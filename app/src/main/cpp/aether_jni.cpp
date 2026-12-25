// Aether AI - JNI bridge over llama.cpp + libmtmd
// CPU (ARM NEON/dotprod/i8mm) inference with streaming tokens, prefix-cached KV cache,
// multimodal image input and a separate embedding context.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <memory>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "AetherNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct Engine {
    std::atomic<bool> blocked{false};
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    mtmd_context * mctx = nullptr;
    std::vector<llama_token> kv_tokens;
    int n_ctx = 4096;
    int n_batch = 512;
    int n_threads = 4;
    std::atomic<bool> cancel{false};
    std::mutex mu;
    bool busy = false;
};

struct Embedder {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_ctx = 512;
    int n_threads = 2;
    std::mutex mu;
};

struct LoadProgress {
    JNIEnv * env = nullptr;
    jobject cb = nullptr;
    jmethodID mid = nullptr;
};

bool load_progress_cb(float progress, void * user_data) {
    auto * lp = static_cast<LoadProgress *>(user_data);
    if (lp && lp->cb && lp->mid) {
        const jboolean keep_loading = lp->env->CallBooleanMethod(lp->cb, lp->mid, static_cast<jfloat>(progress));
        if (lp->env->ExceptionCheck()) {
            lp->env->ExceptionClear();
            return false;
        }
        return keep_loading == JNI_TRUE;
    }
    return true;
}

void log_cb(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) return;
    // llama.cpp emits a per-tensor INFO line for every graph build; forwarding
    // that to logcat both floods the buffer and costs CPU on a phone.
    if (level >= GGML_LOG_LEVEL_ERROR) LOGE("%s", text);
    else if (level == GGML_LOG_LEVEL_WARN) LOGW("%s", text);
}

jmethodID find_method(JNIEnv * env, jobject cb, const char * name, const char * sig) {
    if (cb == nullptr) return nullptr;
    jclass cls = env->GetObjectClass(cb);
    jmethodID mid = env->GetMethodID(cls, name, sig);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        mid = nullptr;
    }
    env->DeleteLocalRef(cls);
    return mid;
}

bool emit_bytes(JNIEnv * env, jobject cb, jmethodID mid, const char * data, size_t len) {
    if (cb == nullptr || mid == nullptr || len == 0) return true;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (arr == nullptr) return false;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte *>(data));
    env->CallVoidMethod(cb, mid, arr);
    env->DeleteLocalRef(arr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return true;
}

std::string to_std(JNIEnv * env, jstring s) {
    if (s == nullptr) return {};
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

std::string fjson(const char * fmt, ...) {
    char buf[1024];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    return std::string(buf);
}

std::string tokenize_prompt(const llama_vocab * vocab, const std::string & prompt, std::vector<llama_token> & out) {
    if (vocab == nullptr) return "ERROR:NO_VOCAB";
    int n = -llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(), nullptr, 0, true, true);
    if (n <= 0) return "ERROR:TOKENIZE_FAILED";
    out.resize(n);
    int rc = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(), out.data(), n, true, true);
    if (rc < 0) return "ERROR:TOKENIZE_FAILED";
    out.resize(rc);
    return {};
}

std::string detokenize_piece(const llama_vocab * vocab, llama_token tok, std::string & piece) {
    char buf[512];
    int n = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, true);
    if (n < 0) {
        std::vector<char> big(-n + 1);
        n = llama_token_to_piece(vocab, tok, big.data(), (int32_t) big.size(), 0, true);
        if (n > 0) piece.assign(big.data(), n);
        return {};
    }
    piece.assign(buf, n);
    return {};
}

bool decode_chunk(Engine * e, const llama_token * tokens, int n_tokens, llama_pos start_pos, bool logits_last) {
    llama_batch batch = llama_batch_init(n_tokens, 0, 1);
    batch.n_tokens = 0;
    for (int i = 0; i < n_tokens; ++i) {
        batch.token[i] = tokens[i];
        batch.pos[i] = start_pos + i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = (logits_last && i == n_tokens - 1) ? 1 : 0;
    }
    batch.n_tokens = n_tokens;
    int rc = llama_decode(e->ctx, batch);
    llama_batch_free(batch);
    return rc == 0;
}

