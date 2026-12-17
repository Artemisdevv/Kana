// SPDX-License-Identifier: GPL-3.0-only
// Input belongs to the isolated service. Neither native addresses nor file
// paths cross Binder, and all Java callbacks are synchronous copies.
#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include "mobi.h"

#ifdef USE_ENCRYPTION
#error "Kana must never enable libmobi encryption"
#endif

enum {
    LEGACY = 0, HYBRID = 1, KF8 = 2,
    INVALID = -1, PROTECTED = -2, UNSUPPORTED = -3, LIMIT = -4,
    MIB = 1024 * 1024,
    MAX_FILE = 96 * MIB, MAX_MARKUP = 16 * MIB, MAX_RESOURCE = 8 * MIB,
    MAX_OUTPUT = 64 * MIB, MAX_PARTS = 2048
};

// Linker wrapping applies only to this DSO. Intentionally charge cumulative
// allocation requests, including reallocation, to bound expansion and churn.
// This also bounds combined allocations whose individual sizes look harmless.
// The isolated service accepts one request per process. Emulated TLS would allocate recursively via the wrappers.
static size_t remaining;
static bool denied;
void *__real_malloc(size_t);
void *__real_calloc(size_t, size_t);
void *__real_realloc(void *, size_t);
char *__real_strdup(const char *);

static bool charge(size_t size) {
    if (size > remaining) {
        denied = true;
        return false;
    }
    remaining -= size;
    return true;
}

void *__wrap_malloc(size_t size) {
    return charge(size) ? __real_malloc(size) : NULL;
}

void *__wrap_calloc(size_t count, size_t size) {
    if (count && size > SIZE_MAX / count) {
        denied = true;
        return NULL;
    }
    return charge(count * size) ? __real_calloc(count, size) : NULL;
}

void *__wrap_realloc(void *p, size_t size) {
    return charge(size) ? __real_realloc(p, size) : NULL;
}

char *__wrap_strdup(const char *s) {
    return charge(strlen(s) + 1) ? __real_strdup(s) : NULL;
}

static uint16_t be16(const unsigned char *p) {
    return (uint16_t)((p[0] << 8) | p[1]);
}

static uint32_t be32(const unsigned char *p) {
    return ((uint32_t)be16(p) << 16) | be16(p + 2);
}

// Check Palm database offsets before upstream subtraction/allocation. Only
// seekable app-staged regular files are accepted, never provider pipes.
static int inspect(FILE *file, bool *palmdoc) {
    struct stat st;
    if (fstat(fileno(file), &st) || !S_ISREG(st.st_mode) || st.st_size < 94) return INVALID;
    if (st.st_size > MAX_FILE) return LIMIT;
    const uint32_t size = (uint32_t)st.st_size;
    unsigned char header[78], record[8], doc[40];
    if (fread(header, 1, sizeof(header), file) != sizeof(header)) return INVALID;
    *palmdoc = memcmp(header + 60, "TEXtREAd", 8) == 0;
    if (!*palmdoc && memcmp(header + 60, "BOOKMOBI", 8)) return UNSUPPORTED;

    uint32_t count = be16(header + 76);
    if (count < 2 || 78 + 8 * count > size) return INVALID;
    if (count > 32768) return LIMIT;
    uint32_t first = 0, second = 0, previous = 0;
    for (uint32_t i = 0; i < count; ++i) {
        if (fread(record, 1, sizeof(record), file) != sizeof(record)) return INVALID;
        uint32_t pos = be32(record);
        if (pos < 78 + 8 * count || pos >= size || pos <= previous) return INVALID;
        if (i == 0) first = pos;
        if (i == 1) second = pos;
        if (i && pos - previous > MAX_RESOURCE) return LIMIT;
        previous = pos;
    }
    if (size - previous > MAX_RESOURCE) return LIMIT;
    size_t needed = *palmdoc ? 16 : sizeof(doc);
    if (second - first < needed || fseek(file, first, SEEK_SET) ||
        fread(doc, 1, needed, file) != needed) return INVALID;
    // Reject any encryption flag before loading even the header into libmobi.
    if (be16(doc + 12)) return PROTECTED;
    if (!be32(doc + 4) || !be16(doc + 8) || be16(doc + 8) >= count) return INVALID;
    if (be32(doc + 4) > MAX_MARKUP) return LIMIT;
    if (!*palmdoc) {
        if (memcmp(doc + 16, "MOBI", 4) || be32(doc + 20) > second - first - 16) return INVALID;
        uint32_t encoding = be32(doc + 28);
        if (encoding && encoding != MOBI_UTF8 && encoding != MOBI_CP1252) return UNSUPPORTED;
        if (be32(doc + 36) > 8) return UNSUPPORTED;
    }
    return fseek(file, 0, SEEK_SET) ? INVALID : LEGACY;
}

