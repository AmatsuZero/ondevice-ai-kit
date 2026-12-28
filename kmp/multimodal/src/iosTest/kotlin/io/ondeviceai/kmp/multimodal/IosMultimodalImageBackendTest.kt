/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(ExperimentalCoroutinesApi::class)

package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun sampleRequest(prompt: String = "Describe the image"): MultimodalImageRequest =
    MultimodalImageRequest(imagePath = "/tmp/sample.jpg", prompt = prompt)

private fun sampleUpdate(text: String): MultimodalTextUpdate = MultimodalTextUpdate(sequence = 0, text = text)

private fun samplePayload(text: String): MultimodalTextPayload = MultimodalTextPayload(text, MultimodalModelIdentity("smol-fixture", "weights", "runtime"))

private class FakeCancellation : IosMultimodalCancellation {
    var cancelCount: Int = 0
        private set

    override fun cancel() {
        cancelCount++
    }
}

private class FakeStart(
    val request: MultimodalImageRequest,
    val updates: IosMultimodalUpdateReceiver,
    val completion: IosMultimodalImageCompletion,
    val cancellation: FakeCancellation,
) {
    var terminalDelivered: Boolean = false
        private set

    fun deliverUpdate(update: MultimodalTextUpdate) {
        updates.receive(update)
    }

    fun completeTerminal(
        payload: MultimodalTextPayload? = null,
        reason: UnavailableReason? = null,
        invalidImage: Boolean = false,
    ) {
        check(!terminalDelivered) { "Native terminal callback must be delivered exactly once" }
        terminalDelivered = true
        completion.complete(payload, reason, invalidImage)
    }
}

private class FakeIosMultimodalImageRuntime(
    private val availabilityReason: UnavailableReason? = null,
) : IosMultimodalImageRuntime {
    val starts = mutableListOf<FakeStart>()
    val closeCompletions = mutableListOf<IosMultimodalCloseCompletion>()

    override fun availability(completion: IosMultimodalAvailabilityCompletion) {
        completion.complete(availabilityReason)
    }

    override fun startImage(
        request: MultimodalImageRequest,
        updates: IosMultimodalUpdateReceiver,
        completion: IosMultimodalImageCompletion,
    ): IosMultimodalCancellation {
        val cancellation = FakeCancellation()
        starts += FakeStart(request, updates, completion, cancellation)
        return cancellation
    }

    override fun close(completion: IosMultimodalCloseCompletion) {
        closeCompletions += completion
    }
}

class IosMultimodalImageBackendTest {
    @Test
    fun cancellationRequestsNativeCancelAndWaitsForTerminal() = runTest {
        val runtime = FakeIosMultimodalImageRuntime()
        val backend = IosMultimodalImageBackend(runtime)
        val received = mutableListOf<MultimodalTextUpdate>()
        val request = sampleRequest()

        val job = launch {
            backend.generateImage(request) { received += it }
        }
        runCurrent()

        assertEquals(1, runtime.starts.size)
        val start = runtime.starts[0]
        assertEquals(request, start.request)
        assertEquals(0, start.cancellation.cancelCount)
        assertFalse(start.terminalDelivered)
        assertTrue(job.isActive)

        start.deliverUpdate(sampleUpdate("early"))
        assertEquals(listOf(sampleUpdate("early")), received)

        job.cancel()
        runCurrent()

        assertEquals(1, start.cancellation.cancelCount)
        assertFalse(start.terminalDelivered)
        assertFalse(job.isCompleted)
        assertTrue(job.isCancelled)

        start.deliverUpdate(sampleUpdate("late-before-terminal"))
        assertEquals(listOf(sampleUpdate("early")), received)

        start.completeTerminal()
        runCurrent()

        assertTrue(start.terminalDelivered)
        assertTrue(job.isCompleted)
        assertTrue(job.isCancelled)
        job.join()
        assertEquals(1, start.cancellation.cancelCount)

        start.deliverUpdate(sampleUpdate("late-after-terminal"))
        assertEquals(listOf(sampleUpdate("early")), received)
    }

