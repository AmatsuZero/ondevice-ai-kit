// SPDX-License-Identifier: Apache-2.0
#include <jni.h>
#include <android/log.h>

#include "llama.h"
#include "ggml-backend.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#include <climits>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#ifndef ODAI_SMOLVLM2_VULKAN
#define ODAI_SMOLVLM2_VULKAN 0
#endif

namespace {

constexpr const char * kTag = "odai_smolvlm2";
constexpr int32_t kCtx = 4096, kBatch = 512, kMinThreads = 1, kMaxThreads = 8;
constexpr size_t kMaxPath = 4096, kMaxPrompt = 65536, kMaxDim = 512;

// 0 success (probe ready / generated), 1 cancelled, 2 unsupported device,
// 3 invalid input / context budget, 4 runtime failure, 5 Vulkan not built.
enum Status : jint { kOk = 0, kCancelled = 1, kUnsupported = 2, kInvalid = 3, kFailure = 4, kVulkanNotBuilt = 5 };

template <typename T, void (*F)(T *)>
struct Deleter { void operator()(T * p) const { if (p) F(p); } };

using ModelPtr  = std::unique_ptr<llama_model, Deleter<llama_model, llama_model_free>>;
using CtxPtr    = std::unique_ptr<llama_context, Deleter<llama_context, llama_free>>;
using BatchPtr  = std::unique_ptr<llama_batch_ext, Deleter<llama_batch_ext, llama_batch_ext_free>>;
using ChunksPtr = std::unique_ptr<mtmd_input_chunks, Deleter<mtmd_input_chunks, mtmd_input_chunks_free>>;
using BitmapPtr = std::unique_ptr<mtmd_bitmap, Deleter<mtmd_bitmap, mtmd_bitmap_free>>;
using MtmdPtr   = std::unique_ptr<mtmd_context, Deleter<mtmd_context, mtmd_free>>;

struct LocalRef {
    JNIEnv * env; jobject ref;
    LocalRef(JNIEnv * e, jobject r) : env(e), ref(r) {}
    ~LocalRef() { if (ref) env->DeleteLocalRef(ref); }
    LocalRef(const LocalRef &) = delete;
    LocalRef & operator=(const LocalRef &) = delete;
};

void init_backend() {
    static std::once_flag once;
    std::call_once(once, [] { llama_backend_init(); });
}

jint cancel_status(JNIEnv * env, jobject cb, jmethodID mid) {
    if (env->ExceptionCheck()) return kFailure;
    const jboolean c = env->CallBooleanMethod(cb, mid);
    if (env->ExceptionCheck()) return kFailure;  // keep Java exception pending
    if (c == JNI_TRUE) {
        __android_log_print(ANDROID_LOG_INFO, kTag, "cancelled at native checkpoint");
        return kCancelled;
    }
    return kOk;
}

bool read_utf8(JNIEnv * env, jbyteArray arr, size_t max_len, std::string & out) {
    if (!arr || env->ExceptionCheck()) return false;
    const jsize n = env->GetArrayLength(arr);
    if (n < 0 || static_cast<size_t>(n) > max_len) return false;
    if (n == 0) { out.clear(); return true; }
    std::vector<jbyte> tmp(static_cast<size_t>(n));
    env->GetByteArrayRegion(arr, 0, n, tmp.data());
    if (env->ExceptionCheck()) return false;
    if (std::memchr(tmp.data(), 0, tmp.size())) return false;
    out.assign(reinterpret_cast<const char *>(tmp.data()), tmp.size());
    return true;
}

std::string smolvlm_prompt(const std::string & sys, const std::string & user) {
    std::vector<llama_chat_message> chat;
    if (!sys.empty()) chat.push_back({"system", sys.c_str()});
    chat.push_back({"user", user.c_str()});
    std::string buf(chat.size() * (sys.size() + user.size()) * 2 + 128, '\0');
    for (int attempt = 0; attempt < 2; ++attempt) {
        const int32_t need = llama_chat_apply_template("smolvlm", chat.data(), chat.size(),
                                                       true, buf.data(), static_cast<int32_t>(buf.size()));
        if (need < 0) return {};
        if (static_cast<size_t>(need) <= buf.size()) { buf.resize(static_cast<size_t>(need)); return buf; }
        buf.resize(static_cast<size_t>(need) + 16);
    }
    return {};
}

llama_token greedy_token(const float * logits, int32_t n_vocab) {
    if (!logits || n_vocab <= 0) return LLAMA_TOKEN_NULL;
    llama_token best = 0;
    float val = logits[0];
    for (int32_t i = 1; i < n_vocab; ++i) if (logits[i] > val) { val = logits[i]; best = i; }
    return best;
}

jint select_vision_device(bool want_vulkan, ggml_backend_dev_t & dev) {
    dev = nullptr;
    if (!want_vulkan) return kOk;
#if !ODAI_SMOLVLM2_VULKAN
    return kVulkanNotBuilt;
#else
    dev = ggml_backend_dev_by_name("Vulkan0");
    if (!dev || (ggml_backend_dev_type(dev) != GGML_BACKEND_DEVICE_TYPE_GPU &&
                 ggml_backend_dev_type(dev) != GGML_BACKEND_DEVICE_TYPE_IGPU) ||
        !ggml_backend_dev_backend_reg(dev) ||
        std::strcmp(ggml_backend_dev_name(dev), "Vulkan0") != 0) {
        dev = nullptr;
        return kUnsupported;
    }
    return kOk;
#endif
}

jint probe_impl(JNIEnv * env, jboolean vulkan) {
    if (env->ExceptionCheck()) return kFailure;
    init_backend();
    if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) return kUnsupported;
    ggml_backend_dev_t dev = nullptr;
    return select_vision_device(vulkan == JNI_TRUE, dev);
}

