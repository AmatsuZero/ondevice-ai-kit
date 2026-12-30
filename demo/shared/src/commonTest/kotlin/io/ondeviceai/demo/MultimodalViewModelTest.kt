/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.MultimodalGenerationEvent
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalModelIdentity
import io.ondeviceai.kmp.multimodal.MultimodalTextPayload
import io.ondeviceai.kmp.multimodal.MultimodalTextUpdate
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MultimodalViewModelTest {
    private class FakeBackend(
        override val backendId: String = "fake.vlm",
        override val engineFamily: String = "fake",
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val reason: UnavailableReason? = null,
        override val supportsVideo: Boolean = false,
    ) : MultimodalBackendProvider {
        override val kind = CapabilityProviderKind.MODEL

        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = reason,
            requiresModelAssets = true,
        )

        override suspend fun generateImage(
            request: MultimodalImageRequest,
            onUpdate: ((MultimodalTextUpdate) -> Unit)?,
        ): MultimodalTextPayload {
            onUpdate?.invoke(MultimodalTextUpdate(0, "partial"))
            return MultimodalTextPayload("image:$backendId", MultimodalModelIdentity("vlm", "r1", "rt1"))
        }

        override suspend fun generateVideo(
            request: MultimodalVideoRequest,
            onUpdate: ((MultimodalTextUpdate) -> Unit)?,
        ): MultimodalTextPayload {
            return MultimodalTextPayload("video:$backendId", MultimodalModelIdentity("vlm", "r1", "rt1"))
        }

        override suspend fun close() = Unit
    }

    @Test
    fun defaultCmpClientHasHostButNoAvailableBackend() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = MultimodalViewModel(
            client = MultimodalClient(emptyList()),
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        vm.refreshBackends()
        advanceUntilIdle()

        assertFalse(vm.state.available)
        assertTrue(vm.state.backends.isEmpty())
        assertNotNull(vm.state.queryFailure)
        assertEquals("BACKEND_UNAVAILABLE", vm.state.queryFailure?.code)
        assertFalse(vm.state.canGenerate)
        vm.close()
        advanceUntilIdle()
        assertTrue(vm.state.closed)
    }

    @Test
    fun registeredBackendDrivesAvailabilityAndGeneration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provider = FakeBackend()
        val vm = MultimodalViewModel(
            client = MultimodalClient(listOf(provider)),
            resolveInputPath = { if (it == "img-1") "/tmp/image.png" else null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        vm.refreshBackends()
        advanceUntilIdle()
        assertTrue(vm.state.available)
        vm.selectImage("img-1", "image.png")
        vm.updatePrompt("Describe this image")
        assertTrue(vm.state.canGenerate)
        vm.generate()
        advanceUntilIdle()

        assertEquals(MultimodalPhase.SUCCEEDED, vm.state.phase)
        assertEquals("image:fake.vlm", vm.state.outputText)
        assertEquals("fake.vlm", vm.state.actualBackendId)
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun unavailableRegisteredBackendNeverEnablesGeneration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = MultimodalViewModel(
            client = MultimodalClient(listOf(FakeBackend(status = CapabilityStatus.UNAVAILABLE, reason = UnavailableReason.UNSUPPORTED_DEVICE))),
            resolveInputPath = { "/tmp/image.png" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        vm.refreshBackends()
        advanceUntilIdle()
        vm.selectImage("img-1", "image.png")

        assertFalse(vm.state.available)
        assertFalse(vm.state.canGenerate)
        assertEquals(UnavailableReason.UNSUPPORTED_DEVICE.name, vm.state.queryFailure?.detail)
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun missingAssetBackendMapsToMissingModelStatus() {
        val state = MultimodalState(
            backends = listOf(
                CapabilityBackendInfo(
                    backendId = "litertlm.android",
                    engineFamily = "litertlm",
                    kind = CapabilityProviderKind.MODEL,
                    status = CapabilityStatus.REQUIRES_ASSETS,
                    unavailableReason = UnavailableReason.MISSING_ASSETS,
                    requiresModelAssets = true,
                ),
            ),
            available = false,
            queryFailure = DemoFailure("BACKEND_UNAVAILABLE", UnavailableReason.MISSING_ASSETS.name),
        )
        val status = multimodalCapabilityStatus(state)
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_MODEL, status.kind)
        assertEquals(UnavailableReason.MISSING_ASSETS.name, status.detail)
    }

    @Test
    fun videoStreamsAndKeepsInputUntilCancelledBackendDrainsThenRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        var acquired = 0
        var released = 0
        var calls = 0
        val outcomes = mutableListOf<DemoRecordOutcome>()
        val backend = object : MultimodalBackendProvider {
            override val backendId = "fake.video.vlm"
            override val engineFamily = "fake"
            override val kind = CapabilityProviderKind.MODEL
            override val supportsVideo = true
            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                requiresModelAssets = true,
            )
            override suspend fun generateImage(
                request: MultimodalImageRequest,
                onUpdate: ((MultimodalTextUpdate) -> Unit)?,
            ) = MultimodalTextPayload("img", MultimodalModelIdentity("vlm", "r1", "rt1"))
            override suspend fun generateVideo(
                request: MultimodalVideoRequest,
                onUpdate: ((MultimodalTextUpdate) -> Unit)?,
            ): MultimodalTextPayload {
                assertEquals("/tmp/clip.mp4", request.videoPath)
                calls++
                onUpdate?.invoke(MultimodalTextUpdate(0, "partial"))
                if (calls == 1) {
                    withContext(NonCancellable) { gate.await() }
                }
                return MultimodalTextPayload("vid", MultimodalModelIdentity("vlm", "r1", "rt1"))
            }
            override suspend fun close() = Unit
        }
        val vm = MultimodalViewModel(
            client = MultimodalClient(listOf(backend)),
            resolveInputPath = { "/tmp/clip.mp4" },
            capabilityId = DemoCapabilityId.VIDEO_UNDERSTANDING,
            supportsVideo = true,
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
            onInputAcquired = { acquired++ },
            onInputReleased = { released++ },
        )
        vm.onTerminal = { _, outcome, _ -> outcomes += outcome }
        assertEquals("Describe this video.", vm.state.prompt)
        vm.refreshBackends()
        advanceUntilIdle()
        vm.selectVideo("vid-1", "clip.mp4")
        vm.generate()
        testScheduler.runCurrent()
        assertEquals(1, acquired)
        assertEquals(0, released)
        assertEquals(MultimodalPhase.RUNNING, vm.state.phase)
        assertEquals("partial", vm.state.outputText)
        assertTrue(outcomes.isEmpty())

        try {
            vm.cancel()
            testScheduler.runCurrent()
            assertEquals(MultimodalPhase.CANCELLING, vm.state.phase)
            assertEquals(null, vm.state.outputText)
            assertEquals(0, released)
            assertTrue(outcomes.isEmpty())
        } finally {
            gate.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(1, released)
        assertEquals(MultimodalPhase.CANCELLED, vm.state.phase)
        assertEquals(listOf(DemoRecordOutcome.CANCELLED), outcomes)

        vm.generate()
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(2, acquired)
        assertEquals(2, released)
        assertEquals(MultimodalPhase.SUCCEEDED, vm.state.phase)
        assertEquals("vid", vm.state.outputText)
        assertEquals("fake.video.vlm", vm.state.actualBackendId)
        assertEquals(listOf(DemoRecordOutcome.CANCELLED, DemoRecordOutcome.COMPLETED), outcomes)
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun explicitUnavailableBackendIsBlockedWithItsOwnReason() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cpu = FakeBackend(backendId = "smolvlm2.cpu", status = CapabilityStatus.AVAILABLE)
        val vulkan = FakeBackend(
            backendId = "smolvlm2.vulkan",
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.BACKEND_NOT_LINKED,
        )
        val vm = MultimodalViewModel(
            client = MultimodalClient(listOf(cpu, vulkan)),
            resolveInputPath = { "/tmp/image.png" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
            initialBackendId = "smolvlm2.vulkan",
        )
        assertTrue(vm.showBackendPicker)
        assertEquals(BackendPreference.Explicit("smolvlm2.vulkan"), vm.state.preference)
        vm.refreshBackends()
        advanceUntilIdle()
        assertEquals(2, vm.state.backends.size)
        assertFalse(vm.state.available)
        assertEquals(UnavailableReason.BACKEND_NOT_LINKED.name, vm.state.queryFailure?.detail)
        vm.selectImage("img-1", "image.png")
        assertFalse(vm.state.canGenerate)
        vm.generate()
        advanceUntilIdle()
        assertEquals(MultimodalPhase.FAILED, vm.state.phase)
        assertEquals(null, vm.state.outputText)
        vm.selectBackend("smolvlm2.cpu")
        advanceUntilIdle()
        assertTrue(vm.state.available)
        vm.generate()
        advanceUntilIdle()
        assertEquals(MultimodalPhase.SUCCEEDED, vm.state.phase)
        assertEquals("image:smolvlm2.cpu", vm.state.outputText)
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun explicitBackendStreamsCumulativeUpdatesBeforeCompletedUsingGatedFake() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstUpdate = CompletableDeferred<Unit>()
        val secondUpdate = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        var generations = 0
        val backend = object : MultimodalBackendProvider {
            override val backendId = "smolvlm2.cpu"
            override val engineFamily = "smolvlm2"
            override val kind = CapabilityProviderKind.MODEL
            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                requiresModelAssets = true,
            )
            override suspend fun generateImage(
                request: MultimodalImageRequest,
                onUpdate: ((MultimodalTextUpdate) -> Unit)?,
            ): MultimodalTextPayload {
                generations++
                onUpdate?.invoke(MultimodalTextUpdate(0, "a"))
                firstUpdate.complete(Unit)
                secondUpdate.await()
                onUpdate?.invoke(MultimodalTextUpdate(1, "ab"))
                completed.await()
                return MultimodalTextPayload("abc", MultimodalModelIdentity("smolvlm2", "r1", "rt1"))
            }
            override suspend fun close() = Unit
        }
        val vm = MultimodalViewModel(
            client = MultimodalClient(listOf(backend)),
            resolveInputPath = { "/tmp/image.png" },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
            initialBackendId = "smolvlm2.cpu",
        )
        vm.refreshBackends()
        advanceUntilIdle()
        assertTrue(vm.state.available)
        vm.selectImage("img-1", "image.png")
        assertTrue(vm.state.canGenerate)
        vm.generate()
        firstUpdate.await()
        advanceUntilIdle()
        assertEquals("a", vm.state.outputText)
        assertEquals(MultimodalPhase.RUNNING, vm.state.phase)
        secondUpdate.complete(Unit)
        advanceUntilIdle()
        assertEquals("ab", vm.state.outputText)
        assertEquals(MultimodalPhase.RUNNING, vm.state.phase)
        completed.complete(Unit)
        advanceUntilIdle()
        assertEquals(MultimodalPhase.SUCCEEDED, vm.state.phase)
        assertEquals("abc", vm.state.outputText)
        assertEquals("smolvlm2.cpu", vm.state.actualBackendId)
        assertEquals(1, generations)
        vm.close()
        advanceUntilIdle()
    }
}
