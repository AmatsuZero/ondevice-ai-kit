/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.speech.SpeechAsrBackendProvider
import io.ondeviceai.kmp.speech.SpeechAsrPayload
import io.ondeviceai.kmp.speech.SpeechAsrRequest
import io.ondeviceai.kmp.speech.SpeechCapability
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.SpeechTtsBackendProvider
import io.ondeviceai.kmp.speech.SpeechTtsPayload
import io.ondeviceai.kmp.speech.SpeechTtsRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechViewModelTest {
    private class FakeTts : SpeechTtsBackendProvider {
        override val backendId = "fake.tts"
        override val engineFamily = "fake"
        override val kind = CapabilityProviderKind.SYSTEM
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, null, "15", true)
        override suspend fun speak(request: SpeechTtsRequest) = SpeechTtsPayload(request.voiceId ?: "default")
        override suspend fun close() = Unit
    }

    private class FakeAsr(private val gate: CompletableDeferred<Unit>? = null) : SpeechAsrBackendProvider {
        override val backendId = "fake.asr"
        override val engineFamily = "fake"
        override val kind = CapabilityProviderKind.SYSTEM
        var finishedCalls = 0
        var lastAudioPath: String? = null
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, null, "15", true)
        override suspend fun recognize(request: SpeechAsrRequest): SpeechAsrPayload {
            lastAudioPath = request.audioPath
            gate?.await()
            return SpeechAsrPayload("hello", 0.9f)
        }
        override suspend fun finishMicrophone() {
            finishedCalls++
            gate?.complete(Unit)
        }
        override suspend fun close() = Unit
    }

    @Test
    fun refreshSpeakAndFileRecognizeWorkDirectlyWithSpeechClient() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsr()
        val vm = SpeechViewModel(
            client = SpeechClient(listOf(FakeTts()), listOf(asr)),
            resolveAudioPath = { if (it == "a1") "/tmp/a.wav" else null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.refreshBackends(SpeechCapability.TTS)
        vm.refreshBackends(SpeechCapability.ASR)
        advanceUntilIdle()
        assertEquals(1, vm.state.tts.backends.size)
        assertEquals(1, vm.state.asr.backends.size)

        vm.speak(SpeechTtsRequest("hi", "en-US"))
        advanceUntilIdle()
        assertEquals(SpeechPhase.SUCCEEDED, vm.state.phase)
        assertEquals("fake.tts", vm.state.ttsResult?.actualBackendId)

        vm.recognize("zh-CN", DemoSpeechInput.AudioFile("a1"))
        advanceUntilIdle()
        assertEquals("/tmp/a.wav", asr.lastAudioPath)
        assertEquals("hello", vm.state.asrResult?.transcript)
    }

    @Test
    fun finishInputAndCloseDiscardStaleMicrophoneState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val asr = FakeAsr(gate)
        val vm = SpeechViewModel(
            client = SpeechClient(emptyList(), listOf(asr)),
            resolveAudioPath = { null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.recognize("zh-CN", DemoSpeechInput.Microphone)
        advanceUntilIdle()
        assertTrue(vm.state.canFinishInput)
        vm.finishInput()
        advanceUntilIdle()
        assertEquals(1, asr.finishedCalls)
        assertEquals("hello", vm.state.asrResult?.transcript)

        vm.close()
        advanceUntilIdle()
        assertTrue(vm.state.closed)
        assertNull(vm.state.asrResult)
    }
}
