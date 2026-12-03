package io.ondeviceai.demo

internal object WalkieOpenVoice {
    init {
        System.loadLibrary("openvoice_demo")
    }

    external fun create(assets: String): Long

    external fun begin(handle: Long, voice: String, inputRate: Int): Boolean

    external fun push(handle: Long, pcm: ShortArray, count: Int): ByteArray?

    external fun finish(handle: Long): ByteArray?

    external fun abort(handle: Long)

    external fun destroy(handle: Long)
}
