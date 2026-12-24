#include <fcntl.h>
#include <jni.h>

JNIEXPORT jint JNICALL
Java_com_artemis_ebookreader_pdf_isolation_LegacyDescriptor_flags(
        JNIEnv *env, jobject self, jint fd, jboolean non_blocking) {
    const int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || (non_blocking && fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0)) {
        (*env)->ThrowNew(env, (*env)->FindClass(env, "java/io/IOException"),
                         "Could not configure PDF descriptor");
        return -1;
    }
    return flags;
}
