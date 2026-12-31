#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "chibi_tts_ffi.h"

static void fail(JNIEnv *env, const char *message) {
    if (!(*env)->ExceptionCheck(env)) {
        jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (cls) (*env)->ThrowNew(env, cls, message);
    }
}

// The private model paths are ASCII. Novel text is passed separately as standard UTF-8.
JNIEXPORT jlong JNICALL Java_com_voiceread_tts_MiliNative_open(
        JNIEnv *env, jobject self, jstring voice, jstring yomi) {
    const char *a = (*env)->GetStringUTFChars(env, voice, NULL);
    if (!a) return 0;
    const char *b = (*env)->GetStringUTFChars(env, yomi, NULL);
    char *error = NULL;
    ChibiTtsHandle *handle = b ? chibi_tts_create_mandarin(a, b, &error) : NULL;
    (*env)->ReleaseStringUTFChars(env, voice, a);
    if (b) (*env)->ReleaseStringUTFChars(env, yomi, b);
    if (!handle) fail(env, error ? error : "Mili model load failed");
    if (error) chibi_tts_free_string(error);
    return (jlong)handle;
}

JNIEXPORT jfloatArray JNICALL Java_com_voiceread_tts_MiliNative_synthesize(
        JNIEnv *env, jobject self, jlong handle, jbyteArray utf8, jfloat speed) {
    jsize size = (*env)->GetArrayLength(env, utf8);
    char *text = malloc((size_t)size + 1);
    if (!text) {
        fail(env, "Mili input allocation failed");
        return NULL;
    }
    (*env)->GetByteArrayRegion(env, utf8, 0, size, (jbyte *)text);
    text[size] = 0;
    uint8_t *wav = NULL;
    size_t len = 0;
    char *error = NULL;
    int status = chibi_tts_synthesize_mandarin_wav((ChibiTtsHandle *)handle,
        text, NULL, speed, 0, 0, &wav, &len, &error);
    free(text);
    jfloatArray result = NULL;
    if (status) {
        if (error && !strcmp(error, "input contains no speakable Mandarin text"))
            result = (*env)->NewFloatArray(env, 0);
        else
            fail(env, error ? error : "Mili synthesis failed");
    } else if (len <= 44 || len % 2 || len > INT32_MAX || memcmp(wav, "RIFF", 4) ||
               memcmp(wav + 8, "WAVEfmt ", 8) || memcmp(wav + 36, "data", 4) ||
               wav[20] != 1 || wav[22] != 1 || wav[34] != 16 ||
               chibi_tts_sample_rate((ChibiTtsHandle *)handle) != 24000) {
        fail(env, "Unexpected Mili audio format");
    } else {
        // The pinned runtime guarantees a canonical 44-byte mono PCM16 header.
        jsize count = (jsize)((len - 44) / 2);
        result = (*env)->NewFloatArray(env, count);
        if (result) {
            jfloat buf[2048];
            for (jsize pos = 0; pos < count; pos += 2048) {
                jsize n = count - pos < 2048 ? count - pos : 2048;
                for (jsize i = 0; i < n; i++) {
                    const uint8_t *p = wav + 44 + 2 * (pos + i);
                    buf[i] = (int16_t)(p[0] | (p[1] << 8)) / 32768.0f;
                }
                (*env)->SetFloatArrayRegion(env, result, pos, n, buf);
                if ((*env)->ExceptionCheck(env)) break;
            }
        }
    }
    if (wav) chibi_tts_free_buffer(wav, len);
    if (error) chibi_tts_free_string(error);
    return result;
}

JNIEXPORT void JNICALL Java_com_voiceread_tts_MiliNative_close(
        JNIEnv *env, jobject self, jlong handle) {
    chibi_tts_destroy((ChibiTtsHandle *)handle);
}
