/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSRBackend
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FrameSRClientTest {
    @Test
    fun closeWaitsForSubmitHandoffBeforeClosingBackend() = runTest {
        val delegate = FakeBackend("shader.cunny")
        val events = mutableListOf<String>()
        lateinit var client: FrameSRClient
        var closeJob: Job? = null
        val backend = object : FrameSRBackend {
            override val backendId: String = delegate.backendId
            override val engineFamily: String = delegate.engineFamily
            override val kind: CapabilityProviderKind = delegate.kind
            override suspend fun availability(): CapabilityBackendInfo = delegate.availability()
            override fun support(frame: FrameBuffer): FrameSupport = delegate.support(frame)

            override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
                events += "submit-entered"
                val accepted = delegate.submit(frame, callback)
                closeJob = launch(start = CoroutineStart.UNDISPATCHED) { client.close() }
                events += "submit-handoff-ended"
                return accepted
            }

            override suspend fun close() {
                events += "backend-close"
                delegate.close()
            }
        }
        client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val frame = TrackingFrameBuffer()

        assertTrue(client.submit(frame, timeoutMs = 100L, generation = 1L) {})
        runCurrent()
        checkNotNull(closeJob).join()

        assertEquals(
            listOf("submit-entered", "submit-handoff-ended", "backend-close"),
            events,
        )
        assertEquals(1, delegate.closeCount)
        assertEquals(1, frame.acquiredLeases.single().releaseCount)
    }

    private class TrackingFrameBuffer : FrameBuffer {
        val acquiredLeases = mutableListOf<TrackingFrameBuffer>()
        var releaseCount = 0

        override val width = 960
        override val height = 540
        override val pixelFormat = FramePixelFormat.NV12
        override val timestampNs = 100L
        override val nativeHandle: Any? = null
        override val bytes = ByteArray(10)

        override fun acquire(): FrameBuffer = TrackingFrameBuffer().also(acquiredLeases::add)

        override fun release() {
            releaseCount += 1
        }
    }

    private class FakeBackend(
        override val backendId: String,
        override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER,
        private val supportResult: FrameSupport = FrameSupport.Supported,
        var acceptSubmissions: Boolean = true,
        override val engineFamily: String = backendId.substringBefore('.'),
        private val statusOverride: CapabilityStatus? = null,
        private val unavailableReasonOverride: UnavailableReason? = null,
    ) : FrameSRBackend {
        private data class Pending(
            val frame: FrameBuffer,
            val callback: (FrameBuffer?) -> Unit,
            var completed: Boolean = false,
        )

        val pending = mutableListOf<Pending>()
        var closed = false
        var closeCount = 0

        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = when {
                closed -> CapabilityStatus.UNAVAILABLE
                statusOverride != null -> statusOverride
                else -> CapabilityStatus.AVAILABLE
            },
            unavailableReason = when {
                closed -> UnavailableReason.CLOSED
                else -> unavailableReasonOverride
            },
        )

        override fun support(frame: FrameBuffer): FrameSupport = supportResult

        override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
            if (!acceptSubmissions || closed) return false
            pending += Pending(frame, callback)
            return true
        }

        fun complete(index: Int, output: FrameBuffer?) {
            val request = pending[index]
            if (request.completed) return
            request.completed = true
            try {
                request.callback(output)
            } finally {
                request.frame.release()
            }
        }

        override suspend fun close() {
            if (closed) return
            closed = true
            closeCount += 1
            pending.indices.forEach { complete(it, null) }
        }
    }

    @Test
    fun isAvailableReturnsFalseWithoutBackendsAndFollowsExplicitPreference() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val emptyClient = FrameSRClient(emptyList(), dispatcher = dispatcher)
        assertFalse(emptyClient.isAvailable())
        emptyClient.close()

        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = dispatcher)
        assertTrue(client.isAvailable(BackendPreference.Explicit("shader.cunny")))
        assertFalse(client.isAvailable(BackendPreference.Explicit("missing")))
        client.close()
    }

    @Test
    fun diagnoseReturnsUnsupportedDetailFromSelectedBackend() = runTest {
        val backend = FakeBackend(
            backendId = "shader.cunny",
            supportResult = FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "bad frame format"),
        )
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()

        val result = assertIs<FrameSupport.Unsupported>(
            client.diagnose(TrackingFrameBuffer(), BackendPreference.Explicit("shader.cunny")),
        )

        assertEquals("bad frame format", result.detail)
        client.close()
    }

    @Test
    fun submitSelectsPreferredBackendAndTransfersOnlyAcquiredLease() = runTest {
        val first = FakeBackend("shader.first")
        val selected = FakeBackend("vendor.selected", CapabilityProviderKind.VENDOR)
        val client = FrameSRClient(listOf(first, selected), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val original = TrackingFrameBuffer()
        val output = TrackingFrameBuffer()
        var result: FrameSRResult? = null

        assertTrue(
            client.submit(original, BackendPreference.Explicit("vendor.selected"), 100L, 7L) { result = it },
        )
        assertTrue(first.pending.isEmpty())
        assertEquals(1, selected.pending.size)
        selected.complete(0, output)

        assertEquals(FrameSRResult(output, "vendor.selected", fellBack = false), result)
        assertEquals(0, original.releaseCount)
        assertEquals(1, original.acquiredLeases.single().releaseCount)
        assertEquals(0, output.releaseCount)
        client.close()
    }

    @Test
    fun newerGenerationDropsAndReleasesOlderOutput() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val oldFrame = TrackingFrameBuffer()
        val currentFrame = TrackingFrameBuffer()
        var oldCallbacks = 0
        var currentResult: FrameSRResult? = null

        assertTrue(client.submit(oldFrame, timeoutMs = 100L, generation = 1L) { oldCallbacks += 1 })
        assertTrue(client.submit(currentFrame, timeoutMs = 100L, generation = 2L) { currentResult = it })
        val staleOutput = TrackingFrameBuffer()
        val currentOutput = TrackingFrameBuffer()
        backend.complete(0, staleOutput)
        backend.complete(1, currentOutput)
        runCurrent()

        assertEquals(0, oldCallbacks)
        assertEquals(1, staleOutput.releaseCount)
        assertEquals(FrameSRResult(currentOutput, "shader.cunny", fellBack = false), currentResult)
        client.close()
    }

    @Test
    fun staleGenerationCannotReplaceLatestGeneration() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        var latestResult: FrameSRResult? = null
        var staleCallbackCount = 0

        assertTrue(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 2L) { latestResult = it })
        assertFalse(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 1L) { staleCallbackCount += 1 })

        val latestOutput = TrackingFrameBuffer()
        backend.complete(0, latestOutput)
        runCurrent()

        assertEquals(FrameSRResult(latestOutput, "shader.cunny", fellBack = false), latestResult)
        assertEquals(0, staleCallbackCount)
        assertEquals(1, backend.pending.size)
        client.close()
    }

    @Test
    fun rejectedNewGenerationStillInvalidatesOlderPendingResult() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val deliveredResults = mutableListOf<FrameSRResult>()

        assertTrue(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 1L, callback = deliveredResults::add))
        backend.closed = true
        assertFalse(client.isAvailable())
        assertFalse(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 2L, callback = deliveredResults::add))

        val staleOutput = TrackingFrameBuffer()
        backend.complete(0, staleOutput)
        runCurrent()

        assertTrue(deliveredResults.isEmpty())
        assertEquals(1, staleOutput.releaseCount)
        client.close()
    }

    @Test
    fun timeoutFallsBackButRetainsInputUntilBackendCompletion() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val original = TrackingFrameBuffer()
        val results = mutableListOf<FrameSRResult>()

        assertTrue(client.submit(original, timeoutMs = 10L, generation = 1L, callback = results::add))
        advanceTimeBy(11L)
        runCurrent()

        assertEquals(listOf(FrameSRResult(null, null, fellBack = true)), results)
        assertEquals(0, original.releaseCount)
        assertEquals(0, original.acquiredLeases.single().releaseCount)

        backend.complete(0, null)
        runCurrent()
        assertEquals(0, original.releaseCount)
        assertEquals(1, original.acquiredLeases.single().releaseCount)
        client.close()
    }

    @Test
    fun closeDrainsPendingWorkAndLeavesDeliveredOutputLeaseWithCaller() = runTest {
        val backend = FakeBackend("shader.cunny")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = FrameSRClient(listOf(backend), dispatcher = dispatcher)
        client.isAvailable()
        val completedOutput = TrackingFrameBuffer()
        var deliveredCount = 0
        val first = TrackingFrameBuffer()
        assertTrue(client.submit(first, timeoutMs = 100L, generation = 1L) { deliveredCount += 1 })
        backend.complete(0, completedOutput)
        runCurrent()
        assertEquals(1, deliveredCount)

        val pendingFrame = TrackingFrameBuffer()
        var callbackAfterClose = 0
        assertTrue(client.submit(pendingFrame, timeoutMs = 100L, generation = 1L) { callbackAfterClose += 1 })
        val closeJob = async { client.close() }
        runCurrent()
        closeJob.await()

        assertEquals(0, callbackAfterClose)
        assertEquals(1, pendingFrame.acquiredLeases.single().releaseCount)
        assertEquals(0, completedOutput.releaseCount)
        assertFalse(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 2L) {})

        completedOutput.release()
        assertEquals(1, completedOutput.releaseCount)
    }

    @Test
    fun lateGpuCompletionAfterTimeoutDoesNotDeliverOutput() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val original = TrackingFrameBuffer()
        val lateOutput = TrackingFrameBuffer()
        val results = mutableListOf<FrameSRResult>()
        assertTrue(client.submit(original, timeoutMs = 10L, generation = 1L, callback = results::add))

        advanceTimeBy(11L)
        runCurrent()
        backend.complete(0, lateOutput)
        runCurrent()

        assertEquals(listOf(FrameSRResult(null, null, fellBack = true)), results)
        assertEquals(1, lateOutput.releaseCount)
        assertEquals(0, original.releaseCount)
        assertEquals(1, original.acquiredLeases.single().releaseCount)
        client.close()
    }

    @Test
    fun busyBackendRejectsWithoutTakingCallersFrame() = runTest {
        val backend = FakeBackend("shader.cunny", acceptSubmissions = false)
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val original = TrackingFrameBuffer()
        var callbackCount = 0

        assertFalse(client.submit(original, timeoutMs = 100L, generation = 1L) { callbackCount += 1 })

        assertEquals(0, callbackCount)
        assertEquals(0, original.releaseCount)
        assertEquals(1, original.acquiredLeases.single().releaseCount)
        client.close()
    }

    @Test
    fun closeCompletesWhenBackendQuiescesAndSuppressesPendingCallbacks() = runTest {
        val quiescenceGate = CompletableDeferred<Unit>()
        val acceptedFrames = mutableListOf<FrameBuffer>()
        val backend = object : FrameSRBackend {
            override val backendId = "shader.quiescing"
            override val engineFamily = "shader"
            override val kind = CapabilityProviderKind.SHADER

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = "shader",
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
            )

            override fun support(frame: FrameBuffer): FrameSupport = FrameSupport.Supported

            override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
                acceptedFrames += frame
                return true
            }

            override suspend fun close() {
                quiescenceGate.await()
                acceptedFrames.forEach(FrameBuffer::release)
                acceptedFrames.clear()
            }
        }
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val pendingFrame = TrackingFrameBuffer()
        var callbackCount = 0

        assertTrue(client.submit(pendingFrame, timeoutMs = 100L, generation = 1L) { callbackCount += 1 })
        val closeJob = async { client.close() }
        runCurrent()

        assertFalse(closeJob.isCompleted)
        assertEquals(0, pendingFrame.acquiredLeases.single().releaseCount)

        quiescenceGate.complete(Unit)
        runCurrent()
        assertTrue(closeJob.isCompleted)
        closeJob.await()
        advanceTimeBy(150L)
        runCurrent()

        assertEquals(0, callbackCount)
        assertEquals(0, pendingFrame.releaseCount)
        assertEquals(1, pendingFrame.acquiredLeases.single().releaseCount)
        assertFalse(client.submit(TrackingFrameBuffer(), timeoutMs = 100L, generation = 2L) {})
    }

    @Test
    fun closeCanBeRetriedAfterCallerCancellation() = runTest {
        val closeGate = CompletableDeferred<Unit>()
        val acceptedFrames = mutableListOf<FrameBuffer>()
        var closeStarted = 0
        var closeCompleted = 0
        val backend = object : FrameSRBackend {
            override val backendId = "shader.cancellable-close"
            override val engineFamily = "shader"
            override val kind = CapabilityProviderKind.SHADER

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = "shader",
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
            )

            override fun support(frame: FrameBuffer): FrameSupport = FrameSupport.Supported

            override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
                acceptedFrames += frame
                return true
            }

            override suspend fun close() {
                closeStarted += 1
                closeGate.await()
                acceptedFrames.forEach(FrameBuffer::release)
                acceptedFrames.clear()
                closeCompleted += 1
            }
        }
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val input = TrackingFrameBuffer()
        assertTrue(client.submit(input, timeoutMs = 100L, generation = 1L) {})

        val firstClose = launch { client.close() }
        runCurrent()
        assertEquals(1, closeStarted)
        assertEquals(0, input.acquiredLeases.single().releaseCount)
        firstClose.cancel()
        runCurrent()
        assertEquals(0, input.acquiredLeases.single().releaseCount)

        val retryClose = async { client.close() }
        runCurrent()
        assertEquals(2, closeStarted)
        assertEquals(0, closeCompleted)
        assertEquals(0, input.acquiredLeases.single().releaseCount)
        closeGate.complete(Unit)
        runCurrent()
        retryClose.await()

        assertEquals(1, closeCompleted)
        assertEquals(1, input.acquiredLeases.single().releaseCount)
    }

    @Test
    fun closePropagatesBackendErrorWithoutHangingOrPrematureInputRelease() = runTest {
        val backend = object : FrameSRBackend {
            private var pendingFrame: FrameBuffer? = null
            private var pendingCallback: ((FrameBuffer?) -> Unit)? = null

            override val backendId = "shader.failing"
            override val engineFamily = "shader"
            override val kind = CapabilityProviderKind.SHADER

            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = "shader",
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                unavailableReason = null,
            )

            override fun support(frame: FrameBuffer): FrameSupport = FrameSupport.Supported

            override fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean {
                pendingFrame = frame
                pendingCallback = callback
                return true
            }

            override suspend fun close(): Unit = throw IllegalStateException("backend close failed")

            fun completePending(output: FrameBuffer?) {
                val frame = checkNotNull(pendingFrame)
                val callback = checkNotNull(pendingCallback)
                pendingFrame = null
                pendingCallback = null
                try {
                    callback(output)
                } finally {
                    frame.release()
                }
            }
        }
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val pendingFrame = TrackingFrameBuffer()
        var callbackCount = 0

        assertTrue(client.submit(pendingFrame, timeoutMs = 100L, generation = 1L) { callbackCount += 1 })
        val closeResult = async { runCatching { client.close() } }
        runCurrent()
        assertTrue(closeResult.isCompleted)
        assertIs<IllegalStateException>(closeResult.await().exceptionOrNull())
        advanceTimeBy(150L)
        runCurrent()

        assertEquals(0, callbackCount)
        assertEquals(0, pendingFrame.releaseCount)
        assertEquals(0, pendingFrame.acquiredLeases.single().releaseCount)

        val lateOutput = TrackingFrameBuffer()
        backend.completePending(lateOutput)
        runCurrent()

        assertEquals(0, callbackCount)
        assertEquals(1, lateOutput.releaseCount)
        assertEquals(0, pendingFrame.releaseCount)
        assertEquals(1, pendingFrame.acquiredLeases.single().releaseCount)
    }

    @Test
    fun throwingCallbackTransfersOutputOwnershipWithoutDoubleRelease() = runTest {
        val backend = FakeBackend("shader.cunny")
        val client = FrameSRClient(listOf(backend), dispatcher = StandardTestDispatcher(testScheduler))
        client.isAvailable()
        val input = TrackingFrameBuffer()
        val output = TrackingFrameBuffer()

        assertTrue(
            client.submit(input, timeoutMs = 100L, generation = 1L) { result ->
                try {
                    throw IllegalStateException("callback failed")
                } finally {
                    result.output?.release()
                }
            },
        )

        assertFailsWith<IllegalStateException> {
            backend.complete(0, output)
        }
        assertEquals(1, output.releaseCount)
        assertEquals(0, input.releaseCount)
        assertEquals(1, input.acquiredLeases.single().releaseCount)
        client.close()
        assertEquals(1, output.releaseCount)
    }

    @Test
    fun availableBackendsRefreshesCachedInfosOmitsUnavailableAndEnablesDiagnose() = runTest {
        val unavailable = FakeBackend(
            backendId = "system.unavailable",
            kind = CapabilityProviderKind.SYSTEM,
            statusOverride = CapabilityStatus.UNAVAILABLE,
            unavailableReasonOverride = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val available = FakeBackend(
            backendId = "shader.cunny",
            kind = CapabilityProviderKind.SHADER,
            supportResult = FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "size mismatch"),
        )
        val client = FrameSRClient(
            backends = listOf(unavailable, available),
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val capabilityClient: Any = client
        assertIs<CapabilityClient>(capabilityClient)

        val availableList = client.availableBackends()
        assertEquals(listOf("shader.cunny"), availableList.map { it.backendId })

        val frame = TrackingFrameBuffer()
        val availableDiag = assertIs<FrameSupport.Unsupported>(
            client.diagnose(frame, BackendPreference.Explicit("shader.cunny")),
        )
        assertEquals("size mismatch", availableDiag.detail)

        val unavailableDiag = assertIs<FrameSupport.Unsupported>(
            client.diagnose(frame, BackendPreference.Explicit("system.unavailable")),
        )
        assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, unavailableDiag.reason)

        client.close()
    }
}
