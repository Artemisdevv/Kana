#define _GNU_SOURCE
#include <jni.h>
#include <link.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>

struct snapshot { char text[8192]; int used; };

// Read the bridge's already-relocated PLT slots. Looking up a basename alone
// can select another namespace's copy when Android preloads a system PDFium.
static int bindings(const struct dl_phdr_info *info, struct snapshot *s) {
    const uintptr_t base = info->dlpi_addr;
    const ElfW(Dyn) *dyn = NULL;
    for (int i = 0; i < info->dlpi_phnum; i++)
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC)
            dyn = (const ElfW(Dyn)*)(base + info->dlpi_phdr[i].p_vaddr);
    if (!dyn) return 1;
    const ElfW(Sym) *symbols = NULL;
    const char *strings = NULL;
    const char *slots = NULL;
    size_t bytes = 0, stride = 0;
    for (; dyn->d_tag != DT_NULL; ++dyn) {
        uintptr_t value = dyn->d_un.d_val;
        switch (dyn->d_tag) {
            case DT_SYMTAB: symbols = (const ElfW(Sym)*)(base + value); break;
            case DT_STRTAB: strings = (const char*)(base + value); break;
            case DT_JMPREL: slots = (const char*)(base + value); break;
            case DT_PLTRELSZ: bytes = value; break;
            case DT_PLTREL: stride = value == DT_RELA ? sizeof(ElfW(Rela)) : sizeof(ElfW(Rel)); break;
        }
    }
    if (!symbols || !strings || !slots || !stride || bytes % stride) return 1;
    for (size_t i = 0; i < bytes; i += stride) {
        const ElfW(Rel) *rel = (const ElfW(Rel)*)(slots + i);
#ifdef __LP64__
        size_t index = ELF64_R_SYM(rel->r_info);
#else
        size_t index = ELF32_R_SYM(rel->r_info);
#endif
        const char *name = strings + symbols[index].st_name;
        if (strcmp(name, "FPDF_LoadCustomDocument") && strcmp(name, "FPDF_RenderPageBitmap") &&
            strcmp(name, "FPDF_RenderPageBitmapWithMatrix")) continue;
        void *address = *(void **)(base + rel->r_offset);
        Dl_info owner = {0};
        if (!dladdr(address, &owner)) return 1;
        int left = sizeof(s->text) - s->used;
        int count = snprintf(s->text + s->used, left, "%s|%s|%p|%s\n",
                             owner.dli_fname, name, address, owner.dli_fname);
        if (count < 0 || count >= left) return 1;
        s->used += count;
    }
    return 0;
}

static int inspect(struct dl_phdr_info *info, size_t size, void *data) {
    const char *path = info->dlpi_name;
    if (!path || !strstr(path, "libpdfium")) return 0;
    struct snapshot *s = data;
    const char *name = strrchr(path, '/');
    name = name ? name + 1 : path;
    int bridge = !strcmp(name, "libpdfiumandroid.so");
    const char *symbol = bridge ? "JNI_OnLoad" : "module";
    // Never introduce PDFium into a process just to test for its presence.
    void *handle = bridge ? dlopen(path, RTLD_NOLOAD | RTLD_NOW) : NULL;
    void *address = handle ? dlsym(handle, symbol) : NULL;
    Dl_info owner = {0};
    int found = address && dladdr(address, &owner);
    int left = sizeof(s->text) - s->used;
    int count = snprintf(s->text + s->used, left, "%s|%s|%p|%s\n",
                         path, symbol, address, found ? owner.dli_fname : "unresolved");
    if (handle) dlclose(handle);
    if (count < 0 || count >= left) return 1;
    s->used += count;
    return bridge ? bindings(info, s) : 0;
}

JNIEXPORT jstring JNICALL
Java_com_artemis_ebookreader_pdf_isolation_PdfSymbols_snapshot(JNIEnv *env, jobject self) {
    struct snapshot s = {0};
    if (dl_iterate_phdr(inspect, &s)) return NULL;
    return (*env)->NewStringUTF(env, s.text);
}
