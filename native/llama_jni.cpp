// Clio Pet local GGUF engine — llama.cpp JNI bridge (0.7.0 → 0.7.1 패치 A)
// Kotlin side: com.clio.petapp.LocalEngine (object)
// Design: Kotlin drives the token loop (nativeNext per token) so cancellation
// is a simple volatile flag check on the Kotlin side.
//
// 0.7.1 hardening (Pickle crash analysis):
// - batch add return value checked (C2), memory module null check (C3)
// - actual n_ctx/n_batch/n_ubatch read back from context (C4)
// - prompt budget = n_ctx - 832 (MAX_NEW_TOKENS 768 + 64) (C5)
// - nativeNext: null = normal end (EOG / ctx full), decode failure throws (C6)
// - load-time canary decode proves KV/batch/graph are usable
#include <jni.h>
#include <android/log.h>
#include "llama.h"

#include <algorithm>
#include <atomic>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "ClioLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Engine {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    llama_sampler* smpl = nullptr;
    llama_batch_ext* batch = nullptr;
    const llama_vocab* vocab = nullptr;
    int32_t n_ctx = 0;     // actual value read back via llama_n_ctx()
    int32_t n_batch = 0;   // actual value read back via llama_n_batch()
    int32_t n_ubatch = 0;  // actual value read back via llama_n_ubatch()
    int32_t n_pos = 0;
    std::atomic<bool> in_use{false}; // set while a generation owns the engine
};

// MAX_NEW_TOKENS(768) + 64 — keep in sync with LocalEngine.PROMPT_RESERVE
constexpr int32_t kPromptReserve = 832;

Engine* from_handle(jlong h) { return reinterpret_cast<Engine*>(h); }

void throw_illegal_state(JNIEnv* env, const char* msg) {
    jclass ex = env->FindClass("java/lang/IllegalStateException");
    if (ex != nullptr) env->ThrowNew(ex, msg);
}

// Fill the batch with tokens at consecutive positions starting from pos_0,
// output logits only for the last one. Returns false if any add fails (C2).
bool batch_set_tokens_checked(llama_batch_ext* b, const llama_token* toks,
                              int32_t n, llama_pos pos0) {
    if (b == nullptr || n <= 0) return false;
    llama_batch_ext_clear(b);
    int32_t last = -1;
    for (int32_t i = 0; i < n; ++i) {
        const int32_t idx = llama_batch_ext_add_token(b, 0, toks[i]);
        if (idx < 0) {
            LOGE("batch add failed at %d/%d (idx=%d)", i, n, idx);
            return false;
        }
        llama_pos p = pos0 + i;
        llama_batch_ext_set_pos(b, idx, &p);
        last = idx;
    }
    if (last < 0) return false;
    return llama_batch_ext_set_output_logits(b, last, true);
}

// Prove KV cache / batch / graph are actually usable with a 1-token decode.
// Catches "load succeeded but buffers unusable" (memory pressure) at load time.
int canaryDecode(Engine* e) {
    llama_token t = llama_vocab_bos(e->vocab);
    if (t < 0) { // model without BOS: tokenize a plain char (no special tokens)
        char c = 'a';
        if (llama_tokenize(e->vocab, &c, 1, &t, 1, false, false) != 1) return -2;
    }
    llama_batch_ext_clear(e->batch);
    const int32_t idx = llama_batch_ext_add_token(e->batch, 0, t);
    if (idx < 0) return -2;
    llama_pos p = 0;
    llama_batch_ext_set_pos(e->batch, idx, &p);
    llama_batch_ext_set_output_logits(e->batch, idx, true);
    const int rc = llama_process(e->ctx, LLAMA_PROCESS_TYPE_DECODE, e->batch);
    llama_memory_clear(llama_get_memory(e->ctx), true);
    e->n_pos = 0;
    return rc;
}

std::string jstring_to_std(JNIEnv* env, jstring s) {
    if (s == nullptr) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

bool g_backend_init = false;

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_clio_petapp_LocalEngine_nativeBackendInit(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!g_backend_init) {
        llama_backend_init();
        g_backend_init = true;
        LOGI("llama backend init done");
    }
}