typedef struct {
    JNIEnv *env;
    jobject sink;
    jmethodID metadata;
    jmethodID part;
    size_t total, markup, parts;
} Output;

static int emit(Output *out, const char *key, int id, const void *data, size_t size) {
    if (!data || !size) return INVALID;
    if (size > MAX_OUTPUT - out->total) return LIMIT;
    if (id < 0 && size > 65536) return LIMIT;
    if (id >= 0) {
        if (++out->parts > MAX_PARTS) return LIMIT;
        if (strcmp(key, "m:html") == 0 || strcmp(key, "f:html") == 0 || strcmp(key, "r:html") == 0) {
            if (size > MAX_MARKUP - out->markup) return LIMIT;
            out->markup += size;
        } else if (size > MAX_RESOURCE) return LIMIT;
    }
    out->total += size;
    JNIEnv *env = out->env;
    if ((*env)->PushLocalFrame(env, 2) < 0) return LIMIT;
    jstring name = (*env)->NewStringUTF(env, key);
    jbyteArray bytes = name ? (*env)->NewByteArray(env, (jsize)size) : NULL;
    if (bytes) {
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)size, (const jbyte *)data);
        if (!(*env)->ExceptionCheck(env)) {
            if (id < 0) (*env)->CallVoidMethod(env, out->sink, out->metadata, name, bytes);
            else (*env)->CallVoidMethod(env, out->sink, out->part, name, id, bytes);
        }
    }
    (*env)->PopLocalFrame(env, NULL);
    return (*env)->ExceptionCheck(env) ? INVALID : LEGACY;
}

static int metadata(Output *out, const MOBIData *book, bool palmdoc) {
    static const struct { const char *key; char *(*get)(const MOBIData *); } fields[] = {
        {"title", mobi_meta_get_title}, {"author", mobi_meta_get_author},
        {"language", mobi_meta_get_language}, {"publisher", mobi_meta_get_publisher},
        {"identifier", mobi_meta_get_isbn}, {"description", mobi_meta_get_description},
        {"subject", mobi_meta_get_subject}, {"date", mobi_meta_get_publishdate},
        {"rights", mobi_meta_get_copyright}, {"asin", mobi_meta_get_asin},
    };
    for (size_t i = 0; i < sizeof(fields) / sizeof(fields[0]); i++) {
        char *value = fields[i].get(book);
        int rc = value && *value ? emit(out, fields[i].key, -1, value, strlen(value)) : LEGACY;
        free(value);
        if (rc < 0) return rc;
    }
    MOBIExthHeader *cover = mobi_get_exthrecord_by_tag(book, EXTH_COVEROFFSET);
    if (cover && cover->size == 4 && cover->data) {
        char digits[11];
        uint32_t n = be32(cover->data);
        if (n != MOBI_NOTSET) {
            int len = snprintf(digits, sizeof(digits), "%u", n);
            int rc = emit(out, "cover", -1, digits, (size_t)len);
            if (rc < 0) return rc;
        }
    }
    return palmdoc ? emit(out, "palmdoc", -1, "1", 1) : LEGACY;
}

static int emit_parts(Output *out, const MOBIPart *part, bool kf8, char collection) {
    size_t count = 0;
    for (; part; part = part->next) {
        if (++count > MAX_PARTS + 2 || part->uid > INT_MAX) return LIMIT;
        const char *kind;
        switch (part->type) {
            case T_HTML: kind = "html"; break;
            case T_CSS: kind = "css"; break;
            case T_JPG: kind = "jpg"; break;
            case T_PNG: kind = "png"; break;
            case T_GIF: kind = "gif"; break;
            case T_NCX: kind = "ncx"; break;
            case T_TTF: if (!kf8) continue; kind = "ttf"; break;
            case T_OTF: if (!kf8) continue; kind = "otf"; break;
            case T_SVG: if (!kf8) continue; kind = "svg"; break;
            default: continue;
        }
        char wire_kind[16];
        int n = snprintf(wire_kind, sizeof(wire_kind), "%c:%s", collection, kind);
        if (n < 0 || (size_t)n >= sizeof(wire_kind)) return INVALID;
        int rc = emit(out, wire_kind, (int)part->uid, part->data, part->size);
        if (rc < 0) return rc;
    }
    return LEGACY;
}

