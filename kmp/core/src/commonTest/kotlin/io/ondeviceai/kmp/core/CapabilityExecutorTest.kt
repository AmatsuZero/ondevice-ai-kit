/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CapabilityExecutorTest {
    private class FakeProvider(
        override val backendId: String,
        override val engineFamily: String = backendId,
        override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER,
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
        private val onClose: suspend () -> Unit = {},
    ) : CapabilityBackendProvider {
        var closeCount = 0

        override suspend fun availability(): CapabilityBackendInfo = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
            requiresModelAssets = requiresModelAssets,
        )

        override suspend fun close() {
            closeCount += 1
            onClose()
        }
    }

    @Test
    fun initRejectsBlankDuplicateAndUnknownDefaultBackendId() {
        assertFailsWith<IllegalArgumentException> {
            CapabilityExecutor(
                capabilityName = "test-cap",
                backends = listOf(FakeProvider(backendId = "   ")),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CapabilityExecutor(
                capabilityName = "test-cap",
                backends = listOf(
                    FakeProvider(backendId = "dup"),
                    FakeProvider(backendId = "dup"),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CapabilityExecutor(
                capabilityName = "test-cap",
                backends = listOf(FakeProvider(backendId = "present")),
                defaultBackendId = "missing",
            )
        }
    }

    @Test
    fun listBackendsReturnsAllWhileAvailableBackendsFiltersOnlyAvailable() = runTest {
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(
                FakeProvider(
                    backendId = "avail",
                    status = CapabilityStatus.AVAILABLE,
                ),
                FakeProvider(
                    backendId = "unavail",
                    status = CapabilityStatus.UNAVAILABLE,
                    unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
                ),
                FakeProvider(
                    backendId = "needs-assets",
                    kind = CapabilityProviderKind.MODEL,
                    status = CapabilityStatus.REQUIRES_ASSETS,
                    unavailableReason = UnavailableReason.MISSING_ASSETS,
                ),
            ),
        )

        assertEquals(3, executor.listBackends().size)
        assertEquals(listOf("avail"), executor.availableBackends().map { it.backendId })
        assertFalse(executor.isAvailable(BackendPreference.Explicit("unavail")))
        assertTrue(executor.isAvailable(BackendPreference.Explicit("avail")))
    }

    @Test
    fun executeRejectsUnavailableAndUnregisteredStrictly() = runTest {
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(
                FakeProvider(
                    backendId = "unavail",
                    status = CapabilityStatus.UNAVAILABLE,
                    unavailableReason = UnavailableReason.REQUIRES_OS_VERSION,
                ),
            ),
        )

        val unavailableError = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            executor.execute(BackendPreference.Explicit("unavail")) { _, _ -> Unit }
        }
        assertEquals("unavail", unavailableError.backendId)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, unavailableError.reason)

        val missingError = assertFailsWith<OnDeviceAIError.BackendNotRegistered> {
            executor.execute(BackendPreference.Explicit("missing")) { _, _ -> Unit }
        }
        assertEquals("missing", missingError.backendId)

        val fallbackRejectedError = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            executor.execute(
                BackendPreference.Explicit("unavail", fallback = FallbackPolicy.FALLBACK_ORIGINAL),
            ) { _, _ -> Unit }
        }
        assertEquals("test-cap", fallbackRejectedError.backendId)
        assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, fallbackRejectedError.reason)
    }

    @Test
    fun exclusiveExecutorRejectsConcurrentCallsAndResetsBusyAfterCancellation() = runTest {
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(FakeProvider(backendId = "avail")),
            exclusive = true,
        )
        val entered = CompletableDeferred<Unit>()
        val blocker = CompletableDeferred<Unit>()

        val firstJob = launch {
            executor.execute(BackendPreference.Auto) { _, _ ->
                entered.complete(Unit)
                blocker.await()
            }
        }
        entered.await()

        assertFailsWith<OnDeviceAIError.Busy> {
            executor.execute(BackendPreference.Auto) { _, _ -> "second" }
        }

        firstJob.cancelAndJoin()

        val result = executor.execute(BackendPreference.Auto) { _, selected -> selected.backend.backendId }
        assertEquals("avail", result)
    }

    @Test
    fun closeDrainsInFlightOperationIsIdempotentAndPropagatesFirstError() = runTest {
        val events = mutableListOf<String>()
        val firstError = IllegalStateException("first close failure")
        val secondError = IllegalStateException("second close failure")
        val first = FakeProvider(
            backendId = "first",
            onClose = {
                events.add("close-first")
                throw firstError
            },
        )
        val second = FakeProvider(
            backendId = "second",
            onClose = {
                events.add("close-second")
                throw secondError
            },
        )
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(first, second),
            exclusive = true,
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val executeJob = launch {
            executor.execute(BackendPreference.Auto) { _, _ ->
                entered.complete(Unit)
                release.await()
                events.add("execute-finished")
            }
        }
        entered.await()

        val closeDeferred = async {
            runCatching { executor.close() }
        }
        runCurrent()

        assertEquals(0, first.closeCount)
        assertEquals(0, second.closeCount)
        assertFalse(closeDeferred.isCompleted)

        release.complete(Unit)
        executeJob.join()

        val closeResult = closeDeferred.await()
        assertEquals(firstError, closeResult.exceptionOrNull())
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)
        assertEquals(listOf("execute-finished", "close-first", "close-second"), events)

        // Second close is a no-op and does not rethrow or close backends again.
        executor.close()
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)

        assertFailsWith<OnDeviceAIError.Closed> { executor.listBackends() }
        assertFailsWith<OnDeviceAIError.Closed> { executor.availableBackends() }
        assertFailsWith<OnDeviceAIError.Closed> { executor.isAvailable() }
        assertFailsWith<OnDeviceAIError.Closed> {
            executor.execute(BackendPreference.Auto) { _, _ -> Unit }
        }
    }

    @Test
    fun closeCancelledDuringDrainDoesNotStrandBackends() = runTest {
        val first = FakeProvider(backendId = "first")
        val second = FakeProvider(backendId = "second")
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(first, second),
            exclusive = true,
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val executeJob = launch {
            executor.execute(BackendPreference.Auto) { _, _ ->
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()

        val closeJob = launch { executor.close() }
        runCurrent()

        closeJob.cancelAndJoin()
        assertTrue(closeJob.isCancelled)
        assertEquals(0, first.closeCount)
        assertEquals(0, second.closeCount)
        assertFailsWith<OnDeviceAIError.Closed> {
            executor.execute(BackendPreference.Auto) { _, _ -> Unit }
        }

        release.complete(Unit)
        executeJob.join()

        executor.close()
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)

        executor.close()
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)
    }

    @Test
    fun closeDoesNotSwallowCancellationExceptionAndRetriesUnclosedBackend() = runTest {
        var firstAttempt = 0
        val first = FakeProvider(
            backendId = "first",
            onClose = {
                firstAttempt += 1
                if (firstAttempt == 1) {
                    throw CancellationException("backend close cancelled")
                }
            },
        )
        val second = FakeProvider(
            backendId = "second",
            onClose = { throw IllegalStateException("non-cancel close error") },
        )
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(first, second),
        )

        val cancelled = assertFailsWith<CancellationException> { executor.close() }
        assertEquals("backend close cancelled", cancelled.message)
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)

        // Retry closes only the backend that failed with CancellationException.
        executor.close()
        assertEquals(2, first.closeCount)
        assertEquals(1, second.closeCount)
    }

    @Test
    fun closeCompletesRemainingBackendsWhenCallerIsCancelledDuringBackendClose() = runTest {
        val firstCloseStarted = CompletableDeferred<Unit>()
        val allowFirstClose = CompletableDeferred<Unit>()
        var secondCompleted = false
        val first = FakeProvider(
            backendId = "first",
            onClose = {
                firstCloseStarted.complete(Unit)
                allowFirstClose.await()
            },
        )
        val second = FakeProvider(
            backendId = "second",
            onClose = {
                yield()
                secondCompleted = true
            },
        )
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(first, second),
        )

        val closeJob = launch { executor.close() }
        firstCloseStarted.await()

        closeJob.cancel()
        allowFirstClose.complete(Unit)
        closeJob.join()

        assertTrue(closeJob.isCancelled)
        assertEquals(1, first.closeCount)
        assertEquals(1, second.closeCount)
        assertTrue(secondCompleted)
    }

    @Test
    fun backendReturnsRegisteredProviderAndRejectsUnknownId() {
        val shader = FakeProvider(backendId = "shader", kind = CapabilityProviderKind.SHADER)
        val model = FakeProvider(backendId = "model", kind = CapabilityProviderKind.MODEL)
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(shader, model),
        )

        assertSame(shader, executor.backend("shader"))
        assertSame(model, executor.backend("model"))
        val missing = assertFailsWith<OnDeviceAIError.BackendNotRegistered> {
            executor.backend("missing")
        }
        assertEquals("missing", missing.backendId)
    }

    @Test
    fun requiresModelAssetsMatchesProviderKindAndAvailabilityInfo() = runTest {
        val shader = FakeProvider(backendId = "shader", kind = CapabilityProviderKind.SHADER)
        val system = FakeProvider(backendId = "system", kind = CapabilityProviderKind.SYSTEM)
        val model = FakeProvider(backendId = "model", kind = CapabilityProviderKind.MODEL)
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(shader, system, model),
        )

        assertFalse(shader.requiresModelAssets)
        assertFalse(system.requiresModelAssets)
        assertTrue(model.requiresModelAssets)

        val infosById = executor.listBackends().associateBy { it.backendId }
        assertFalse(infosById.getValue("shader").requiresModelAssets)
        assertFalse(infosById.getValue("system").requiresModelAssets)
        assertTrue(infosById.getValue("model").requiresModelAssets)
    }

    @Test
    fun isClosedAndEnsureOpenReflectLifecycleState() = runTest {
        val provider = FakeProvider(backendId = "avail")
        val executor = CapabilityExecutor(
            capabilityName = "test-cap",
            backends = listOf(provider),
        )

        assertFalse(executor.isClosed())
        executor.ensureOpen()

        executor.markClosed()
        assertTrue(executor.isClosed())
        assertFailsWith<OnDeviceAIError.Closed> { executor.ensureOpen() }
        assertEquals(0, provider.closeCount)

        executor.close()
        assertTrue(executor.isClosed())
        assertFailsWith<OnDeviceAIError.Closed> { executor.ensureOpen() }
        assertEquals(1, provider.closeCount)
    }
}
