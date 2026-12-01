#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <sys/resource.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

#include "ggml-cpu.h"
#include "qwen.h"

#define LOG_TAG "VoiceReadTTS"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct EngineHolder {
    qt_context * ctx = nullptr;
    std::atomic<bool> cancel_flag{false};
};

// 将当前推理线程（以及后续由 ggml-cpu 派生继承亲和性的 worker 线程）绑定到全部大/中性能核，
// 避免单颗 A520 小核成为每层矩阵乘同步栅栏的木桶短板。
static void pin_to_performance_cores(bool verbose_log) {
    long freqs[32] = {};
    long min_freq = 0;
    long max_freq = 0;
    int valid = 0;
    for (int i = 0; i < 32; ++i) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        FILE * f = fopen(path, "r");
        if (!f) continue;
        long khz = 0;
        if (fscanf(f, "%ld", &khz) == 1 && khz > 0) {
            freqs[i] = khz;
            if (min_freq == 0 || khz < min_freq) min_freq = khz;
            if (khz > max_freq) max_freq = khz;
            valid++;
        }
        fclose(f);
    }
    if (valid < 4 || max_freq <= min_freq) return;

    cpu_set_t mask;
    CPU_ZERO(&mask);
    int pinned_count = 0;
    std::string core_list;
    for (int i = 0; i < 32; ++i) {
        if (freqs[i] > min_freq) {
            CPU_SET(i, &mask);
            pinned_count++;
            if (!core_list.empty()) core_list += ",";
            core_list += std::to_string(i);
        }
    }
    if (pinned_count >= 2) {
        int rc = sched_setaffinity(0, sizeof(mask), &mask);
        if (verbose_log) {
            LOGI("CPU affinity pin to %d perf cores [%s] (min_little=%ldkHz max_big=%ldkHz) rc=%d",
                 pinned_count, core_list.c_str(), min_freq, max_freq, rc);
        }
    }
}

static void android_log_bridge(enum qt_log_level level, const char * msg, void * /*user_data*/) {
    if (level >= QT_LOG_ERROR) {
        LOGE("%s", msg);
    } else if (level >= QT_LOG_INFO) {
        LOGI("%s", msg);
    }
}

struct StreamBridgeCtx {
    JavaVM * jvm = nullptr;
    jobject callback_global = nullptr;
    jmethodID on_chunk_mid = nullptr;
    std::atomic<bool> * cancel_flag = nullptr;
    std::chrono::steady_clock::time_point start_tp;
    int64_t first_chunk_ms = -1;
    int64_t total_samples = 0;
    int chunk_count = 0;
};

static bool cancel_bridge(void * user_data) {
    auto * flag = static_cast<std::atomic<bool> *>(user_data);
    return flag != nullptr && flag->load(std::memory_order_relaxed);
}

static bool chunk_bridge(const float * samples, int n_samples, void * user_data) {
    auto * ctx = static_cast<StreamBridgeCtx *>(user_data);
    if (!ctx || !ctx->jvm || !ctx->callback_global || !ctx->on_chunk_mid) return false;
    if (ctx->cancel_flag && ctx->cancel_flag->load(std::memory_order_relaxed)) return false;
    if (n_samples <= 0) return true;

    if (ctx->first_chunk_ms < 0) {
        auto now = std::chrono::steady_clock::now();
        ctx->first_chunk_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - ctx->start_tp).count();
    }
    ctx->total_samples += n_samples;
    ctx->chunk_count++;

    JNIEnv * env = nullptr;
    bool attached = false;
    if (ctx->jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (ctx->jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return false;
        }
        attached = true;
    }

    jfloatArray arr = env->NewFloatArray(n_samples);
    bool keep_going = false;
    if (arr != nullptr) {
        env->SetFloatArrayRegion(arr, 0, n_samples, samples);
        jboolean res = env->CallBooleanMethod(ctx->callback_global, ctx->on_chunk_mid, arr);
        keep_going = (res == JNI_TRUE) && !env->ExceptionCheck();
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            keep_going = false;
        }
        env->DeleteLocalRef(arr);
    }

    if (attached) {
        ctx->jvm->DetachCurrentThread();
    }
    return keep_going;
}

