#include <jni.h>
#include "llama.h"
#include "mtmd-helper.h"

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <stdexcept>

namespace {
struct Session {
    std::atomic_bool cancelled{false};
    llama_model *model = nullptr;
    llama_context *context = nullptr;
    mtmd_context *vision = nullptr;
    bool mini = false;
    ~Session() {
        if (vision) mtmd_free(vision);
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};
Session *session(jlong handle) { return reinterpret_cast<Session *>(handle); }
bool stopped(void *handle) { return static_cast<Session *>(handle)->cancelled.load(); }
bool loading(float, void *handle) { return !stopped(handle); }

std::string readBytes(JNIEnv *env, jbyteArray bytes) {
    std::string result(env->GetArrayLength(bytes), '\0');
    if (!result.empty()) env->GetByteArrayRegion(bytes, 0, result.size(), reinterpret_cast<jbyte *>(result.data()));
    return result;
}

bool load(Session *s, const std::string &file, const std::string &projector, int threads) {
    auto modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = 0;
    modelParams.load_mode = LLAMA_LOAD_MODE_MMAP;
    modelParams.progress_callback = loading;
    modelParams.progress_callback_user_data = s;
    s->model = llama_model_load_from_file(file.c_str(), modelParams);
    if (!s->model || stopped(s)) return false;
    auto params = llama_context_default_params();
    params.n_ctx = 4096;
    params.n_batch = 256;
    params.n_ubatch = 256;
    params.n_threads = threads;
    params.n_threads_batch = threads;
    s->context = llama_init_from_model(s->model, params);
    if (!s->context || stopped(s)) return false;
    llama_set_abort_callback(s->context, stopped, s);
    auto vp = mtmd_context_params_default();
    vp.n_threads = threads;
    vp.use_gpu = false;
    vp.warmup = false;
    vp.image_max_tokens = 512;
    vp.progress_callback = loading;
    vp.progress_callback_user_data = s;
    s->vision = mtmd_init_from_file(projector.c_str(), s->model, vp);
    return s->vision && mtmd_support_vision(s->vision) && !stopped(s);
}

// The catalog's MiniCPM and Qwen3-VL Instruct GGUFs use ChatML. mtmd inserts model-specific
// image boundaries. We never interpret control tokens supplied by a product title or user.
std::string generate(Session *s, std::string text, const std::string &jpeg) {
    if (!s->vision || stopped(s)) return {};
    const std::string marker = mtmd_default_marker();
    for (const auto &tag : {marker, std::string("<|"), std::string("<image>")}) {
        if (tag.empty()) continue;
        for (size_t at = 0; (at = text.find(tag, at)) != std::string::npos; )
            text.replace(at, tag.size(), " ");
    }
    std::string prompt = "<|im_start|>user\n";
    std::unique_ptr<mtmd_bitmap, decltype(&mtmd_bitmap_free)> bitmap(nullptr, mtmd_bitmap_free);
    if (!jpeg.empty()) {
        if (jpeg.size() < 4 || uint8_t(jpeg[0]) != 0xff || uint8_t(jpeg[1]) != 0xd8) return {};
        auto image = mtmd_helper_bitmap_init_from_buf(s->vision,
            reinterpret_cast<const unsigned char *>(jpeg.data()), jpeg.size(), false, mtmd_helper_init_opt_default());
        bitmap.reset(image.bitmap);
        if (!bitmap) return {};
        prompt += marker;
        if (s->mini) prompt += "\n";
    }
    prompt += text + "<|im_end|>\n<|im_start|>assistant\n";
    if (s->mini) prompt += "<think>\n\n</think>\n\n";

    auto *ctx = s->context;
    llama_memory_clear(llama_get_memory(ctx), true);
    std::unique_ptr<mtmd_input_chunks, decltype(&mtmd_input_chunks_free)> chunks(
        mtmd_input_chunks_init(), mtmd_input_chunks_free);
    const mtmd_bitmap *images[] = {bitmap.get()};
    mtmd_input_text input{prompt.c_str(), prompt.size(), false, true};
    if (!chunks || mtmd_tokenize(s->vision, chunks.get(), &input, images, bitmap ? 1 : 0) != 0) return {};
    const auto used = mtmd_helper_get_n_tokens(chunks.get());
    const auto capacity = llama_n_ctx(ctx);
    if (used + 32 >= capacity || stopped(s)) return {};
    llama_pos pos = 0;
    if (mtmd_helper_eval_chunks(s->vision, ctx, chunks.get(), 0, 0, llama_n_batch(ctx), true, &pos)) return {};

    const auto *vocab = llama_model_get_vocab(s->model);
    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(
        llama_sampler_init_greedy(), llama_sampler_free);
    std::unique_ptr<llama_batch_ext, decltype(&llama_batch_ext_free)> batch(
        llama_batch_ext_init(ctx), llama_batch_ext_free);
    if (!sampler || !batch) return {};
    std::string result;
    bool quoted = false, escaped = false;
    int depth = 0;
    for (size_t i = 0; i < 384 && used + i < capacity && !stopped(s); ++i) {
        const llama_token token = llama_sampler_sample(sampler.get(), ctx, -1);
        if (llama_vocab_is_eog(vocab, token)) break;
        char piece[1024];
        const int n = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
        if (n < 0) return {};
        // Stop immediately after a complete JSON object, even when wrapped in Markdown.
        for (int j = 0; j < n; ++j) {
            const char c = piece[j];
            if (!depth && c != '{') continue;
            result.push_back(c);
            if (escaped) { escaped = false; continue; }
            if (quoted && c == '\\') { escaped = true; continue; }
            if (c == '"') quoted = !quoted;
            if (!quoted && c == '{') ++depth;
            if (!quoted && c == '}' && --depth == 0) return result;
        }
        llama_batch_ext_clear(batch.get());
        const auto idx = llama_batch_ext_add_token(batch.get(), 0, token);
        if (idx < 0 || !llama_batch_ext_set_pos(batch.get(), idx, &pos) ||
            !llama_batch_ext_set_output_logits(batch.get(), idx, true) ||
            llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get())) return {};
        ++pos;
    }
    return {};
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_cn_bijia_app_offline_NativeEngine_create(JNIEnv *, jobject) {
    try {
        static std::once_flag init;
        std::call_once(init, [] { llama_backend_init(); });
        return reinterpret_cast<jlong>(new Session());
    } catch (...) { return 0; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_cn_bijia_app_offline_NativeEngine_load(JNIEnv *env, jobject, jlong handle, jbyteArray weights,
                                             jbyteArray projector, jint threads, jboolean mini) {
    try {
        auto *s = session(handle);
        s->mini = mini;
        return load(s, readBytes(env, weights), readBytes(env, projector), threads);
    } catch (...) { return false; }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_cn_bijia_app_offline_NativeEngine_reply(JNIEnv *env, jobject, jlong handle, jbyteArray text, jbyteArray jpeg) {
    try {
        auto answer = generate(session(handle), readBytes(env, text), readBytes(env, jpeg));
        if (answer.empty()) return nullptr;
        auto bytes = env->NewByteArray(answer.size());
        if (bytes) env->SetByteArrayRegion(bytes, 0, answer.size(), reinterpret_cast<const jbyte *>(answer.data()));
        return bytes;
    } catch (...) { return nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_cn_bijia_app_offline_NativeEngine_cancel(JNIEnv *, jobject, jlong handle) {
    session(handle)->cancelled.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_cn_bijia_app_offline_NativeEngine_destroy(JNIEnv *, jobject, jlong handle) {
    delete session(handle);
}