    @Test
    fun secondRequestSucceedsWithActualPayloadAfterCancellation() = runTest {
        val runtime = FakeIosMultimodalImageRuntime()
        val backend = IosMultimodalImageBackend(runtime)
        val received = mutableListOf<MultimodalTextUpdate>()
        val expected = samplePayload("A cat sitting on a mat")

        val cancelled = launch {
            backend.generateImage(sampleRequest("first")) { received += it }
        }
        runCurrent()
        val first = runtime.starts[0]
        cancelled.cancel()
        runCurrent()
        assertEquals(1, first.cancellation.cancelCount)
        assertFalse(first.terminalDelivered)
        first.completeTerminal()
        runCurrent()
        cancelled.join()

        var result: MultimodalTextPayload? = null
        val secondJob = launch {
            result = backend.generateImage(sampleRequest("second")) { received += it }
        }
        runCurrent()

        assertEquals(2, runtime.starts.size)
        val second = runtime.starts[1]
        assertEquals(0, second.cancellation.cancelCount)
        assertFalse(secondJob.isCompleted)

        second.deliverUpdate(sampleUpdate("part-1"))
        second.deliverUpdate(sampleUpdate("part-2"))
        assertEquals(listOf(sampleUpdate("part-1"), sampleUpdate("part-2")), received)

        second.completeTerminal(payload = expected, reason = null, invalidImage = false)
        runCurrent()

        assertTrue(secondJob.isCompleted)
        assertFalse(secondJob.isCancelled)
        assertTrue(second.terminalDelivered)
        assertEquals(expected, result)
        assertEquals(0, second.cancellation.cancelCount)
    }

    @Test
    fun availabilityDistinguishesNilFromMissingAssets() = runTest {
        val backend = IosMultimodalImageBackend(FakeIosMultimodalImageRuntime())
        assertFalse(backend.supportsVideo)
        val ready = backend.availability()

        assertEquals("mlx.smolvlm2-500m", ready.backendId)
        assertEquals("mlx", ready.engineFamily)
        assertEquals(CapabilityProviderKind.MODEL, ready.kind)
        assertEquals(CapabilityStatus.AVAILABLE, ready.status)
        assertNull(ready.unavailableReason)
        assertTrue(ready.offline)
        assertTrue(ready.requiresModelAssets)

        val missing = IosMultimodalImageBackend(
            FakeIosMultimodalImageRuntime(availabilityReason = UnavailableReason.MISSING_ASSETS),
        ).availability()

        assertEquals(CapabilityStatus.UNAVAILABLE, missing.status)
        assertEquals(UnavailableReason.MISSING_ASSETS, missing.unavailableReason)
        assertTrue(missing.offline)
        assertTrue(missing.requiresModelAssets)
    }

    @Test
    fun closeDoesNotCompleteBeforeNativeCloseFinishes() = runTest {
        val runtime = FakeIosMultimodalImageRuntime()
        val backend = IosMultimodalImageBackend(runtime)

        val closeJob = launch { backend.close() }
        runCurrent()

        assertEquals(1, runtime.closeCompletions.size)
        assertFalse(closeJob.isCompleted)
        assertTrue(closeJob.isActive)

        runtime.closeCompletions[0].complete()
        runCurrent()

        assertTrue(closeJob.isCompleted)
        assertFalse(closeJob.isCancelled)
    }

    @Test
    fun cancelledCloseStillWaitsForNativeCloseCompletion() = runTest {
        val runtime = FakeIosMultimodalImageRuntime()
        val backend = IosMultimodalImageBackend(runtime)

        val closeJob = launch { backend.close() }
        runCurrent()
        assertEquals(1, runtime.closeCompletions.size)

        closeJob.cancel()
        runCurrent()
        assertFalse(closeJob.isCompleted)
        assertTrue(closeJob.isCancelled)

        runtime.closeCompletions[0].complete()
        runCurrent()

        assertTrue(closeJob.isCompleted)
        assertTrue(closeJob.isCancelled)
        closeJob.join()
    }
}
