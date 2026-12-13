#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "ChirpMLSNative.h"

#define MAX_ARG (256u * 1024u)
#define JNI_METHOD(name) Java_cn_youzifeile_chirp_data_NativeCore_##name

static void fail(JNIEnv *env, const char *type) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass cls = (*env)->FindClass(env, type);
    if (cls) {
        (*env)->ThrowNew(env, cls, "Chirp V6");
        (*env)->DeleteLocalRef(env, cls);
    }
}

static void wipe(ChirpBytes bytes) {
    volatile uint8_t *p = (volatile uint8_t *)bytes.ptr;
    for (size_t i = 0; i < bytes.len; ++i) p[i] = 0;
    free((void *)bytes.ptr);
}

static int borrow_copy(JNIEnv *env, jbyteArray input, ChirpBytes *out) {
    if (!input) return 0;
    jsize size = (*env)->GetArrayLength(env, input);
    if ((*env)->ExceptionCheck(env) || size < 0 || (size_t)size > MAX_ARG) return 0;
    if (!size) return 1; // Empty consent/ready rows and singleton Welcome are valid.
    uint8_t *bytes = malloc((size_t)size);
    if (!bytes) {
        fail(env, "java/lang/OutOfMemoryError");
        return 0;
    }
    *out = (ChirpBytes){bytes, (size_t)size};
    (*env)->GetByteArrayRegion(env, input, 0, size, (jbyte *)bytes);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jlong JNICALL JNI_METHOD(create)(JNIEnv *env, jobject self, jbyteArray sid, jbyteArray origin) {
    (void)self;
    ChirpBytes site = {0}, name = {0};
    ChirpMLSContext *ctx = NULL;
    if (borrow_copy(env, sid, &site) && site.len == 32 &&
        borrow_copy(env, origin, &name) && name.len > 0 && name.len <= 4096)
        ctx = chirp_mls_new(site, name);
    wipe(site);
    wipe(name);
    if (!ctx) fail(env, "java/lang/IllegalArgumentException");
    return (jlong)(intptr_t)ctx;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(invokeNative)(JNIEnv *env, jobject self, jlong ctx, jint op, jobjectArray items) {
    (void)self;
    ChirpBytes args[6] = {0};
    ChirpBuffer out = {0};
    jbyteArray result = NULL;
    jsize count = items ? (*env)->GetArrayLength(env, items) : -1;
    if ((*env)->ExceptionCheck(env) || !ctx || count < 0 || count > 6) {
        fail(env, "java/lang/IllegalArgumentException");
        return NULL;
    }
    for (jsize i = 0; i < count; ++i) {
        jbyteArray input = (jbyteArray)(*env)->GetObjectArrayElement(env, items, i);
        int ok = !(*env)->ExceptionCheck(env) && borrow_copy(env, input, &args[i]);
        if (input) (*env)->DeleteLocalRef(env, input);
        if (!ok) {
            fail(env, "java/lang/IllegalArgumentException");
            goto cleanup;
        }
    }
    int32_t code = chirp_mls_call((ChirpMLSContext *)(intptr_t)ctx, (uint32_t)op, args, (size_t)count, &out);
    if (code == -2) fail(env, "java/lang/IllegalStateException");
    if (code != 0) goto cleanup;
    if (out.len > MAX_ARG * 2 || out.len > out.capacity || (out.len && !out.ptr)) {
        fail(env, "java/lang/IllegalStateException");
        goto cleanup;
    }
    result = (*env)->NewByteArray(env, (jsize)out.len);
    if (result && out.len) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)out.len, (const jbyte *)out.ptr);
        if ((*env)->ExceptionCheck(env)) result = NULL;
    }
cleanup:
    chirp_mls_buffer_free(out);
    for (jsize i = 0; i < count; ++i) wipe(args[i]);
    return result;
}

JNIEXPORT jlong JNICALL JNI_METHOD(acquireVoice)(JNIEnv *env, jobject self, jlong ctx) {
    (void)env; (void)self;
    return ctx ? (jlong)(intptr_t)chirp_voice_acquire((ChirpMLSContext *)(intptr_t)ctx) : 0;
}

JNIEXPORT void JNICALL JNI_METHOD(destroy)(JNIEnv *env, jobject self, jlong ctx) {
    (void)env; (void)self;
    chirp_mls_free((ChirpMLSContext *)(intptr_t)ctx);
}
