#include <jni.h>
#include "llama.h"
#include <algorithm>
#include <cmath>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {
struct Director {
    llama_model * model = nullptr;
    llama_context * context = nullptr;
    std::vector<llama_token> labels;
    ~Director() {
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};

std::string bytes(JNIEnv * env, jbyteArray data) {
    std::string result(env->GetArrayLength(data), '\0');
    env->GetByteArrayRegion(data, 0, result.size(), reinterpret_cast<jbyte *>(result.data()));
    return result;
}

void fail(JNIEnv * env, const char * message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voiceread_cast_LocalDirector_open(JNIEnv * env, jobject, jbyteArray path) {
    try {
        static std::once_flag init;
        std::call_once(init, llama_backend_init);
        auto director = std::make_unique<Director>();
        auto params = llama_model_default_params();
        params.n_gpu_layers = 0;
        director->model = llama_model_load_from_file(bytes(env, path).c_str(), params);
        if (!director->model) throw std::runtime_error("Cannot open director model");
        auto cp = llama_context_default_params();
        cp.n_ctx = 1024;
        cp.n_batch = 512;
        cp.n_threads = cp.n_threads_batch = std::clamp(std::thread::hardware_concurrency(), 1u, 4u);
        director->context = llama_init_from_model(director->model, cp);
        if (!director->context) throw std::runtime_error("Cannot allocate director context");
        const auto * vocab = llama_model_get_vocab(director->model);
        for (char c : std::string("ABCDEFGHX")) {
            llama_token token;
            if (llama_tokenize(vocab, &c, 1, &token, 1, false, false) != 1)
                throw std::runtime_error("Unsupported director vocabulary");
            director->labels.push_back(token);
        }
        return reinterpret_cast<jlong>(director.release());
    } catch (const std::exception & e) {
        fail(env, e.what());
        return 0;
    }
}

// Classify one quote by scoring a single answer token. No book text is generated.
extern "C" JNIEXPORT jint JNICALL
Java_com_voiceread_cast_LocalDirector_classify(JNIEnv * env, jobject, jlong ptr, jbyteArray input, jint count) {
    try {
        if (!ptr || count < 1 || count > 8) throw std::runtime_error("Invalid director options");
        auto & d = *reinterpret_cast<Director *>(ptr);
        auto prompt = bytes(env, input);
        std::vector<llama_token> tokens(llama_n_ctx(d.context));
        int n = llama_tokenize(llama_model_get_vocab(d.model), prompt.data(), prompt.size(),
                               tokens.data(), tokens.size(), false, true);
        if (n <= 0) return -1; // Oversize input, retain the rule result.
        llama_memory_clear(llama_get_memory(d.context), false);
        for (int offset = 0; offset < n; offset += 512) {
            auto batch = llama_batch_get_one(tokens.data() + offset, std::min(512, n - offset));
            if (llama_decode(d.context, batch) != 0) throw std::runtime_error("Director decode failed");
        }
        auto * logits = llama_get_logits_ith(d.context, -1);
        if (!logits) throw std::runtime_error("No director output");
        float best = logits[d.labels.back()];
        int choice = -1;
        for (int i = 0; i < count; ++i) {
            if (logits[d.labels[i]] > best) {
                best = logits[d.labels[i]];
                choice = i;
            }
        }
        return choice;
    } catch (const std::exception & e) {
        fail(env, e.what());
        return -1;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_voiceread_cast_LocalDirector_release(JNIEnv *, jobject, jlong ptr) {
    delete reinterpret_cast<Director *>(ptr);
}
