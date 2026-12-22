/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.kmp.video.VideoOutputInfo
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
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
class VideoViewModelTest {
    private class FakeLease(override val outputPath: String) : VideoOutputLease {
        override val info = VideoOutputInfo(1280, 720, 10, 1.0, 0)
        var releases = 0
        override suspend fun release() {
            releases++
        }
    }

    private class FakeVideoBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        override val supportedScaleFactors: List<Int>,
        private val gate: CompletableDeferred<Unit>? = null,
        private val releaseGate: CompletableDeferred<Unit>? = null,
    ) : VideoBackendProvider {
        val leases = mutableListOf<FakeLease>()
        var closedCount = 0
        var releaseCompletedBeforeClose = false
        override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE, VideoAudioPolicy.DISCARD)
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, null, "15", true)
        override suspend fun process(request: VideoSuperResolutionRequest, onProgress: ((VideoProcessingProgress) -> Unit)?): VideoOutputLease {
            onProgress?.invoke(VideoProcessingProgress(1, 2))
            gate?.await()
            val path = "/tmp/${backendId}.mp4"
            val counter = FakeLease(path).also { leases += it }
            return object : VideoOutputLease {
                override val outputPath = path
                override val info = counter.info
                override suspend fun release() {
                    releaseGate?.await()
                    counter.releases++
                    releaseCompletedBeforeClose = closedCount == 0
                }
            }
        }
        override suspend fun close() {
            closedCount++
        }
    }

    @Test
    fun processSelectsPreferenceAndReleasesOutputOnClear() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cunny = FakeVideoBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val vm = VideoViewModel(
            client = VideoSuperResolutionClient(listOf(cunny)),
            resolveInputPath = { if (it == "v1") "/tmp/in.mp4" else null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.refreshBackends()
        advanceUntilIdle()
        assertEquals(2, vm.state.scaleFactor)
        assertTrue(vm.state.defaultAvailable)

        vm.selectVideo("v1", "in.mp4")
        vm.selectPreference(BackendPreference.ByKind(CapabilityProviderKind.SHADER))
        vm.process()
        advanceUntilIdle()
        assertEquals(VideoPhase.SUCCEEDED, vm.state.phase)
        assertEquals("cunny.x2", vm.state.output?.actualBackendId)

        vm.clearOutput()
        advanceUntilIdle()
        assertNull(vm.state.output)
        assertEquals(1, cunny.leases.single().releases)
    }

    @Test
    fun lateResultAfterCloseIsReleasedImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val cunny = FakeVideoBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2), gate)
        val vm = VideoViewModel(
            client = VideoSuperResolutionClient(listOf(cunny)),
            resolveInputPath = { "/tmp/in.mp4" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.selectVideo("v1", "in.mp4")
        vm.process()
        advanceUntilIdle()
        vm.close()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(vm.state.closed)
        assertNull(vm.state.output)
        assertTrue(cunny.leases.all { it.releases == 1 })
    }

    @Test
    fun closeWaitsForLeaseReleaseBeforeClosingClient() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val releaseGate = CompletableDeferred<Unit>()
        val cunny = FakeVideoBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2), releaseGate = releaseGate)
        val vm = VideoViewModel(
            client = VideoSuperResolutionClient(listOf(cunny)),
            resolveInputPath = { "/tmp/in.mp4" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.selectVideo("v1", "in.mp4")
        vm.process()
        advanceUntilIdle()
        assertEquals(VideoPhase.SUCCEEDED, vm.state.phase)

        vm.close()
        advanceUntilIdle()
        assertTrue(vm.state.closed)
        assertEquals(0, cunny.closedCount)

        releaseGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, cunny.leases.single().releases)
        assertTrue(cunny.releaseCompletedBeforeClose)
        assertEquals(1, cunny.closedCount)
    }
}