static int error_code(MOBI_RET result) {
    switch (result) {
        case MOBI_MALLOC_FAILED: return LIMIT;
        case MOBI_FILE_UNSUPPORTED: return UNSUPPORTED;
        case MOBI_FILE_ENCRYPTED: case MOBI_DRM_UNSUPPORTED: return PROTECTED;
        default: return INVALID;
    }
}

static int extract(FILE *file, MOBIData *book, Output *out) {
    bool palmdoc;
    int rc = inspect(file, &palmdoc);
    if (rc < 0) return rc;
    // Selection must precede loading, when libmobi chooses the primary header.
    mobi_parse_kf7(book);
    MOBI_RET result = mobi_load_file(book, file);
    if (result != MOBI_SUCCESS) return error_code(result);
    const bool hybrid = mobi_is_hybrid(book);
    if (!book->rh || (hybrid && (!book->next || !book->next->rh))) return INVALID;
    if (book->rh->encryption_type || (hybrid && book->next->rh->encryption_type)) return PROTECTED;
    if (!palmdoc && (!book->mh || mobi_get_fileversion(book) == MOBI_NOTSET)) return INVALID;
    if (mobi_is_replica(book) || mobi_is_dictionary(book)) return UNSUPPORTED;
    const bool kf8 = mobi_is_kf8(book);
    if (hybrid && (kf8 || book->rh->text_record_count >= book->kf8_boundary_offset)) return INVALID;
    if (mobi_get_text_maxsize(book) > MAX_MARKUP + 65536) return LIMIT;
    size_t headers = 0, header_bytes = 0;
    for (const MOBIExthHeader *h = book->eh; h; h = h->next) {
        if (++headers > 1024 || h->size > MIB - header_bytes) return LIMIT;
        header_bytes += h->size;
    }

    MOBIRawml *raw = mobi_init_rawml(book);
    if (!raw) return LIMIT;
    result = mobi_parse_rawml_opt(raw, book, true, false, true);
    if (result != MOBI_SUCCESS) rc = error_code(result);
    else if (!raw->markup || !raw->flow || raw->flow->type != T_HTML) rc = UNSUPPORTED;
    else if (!kf8 && raw->flow->size < book->rh->text_length) rc = INVALID;
    else {
        rc = metadata(out, book, palmdoc);
        if (!rc) rc = emit_parts(out, raw->markup, kf8, 'm');
        if (!rc && !out->markup) rc = INVALID;
        if (!rc) rc = emit_parts(out, raw->flow->next, kf8, 'f');
        if (!rc) rc = emit_parts(out, raw->resources, kf8, 'r');
        if (!rc) rc = hybrid ? HYBRID : kf8 ? KF8 : LEGACY;
    }
    mobi_free_rawml(raw);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_artemis_ebookreader_formats_MobiNative_extract(JNIEnv *env, jobject self, jint fd, jobject sink) {
    (void)self;
    if (!sink || fd < 0) return INVALID;
    jclass type = (*env)->GetObjectClass(env, sink);
    if (!type) return INVALID;
    Output out = {.env = env, .sink = sink};
    out.metadata = (*env)->GetMethodID(env, type, "metadata", "(Ljava/lang/String;[B)V");
    if (!out.metadata) return INVALID;
    out.part = (*env)->GetMethodID(env, type, "part", "(Ljava/lang/String;I[B)V");
    if (!out.part) return INVALID;

    int handle = dup(fd);
    if (handle < 0) return INVALID;
    FILE *file = fdopen(handle, "rb");
    if (!file) {
        close(handle);
        return INVALID;
    }
    remaining = 384 * MIB;
    denied = false;
    MOBIData *book = mobi_init();
    int status = book ? extract(file, book, &out) : LIMIT;
    if (book) mobi_free(book);
    fclose(file);
    return denied ? LIMIT : status;
}