// Build an RGB24 mtmd bitmap from Android ARGB_8888 pixels, scaled down on the Java side.
mtmd_bitmap * bitmap_from_argb(JNIEnv * env, jintArray argb, jint w, jint h) {
    if (argb == nullptr || w <= 0 || h <= 0) return nullptr;
    jsize n = env->GetArrayLength(argb);
    if (n < w * h) return nullptr;
    std::vector<jint> px(static_cast<size_t>(n));
    env->GetIntArrayRegion(argb, 0, n, px.data());
    std::vector<unsigned char> rgb(static_cast<size_t>(w) * h * 3);
    for (int i = 0; i < w * h; ++i) {
        jint c = px[i];
        rgb[i * 3 + 0] = (unsigned char) ((c >> 16) & 0xFF);
        rgb[i * 3 + 1] = (unsigned char) ((c >> 8) & 0xFF);
        rgb[i * 3 + 2] = (unsigned char) (c & 0xFF);
    }
    return mtmd_bitmap_init((uint32_t) w, (uint32_t) h, rgb.data());
}

std::string run_generation(JNIEnv * env, Engine * e, const std::string & prompt,
                           jint max_tokens, jfloat temp, jfloat top_p, jint top_k, jfloat min_p,
                           jint seed, const std::vector<const mtmd_bitmap *> & images,
                           jobject cb, jmethodID on_token) {
    e->cancel.store(false);
    if (e->blocked.load()) return "ERROR:CANCELLED";
    const auto t_start = std::chrono::steady_clock::now();
    double prompt_ms = 0.0;
    int prompt_tokens = 0;
    int generated = 0;
    std::string stop_reason = "max";

    if (e->ctx == nullptr || e->vocab == nullptr) return "ERROR:NO_MODEL";

    const bool has_image = !images.empty();
    llama_memory_t mem = llama_get_memory(e->ctx);
    const auto clear_cache = [&] {
        llama_memory_clear(mem, true);
        e->kv_tokens.clear();
    };
    llama_pos next_pos = 0;

    if (has_image) {
        if (e->mctx == nullptr) return "ERROR:VISION_NOT_LOADED";
        if (!mtmd_support_vision(e->mctx)) return "ERROR:MODEL_HAS_NO_VISION";
        clear_cache();

        mtmd_input_text txt{ prompt.data(), prompt.size(), true, true };
        mtmd_input_chunks * chunks = mtmd_input_chunks_init();
        int32_t rc = mtmd_tokenize(e->mctx, chunks, &txt, images.data(), images.size());
        if (rc != 0) {
            mtmd_input_chunks_free(chunks);
            return fjson("ERROR:IMAGE_TOKENIZE_%d", rc);
        }
        prompt_tokens = (int) mtmd_helper_get_n_tokens(chunks);
        if (prompt_tokens + 64 >= e->n_ctx) {
            mtmd_input_chunks_free(chunks);
            return fjson("ERROR:CTX_OVERFLOW:%d/%d", prompt_tokens, e->n_ctx);
        }
        const auto t_prompt = std::chrono::steady_clock::now();
        llama_pos new_past = 0;
        const size_t count = mtmd_input_chunks_size(chunks);
        for (size_t i = 0; i < count; ++i) {
            if (e->cancel.load()) break;
            rc = mtmd_helper_eval_chunk_single(
                e->mctx, e->ctx, mtmd_input_chunks_get(chunks, i), new_past, 0,
                e->n_batch, i + 1 == count, &new_past
            );
            if (rc != 0) break;
        }
        mtmd_input_chunks_free(chunks);
        if (e->cancel.load()) {
            clear_cache();
            return "ERROR:CANCELLED";
        }
        if (rc != 0) {
            clear_cache();
            return fjson("ERROR:IMAGE_EVAL_%d", rc);
        }
        next_pos = new_past;
        prompt_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_prompt).count();
        LOGI("vision prompt: %d tokens, %.0f ms", prompt_tokens, prompt_ms);
    } else {
        std::vector<llama_token> toks;
        std::string err = tokenize_prompt(e->vocab, prompt, toks);
        if (!err.empty()) return err;
        if (toks.empty()) return "ERROR:EMPTY_PROMPT";
        prompt_tokens = (int) toks.size();
        if (prompt_tokens + 32 >= e->n_ctx) return fjson("ERROR:CTX_OVERFLOW:%d/%d", prompt_tokens, e->n_ctx);

        // Longest common prefix with the KV cache already in memory.
        size_t match = 0;
        while (match < toks.size() && match < e->kv_tokens.size() && toks[match] == e->kv_tokens[match]) ++match;
        // Decode at least the final prompt token to refresh the sampling logits.
        match = std::min(match, toks.size() - 1);
        if (match == 0 || (match < e->kv_tokens.size() &&
                !llama_memory_seq_rm(mem, 0, (llama_pos) match, -1))) {
            clear_cache();
            match = 0;
        }
        const auto t_prompt = std::chrono::steady_clock::now();
        for (size_t i = match; i < toks.size(); i += e->n_batch) {
            int n = (int) std::min<size_t>(e->n_batch, toks.size() - i);
            bool last = (i + n == toks.size());
            if (!decode_chunk(e, toks.data() + i, n, (llama_pos) i, last)) {
                clear_cache();
                if (e->cancel.load()) return "ERROR:CANCELLED";
                return "ERROR:DECODE_FAILED";
            }
        }
        e->kv_tokens = toks;
        next_pos = (llama_pos) toks.size();
        prompt_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_prompt).count();
    }

    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sp);
    if (top_k > 0) llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
    if (top_p > 0.0f && top_p < 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
    if (min_p > 0.0f) llama_sampler_chain_add(smpl, llama_sampler_init_min_p(min_p, 1));
    if (temp > 0.0f) llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed == 0 ? LLAMA_DEFAULT_SEED : seed));

    const auto t_gen = std::chrono::steady_clock::now();
    std::string piece;
    while (generated < max_tokens) {
        if (e->cancel.load()) { stop_reason = "cancelled"; break; }
        llama_token tok = llama_sampler_sample(smpl, e->ctx, -1);
        if (llama_vocab_is_eog(e->vocab, tok)) { stop_reason = "eog"; break; }
        piece.clear();
        detokenize_piece(e->vocab, tok, piece);
        if (!piece.empty()) {
            if (!emit_bytes(env, cb, on_token, piece.data(), piece.size())) {
                stop_reason = "cancelled";
                break;
            }
        }
        if (next_pos >= e->n_ctx - 1) { stop_reason = "ctx_full"; break; }
        if (!decode_chunk(e, &tok, 1, next_pos, true)) {
            stop_reason = e->cancel.load() ? "cancelled" : "decode_error";
            clear_cache();
            break;
        }
        ++next_pos;
        if (!has_image) e->kv_tokens.push_back(tok);
        ++generated;
    }
    double gen_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_gen).count();
    double total_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_start).count();
    llama_sampler_free(smpl);
    if (has_image) clear_cache();
    if (stop_reason == "cancelled") return "ERROR:CANCELLED";
    if (stop_reason == "decode_error") return "ERROR:DECODE_FAILED";

    return fjson("{\"promptMs\":%.1f,\"genMs\":%.1f,\"totalMs\":%.1f,\"promptTokens\":%d,\"genTokens\":%d,\"stop\":\"%s\"}",
                 prompt_ms, gen_ms, total_ms, prompt_tokens, generated, stop_reason.c_str());
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeInit(JNIEnv *, jclass) {
    llama_log_set(log_cb, nullptr);
    llama_backend_init();
    LOGI("llama.cpp %s", llama_version());
}

JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeVersion(JNIEnv * env, jclass) {
    return env->NewStringUTF(llama_version());
}

JNIEXPORT jlong JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeLoadModel(JNIEnv * env, jclass, jstring jpath, jstring jmmproj,
                                                       jint n_ctx, jint n_threads, jint n_batch, jobject progress) {
    const std::string path = to_std(env, jpath);
    const std::string mmproj = to_std(env, jmmproj);

    auto * e = new Engine();
    e->n_ctx = n_ctx > 0 ? n_ctx : 4096;
    e->n_threads = n_threads > 0 ? n_threads : 4;
    e->n_batch = n_batch > 0 ? n_batch : 512;

    LoadProgress lp;
    lp.env = env;
    lp.cb = progress;
    lp.mid = find_method(env, progress, "onProgress", "(F)Z");

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.load_mode = llama_supports_mmap() ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_AUTO;
    mp.progress_callback = load_progress_cb;
    mp.progress_callback_user_data = &lp;

    e->model = llama_model_load_from_file(path.c_str(), mp);
    if (e->model == nullptr) {
        LOGE("model load failed: %s", path.c_str());
        delete e;
        return 0;
    }
    e->vocab = llama_model_get_vocab(e->model);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) e->n_ctx;
    cp.n_batch = (uint32_t) e->n_batch;
    cp.n_ubatch = (uint32_t) e->n_batch;
    cp.n_threads = e->n_threads;
    cp.n_threads_batch = e->n_threads;
    cp.n_seq_max = 1;
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    cp.no_perf = false;
    cp.abort_callback = [](void * data) { return static_cast<Engine *>(data)->cancel.load(); };
    cp.abort_callback_data = e;

    e->ctx = llama_init_from_model(e->model, cp);
    if (e->ctx == nullptr) {
        llama_model_free(e->model);
        delete e;
        return 0;
    }

    if (!mmproj.empty()) {
        mtmd_context_params mcp = mtmd_context_params_default();
        mcp.use_gpu = false;
        mcp.print_timings = false;
        mcp.n_threads = e->n_threads;
        mcp.image_max_tokens = 768;
        e->mctx = mtmd_init_from_file(mmproj.c_str(), e->model, mcp);
        if (e->mctx == nullptr) LOGE("mmproj load failed: %s", mmproj.c_str());
        else LOGI("vision projector ready: vision=%d audio=%d", (int) mtmd_support_vision(e->mctx), (int) mtmd_support_audio(e->mctx));
    }

    e->kv_tokens.reserve((size_t) e->n_ctx);
    LOGI("model loaded: %s ctx=%d threads=%d", path.c_str(), e->n_ctx, e->n_threads);
    return reinterpret_cast<jlong>(e);
}

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeFreeModel(JNIEnv *, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(e->mu);
        if (e->mctx) mtmd_free(e->mctx);
        if (e->ctx) llama_free(e->ctx);
        if (e->model) llama_model_free(e->model);
    }
    delete e;
}

JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeModelInfo(JNIEnv * env, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr || e->model == nullptr) return env->NewStringUTF("{}");
    char desc[512] = {0};
    llama_model_desc(e->model, desc, sizeof(desc));
    std::string s = fjson(
        "{\"desc\":\"%s\",\"nParams\":%.2f,\"sizeBytes\":%.0f,\"nCtxTrain\":%d,\"nEmbd\":%d,\"nLayer\":%d,\"vision\":%s,"
        "\"chatTemplate\":%s,\"bosId\":%d,\"eosId\":%d}",
        desc,
        (double) llama_model_n_params(e->model) / 1e9,
        (double) llama_model_size(e->model),
        llama_model_n_ctx_train(e->model),
        llama_model_n_embd(e->model),
        llama_model_n_layer(e->model),
        e->mctx && mtmd_support_vision(e->mctx) ? "true" : "false",
        llama_model_chat_template(e->model, nullptr) ? "true" : "false",
        llama_vocab_bos(e->vocab),
        llama_vocab_eos(e->vocab));
    return env->NewStringUTF(s.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeChatTemplate(JNIEnv * env, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr || e->model == nullptr) return env->NewStringUTF("");
    const char * t = llama_model_chat_template(e->model, nullptr);
    return env->NewStringUTF(t ? t : "");
}

