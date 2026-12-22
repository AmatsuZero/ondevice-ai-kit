/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.core.CapabilityAvailability
import io.ondeviceai.core.CapabilityStatus
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.speech.SpeechCapability as NativeSpeechCapability
import io.ondeviceai.speech.SpeechRecognitionBackend
import io.ondeviceai.speech.SpeechRecognitionRequest
import io.ondeviceai.speech.SpeechRecognitionResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AndroidSpeechAdaptersTest {

    private class FakeRecognitionBackend(
        private val result: SpeechRecognitionResult = SpeechRecognitionResult("fake.asr", "hello", 0.8f),
    ) : SpeechRecognitionBackend {
        override val backendId: String = result.backendId
        override val capability: NativeSpeechCapability = NativeSpeechCapability.ASR
        var recognizeCalls: Int = 0
        var lastLocale: String? = null
        var closed: Boolean = false

        override suspend fun availability(): CapabilityAvailability = CapabilityAvailability(
            status = CapabilityStatus.AVAILABLE,
            backendId = backendId,
            minOS = "26",
            offline = true,
        )

        override suspend fun recognize(request: SpeechRecognitionRequest): SpeechRecognitionResult {
            recognizeCalls++
            lastLocale = request.locale
            return result
        }

        override suspend fun close() {
            closed = true
        }
    }

    @Test
    fun recognizeWithAudioPathThrowsExplicitlyWhenFileRecognitionUnsupported() = runTest {
        val delegate = FakeRecognitionBackend()
        val adapter = AndroidSpeechAsrBackendAdapter(delegate, "system", CapabilityProviderKind.SYSTEM)

        val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            adapter.recognize(SpeechAsrRequest(locale = "zh-CN", audioPath = "/tmp/sample.wav"))
        }

        assertEquals(delegate.backendId, error.backendId)
        assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, error.reason)
        assertEquals(0, delegate.recognizeCalls)
    }

    @Test
    fun recognizeWithAudioPathInvokesFileRecognizerWithoutCallingMicDelegate() = runTest {
        val delegate = FakeRecognitionBackend()
        val adapter = AndroidSpeechAsrBackendAdapter(
            delegate = delegate,
            engineFamily = "sherpa",
            kind = CapabilityProviderKind.MODEL,
            fileRecognizer = { path, locale -> SpeechAsrPayload("ok:$locale:$path", 0.9f) },
        )

        val payload = adapter.recognize(SpeechAsrRequest(locale = "zh-CN", audioPath = "/tmp/a.wav"))

        assertEquals("ok:zh-CN:/tmp/a.wav", payload.transcript)
        assertEquals(0.9f, payload.confidence)
        assertEquals(0, delegate.recognizeCalls)
    }

    @Test
    fun recognizeWithoutAudioPathDelegatesToMicRecognizer() = runTest {
        val delegate = FakeRecognitionBackend(SpeechRecognitionResult("fake.asr", "mic"))
        val adapter = AndroidSpeechAsrBackendAdapter(delegate, "system", CapabilityProviderKind.SYSTEM)

        val payload = adapter.recognize(SpeechAsrRequest(locale = "zh-CN"))

        assertEquals("mic", payload.transcript)
        assertEquals(1, delegate.recognizeCalls)
        assertEquals("zh-CN", delegate.lastLocale)
    }

    @Test
    fun finishMicrophoneDelegatesToHook() = runTest {
        var finished = 0
        val adapter = AndroidSpeechAsrBackendAdapter(
            delegate = FakeRecognitionBackend(),
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            onFinishMicrophone = { finished++ },
        )

        adapter.finishMicrophone()

        assertEquals(1, finished)
    }
}
