package io.ondeviceai.demo

import android.content.Context
import java.io.File
import java.util.UUID

/** Retained helper for OpenVoice native assets under demo/openvoice/ (not wired in default KMP Demo). */
internal object OpenVoiceAudio {
    init { System.loadLibrary("openvoice_demo") }
    private external fun render(assets: String, input: String, voice: String, output: String): Int
    private external fun renderReference(assets: String, reference: String, input: String, output: String): Int

    @Synchronized
    fun renderTo(context: Context, input: File, key: String, output: File) {
        require(key in setOf("voiceA", "voiceB", "voiceC"))
        check(render(assets(context).path, input.path, key, output.path) == 0)
    }

    @Synchronized
    fun renderReferenceTo(context: Context, reference: File, input: File, output: File) {
        check(renderReference(assets(context).path, reference.path, input.path, output.path) == 0)
    }

    @Synchronized
    internal fun assets(context: Context): File {
        val assets = File(context.cacheDir, "OpenVoice-Demo-v1")
        if (!assets.isDirectory) {
            val stage = File(context.cacheDir, "OpenVoice-${UUID.randomUUID()}")
            check(stage.mkdir())
            try {
                for (name in listOf("converter.onnx", "ref_encoder.onnx", "voiceA.f32", "voiceB.f32", "voiceC.f32")) {
                    context.assets.open("OpenVoice/$name").use { source ->
                        File(stage, name).outputStream().use(source::copyTo)
                    }
                }
                check(stage.renameTo(assets))
            } finally { stage.deleteRecursively() }
        }
        return assets
    }
}