// Applies the model's own chat template. roles/contents are parallel arrays.
JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeApplyTemplate(JNIEnv * env, jclass, jlong h,
                                                           jobjectArray roles, jobjectArray contents,
                                                           jboolean add_assistant) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr || e->model == nullptr) return env->NewStringUTF("");
    const char * tmpl = llama_model_chat_template(e->model, nullptr);
    if (tmpl == nullptr) return env->NewStringUTF("");

    jsize n = env->GetArrayLength(roles);
    std::vector<std::string> role_store((size_t) n), content_store((size_t) n);
    std::vector<llama_chat_message> msgs((size_t) n);
    for (jsize i = 0; i < n; ++i) {
        auto jr = (jstring) env->GetObjectArrayElement(roles, i);
        auto jc = (jstring) env->GetObjectArrayElement(contents, i);
        role_store[i] = to_std(env, jr);
        content_store[i] = to_std(env, jc);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jc);
        msgs[i].role = role_store[i].c_str();
        msgs[i].content = content_store[i].c_str();
    }
    int32_t len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), add_assistant, nullptr, 0);
    if (len <= 0) return env->NewStringUTF("");
    std::string out((size_t) len + 1, '\0');
    llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), add_assistant, out.data(), (int32_t) out.size());
    out.resize((size_t) len);
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT jint JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeCountTokens(JNIEnv * env, jclass, jlong h, jstring text) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr || e->vocab == nullptr) return -1;
    std::string s = to_std(env, text);
    const int32_t count = llama_tokenize(e->vocab, s.c_str(), (int32_t) s.size(), nullptr, 0, true, true);
    return count == INT32_MIN ? -1 : std::abs(count);
}

JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeGenerate(JNIEnv * env, jclass, jlong h, jstring prompt,
                                                      jint max_tokens, jfloat temp, jfloat top_p, jint top_k,
                                                      jfloat min_p, jint seed, jobject cb) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr) return env->NewStringUTF("ERROR:NO_MODEL");
    std::lock_guard<std::mutex> lock(e->mu);
    if (e->busy) return env->NewStringUTF("ERROR:BUSY");
    e->busy = true;
    jmethodID on_token = find_method(env, cb, "onToken", "([B)V");
    std::string res = run_generation(env, e, to_std(env, prompt), max_tokens, temp, top_p, top_k,
                                     min_p, seed, {}, cb, on_token);
    e->busy = false;
    return env->NewStringUTF(res.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeGenerateImages(JNIEnv * env, jclass, jlong h, jstring prompt,
                                                           jobjectArray argb, jintArray dimensions,
                                                           jint max_tokens, jfloat temp, jfloat top_p, jint top_k,
                                                           jfloat min_p, jint seed, jobject cb) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e == nullptr) return env->NewStringUTF("ERROR:NO_MODEL");
    std::lock_guard<std::mutex> lock(e->mu);
    if (e->busy) return env->NewStringUTF("ERROR:BUSY");
    const jsize count = env->GetArrayLength(argb);
    if (count < 1 || count > 3 || env->GetArrayLength(dimensions) != count * 2) {
        return env->NewStringUTF("ERROR:BAD_IMAGE");
    }
    jint sizes[6];
    env->GetIntArrayRegion(dimensions, 0, count * 2, sizes);
    std::vector<std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)>> owned;
    std::vector<const mtmd_bitmap *> images;
    for (jsize i = 0; i < count; ++i) {
        auto array = static_cast<jintArray>(env->GetObjectArrayElement(argb, i));
        mtmd_bitmap * bitmap = bitmap_from_argb(env, array, sizes[2 * i], sizes[2 * i + 1]);
        env->DeleteLocalRef(array);
        if (!bitmap) return env->NewStringUTF("ERROR:BAD_IMAGE");
        owned.emplace_back(bitmap, &mtmd_bitmap_free);
        images.push_back(bitmap);
    }
    e->busy = true;
    jmethodID on_token = find_method(env, cb, "onToken", "([B)V");
    std::string res = run_generation(env, e, to_std(env, prompt), max_tokens, temp, top_p, top_k,
                                     min_p, seed, images, cb, on_token);
    e->busy = false;
    return env->NewStringUTF(res.c_str());
}

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeCancel(JNIEnv *, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e) e->cancel.store(true);
}

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeBlockGeneration(JNIEnv *, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (e) {
        e->blocked.store(true);
        e->cancel.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeResetContext(JNIEnv *, jclass, jlong h) {
    auto * e = reinterpret_cast<Engine *>(h);
    if (!e || !e->ctx) return;
    std::lock_guard<std::mutex> lock(e->mu);
    llama_memory_clear(llama_get_memory(e->ctx), true);
    e->kv_tokens.clear();
}

// ---------------------------------------------------------------- embeddings

JNIEXPORT jlong JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeLoadEmbedder(JNIEnv * env, jclass, jstring jpath, jint n_threads) {
    const std::string path = to_std(env, jpath);
    auto * emb = new Embedder();
    emb->n_threads = n_threads > 0 ? n_threads : 2;
    emb->n_ctx = 512;

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    emb->model = llama_model_load_from_file(path.c_str(), mp);
    if (emb->model == nullptr) {
        delete emb;
        return 0;
    }
    emb->vocab = llama_model_get_vocab(emb->model);

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) emb->n_ctx;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = emb->n_threads;
    cp.n_threads_batch = emb->n_threads;
    cp.embeddings = true;
    cp.pooling_type = LLAMA_POOLING_TYPE_MEAN;
    emb->ctx = llama_init_from_model(emb->model, cp);
    if (emb->ctx == nullptr) {
        llama_model_free(emb->model);
        delete emb;
        return 0;
    }
    LOGI("embedder loaded: %s", path.c_str());
    return reinterpret_cast<jlong>(emb);
}

JNIEXPORT void JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeFreeEmbedder(JNIEnv *, jclass, jlong h) {
    auto * emb = reinterpret_cast<Embedder *>(h);
    if (emb == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(emb->mu);
        if (emb->ctx) llama_free(emb->ctx);
        if (emb->model) llama_model_free(emb->model);
    }
    delete emb;
}

JNIEXPORT jint JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeEmbeddingDim(JNIEnv *, jclass, jlong h) {
    auto * emb = reinterpret_cast<Embedder *>(h);
    if (emb == nullptr || emb->model == nullptr) return 0;
    return llama_model_n_embd(emb->model);
}

JNIEXPORT jfloatArray JNICALL
Java_com_aether_ai_engine_NativeBridge_nativeEmbed(JNIEnv * env, jclass, jlong h, jstring jtext) {
    auto * emb = reinterpret_cast<Embedder *>(h);
    if (emb == nullptr || emb->ctx == nullptr) return nullptr;
    const int n_embd = llama_model_n_embd(emb->model);
    std::string text = to_std(env, jtext);

    std::vector<llama_token> toks;
    std::string err = tokenize_prompt(emb->vocab, text, toks);
    if (!err.empty()) return nullptr;
    if ((int) toks.size() > emb->n_ctx - 8) toks.resize(emb->n_ctx - 8);

    std::lock_guard<std::mutex> lock(emb->mu);
    llama_memory_clear(llama_get_memory(emb->ctx), true);
    llama_batch batch = llama_batch_init((int32_t) toks.size(), 0, 1);
    batch.n_tokens = 0;
    for (size_t i = 0; i < toks.size(); ++i) {
        batch.token[i] = toks[i];
        batch.pos[i] = (llama_pos) i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = 1;
    }
    batch.n_tokens = (int32_t) toks.size();
    int rc = llama_decode(emb->ctx, batch);
    llama_batch_free(batch);
    if (rc != 0) return nullptr;

    float * vec = llama_get_embeddings_seq(emb->ctx, 0);
    if (vec == nullptr) return nullptr;
    std::vector<float> out(vec, vec + n_embd);
    double norm = 0.0;
    for (float v : out) norm += (double) v * v;
    norm = std::sqrt(norm);
    if (norm > 1e-8) for (float & v : out) v = (float) (v / norm);

    jfloatArray arr = env->NewFloatArray(n_embd);
    env->SetFloatArrayRegion(arr, 0, n_embd, out.data());
    return arr;
}

} // extern "C"
