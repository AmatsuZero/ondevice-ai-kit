/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityBackendProvider
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpeechClientTest {
    private class FakeAsr(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        private val transcript: String,
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
        private val onClose: suspend () -> Unit = {},
    ) : SpeechAsrBackendProvider {
        var closeCount = 0
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
        )
        override suspend fun recognize(request: SpeechAsrRequest) = SpeechAsrPayload(transcript, 0.95f)
        override suspend fun close() {
            closeCount += 1
            onClose()
        }
    }

    private class FakeTts(
        override val backendId: String,
        private val status: CapabilityStatus,
        private val unavailableReason: UnavailableReason? = null,
        private val onClose: suspend () -> Unit = {},
    ) : SpeechTtsBackendProvider {
        var closeCount = 0
        override val engineFamily: String = "test"
        override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
        )
        override suspend fun speak(request: SpeechTtsRequest) = SpeechTtsPayload()
        override suspend fun close() {
            closeCount += 1
            onClose()
        }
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

    @Test
    fun speechProvidersAndResultsConformToUnifiedProtocolsWhileClientIsAggregate() = runTest {
        val tts = FakeTts("tts.available", CapabilityStatus.AVAILABLE)
        val asr = FakeAsr("asr.available", "system", CapabilityProviderKind.SYSTEM, "hello")
        val client = SpeechClient(ttsBackends = listOf(tts), asrBackends = listOf(asr))
        val ttsResult = client.speak(SpeechTtsRequest("hello", "en-US"))
        val asrResult = client.recognize(SpeechAsrRequest("en-US"))

        val ttsAsAny: Any = tts
        val asrAsAny: Any = asr
        val ttsResultAsAny: Any = ttsResult
        val asrResultAsAny: Any = asrResult
        val clientAsAny: Any = client
        assertTrue(ttsAsAny is CapabilityBackendProvider)
        assertTrue(asrAsAny is CapabilityBackendProvider)
        assertTrue(ttsResultAsAny is CapabilityExecutionMetadata)
        assertTrue(asrResultAsAny is CapabilityExecutionMetadata)
        assertFalse(clientAsAny is CapabilityClient)

        client.close()
    }

    @Test
    fun availableBackendsFiltersTtsAndAsrIndependently() = runTest {
        val ttsAvailable = FakeTts("tts.available", CapabilityStatus.AVAILABLE)
        val ttsUnavailable = FakeTts(
            backendId = "tts.unavailable",
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val ttsRequiresAssets = FakeTts(
            backendId = "tts.assets",
            status = CapabilityStatus.REQUIRES_ASSETS,
            unavailableReason = UnavailableReason.MISSING_ASSETS,
        )
        val asrUnavailable = FakeAsr(
            backendId = "asr.unavailable",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            transcript = "unused",
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val asrAvailable = FakeAsr(
            backendId = "asr.available",
            engineFamily = "sherpa",
            kind = CapabilityProviderKind.MODEL,
            transcript = "hi",
            status = CapabilityStatus.AVAILABLE,
        )
        val client = SpeechClient(
            ttsBackends = listOf(ttsAvailable, ttsUnavailable, ttsRequiresAssets),
            asrBackends = listOf(asrUnavailable, asrAvailable),
        )

        assertEquals(
            listOf("tts.available", "tts.unavailable", "tts.assets"),
            client.listBackends(SpeechCapability.TTS).map { it.backendId },
        )
        assertEquals(
            listOf("tts.available"),
            client.availableBackends(SpeechCapability.TTS).map { it.backendId },
        )
        assertEquals(
            listOf("asr.unavailable", "asr.available"),
            client.listBackends(SpeechCapability.ASR).map { it.backendId },
        )
        assertEquals(
            listOf("asr.available"),
            client.availableBackends(SpeechCapability.ASR).map { it.backendId },
        )

        client.close()
    }

    @Test
    fun closeDrainsBothExecutorsAndPreservesFirstError() = runTest {
        val firstFailure = IllegalStateException("tts close failed")
        val secondFailure = IllegalStateException("asr close failed")
        val tts = FakeTts("tts.fail", CapabilityStatus.AVAILABLE, onClose = { throw firstFailure })
        val asr = FakeAsr(
            backendId = "asr.fail",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            transcript = "hi",
            onClose = { throw secondFailure },
        )
        val client = SpeechClient(ttsBackends = listOf(tts), asrBackends = listOf(asr))

        val thrown = assertFailsWith<IllegalStateException> { client.close() }
        assertEquals("tts close failed", thrown.message)
        assertEquals(1, tts.closeCount)
        assertEquals(1, asr.closeCount)
    }

    @Test
    fun closeMarksAsrClosedBeforeTtsTeardownSuspends() = runTest {
        val ttsCloseStarted = CompletableDeferred<Unit>()
        val allowTtsCloseToFinish = CompletableDeferred<Unit>()
        val tts = FakeTts(
            backendId = "tts.slow",
            status = CapabilityStatus.AVAILABLE,
            onClose = {
                ttsCloseStarted.complete(Unit)
                allowTtsCloseToFinish.await()
            },
        )
        val asr = FakeAsr(
            backendId = "asr.ready",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            transcript = "hi",
        )
        val client = SpeechClient(ttsBackends = listOf(tts), asrBackends = listOf(asr))

        val closeJob = launch { client.close() }
        try {
            ttsCloseStarted.await()

            assertFailsWith<OnDeviceAIError.Closed> { client.listBackends(SpeechCapability.ASR) }
            assertFailsWith<OnDeviceAIError.Closed> { client.availableBackends(SpeechCapability.ASR) }
            assertFailsWith<OnDeviceAIError.Closed> { client.isAvailable(SpeechCapability.ASR) }
            assertFailsWith<OnDeviceAIError.Closed> { client.recognize(SpeechAsrRequest("en-US")) }
        } finally {
            allowTtsCloseToFinish.complete(Unit)
        }
        closeJob.join()
        assertEquals(1, tts.closeCount)
        assertEquals(1, asr.closeCount)
    }

    @Test
    fun closePrioritizesCancellationExceptionOverOrdinaryFailureAndRetriesCancelledProvider() = runTest {
        val tts = FakeTts(
            backendId = "tts.fail",
            status = CapabilityStatus.AVAILABLE,
            onClose = { throw IllegalStateException("tts close failed") },
        )
        var asrAttempts = 0
        val asr = FakeAsr(
            backendId = "asr.cancel",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            transcript = "hi",
            onClose = {
                asrAttempts += 1
                if (asrAttempts == 1) {
                    throw CancellationException("asr close cancelled")
                }
            },
        )
        val client = SpeechClient(ttsBackends = listOf(tts), asrBackends = listOf(asr))

        val cancelled = assertFailsWith<CancellationException> { client.close() }
        assertEquals("asr close cancelled", cancelled.message)
        assertEquals(1, tts.closeCount)
        assertEquals(1, asr.closeCount)

        client.close()
        assertEquals(1, tts.closeCount)
        assertEquals(2, asr.closeCount)

        client.close()
        assertEquals(1, tts.closeCount)
        assertEquals(2, asr.closeCount)

        var ttsAttempts = 0
        val cancellingTts = FakeTts(
            backendId = "tts.cancel",
            status = CapabilityStatus.AVAILABLE,
            onClose = {
                ttsAttempts += 1
                if (ttsAttempts == 1) {
                    throw CancellationException("tts close cancelled")
                }
            },
        )
        val failingAsr = FakeAsr(
            backendId = "asr.fail",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            transcript = "hi",
            onClose = { throw IllegalStateException("asr close failed") },
        )
        val reverseClient = SpeechClient(ttsBackends = listOf(cancellingTts), asrBackends = listOf(failingAsr))

        val reverseCancelled = assertFailsWith<CancellationException> { reverseClient.close() }
        assertEquals("tts close cancelled", reverseCancelled.message)
        assertEquals(1, cancellingTts.closeCount)
        assertEquals(1, failingAsr.closeCount)

        reverseClient.close()
        assertEquals(2, cancellingTts.closeCount)
        assertEquals(1, failingAsr.closeCount)
    }

    @Test
    fun closeIsIdempotentAcrossRepeatedCallsForBothProviders() = runTest {
        val tts = FakeTts("tts.ready", CapabilityStatus.AVAILABLE)
        val asr = FakeAsr("asr.ready", "system", CapabilityProviderKind.SYSTEM, "hi")
        val client = SpeechClient(ttsBackends = listOf(tts), asrBackends = listOf(asr))

        client.close()
        client.close()

        assertEquals(1, tts.closeCount)
        assertEquals(1, asr.closeCount)
        assertFailsWith<OnDeviceAIError.Closed> { client.speak(SpeechTtsRequest("hello", "en-US")) }
        assertFailsWith<OnDeviceAIError.Closed> { client.recognize(SpeechAsrRequest("en-US")) }
    }
}