jint generate_impl(JNIEnv * env, jboolean vulkan,
                   jbyteArray model_path, jbyteArray projector_path,
                   jbyteArray system_prompt, jbyteArray user_prompt,
                   jobjectArray frames_rgb, jintArray widths, jintArray heights,
                   jint max_tokens, jint cpu_threads, jobject callback) {
    if (max_tokens < 1 || max_tokens > 256 || cpu_threads < kMinThreads || cpu_threads > kMaxThreads ||
        !callback || !frames_rgb || !widths || !heights)
        return kInvalid;
    if (env->ExceptionCheck()) return kFailure;
    LocalRef cb_cls(env, env->GetObjectClass(callback));
    if (!cb_cls.ref || env->ExceptionCheck()) return kFailure;
    jclass cls = static_cast<jclass>(cb_cls.ref);
    const jmethodID is_cancelled = env->GetMethodID(cls, "isCancelled", "()Z");
    if (!is_cancelled || env->ExceptionCheck()) return kFailure;
    const jmethodID on_piece = env->GetMethodID(cls, "onPiece", "([B)V");
    if (!on_piece || env->ExceptionCheck()) return kFailure;

    jint st = cancel_status(env, callback, is_cancelled);
    if (st != kOk) return st;
    init_backend();
    if (!ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU)) return kUnsupported;
    ggml_backend_dev_t vision_dev = nullptr;
    st = select_vision_device(vulkan == JNI_TRUE, vision_dev);
    if (st != kOk) return st;

    std::string model_s, proj_s, sys_s, user_s;
    if (!read_utf8(env, model_path, kMaxPath, model_s) ||
        !read_utf8(env, projector_path, kMaxPath, proj_s) ||
        !read_utf8(env, system_prompt, kMaxPrompt, sys_s) ||
        !read_utf8(env, user_prompt, kMaxPrompt, user_s) ||
        model_s.empty() || proj_s.empty()) return kInvalid;
    if (env->ExceptionCheck()) return kFailure;

    const jsize n_frames = env->GetArrayLength(frames_rgb);
    if (env->ExceptionCheck()) return kFailure;
    if ((n_frames != 1 && n_frames != 8) ||
        env->GetArrayLength(widths) != n_frames ||
        env->GetArrayLength(heights) != n_frames) return kInvalid;
    if (env->ExceptionCheck()) return kFailure;

    std::vector<int32_t> ws(static_cast<size_t>(n_frames)), hs(static_cast<size_t>(n_frames));
    env->GetIntArrayRegion(widths, 0, n_frames, ws.data());
    env->GetIntArrayRegion(heights, 0, n_frames, hs.data());
    if (env->ExceptionCheck()) return kFailure;

    std::vector<std::vector<uint8_t>> frames(static_cast<size_t>(n_frames));
    std::vector<BitmapPtr> bitmaps(static_cast<size_t>(n_frames));
    for (jsize i = 0; i < n_frames; ++i) {
        const int32_t w = ws[static_cast<size_t>(i)], h = hs[static_cast<size_t>(i)];
        if (w <= 0 || static_cast<size_t>(w) > kMaxDim ||
            h <= 0 || static_cast<size_t>(h) > kMaxDim) return kInvalid;
        const size_t bytes = static_cast<size_t>(w) * static_cast<size_t>(h) * 3;
        LocalRef frame(env, env->GetObjectArrayElement(frames_rgb, i));
        if (!frame.ref || env->ExceptionCheck()) return kFailure;
        const jsize n = env->GetArrayLength(static_cast<jbyteArray>(frame.ref));
        if (env->ExceptionCheck()) return kFailure;
        if (n < 0 || static_cast<size_t>(n) != bytes) return kInvalid;
        auto & buf = frames[static_cast<size_t>(i)];
        buf.resize(bytes);
        env->GetByteArrayRegion(static_cast<jbyteArray>(frame.ref), 0, n,
                                reinterpret_cast<jbyte *>(buf.data()));
        if (env->ExceptionCheck()) return kFailure;
        bitmaps[static_cast<size_t>(i)].reset(mtmd_bitmap_init(static_cast<uint32_t>(w),
                                                               static_cast<uint32_t>(h), buf.data()));
        if (!bitmaps[static_cast<size_t>(i)]) return kFailure;
        st = cancel_status(env, callback, is_cancelled);
        if (st != kOk) return st;
    }

    st = cancel_status(env, callback, is_cancelled);
    if (st != kOk) return st;
    auto mparams = llama_model_default_params();
    ggml_backend_dev_t devices[] = {nullptr};  // text stays CPU-only for both selections
    mparams.devices = devices;
    mparams.n_gpu_layers = 0;
    mparams.progress_callback = nullptr;
    mparams.progress_callback_user_data = nullptr;
    ModelPtr model(llama_model_load_from_file(model_s.c_str(), mparams));
    if (!model) return kFailure;

    st = cancel_status(env, callback, is_cancelled);
    if (st != kOk) return st;
    auto cparams = llama_context_default_params();
    cparams.n_ctx = kCtx; cparams.n_batch = kBatch; cparams.n_ubatch = kBatch;
    cparams.n_threads = cpu_threads; cparams.n_threads_batch = cpu_threads;
    cparams.abort_callback = nullptr;
    CtxPtr lctx(llama_init_from_model(model.get(), cparams));
    if (!lctx) return kFailure;

    st = cancel_status(env, callback, is_cancelled);
    if (st != kOk) return st;
    auto mp = mtmd_context_params_default();
    mp.n_threads = cpu_threads; mp.warmup = false; mp.print_timings = false;
    mp.use_gpu = vision_dev != nullptr; mp.device = vision_dev;
    mp.progress_callback = nullptr;
    MtmdPtr mctx(mtmd_init_from_file(proj_s.c_str(), model.get(), mp));
    if (!mctx) return kFailure;
    __android_log_print(ANDROID_LOG_INFO, kTag, "vision ready: %s, cpuThreads=%d",
                        vision_dev ? ggml_backend_dev_name(vision_dev) : "CPU", cpu_threads);

    st = cancel_status(env, callback, is_cancelled);
    if (st != kOk) return st;
    const std::string prompt = smolvlm_prompt(sys_s, user_s);
    if (prompt.empty()) return kInvalid;
    mtmd_input_text text{};
    text.text = prompt.c_str();
    text.text_len = prompt.size();
    text.add_special = false;  // built-in "smolvlm" template supplies <|im_start|> BOS
    text.parse_special = true;
    std::vector<const mtmd_bitmap *> bmp_ptrs;
    for (const auto & b : bitmaps) bmp_ptrs.push_back(b.get());
    ChunksPtr chunks(mtmd_input_chunks_init());
    if (!chunks) return kFailure;
    if (mtmd_tokenize(mctx.get(), chunks.get(), &text, bmp_ptrs.data(), bmp_ptrs.size()) != 0)
        return kInvalid;
    if (mtmd_helper_get_n_tokens(chunks.get()) > static_cast<size_t>(kCtx - max_tokens))
        return kInvalid;

    const size_t n_chunks = mtmd_input_chunks_size(chunks.get());
    llama_pos n_past = 0;
    for (size_t c = 0; c < n_chunks; ++c) {
        st = cancel_status(env, callback, is_cancelled);
        if (st != kOk) return st;
        const mtmd_input_chunk * chunk = mtmd_input_chunks_get(chunks.get(), c);
        if (!chunk) return kFailure;
        llama_pos next_past = n_past;
        if (mtmd_helper_eval_chunk_single(mctx.get(), lctx.get(), chunk, n_past, 0,
                                          kBatch, c + 1 == n_chunks, &next_past) != 0)
            return kFailure;
        n_past = next_past;
        if (mtmd_input_chunk_get_type(chunk) != MTMD_INPUT_CHUNK_TYPE_TEXT)
            __android_log_print(ANDROID_LOG_INFO, kTag, "vision encode ok %zu/%zu", c + 1, n_chunks);
    }

    BatchPtr batch(llama_batch_ext_init(lctx.get()));
    if (!batch) return kFailure;
    const llama_vocab * vocab = llama_model_get_vocab(model.get());
    if (!vocab || llama_vocab_n_tokens(vocab) <= 0) return kFailure;
    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    llama_token token = greedy_token(llama_get_logits(lctx.get()), n_vocab);
    int32_t emitted = 0;
    while (true) {
        st = cancel_status(env, callback, is_cancelled);
        if (st != kOk) return st;
        if (token == LLAMA_TOKEN_NULL || llama_vocab_is_eog(vocab, token) || emitted >= max_tokens) break;
        char buf[128];
        int32_t np = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, false);
        std::string piece;
        if (np < 0) {
            if (np == INT32_MIN) return kFailure;
            piece.resize(static_cast<size_t>(-np));
            np = llama_token_to_piece(vocab, token, piece.data(), static_cast<int32_t>(piece.size()), 0, false);
            if (np < 0 || static_cast<size_t>(np) > piece.size()) return kFailure;
            piece.resize(static_cast<size_t>(np));
        } else if (np > 0) {
            piece.assign(buf, static_cast<size_t>(np));
        }
        if (!piece.empty()) {
            LocalRef arr(env, env->NewByteArray(static_cast<jsize>(piece.size())));
            if (!arr.ref || env->ExceptionCheck()) return kFailure;
            env->SetByteArrayRegion(static_cast<jbyteArray>(arr.ref), 0,
                                    static_cast<jsize>(piece.size()),
                                    reinterpret_cast<const jbyte *>(piece.data()));
            if (env->ExceptionCheck()) return kFailure;
            env->CallVoidMethod(callback, on_piece, arr.ref);
            if (env->ExceptionCheck()) return kFailure;
        }
        if (++emitted >= max_tokens) break;  // do not decode the last sampled token
        st = cancel_status(env, callback, is_cancelled);
        if (st != kOk) return st;
        llama_batch_ext_clear(batch.get());
        const int32_t i = llama_batch_ext_add_token(batch.get(), 0, token);
        if (i < 0) return kFailure;
        const llama_pos pos = n_past++;
        if (!llama_batch_ext_set_pos(batch.get(), i, &pos) ||
            !llama_batch_ext_set_output_logits(batch.get(), i, true)) return kFailure;
        if (llama_process(lctx.get(), LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) return kFailure;
        token = greedy_token(llama_get_logits(lctx.get()), n_vocab);
    }
    return kOk;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_ondeviceai_kmp_multimodal_smolvlm2_SmolVlm2Jni_probeNative(
        JNIEnv * env, jobject thiz, jboolean vulkan) {
    (void) thiz;
    try { return probe_impl(env, vulkan); } catch (...) { return kFailure; }
}

extern "C" JNIEXPORT jint JNICALL
Java_io_ondeviceai_kmp_multimodal_smolvlm2_SmolVlm2Jni_generateNative(
        JNIEnv * env, jobject thiz, jboolean vulkan,
        jbyteArray modelPath, jbyteArray projectorPath,
        jbyteArray systemPrompt, jbyteArray userPrompt,
        jobjectArray framesRgb, jintArray widths, jintArray heights,
        jint maxTokens, jint cpuThreads, jobject callback) {
    (void) thiz;
    try {
        return generate_impl(env, vulkan, modelPath, projectorPath, systemPrompt, userPrompt,
                             framesRgb, widths, heights, maxTokens, cpuThreads, callback);
    } catch (...) { return kFailure; }
}
