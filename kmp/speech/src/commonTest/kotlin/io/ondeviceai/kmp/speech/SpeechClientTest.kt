/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeechClientTest {
    private class FakeAsr(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        private val transcript: String,
    ) : SpeechAsrBackendProvider {
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE)
        override suspend fun recognize(request: SpeechAsrRequest) = SpeechAsrPayload(transcript, 0.95f)
        override suspend fun close() = Unit
    }

    private class FakeTts(
        override val backendId: String,
        private val status: CapabilityStatus,
    ) : SpeechTtsBackendProvider {
        override val engineFamily: String = "test"
        override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, status)
        override suspend fun speak(request: SpeechTtsRequest) = SpeechTtsPayload()
        override suspend fun close() = Unit
    }

    @Test
    fun callerSelectsSystemAsrVsModelSherpaAsrExplicitly() = runTest {
        val system = FakeAsr("android.speech.recognizer", "system", CapabilityProviderKind.SYSTEM, "system hello")
        val sherpa = FakeAsr("sherpa.onnx.asr", "sherpa", CapabilityProviderKind.MODEL, "sherpa hello")
        val client = SpeechClient(asrBackends = listOf(system, sherpa))

        val sysRes = client.recognize(SpeechAsrRequest("en-US"), BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals("system hello", sysRes.transcript)
        assertEquals("android.speech.recognizer", sysRes.actualBackendId)

        val modelRes = client.recognize(SpeechAsrRequest("en-US"), BackendPreference.Explicit("sherpa"))
        assertEquals("sherpa hello", modelRes.transcript)
        assertEquals("sherpa.onnx.asr", modelRes.actualBackendId)

        client.close()
    }

    @Test
    fun isAvailableSplitsTtsAndAsr() = runTest {
        val asr = FakeAsr("android.speech.recognizer", "system", CapabilityProviderKind.SYSTEM, "hi")
        val client = SpeechClient(asrBackends = listOf(asr)) // no TTS backends
        assertFalse(client.isAvailable(SpeechCapability.TTS))   // empty TTS registry
        assertTrue(client.isAvailable(SpeechCapability.ASR))
        client.close()
    }

    @Test
    fun isAvailableHonorsPreferenceForAsr() = runTest {
        val asr = FakeAsr("android.speech.recognizer", "system", CapabilityProviderKind.SYSTEM, "hi")
        val client = SpeechClient(asrBackends = listOf(asr))
        assertTrue(client.isAvailable(SpeechCapability.ASR, BackendPreference.Explicit("android.speech.recognizer")))
        assertFalse(client.isAvailable(SpeechCapability.ASR, BackendPreference.Explicit("nonexistent")))
        client.close()
    }

    @Test
    fun isAvailableUsesCapabilitySpecificDefaultBackendId() = runTest {
        val tts = FakeTts("tts.default", CapabilityStatus.UNAVAILABLE)
        val asr = FakeAsr("asr.default", "system", CapabilityProviderKind.SYSTEM, "hi")
        val client = SpeechClient(
            ttsBackends = listOf(tts),
            asrBackends = listOf(asr),
            defaultTtsBackendId = "tts.default",
            defaultAsrBackendId = "asr.default",
        )
        // TTS 命中不可用的 tts.default → false；ASR 命中可用的 asr.default → true。
        // 若两个 default id 映射写反，ASR 会去 TTS 注册表查 tts.default（未注册 → false），断言失败。
        assertFalse(client.isAvailable(SpeechCapability.TTS))
        assertTrue(client.isAvailable(SpeechCapability.ASR))
        client.close()
    }
}
