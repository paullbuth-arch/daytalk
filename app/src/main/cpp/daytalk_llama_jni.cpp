#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <cstring>
#include <algorithm>
#include "llama.h"

#define LOG_TAG "DayTalkLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct LlamaSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    int32_t n_ctx = 4096;
    int32_t n_batch = 512;
    std::mutex mu;

    ~LlamaSession() {
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
    }
};

std::once_flag g_backend_once;

void ensure_backend_initialized() {
    std::call_once(g_backend_once, []() {
        llama_backend_init();
        LOGI("llama_backend_init completed");
    });
}

std::string jstring_to_utf8(JNIEnv * env, jstring jstr) {
    if (!jstr) return {};
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

jbyteArray string_to_jbytearray(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()),
                                reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_daytalk_app_llm_LlamaCppBridge_nativeLoadModel(
        JNIEnv * env,
        jobject /* thiz */,
        jstring jModelPath,
        jint nCtx,
        jint nThreads) {
    ensure_backend_initialized();
    std::string path = jstring_to_utf8(env, jModelPath);
    if (path.empty()) {
        LOGE("Empty model path");
        return 0;
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // 禁用 mmap 重复映射，保留 ARM64 dotprod/i8mm 权重重排全速，同时将峰值 RSS 从 5.2GB 压降至 ~2.8GB
    mparams.load_mode = LLAMA_LOAD_MODE_NONE;
    mparams.use_extra_bufts = true;

    LOGI("Loading GGUF model: %s (nCtx=%d, threads=%d)", path.c_str(), nCtx, nThreads);
    llama_model * model = llama_model_load_from_file(path.c_str(), mparams);
    if (!model) {
        LOGE("llama_model_load_from_file failed: %s", path.c_str());
        return 0;
    }

    int32_t safeCtx = std::clamp<int32_t>(nCtx, 1024, 8192);
    int32_t safeThreads = std::clamp<int32_t>(nThreads, 1, 8);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(safeCtx);
    cparams.n_batch = 512;
    cparams.n_ubatch = 256;
    cparams.n_threads = safeThreads;
    cparams.n_threads_batch = safeThreads;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    cparams.type_k = GGML_TYPE_Q8_0;
    cparams.type_v = GGML_TYPE_Q8_0;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("llama_init_from_model failed");
        llama_model_free(model);
        return 0;
    }

    auto * session = new LlamaSession();
    session->model = model;
    session->ctx = ctx;
    session->n_ctx = safeCtx;
    session->n_batch = static_cast<int32_t>(cparams.n_batch);
    LOGI("GGUF model loaded successfully");
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jbyteArray JNICALL
Java_com_daytalk_app_llm_LlamaCppBridge_nativeCompleteUtf8(
        JNIEnv * env,
        jobject /* thiz */,
        jlong handle,
        jstring jPrompt,
        jstring jGbnfGrammar,
        jint maxTokens,
        jfloat temperature) {
    if (handle == 0) {
        return string_to_jbytearray(env, "");
    }
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    std::lock_guard<std::mutex> lock(session->mu);

    const std::string prompt = jstring_to_utf8(env, jPrompt);
    const std::string grammar = jstring_to_utf8(env, jGbnfGrammar);
    const llama_vocab * vocab = llama_model_get_vocab(session->model);
    if (!vocab || prompt.empty()) {
        return string_to_jbytearray(env, "");
    }

    // 清空上一轮 KV Cache，确保每个微任务完全独立零串台
    llama_memory_clear(llama_get_memory(session->ctx), true);

    // Tokenize prompt (parse_special=true 支持 <|im_start|>, <|im_end|>, <think>, </think>)
    int32_t n_prompt = -llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        nullptr, 0, true, true);
    if (n_prompt <= 0) {
        LOGE("llama_tokenize sizing failed: %d", n_prompt);
        return string_to_jbytearray(env, "");
    }

    std::vector<llama_token> prompt_tokens(static_cast<size_t>(n_prompt));
    int32_t actual = llama_tokenize(
        vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
        prompt_tokens.data(), n_prompt, true, true);
    if (actual < 0) {
        LOGE("llama_tokenize failed: %d", actual);
        return string_to_jbytearray(env, "");
    }
    prompt_tokens.resize(static_cast<size_t>(actual));

    // 安全截断：保证给生成输出至少预留 256 tokens 空间
    const int32_t max_prompt_tokens = session->n_ctx - 256;
    if (static_cast<int32_t>(prompt_tokens.size()) > max_prompt_tokens) {
        LOGI("Truncating prompt tokens from %zu to %d", prompt_tokens.size(), max_prompt_tokens);
        prompt_tokens.resize(static_cast<size_t>(max_prompt_tokens));
    }

    // 分块 Prefill（每次最多 n_batch = 512 tokens）
    const int32_t total_prompt = static_cast<int32_t>(prompt_tokens.size());
    for (int32_t pos = 0; pos < total_prompt; pos += session->n_batch) {
        int32_t chunk = std::min(session->n_batch, total_prompt - pos);
        llama_batch batch = llama_batch_get_one(prompt_tokens.data() + pos, chunk);
        int32_t rc = llama_decode(session->ctx, batch);
        if (rc != 0) {
            LOGE("Prefill llama_decode failed at pos=%d rc=%d", pos, rc);
            return string_to_jbytearray(env, "");
        }
    }

    // 构造采样链：先 GBNF 强语法约束，再轻度复读惩罚 + top_p/min_p + temp
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);

    if (!grammar.empty()) {
        llama_sampler * g_smpl = llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
        if (g_smpl) {
            llama_sampler_chain_add(smpl, g_smpl);
        } else {
            LOGE("Failed to parse GBNF grammar, proceeding unconstrained");
        }
    }

    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 64, 1.06f, 0.0f, 0.0f));
    if (temperature <= 0.05f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.90f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(42));
    }

    const int32_t limit = std::clamp<int32_t>(
        maxTokens, 16, std::max<int32_t>(16, session->n_ctx - total_prompt - 4));

    std::string output;
    output.reserve(static_cast<size_t>(limit) * 4);
    char piece_buf[256];

    for (int32_t i = 0; i < limit; ++i) {
        llama_token tok = llama_sampler_sample(smpl, session->ctx, -1);
        if (llama_vocab_is_eog(vocab, tok)) {
            break;
        }
        int32_t n = llama_token_to_piece(vocab, tok, piece_buf, sizeof(piece_buf), 0, false);
        if (n > 0) {
            output.append(piece_buf, static_cast<size_t>(n));
        } else if (n < 0) {
            std::vector<char> dyn(static_cast<size_t>(-n));
            int32_t n2 = llama_token_to_piece(vocab, tok, dyn.data(), static_cast<int32_t>(dyn.size()), 0, false);
            if (n2 > 0) {
                output.append(dyn.data(), static_cast<size_t>(n2));
            }
        }

        llama_batch next = llama_batch_get_one(&tok, 1);
        if (llama_decode(session->ctx, next) != 0) {
            LOGE("Decode step %d failed", i);
            break;
        }
    }

    llama_sampler_free(smpl);
    LOGI("Completed generation: prompt=%d tok, out=%zu bytes", total_prompt, output.size());
    return string_to_jbytearray(env, output);
}

JNIEXPORT void JNICALL
Java_com_daytalk_app_llm_LlamaCppBridge_nativeFreeModel(
        JNIEnv * /* env */,
        jobject /* thiz */,
        jlong handle) {
    if (handle == 0) return;
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    delete session;
    LOGI("Freed GGUF model handle");
}

} // extern "C"
