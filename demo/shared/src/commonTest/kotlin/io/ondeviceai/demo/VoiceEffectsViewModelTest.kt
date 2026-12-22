/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsBackendProvider
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsClient
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsOutputLease
import io.ondeviceai.kmp.voiceeffects.VoiceEffectsRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceEffectsViewModelTest {
    private class FakeLease(override val outputId: String) : VoiceEffectsOutputLease {
        override val outputPath = "/tmp/$outputId.wav"
        override val sampleRate = 16000
        override val frameCount = 16000L
        override val durationSeconds = 1.0
        var releases = 0
        override suspend fun release() {
            releases++
        }
    }

    private class FakeVoiceBackend(
        private val releaseGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
    ) : VoiceEffectsBackendProvider {
        override val backendId = "fake.pitch"
        override val engineFamily = "pitch"
        override val kind = CapabilityProviderKind.SYSTEM
        val leases = mutableListOf<FakeLease>()
        var closedCount = 0
        var releaseCompletedBeforeClose = false
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, null, "15", true)
        override suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease {
            val id = "out-${leases.size}"
            return object : VoiceEffectsOutputLease {
                override val outputId = id
                override val outputPath = "/tmp/$id.wav"
                override val sampleRate = 16000
                override val frameCount = 16000L
                override val durationSeconds = 1.0
                var releases = 0
                override suspend fun release() {
                    releaseGate?.await()
                    releases++
                    leases.firstOrNull { it.outputId == id }?.let { it.releases = releases }
                    releaseCompletedBeforeClose = closedCount == 0
                }
            }.also { leases += FakeLease(id) }
        }
        override suspend fun close() {
            closedCount++
        }
    }

    @Test
    fun processAndHoldReleaseLifecycleWorksWithVoiceEffectsClient() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backend = FakeVoiceBackend()
        val vm = VoiceEffectsViewModel(
            client = VoiceEffectsClient(listOf(backend)),
            resolveInputPath = { if (it == "in1") "/tmp/in.wav" else null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.selectInput("in1", "in.wav")
        vm.selectEffect(DemoVoiceEffect.HIGH)
        vm.process()
        advanceUntilIdle()
        assertEquals(VoiceEffectsPhase.SUCCEEDED, vm.state.phase)
        val ref = vm.state.output?.output?.outputId!!
        assertTrue(vm.holdOutput(ref))
        vm.clearOutput()
        advanceUntilIdle()
        assertEquals(0, backend.leases.single().releases)
        assertEquals(1, vm.state.pendingReleases)

        vm.endOutputUse(ref)
        advanceUntilIdle()
        assertEquals(1, backend.leases.single().releases)
        assertEquals(0, vm.state.pendingReleases)
        assertNull(vm.state.output)
    }

    @Test
    fun closeWaitsForActiveHoldAndLeaseReleaseBeforeClosingClient() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val releaseGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = FakeVoiceBackend(releaseGate)
        val vm = VoiceEffectsViewModel(
            client = VoiceEffectsClient(listOf(backend)),
            resolveInputPath = { "/tmp/in.wav" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.selectInput("in1", "in.wav")
        vm.process()
        advanceUntilIdle()
        val ref = vm.state.output?.output?.outputId!!
        assertTrue(vm.holdOutput(ref))

        vm.close()
        advanceUntilIdle()
        assertTrue(vm.state.closed)
        assertEquals(0, backend.closedCount)
        assertEquals(0, backend.leases.single().releases)

        vm.setMediaBusy(true)
        assertEquals(false, vm.state.mediaBusy)

        vm.endOutputUse(ref)
        advanceUntilIdle()
        assertEquals(0, backend.closedCount)

        releaseGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, backend.leases.single().releases)
        assertTrue(backend.releaseCompletedBeforeClose)
        assertEquals(1, backend.closedCount)
    }
}
