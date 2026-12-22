package io.ondeviceai.demo

import android.content.Context
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider

internal object DemoOfflineAsrFactory {
    val defaultBackendId: String? = null
    suspend fun create(context: Context): List<SpeechAsrBackendProvider> = emptyList()
}