static bool read_binary_floats(const std::string & path, std::vector<float> & out) {
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) return false;
    std::streamsize sz = ifs.tellg();
    if (sz <= 0 || (sz % sizeof(float)) != 0) return false;
    ifs.seekg(0, std::ios::beg);
    out.resize(static_cast<size_t>(sz) / sizeof(float));
    return static_cast<bool>(ifs.read(reinterpret_cast<char *>(out.data()), sz));
}

static bool read_binary_int32s(const std::string & path, std::vector<int32_t> & out) {
    std::ifstream ifs(path, std::ios::binary | std::ios::ate);
    if (!ifs.is_open()) return false;
    std::streamsize sz = ifs.tellg();
    if (sz <= 0 || (sz % sizeof(int32_t)) != 0) return false;
    ifs.seekg(0, std::ios::beg);
    out.resize(static_cast<size_t>(sz) / sizeof(int32_t));
    return static_cast<bool>(ifs.read(reinterpret_cast<char *>(out.data()), sz));
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeInit(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring jTalkerPath,
    jstring jCodecPath,
    jfloat codecChunkSec
) {
    setpriority(PRIO_PROCESS, 0, -10);
    pin_to_performance_cores(true);
    qt_log_set(android_log_bridge, nullptr);

    const char * talker_c = env->GetStringUTFChars(jTalkerPath, nullptr);
    const char * codec_c = env->GetStringUTFChars(jCodecPath, nullptr);

    qt_init_params params;
    qt_init_default_params(&params);
    params.talker_path = talker_c;
    params.codec_path = codec_c;
    params.use_fa = false;
    params.max_batch = 1;
    params.codec_chunk_sec = codecChunkSec > 0.5f ? codecChunkSec : 8.0f;
    params.device = "CPU";

    LOGI("Initializing qwentts.cpp (%s) backend=CPU neon=%d fp16=%d dotprod=%d i8mm=%d talker=%s codec=%s chunk=%.1fs",
         qt_version(),
         ggml_cpu_has_neon(),
         ggml_cpu_has_fp16_va(),
         ggml_cpu_has_dotprod(),
         ggml_cpu_has_matmul_int8(),
         talker_c, codec_c, params.codec_chunk_sec);
    auto init_t0 = std::chrono::steady_clock::now();
    qt_context * ctx = qt_init(&params);
    auto init_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - init_t0).count();
    LOGI("qt_init finished in %lld ms (ok=%d)", static_cast<long long>(init_ms), ctx != nullptr ? 1 : 0);

    env->ReleaseStringUTFChars(jTalkerPath, talker_c);
    env->ReleaseStringUTFChars(jCodecPath, codec_c);

    if (!ctx) {
        LOGE("qt_init failed: %s", qt_last_error());
        return 0L;
    }

    auto * holder = new EngineHolder();
    holder->ctx = ctx;
    return reinterpret_cast<jlong>(holder);
}

