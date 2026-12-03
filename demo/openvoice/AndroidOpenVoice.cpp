#include "OpenVoice.h"
#include <jni.h>

namespace {
class UtfChars {
public:
    UtfChars(JNIEnv *env, jstring value) : env(env), value(value), text(env->GetStringUTFChars(value, nullptr)) {}
    ~UtfChars() { if (text) env->ReleaseStringUTFChars(value, text); }
    JNIEnv *env;
    jstring value;
    const char *text;
};
}
extern "C" JNIEXPORT jint JNICALL Java_io_ondeviceai_demo_OpenVoiceAudio_render(
    JNIEnv *env, jobject, jstring assets, jstring input, jstring voice, jstring output) {
    UtfChars a(env,assets); if (!a.text) return 1;
    UtfChars i(env,input); if (!i.text) return 1;
    UtfChars v(env,voice); if (!v.text) return 1;
    UtfChars o(env,output); if (!o.text) return 1;
    return openvoice_render(a.text,i.text,v.text,o.text);
}
extern "C" JNIEXPORT jint JNICALL Java_io_ondeviceai_demo_OpenVoiceAudio_renderReference(
    JNIEnv *env, jobject, jstring assets, jstring reference, jstring input, jstring output) {
    UtfChars a(env,assets); if (!a.text) return 1;
    UtfChars r(env,reference); if (!r.text) return 1;
    UtfChars i(env,input); if (!i.text) return 1;
    UtfChars o(env,output); if (!o.text) return 1;
    return openvoice_render_reference(a.text,r.text,i.text,o.text);
}

#include <cstddef>
#include <cstdint>
#include <vector>

namespace {
constexpr jint kMaxStreamPushFrames = 48000;

static_assert(sizeof(jshort) == sizeof(int16_t), "jshort must be 16-bit");

struct StreamEmitBuffer {
    std::vector<jbyte> bytes;
    bool failed = false;
};

OVStream *streamFromHandle(jlong handle) {
    if (handle == 0) return nullptr;
    return reinterpret_cast<OVStream *>(static_cast<uintptr_t>(handle));
}

void onStreamEmit(void *ctx, const int16_t *pcm, size_t frames) {
    if (!ctx || !pcm || frames == 0) return;
    auto *buf = static_cast<StreamEmitBuffer *>(ctx);
    if (buf->failed) return;
    try {
        if (frames > (SIZE_MAX - buf->bytes.size()) / 2) {
            buf->failed = true;
            return;
        }
        const size_t prevSize = buf->bytes.size();
        buf->bytes.resize(prevSize + frames * 2);
        for (size_t i = 0; i < frames; ++i) {
            const uint16_t sample = static_cast<uint16_t>(pcm[i]);
            buf->bytes[prevSize + i * 2] = static_cast<jbyte>(sample & 0xFFu);
            buf->bytes[prevSize + i * 2 + 1] = static_cast<jbyte>((sample >> 8) & 0xFFu);
        }
    } catch (...) {
        buf->failed = true;
    }
}

jbyteArray emitBufferToByteArray(JNIEnv *env, const StreamEmitBuffer &buf) {
    if (!env || buf.failed) return nullptr;
    if (buf.bytes.size() > static_cast<size_t>(INT32_MAX)) return nullptr;
    const jsize len = static_cast<jsize>(buf.bytes.size());
    jbyteArray out = env->NewByteArray(len);
    if (!out) return nullptr;
    if (len > 0) {
        env->SetByteArrayRegion(out, 0, len, buf.bytes.data());
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_create(
    JNIEnv *env, jobject, jstring assets) {
    if (!env || !assets) return 0;
    try {
        UtfChars a(env, assets);
        if (!a.text) return 0;
        OVStream *stream = nullptr;
        if (openvoice_stream_create(a.text, &stream) != 0 || !stream) return 0;
        return static_cast<jlong>(reinterpret_cast<uintptr_t>(stream));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_begin(
    JNIEnv *env, jobject, jlong handle, jstring voice, jint inputRate) {
    if (!env || !voice || inputRate <= 0) return JNI_FALSE;
    OVStream *stream = streamFromHandle(handle);
    if (!stream) return JNI_FALSE;
    try {
        UtfChars v(env, voice);
        if (!v.text) return JNI_FALSE;
        return openvoice_stream_begin(stream, v.text, static_cast<int>(inputRate)) == 0 ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_push(
    JNIEnv *env, jobject, jlong handle, jshortArray pcm, jint count) {
    if (!env || !pcm) return nullptr;
    OVStream *stream = streamFromHandle(handle);
    if (!stream) return nullptr;
    if (count < 0 || count > kMaxStreamPushFrames) return nullptr;
    const jsize length = env->GetArrayLength(pcm);
    if (env->ExceptionCheck() || count > length) return nullptr;
    try {
        std::vector<int16_t> input(static_cast<size_t>(count));
        if (count > 0) {
            env->GetShortArrayRegion(pcm, 0, count, reinterpret_cast<jshort *>(input.data()));
            if (env->ExceptionCheck()) return nullptr;
        }
        StreamEmitBuffer emit;
        const int rc = openvoice_stream_push(
            stream,
            count > 0 ? input.data() : nullptr,
            static_cast<size_t>(count),
            &onStreamEmit,
            &emit);
        if (rc != 0 || emit.failed) return nullptr;
        return emitBufferToByteArray(env, emit);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_finish(
    JNIEnv *env, jobject, jlong handle) {
    if (!env) return nullptr;
    OVStream *stream = streamFromHandle(handle);
    if (!stream) return nullptr;
    try {
        StreamEmitBuffer emit;
        const int rc = openvoice_stream_finish(stream, &onStreamEmit, &emit);
        if (rc != 0 || emit.failed) return nullptr;
        return emitBufferToByteArray(env, emit);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_abort(
    JNIEnv *, jobject, jlong handle) {
    OVStream *stream = streamFromHandle(handle);
    if (!stream) return;
    try {
        openvoice_stream_abort(stream);
    } catch (...) {
    }
}

extern "C" JNIEXPORT void JNICALL Java_io_ondeviceai_demo_WalkieOpenVoice_destroy(
    JNIEnv *, jobject, jlong handle) {
    OVStream *stream = streamFromHandle(handle);
    if (!stream) return;
    try {
        openvoice_stream_destroy(stream);
    } catch (...) {
    }
}
