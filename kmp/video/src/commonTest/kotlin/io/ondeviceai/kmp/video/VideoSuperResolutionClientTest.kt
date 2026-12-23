/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VideoSuperResolutionClientTest {
    private class FakeBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        override val supportedScaleFactors: List<Int> = listOf(2, 4),
        override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(VideoAudioPolicy.PRESERVE, VideoAudioPolicy.DISCARD),
        var status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        var reason: UnavailableReason? = null,
    ) : VideoBackendProvider {
        var closed = false
        var calls = 0

        override suspend fun availability(): CapabilityBackendInfo = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (closed) CapabilityStatus.UNAVAILABLE else status,
            unavailableReason = if (closed) UnavailableReason.CLOSED else reason,
            requiresModelAssets = kind == CapabilityProviderKind.MODEL,
        )

        override suspend fun process(
            request: VideoSuperResolutionRequest,
            onProgress: ((VideoProcessingProgress) -> Unit)?,
        ): VideoOutputLease {
            calls += 1
            onProgress?.invoke(VideoProcessingProgress(1, 2))
            onProgress?.invoke(VideoProcessingProgress(2, 2))
            return object : VideoOutputLease {
                override val outputPath: String = "/tmp/out-${backendId}.mp4"
                override val info: VideoOutputInfo = VideoOutputInfo(1280, 720, 2, 1.0, 1)
                override suspend fun release() = Unit
            }
        }

        override suspend fun close() {
            closed = true
        }
    }

    @Test
    fun callerCanExplicitlySelectSystemModelOrCunnyBackend() = runTest {
        val system = FakeBackend("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM, listOf(4))
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL, listOf(4))
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(system, model, cunny))

        val req4x = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4)
        val req2x = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2)

        val sysRes = client.process(req4x, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        val capabilityClient: Any = client
        assertIs<CapabilityClient>(capabilityClient)
        val metadata: Any = sysRes
        assertIs<CapabilityExecutionMetadata>(metadata)
        assertEquals("apple.videotoolbox.sr", sysRes.actualBackendId)
        assertEquals(CapabilityProviderKind.SYSTEM, sysRes.actualKind)
        assertFalse(sysRes.fellBack)

        val modelRes = client.process(req4x, BackendPreference.ByKind(CapabilityProviderKind.MODEL))
        assertEquals("litert.esrgan.x4", modelRes.actualBackendId)
        assertEquals(CapabilityProviderKind.MODEL, modelRes.actualKind)

        val cunnyRes = client.process(req2x, BackendPreference.Explicit("cunny"))
        assertEquals("cunny.x2", cunnyRes.actualBackendId)
        assertEquals("cunny", cunnyRes.actualEngineFamily)
        assertEquals(CapabilityProviderKind.SHADER, cunnyRes.actualKind)

        client.close()
        assertTrue(system.closed && model.closed && cunny.closed)
    }

    @Test
    fun strictSelectionNeverSilentlySwitchesWhenPreferredBackendUnavailable() = runTest {
        val system = FakeBackend(
            backendId = "apple.videotoolbox.sr",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.REQUIRES_OS_VERSION,
        )
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL)
        val client = VideoSuperResolutionClient(listOf(system, model))

        val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            client.process(
                VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4),
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
            )
        }
        assertEquals("apple.videotoolbox.sr", error.backendId)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, error.reason)
        assertEquals(0, model.calls)
    }

    @Test
    fun prioritySelectionFallsThroughExplicitlyAndEmitsFlowEvents() = runTest {
        val system = FakeBackend(
            backendId = "apple.videotoolbox.sr",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(system, cunny))

        val events = client.processAsFlow(
            request = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2),
            preference = BackendPreference.Priority(
                listOf(
                    BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                    BackendPreference.Explicit("cunny"),
                ),
            ),
        ).toList()

        assertEquals(3, events.size)
        assertIs<VideoSuperResolutionEvent.Progress>(events[0])
        assertIs<VideoSuperResolutionEvent.Progress>(events[1])
        val completed = assertIs<VideoSuperResolutionEvent.Completed>(events[2])
        assertEquals("cunny.x2", completed.result.actualBackendId)
        assertTrue(completed.result.fellBack)
    }

    @Test
    fun unsupportedScaleFactorAndCloseAreEnforced() = runTest {
        val cunny = FakeBackend("cunny.x2", "cunny", CapabilityProviderKind.SHADER, listOf(2))
        val client = VideoSuperResolutionClient(listOf(cunny))

        assertFailsWith<OnDeviceAIError.UnsupportedOption> {
            client.process(
                VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 4),
                BackendPreference.Explicit("cunny"),
            )
        }

        client.close()
        assertFailsWith<OnDeviceAIError.Closed> {
            client.listBackends()
        }
        assertFailsWith<OnDeviceAIError.Closed> {
            client.listBackendDescriptors()
        }
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val system = FakeBackend("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM)
        val model = FakeBackend("litert.esrgan.x4", "esrgan", CapabilityProviderKind.MODEL)
        val client = VideoSuperResolutionClient(listOf(system, model))
        val modelPreference = BackendPreference.ByKind(CapabilityProviderKind.MODEL)

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(modelPreference))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends(), modelPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("litert.esrgan.x4", selected.backend.backendId)

        client.close()
    }

    @Test
    fun listBackendsMatchesDescriptorsAndAvailableBackendsFiltersOnlyAvailable() = runTest {
        val system = FakeBackend("apple.videotoolbox.sr", "system", CapabilityProviderKind.SYSTEM, listOf(4))
        val unavailable = FakeBackend(
            backendId = "android.unavailable",
            engineFamily = "vendor",
            kind = CapabilityProviderKind.VENDOR,
            status = CapabilityStatus.UNAVAILABLE,
            reason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val requiresAssets = FakeBackend(
            backendId = "litert.esrgan.x4",
            engineFamily = "esrgan",
            kind = CapabilityProviderKind.MODEL,
            status = CapabilityStatus.REQUIRES_ASSETS,
            reason = UnavailableReason.MISSING_ASSETS,
        )
        val client = VideoSuperResolutionClient(listOf(system, unavailable, requiresAssets))

        val infos = client.listBackends()
        val descriptors = client.listBackendDescriptors()
        assertEquals(descriptors.map { it.info }, infos)
        assertEquals(listOf(4), descriptors.first().supportedScaleFactors)
        assertEquals(listOf("apple.videotoolbox.sr"), client.availableBackends().map { it.backendId })

        client.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun concurrentCloseReleasesUndeliveredLease() = runTest {
        val started = CompletableDeferred<Unit>()
        val finishProcess = CompletableDeferred<Unit>()
        var leaseReleased = 0
        var backendClosed = false
        val backend = object : VideoBackendProvider {
            override val backendId = "cunny.x2"
            override val engineFamily = "cunny"
            override val kind = CapabilityProviderKind.SHADER
            override val supportedScaleFactors = listOf(2)
            override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE)

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = if (backendClosed) CapabilityStatus.UNAVAILABLE else CapabilityStatus.AVAILABLE,
                unavailableReason = if (backendClosed) UnavailableReason.CLOSED else null,
            )

            override suspend fun process(
                request: VideoSuperResolutionRequest,
                onProgress: ((VideoProcessingProgress) -> Unit)?,
            ): VideoOutputLease {
                started.complete(Unit)
                finishProcess.await()
                return object : VideoOutputLease {
                    override val outputPath = "/tmp/undelivered.mp4"
                    override val info = VideoOutputInfo(640, 360, 1, 1.0, 0)
                    override suspend fun release() {
                        leaseReleased += 1
                    }
                }
            }

            override suspend fun close() {
                backendClosed = true
            }
        }
        val client = VideoSuperResolutionClient(listOf(backend))

        val processDeferred = async {
            runCatching {
                client.process(
                    VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2),
                    BackendPreference.Explicit("cunny"),
                )
            }
        }
        started.await()
        val closeJob = launch(start = CoroutineStart.UNDISPATCHED) { client.close() }
        runCurrent()
        assertFalse(closeJob.isCompleted)

        finishProcess.complete(Unit)
        val processResult = processDeferred.await()
        closeJob.join()

        assertIs<CancellationException>(processResult.exceptionOrNull())
        assertEquals(1, leaseReleased)
        assertTrue(backendClosed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun canceledCoroutineReturningLeaseReleasesUndeliveredOutputExactlyOnce() = runTest {
        val started = CompletableDeferred<Unit>()
        val finishProcess = CompletableDeferred<Unit>()
        val expectedCancellation = CancellationException("caller canceled during mux finalize")
        val allocatedOutputs = mutableSetOf<String>()
        var releaseCalls = 0
        var calls = 0
        val backend = object : VideoBackendProvider {
            override val backendId = "cunny.x2"
            override val engineFamily = "cunny"
            override val kind = CapabilityProviderKind.SHADER
            override val supportedScaleFactors = listOf(2)
            override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE)

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
            )

            override suspend fun process(
                request: VideoSuperResolutionRequest,
                onProgress: ((VideoProcessingProgress) -> Unit)?,
            ): VideoOutputLease {
                calls += 1
                if (calls == 1) {
                    started.complete(Unit)
                    withContext(NonCancellable) {
                        finishProcess.await()
                    }
                }
                val path = "/tmp/undelivered-$calls.mp4"
                allocatedOutputs += path
                return object : VideoOutputLease {
                    override val outputPath = path
                    override val info = VideoOutputInfo(640, 360, 1, 1.0, 0)
                    override suspend fun release() {
                        releaseCalls += 1
                        yield()
                        check(allocatedOutputs.remove(outputPath)) { "double release: $outputPath" }
                    }
                }
            }

            override suspend fun close() = Unit
        }
        val client = VideoSuperResolutionClient(listOf(backend))

        var capturedError: Throwable? = null
        val processJob = launch {
            capturedError = runCatching {
                client.process(
                    VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2),
                    BackendPreference.Explicit("cunny"),
                )
            }.exceptionOrNull()
        }
        started.await()
        processJob.cancel(expectedCancellation)
        runCurrent()
        assertFalse(processJob.isCompleted)

        finishProcess.complete(Unit)
        processJob.join()

        assertSame(expectedCancellation, capturedError)
        assertEquals(1, releaseCalls)
        assertTrue(allocatedOutputs.isEmpty())

        val followUp = client.process(
            VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2),
            BackendPreference.Explicit("cunny"),
        )
        assertEquals("/tmp/undelivered-2.mp4", followUp.output.outputPath)
        assertTrue(followUp.output.outputPath in allocatedOutputs)
        followUp.output.release()
        assertTrue(allocatedOutputs.isEmpty())
        client.close()
    }

    @Test
    fun cleanupFailureKeepsCancellationIdentityAndProviderThrowFollowsExistingContract() = runTest {
        val cleanupFailure = IllegalStateException("temp file delete failed")
        val providerFailure = IllegalStateException("provider failed before lease")
        var activeCancellation = CancellationException("canceled after provider output")
        var mode = "distinct_cleanup_error"
        var releaseCalls = 0
        val backend = object : VideoBackendProvider {
            override val backendId = "cunny.x2"
            override val engineFamily = "cunny"
            override val kind = CapabilityProviderKind.SHADER
            override val supportedScaleFactors = listOf(2)
            override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE)

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
            )

            override suspend fun process(
                request: VideoSuperResolutionRequest,
                onProgress: ((VideoProcessingProgress) -> Unit)?,
            ): VideoOutputLease {
                if (mode == "provider_throw") {
                    throw providerFailure
                }
                currentCoroutineContext().cancel(activeCancellation)
                return object : VideoOutputLease {
                    override val outputPath = "/tmp/cleanup-failure.mp4"
                    override val info = VideoOutputInfo(640, 360, 1, 1.0, 0)
                    override suspend fun release() {
                        releaseCalls += 1
                        yield()
                        if (mode == "same_cleanup_error") {
                            throw activeCancellation
                        }
                        throw cleanupFailure
                    }
                }
            }

            override suspend fun close() = Unit
        }
        val client = VideoSuperResolutionClient(listOf(backend))
        val request = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2)

        var distinctCaptured: Throwable? = null
        val distinctJob = launch {
            distinctCaptured = runCatching {
                client.process(request, BackendPreference.Explicit("cunny"))
            }.exceptionOrNull()
        }
        distinctJob.join()
        assertSame(activeCancellation, distinctCaptured)
        assertEquals(1, releaseCalls)
        assertEquals(listOf<Throwable>(cleanupFailure), distinctCaptured?.suppressedExceptions)

        mode = "same_cleanup_error"
        activeCancellation = CancellationException("same instance thrown by cleanup")
        var sameCaptured: Throwable? = null
        val sameJob = launch {
            sameCaptured = runCatching {
                client.process(request, BackendPreference.Explicit("cunny"))
            }.exceptionOrNull()
        }
        sameJob.join()
        assertSame(activeCancellation, sameCaptured)
        assertEquals(2, releaseCalls)
        assertTrue(sameCaptured?.suppressedExceptions.orEmpty().isEmpty())

        mode = "provider_throw"
        val thrown = assertFailsWith<IllegalStateException> {
            client.process(request, BackendPreference.Explicit("cunny"))
        }
        assertSame(providerFailure, thrown)
        assertEquals(2, releaseCalls)
        client.close()
    }

    private class StreamingLeaseBackend(
        private val onProcess: suspend (
            callIndex: Int,
            onProgress: ((VideoProcessingProgress) -> Unit)?,
            allocateLease: (String) -> VideoOutputLease,
        ) -> VideoOutputLease,
    ) : VideoBackendProvider {
        override val backendId = "cunny.x2"
        override val engineFamily = "cunny"
        override val kind = CapabilityProviderKind.SHADER
        override val supportedScaleFactors = listOf(2)
        override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE)
        val allocatedOutputs = mutableSetOf<String>()
        var releaseCalls = 0
        var calls = 0
        var releaseFailure: Throwable? = null

        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = CapabilityStatus.AVAILABLE,
            unavailableReason = null,
        )

        override suspend fun process(
            request: VideoSuperResolutionRequest,
            onProgress: ((VideoProcessingProgress) -> Unit)?,
        ): VideoOutputLease {
            calls += 1
            return onProcess(calls, onProgress) { path ->
                allocatedOutputs += path
                object : VideoOutputLease {
                    override val outputPath = path
                    override val info = VideoOutputInfo(1280, 720, 2, 1.0, 1)
                    override suspend fun release() {
                        releaseCalls += 1
                        yield()
                        check(allocatedOutputs.remove(outputPath)) { "double release: $outputPath" }
                        releaseFailure?.let { throw it }
                    }
                }
            }
        }

        override suspend fun close() = Unit
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun processAsFlowReleasesUndeliveredLeaseWhenCanceledWhileProgressCollectorSuspended() = runTest {
        val collectorInProgress = CompletableDeferred<Unit>()
        val resumeCollector = CompletableDeferred<Unit>()
        val allowProducerReturn = CompletableDeferred<Unit>()
        val leaseCreated = CompletableDeferred<Unit>()
        val expectedCancellation = CancellationException("canceled while handling progress")
        val cleanupFailure = IllegalStateException("flow lease cleanup failed")
        val backend = StreamingLeaseBackend { callIndex, onProgress, allocateLease ->
            onProgress?.invoke(VideoProcessingProgress(1, 2))
            allowProducerReturn.await()
            val lease = allocateLease("/tmp/flow-undelivered-$callIndex.mp4")
            leaseCreated.complete(Unit)
            lease
        }
        val client = VideoSuperResolutionClient(listOf(backend))
        val request = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2)
        val observed = mutableListOf<VideoSuperResolutionEvent>()

        var capturedError: Throwable? = null
        val collectJob = launch {
            capturedError = runCatching {
                client.processAsFlow(request, BackendPreference.Explicit("cunny")).collect { event ->
                    observed += event
                    if (event is VideoSuperResolutionEvent.Progress) {
                        collectorInProgress.complete(Unit)
                        resumeCollector.await()
                    }
                }
            }.exceptionOrNull()
        }

        collectorInProgress.await()
        allowProducerReturn.complete(Unit)
        leaseCreated.await()
        runCurrent()
        assertEquals(1, backend.calls)
        assertEquals(0, backend.releaseCalls)

        backend.releaseFailure = cleanupFailure
        collectJob.cancel(expectedCancellation)
        collectJob.join()

        assertEquals(1, observed.size)
        assertIs<VideoSuperResolutionEvent.Progress>(observed.single())
        assertEquals(1, backend.releaseCalls)
        assertTrue(backend.allocatedOutputs.isEmpty())
        val cancellation = assertIs<CancellationException>(capturedError)
        assertEquals(expectedCancellation.message, cancellation.message)
        assertEquals(listOf<Throwable>(cleanupFailure), cancellation.suppressedExceptions)

        client.close()
    }

    @Test
    fun processAsFlowHandsOffCompletedOwnershipAcrossSuspendedProgressAndEarlyOperators() = runTest {
        var gateProducer = true
        var allowProducerReturn = CompletableDeferred<Unit>()
        var leaseCreated = CompletableDeferred<Unit>()
        val backend = StreamingLeaseBackend { callIndex, onProgress, allocateLease ->
            onProgress?.invoke(VideoProcessingProgress(1, 2))
            onProgress?.invoke(VideoProcessingProgress(2, 2))
            if (gateProducer) {
                allowProducerReturn.await()
            }
            val lease = allocateLease("/tmp/flow-handoff-$callIndex.mp4")
            leaseCreated.complete(Unit)
            lease
        }
        val client = VideoSuperResolutionClient(listOf(backend))
        val request = VideoSuperResolutionRequest("/tmp/in.mp4", scaleFactor = 2)
        val preference = BackendPreference.Explicit("cunny")

        val postReleaseFailure = IllegalStateException("collector failed after releasing output")
        val seenBeforeFailure = mutableListOf<VideoSuperResolutionEvent>()
        val thrown = assertFailsWith<IllegalStateException> {
            client.processAsFlow(request, preference).collect { event ->
                seenBeforeFailure += event
                when (event) {
                    is VideoSuperResolutionEvent.Progress -> {
                        if (event.progress.completedFrames == 1) {
                            allowProducerReturn.complete(Unit)
                            leaseCreated.await()
                            yield()
                        }
                    }
                    is VideoSuperResolutionEvent.Completed -> {
                        assertEquals("/tmp/flow-handoff-1.mp4", event.result.output.outputPath)
                        assertTrue(event.result.output.outputPath in backend.allocatedOutputs)
                        assertEquals(0, backend.releaseCalls)
                        event.result.output.release()
                        throw postReleaseFailure
                    }
                }
            }
        }
        assertEquals(3, seenBeforeFailure.size)
        assertIs<VideoSuperResolutionEvent.Progress>(seenBeforeFailure[0])
        assertIs<VideoSuperResolutionEvent.Progress>(seenBeforeFailure[1])
        assertIs<VideoSuperResolutionEvent.Completed>(seenBeforeFailure[2])
        assertEquals(1, backend.calls)
        assertEquals(1, backend.releaseCalls)
        assertTrue(backend.allocatedOutputs.isEmpty())

        gateProducer = false
        leaseCreated = CompletableDeferred()
        val completedViaFirst = assertIs<VideoSuperResolutionEvent.Completed>(
            client.processAsFlow(request, preference)
                .first { it is VideoSuperResolutionEvent.Completed },
        )
        assertEquals(2, backend.calls)
        assertEquals(1, backend.releaseCalls)
        assertEquals("/tmp/flow-handoff-2.mp4", completedViaFirst.result.output.outputPath)
        assertTrue(completedViaFirst.result.output.outputPath in backend.allocatedOutputs)
        completedViaFirst.result.output.release()
        assertEquals(2, backend.releaseCalls)
        assertTrue(backend.allocatedOutputs.isEmpty())

        gateProducer = true
        allowProducerReturn = CompletableDeferred()
        leaseCreated = CompletableDeferred()
        val progressOnly = mutableListOf<VideoSuperResolutionEvent>()
        client.processAsFlow(request, preference).take(1).collect { event ->
            progressOnly += event
            allowProducerReturn.complete(Unit)
            leaseCreated.await()
            yield()
        }
        assertEquals(1, progressOnly.size)
        assertIs<VideoSuperResolutionEvent.Progress>(progressOnly.single())
        assertEquals(3, backend.calls)
        assertEquals(3, backend.releaseCalls)
        assertTrue(backend.allocatedOutputs.isEmpty())
        assertSame(postReleaseFailure, thrown)

        client.close()
    }
}