JNIEXPORT jboolean JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeExtractVoiceRefToFiles(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handle,
    jfloatArray jRefAudio24k,
    jstring jOutSpkPath,
    jstring jOutCodesPath
) {
    auto * holder = reinterpret_cast<EngineHolder *>(handle);
    if (!holder || !holder->ctx || !jRefAudio24k) return JNI_FALSE;

    jsize n = env->GetArrayLength(jRefAudio24k);
    jfloat * samples = env->GetFloatArrayElements(jRefAudio24k, nullptr);
    if (!samples) return JNI_FALSE;

    qt_voice_ref ref = {};
    qt_status st = qt_extract_voice_ref(holder->ctx, samples, static_cast<int>(n), &ref);
    env->ReleaseFloatArrayElements(jRefAudio24k, samples, JNI_ABORT);

    if (st != QT_STATUS_OK) {
        LOGE("qt_extract_voice_ref failed (%d): %s", static_cast<int>(st), qt_last_error());
        return JNI_FALSE;
    }

    const char * spk_path = env->GetStringUTFChars(jOutSpkPath, nullptr);
    const char * codes_path = env->GetStringUTFChars(jOutCodesPath, nullptr);

    bool ok = true;
    {
        std::ofstream ofs(spk_path, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open() || !ref.ref_spk_emb || ref.ref_spk_dim <= 0) {
            ok = false;
        } else {
            ofs.write(reinterpret_cast<const char *>(ref.ref_spk_emb),
                      static_cast<std::streamsize>(ref.ref_spk_dim) * sizeof(float));
        }
    }
    if (ok && ref.ref_codes && ref.ref_T > 0 && ref.num_codebooks > 0) {
        std::ofstream ofs(codes_path, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open()) {
            ok = false;
        } else {
            int64_t total = static_cast<int64_t>(ref.num_codebooks) * ref.ref_T;
            ofs.write(reinterpret_cast<const char *>(ref.ref_codes),
                      static_cast<std::streamsize>(total) * sizeof(int32_t));
        }
    }

    env->ReleaseStringUTFChars(jOutSpkPath, spk_path);
    env->ReleaseStringUTFChars(jOutCodesPath, codes_path);
    qt_voice_ref_free(&ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeSynthesizeStream(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handle,
    jstring jText,
    jstring jLang,
    jstring jSpkEmbPath,
    jstring jRefCodesPath,
    jstring jRefText,
    jfloatArray jFallbackAudio24k,
    jint maxTokens,
    jfloat repPenalty,
    jobject jChunkCallback
) {
    auto * holder = reinterpret_cast<EngineHolder *>(handle);
    if (!holder || !holder->ctx || !jText || !jChunkCallback) {
        return QT_STATUS_INVALID_PARAMS;
    }
    holder->cancel_flag.store(false, std::memory_order_relaxed);
    pin_to_performance_cores(false);

    const char * text_c = env->GetStringUTFChars(jText, nullptr);
    const char * lang_c = jLang ? env->GetStringUTFChars(jLang, nullptr) : nullptr;
    const char * ref_text_c = jRefText ? env->GetStringUTFChars(jRefText, nullptr) : nullptr;

    std::vector<float> spk_emb;
    std::vector<int32_t> ref_codes;
    bool has_preencoded_spk = false;
    bool has_preencoded_codes = false;

    if (jSpkEmbPath) {
        const char * p = env->GetStringUTFChars(jSpkEmbPath, nullptr);
        if (p && p[0] != '\0') has_preencoded_spk = read_binary_floats(p, spk_emb);
        env->ReleaseStringUTFChars(jSpkEmbPath, p);
    }
    if (jRefCodesPath) {
        const char * p = env->GetStringUTFChars(jRefCodesPath, nullptr);
        if (p && p[0] != '\0') has_preencoded_codes = read_binary_int32s(p, ref_codes);
        env->ReleaseStringUTFChars(jRefCodesPath, p);
    }

    jfloat * raw_audio_ptr = nullptr;
    jsize raw_audio_len = 0;
    if (!has_preencoded_spk && jFallbackAudio24k) {
        raw_audio_len = env->GetArrayLength(jFallbackAudio24k);
        raw_audio_ptr = env->GetFloatArrayElements(jFallbackAudio24k, nullptr);
    }

    qt_tts_params p;
    qt_tts_default_params(&p);
    p.text = text_c;
    p.lang = (lang_c && lang_c[0] != '\0') ? lang_c : "auto";
    p.max_new_tokens = maxTokens > 24 ? maxTokens : 240;
    p.repetition_penalty = repPenalty > 1.0f ? repPenalty : 1.35f;

    if (has_preencoded_spk) {
        p.ref_spk_emb = spk_emb.data();
        p.ref_spk_dim = static_cast<int>(spk_emb.size());
        int K = qt_num_codebooks(holder->ctx);
        if (has_preencoded_codes && K > 0 && (ref_codes.size() % static_cast<size_t>(K)) == 0 &&
            ref_text_c && ref_text_c[0] != '\0') {
            p.ref_codes = ref_codes.data();
            p.ref_T = static_cast<int>(ref_codes.size() / static_cast<size_t>(K));
            p.ref_text = ref_text_c;
        }
    } else if (raw_audio_ptr && raw_audio_len > 0) {
        p.ref_audio_24k = raw_audio_ptr;
        p.ref_n_samples = static_cast<int>(raw_audio_len);
        if (ref_text_c && ref_text_c[0] != '\0') {
            p.ref_text = ref_text_c;
        }
    }

    JavaVM * jvm = nullptr;
    env->GetJavaVM(&jvm);
    jclass cbCls = env->GetObjectClass(jChunkCallback);
    jmethodID mid = env->GetMethodID(cbCls, "onAudioChunk", "([F)Z");
    jobject globalCb = env->NewGlobalRef(jChunkCallback);

    StreamBridgeCtx stream_ctx;
    stream_ctx.jvm = jvm;
    stream_ctx.callback_global = globalCb;
    stream_ctx.on_chunk_mid = mid;
    stream_ctx.cancel_flag = &holder->cancel_flag;
    stream_ctx.start_tp = std::chrono::steady_clock::now();

    p.on_chunk = chunk_bridge;
    p.on_chunk_user_data = &stream_ctx;
    p.cancel = cancel_bridge;
    p.cancel_user_data = &holder->cancel_flag;

    const size_t text_bytes = text_c ? strlen(text_c) : 0;
    qt_audio out = {};
    qt_status st = qt_synthesize(holder->ctx, &p, &out);
    qt_audio_free(&out);

    auto total_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - stream_ctx.start_tp).count();
    double audio_sec = static_cast<double>(stream_ctx.total_samples) / 24000.0;
    double rtf = audio_sec > 0.01 ? (static_cast<double>(total_ms) / 1000.0) / audio_sec : 0.0;
    LOGI("[Perf] st=%d text_bytes=%zu chunks=%d audio=%.2fs first_chunk=%lldms total=%lldms RTF=%.2f",
         static_cast<int>(st), text_bytes, stream_ctx.chunk_count, audio_sec,
         static_cast<long long>(stream_ctx.first_chunk_ms), static_cast<long long>(total_ms), rtf);

    env->DeleteGlobalRef(globalCb);
    if (raw_audio_ptr) {
        env->ReleaseFloatArrayElements(jFallbackAudio24k, raw_audio_ptr, JNI_ABORT);
    }
    if (ref_text_c) env->ReleaseStringUTFChars(jRefText, ref_text_c);
    if (lang_c) env->ReleaseStringUTFChars(jLang, lang_c);
    env->ReleaseStringUTFChars(jText, text_c);

    if (st != QT_STATUS_OK && st != QT_STATUS_CANCELLED) {
        LOGE("qt_synthesize failed (%d): %s", static_cast<int>(st), qt_last_error());
    }
    return static_cast<jint>(st);
}

JNIEXPORT void JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeCancel(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * holder = reinterpret_cast<EngineHolder *>(handle);
    if (holder) {
        holder->cancel_flag.store(true, std::memory_order_relaxed);
    }
}

JNIEXPORT void JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeFree(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * holder = reinterpret_cast<EngineHolder *>(handle);
    if (holder) {
        if (holder->ctx) {
            qt_free(holder->ctx);
            holder->ctx = nullptr;
        }
        delete holder;
    }
}

JNIEXPORT jstring JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativeLastError(JNIEnv * env, jobject /*thiz*/) {
    const char * err = qt_last_error();
    return env->NewStringUTF(err ? err : "");
}

JNIEXPORT void JNICALL
Java_com_voiceread_tts_QwenTtsBridge_nativePinPerfCores(JNIEnv * /*env*/, jobject /*thiz*/) {
    setpriority(PRIO_PROCESS, 0, -10);
    pin_to_performance_cores(true);
}

} // extern "C"