JNIEXPORT jlong JNICALL
Java_com_clio_petapp_LocalEngine_nativeLoad(JNIEnv* env, jobject /*thiz*/,
                                            jstring path, jint n_ctx, jint n_batch,
                                            jint n_ubatch, jint n_threads) {
    if (!g_backend_init) {
        llama_backend_init();
        g_backend_init = true;
    }
    const std::string path_str = jstring_to_std(env, path);
    if (path_str.empty()) {
        LOGE("nativeLoad: empty path");
        return 0;
    }

    auto* e = new Engine();

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0; // CPU only
    e->model = llama_model_load_from_file(path_str.c_str(), mp);
    if (e->model == nullptr) {
        LOGE("nativeLoad: failed to load model: %s", path_str.c_str());
        delete e;
        return 0;
    }
    e->vocab = llama_model_get_vocab(e->model);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(std::max(512, (int)n_ctx));
    cp.n_batch = static_cast<uint32_t>(std::max(32, (int)n_batch));
    cp.n_ubatch = static_cast<uint32_t>(
        std::max(32, std::min((int)n_ubatch, (int)n_batch))); // ubatch <= batch
    cp.n_seq_max = 1;
    cp.n_threads = n_threads > 0 ? n_threads : 4;
    cp.n_threads_batch = n_threads > 0 ? n_threads : 4;
    e->ctx = llama_init_from_model(e->model, cp);
    if (e->ctx == nullptr) {
        LOGE("nativeLoad: failed to create context");
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    // C4: read back the actual values (the fork may adjust them)
    e->n_ctx = static_cast<int32_t>(llama_n_ctx(e->ctx));
    e->n_batch = static_cast<int32_t>(llama_n_batch(e->ctx));
    e->n_ubatch = static_cast<int32_t>(llama_n_ubatch(e->ctx));

    // C3: memory module must exist
    if (llama_get_memory(e->ctx) == nullptr) {
        LOGE("nativeLoad: memory module null");
        llama_free(e->ctx);
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    auto sparams = llama_sampler_chain_default_params();
    e->smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(e->smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(e->smpl, llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(e->smpl, llama_sampler_init_penalties(
        llama_vocab_n_tokens(e->vocab), 64, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(e->smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(e->smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    e->batch = llama_batch_ext_init(e->ctx);
    if (e->batch == nullptr) {
        LOGE("nativeLoad: failed to create batch");
        llama_sampler_free(e->smpl);
        llama_free(e->ctx);
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    // canary: prove KV/batch/graph usable now, not at first user message
    if (canaryDecode(e) != 0) {
        LOGE("nativeLoad: canary decode failed (memory pressure suspected)");
        llama_batch_ext_free(e->batch);
        llama_sampler_free(e->smpl);
        llama_free(e->ctx);
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    LOGI("nativeLoad: ok n_ctx=%d n_batch=%d n_ubatch=%d n_threads=%d",
         e->n_ctx, e->n_batch, e->n_ubatch, cp.n_threads);
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL
Java_com_clio_petapp_LocalEngine_nativeFree(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Engine* e = from_handle(handle);
    if (e == nullptr) return;
    if (e->in_use.load()) {
        // Kotlin guarantees single-owner access; this would be a bug — log loudly.
        LOGE("nativeFree: freed while in use!");
    }
    if (e->batch != nullptr) llama_batch_ext_free(e->batch);
    if (e->smpl != nullptr) llama_sampler_free(e->smpl);
    if (e->ctx != nullptr) llama_free(e->ctx);
    if (e->model != nullptr) llama_model_free(e->model);
    delete e;
    LOGI("nativeFree: done");
}

// Apply the model's built-in chat template. Returns null if the model has no
// template or formatting fails (Kotlin falls back to ChatML).
JNIEXPORT jstring JNICALL
Java_com_clio_petapp_LocalEngine_nativeApplyTemplate(JNIEnv* env, jobject /*thiz*/, jlong handle,
                                                     jobjectArray roles, jobjectArray contents) {
    Engine* e = from_handle(handle);
    if (e == nullptr || e->model == nullptr) return nullptr;

    const char* tmpl = llama_model_chat_template(e->model, nullptr);
    if (tmpl == nullptr) {
        LOGI("nativeApplyTemplate: model has no chat template");
        return nullptr;
    }

    const jsize n = env->GetArrayLength(roles);
    if (n <= 0 || env->GetArrayLength(contents) != n) return nullptr;

    std::vector<std::string> role_strs;
    std::vector<std::string> content_strs;
    role_strs.reserve(n);
    content_strs.reserve(n);
    size_t total = 0;
    for (jsize i = 0; i < n; ++i) {
        auto* r = static_cast<jstring>(env->GetObjectArrayElement(roles, i));
        auto* c = static_cast<jstring>(env->GetObjectArrayElement(contents, i));
        role_strs.push_back(jstring_to_std(env, r));
        content_strs.push_back(jstring_to_std(env, c));
        total += role_strs.back().size() + content_strs.back().size();
        if (r != nullptr) env->DeleteLocalRef(r);
        if (c != nullptr) env->DeleteLocalRef(c);
    }

    std::vector<llama_chat_message> msgs;
    msgs.reserve(n);
    for (jsize i = 0; i < n; ++i) {
        msgs.push_back({role_strs[i].c_str(), content_strs[i].c_str()});
    }

    std::vector<char> buf(total * 2 + 1024);
    int32_t len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                            buf.data(), static_cast<int32_t>(buf.size()));
    if (len < 0) {
        LOGE("nativeApplyTemplate: apply failed");
        return nullptr;
    }
    if (len > static_cast<int32_t>(buf.size())) {
        buf.resize(len);
        len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true,
                                        buf.data(), static_cast<int32_t>(buf.size()));
        if (len < 0) return nullptr;
    }
    return env->NewStringUTF(std::string(buf.data(), len).c_str());
}

// Count prompt tokens only (for Kotlin-side trimming). Returns -1 on failure.
JNIEXPORT jint JNICALL
Java_com_clio_petapp_LocalEngine_nativeCountTokens(JNIEnv* env, jobject /*thiz*/, jlong handle,
                                                   jstring prompt) {
    Engine* e = from_handle(handle);
    if (e == nullptr || e->vocab == nullptr) return -1;
    const std::string prompt_str = jstring_to_std(env, prompt);
    const int32_t n = -llama_tokenize(e->vocab, prompt_str.c_str(),
                                      static_cast<int32_t>(prompt_str.size()),
                                      nullptr, 0, true, true);
    return n > 0 ? n : -1;
}

// Clear KV cache, tokenize + decode the prompt.
// Returns: >=0 prompt token count, -1 tokenize fail, -2 prompt too long, -3 decode fail
JNIEXPORT jint JNICALL
Java_com_clio_petapp_LocalEngine_nativePrepare(JNIEnv* env, jobject /*thiz*/, jlong handle,
                                               jstring prompt, jint n_batch) {
    Engine* e = from_handle(handle);
    if (e == nullptr || e->ctx == nullptr || e->batch == nullptr || e->smpl == nullptr) {
        return -3; // C3
    }
    llama_memory_t mem = llama_get_memory(e->ctx);
    if (mem == nullptr) {
        LOGE("prepare: memory null");
        return -3; // C3
    }
    e->in_use.store(true);

    const std::string prompt_str = jstring_to_std(env, prompt);

    llama_memory_clear(mem, true);
    llama_sampler_reset(e->smpl);
    e->n_pos = 0;

    const int32_t n_prompt = -llama_tokenize(e->vocab, prompt_str.c_str(),
                                             static_cast<int32_t>(prompt_str.size()),
                                             nullptr, 0, true, true);
    if (n_prompt <= 0) {
        LOGE("nativePrepare: tokenize count failed");
        e->in_use.store(false);
        return -1;
    }
    // C5: leave room for a full generation, not just 64 tokens
    const int32_t budget = e->n_ctx - kPromptReserve;
    if (n_prompt > budget) {
        LOGE("nativePrepare: prompt too long (%d tokens, budget=%d, n_ctx=%d)",
             n_prompt, budget, e->n_ctx);
        e->in_use.store(false);
        return -2;
    }

    std::vector<llama_token> toks(n_prompt);
    if (llama_tokenize(e->vocab, prompt_str.c_str(), static_cast<int32_t>(prompt_str.size()),
                       toks.data(), n_prompt, true, true) < 0) {
        LOGE("nativePrepare: tokenize failed");
        e->in_use.store(false);
        return -1;
    }

    const int32_t chunk_max = n_batch > 0 ? std::min((int32_t)n_batch, e->n_batch) : e->n_batch;
    for (int32_t i = 0; i < n_prompt; i += chunk_max) {
        const int32_t chunk = std::min(chunk_max, n_prompt - i);
        if (!batch_set_tokens_checked(e->batch, toks.data() + i, chunk, e->n_pos)) {
            LOGE("nativePrepare: batch build failed at %d/%d", i, n_prompt);
            llama_memory_clear(mem, true);
            e->n_pos = 0;
            e->in_use.store(false);
            return -3;
        }
        if (llama_process(e->ctx, LLAMA_PROCESS_TYPE_DECODE, e->batch) != 0) {
            LOGE("nativePrepare: decode failed at %d/%d (n_ctx=%d)", i, n_prompt, e->n_ctx);
            llama_memory_clear(mem, true); // don't leave partial state behind
            e->n_pos = 0;
            e->in_use.store(false);
            return -3;
        }
        e->n_pos += chunk;
    }
    LOGI("nativePrepare: ok tokens=%d chunk=%d n_ctx=%d", n_prompt, chunk_max, e->n_ctx);
    return n_prompt;
}

// Sample one token, decode it, return its piece as raw UTF-8 bytes.
// Returns null on normal end (EOG / context full). Decode failures throw
// IllegalStateException so Kotlin can tell them apart from normal end (C6).
// Empty array is possible for tokens that render to nothing; keep going.
JNIEXPORT jbyteArray JNICALL
Java_com_clio_petapp_LocalEngine_nativeNext(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    Engine* e = from_handle(handle);
    if (e == nullptr || e->ctx == nullptr) {
        throw_illegal_state(env, "engine not loaded");
        return nullptr;
    }
    if (e->n_pos >= e->n_ctx - 1) {
        LOGI("nativeNext: ctx full at %d/%d", e->n_pos, e->n_ctx);
        e->in_use.store(false);
        return nullptr; // normal end
    }

    const llama_token id = llama_sampler_sample(e->smpl, e->ctx, -1);
    if (llama_vocab_is_eog(e->vocab, id)) {
        e->in_use.store(false);
        return nullptr; // normal end
    }

    std::string piece;
    {
        char buf[512];
        int32_t n = llama_token_to_piece(e->vocab, id, buf, sizeof(buf), 0, false);
        if (n < 0) {
            std::vector<char> big(-n);
            n = llama_token_to_piece(e->vocab, id, big.data(), static_cast<int32_t>(big.size()), 0, false);
            if (n < 0) {
                LOGE("nativeNext: token_to_piece failed");
                e->in_use.store(false);
                throw_illegal_state(env, "token render failed");
                return nullptr;
            }
            piece.assign(big.data(), n);
        } else {
            piece.assign(buf, n);
        }
    }

    if (!batch_set_tokens_checked(e->batch, &id, 1, e->n_pos)) {
        e->in_use.store(false);
        throw_illegal_state(env, "decode batch failed");
        return nullptr;
    }
    if (llama_process(e->ctx, LLAMA_PROCESS_TYPE_DECODE, e->batch) != 0) {
        LOGE("nativeNext: decode failed at pos=%d", e->n_pos);
        e->in_use.store(false);
        throw_illegal_state(env, "decode failed");
        return nullptr;
    }
    e->n_pos += 1;

    jbyteArray out = env->NewByteArray(static_cast<jsize>(piece.size()));
    if (out == nullptr) return nullptr;
    if (!piece.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(piece.size()),
                                reinterpret_cast<const jbyte*>(piece.data()));
    }
    return out;
}

} // extern "C"
