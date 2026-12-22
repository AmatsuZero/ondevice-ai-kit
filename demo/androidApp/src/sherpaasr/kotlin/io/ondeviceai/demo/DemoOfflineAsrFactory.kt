package io.ondeviceai.demo

import android.content.Context
import android.net.Uri
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.speech.AndroidSpeechAsrBackendAdapter
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechAsrPayload
import io.ondeviceai.sherpaasr.SherpaAsrBackend
import io.ondeviceai.sherpaasr.SherpaWhisperModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object DemoOfflineAsrFactory {
    const val defaultBackendId = "sherpa.onnx.whisper"
    private val modelInstallation = Mutex()

    suspend fun create(context: Context): List<SpeechAsrBackendProvider> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val model = prepareModel(appContext)
        val backend = SherpaAsrBackend(appContext, model)
        listOf(
            AndroidSpeechAsrBackendAdapter(
                delegate = backend,
                engineFamily = "sherpa",
                kind = CapabilityProviderKind.MODEL,
                requiresModelAssets = true,
                fileRecognizer = { audioPath, locale ->
                    val result = backend.transcribeFile(locale, speechFilePcm(appContext, Uri.parse(audioPath)))
                    SpeechAsrPayload(transcript = result.transcript, confidence = result.confidence)
                },
            ),
        )
    }

    suspend fun prepareModel(context: Context): SherpaWhisperModel = withContext(Dispatchers.IO) {
        modelInstallation.withLock {
            val directory = context.noBackupFilesDir.resolve("sherpa-whisper-tiny-65176e2d-vad9e2449e1")
            directory.mkdirs()
            val model = SherpaWhisperModel(directory)
            if (runCatching { model.verify() }.isFailure) {
                for (name in SherpaWhisperModel.files.keys) {
                    val temporary = directory.resolve("$name.tmp")
                    context.assets.open("sherpa-whisper-tiny/$name").use { source ->
                        temporary.outputStream().use { source.copyTo(it) }
                    }
                    check(temporary.renameTo(directory.resolve(name))) { "model asset installation failed" }
                }
                model.verify()
            }
            model
        }
    }
}
