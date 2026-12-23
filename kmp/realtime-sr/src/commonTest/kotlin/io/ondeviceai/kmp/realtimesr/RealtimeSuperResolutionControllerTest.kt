/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.realtimesr

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.FallbackPolicy
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RealtimeSuperResolutionControllerTest {
    private class FakeHost(
        var backends: List<CapabilityBackendInfo>,
        var acceptSwitches: Boolean = true,
    ) : RealtimeSRRendererHost {
        val applied = mutableListOf<Pair<String?, Long>>()

        override fun registeredBackends(): List<CapabilityBackendInfo> = backends

        override fun applyBackend(backendId: String?, generation: Long): Boolean {
            if (!acceptSwitches) return false
            applied += backendId to generation
            return true
        }
    }

    private val systemAvailable = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.SYSTEM,
        engineFamily = RealtimeSRBackends.FAMILY_SYSTEM,
        kind = CapabilityProviderKind.SYSTEM,
        status = CapabilityStatus.AVAILABLE,
    )
    private val cunnyAvailable = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.CUNNY,
        engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
        kind = CapabilityProviderKind.SHADER,
        status = CapabilityStatus.AVAILABLE,
    )
    private val litertAvailable = CapabilityBackendInfo(
        backendId = RealtimeSRBackends.LITERT,
        engineFamily = RealtimeSRBackends.FAMILY_LITERT,
        kind = CapabilityProviderKind.MODEL,
        status = CapabilityStatus.AVAILABLE,
    )

    @Test
    fun callerCanExplicitlySwitchBetweenSystemCunnyAndModelBackends() {
        val host = FakeHost(listOf(systemAvailable, cunnyAvailable, litertAvailable))
        val controller = RealtimeSuperResolutionController(host)

        val cunny = assertIs<RealtimeSRSelectionOutcome.Applied>(
            controller.select(BackendPreference.Explicit("cunny")),
        )
        assertEquals(RealtimeSRBackends.CUNNY, cunny.backend.backendId)
        assertEquals(1L, cunny.generation)
        assertNull(controller.status().presentedBackendId)

        assertTrue(controller.reportPresented(1L, 10L, RealtimeSRBackends.CUNNY, enhancementRequested = true))
        assertEquals(RealtimeSRBackends.CUNNY, controller.status().presentedBackendId)
        assertFalse(controller.status().fellBackToOriginal)

        // Stale frame ordinal is ignored
        assertFalse(controller.reportPresented(1L, 9L, null, enhancementRequested = false))
        assertEquals(RealtimeSRBackends.CUNNY, controller.status().presentedBackendId)

        // Switch to SYSTEM
        val sys = assertIs<RealtimeSRSelectionOutcome.Applied>(
            controller.select(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)),
        )
        assertEquals(RealtimeSRBackends.SYSTEM, sys.backend.backendId)
        assertEquals(2L, sys.generation)
        // Old generation presentation cannot overwrite new generation
        assertFalse(controller.reportPresented(1L, 99L, RealtimeSRBackends.CUNNY, enhancementRequested = true))
        assertNull(controller.status().presentedBackendId)

        // Switch to MODEL (LiteRT) — dynamically supported without hardcoded rejection
        val model = assertIs<RealtimeSRSelectionOutcome.Applied>(
            controller.select(BackendPreference.ByKind(CapabilityProviderKind.MODEL)),
        )
        assertEquals(RealtimeSRBackends.LITERT, model.backend.backendId)
        assertEquals(3L, model.generation)
    }

    @Test
    fun fallbackToOriginalIsReportedAccuratelyOnSkippedFrameOrExplicitPolicy() {
        val systemUnavailable = systemAvailable.copy(
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.REQUIRES_OS_VERSION,
        )
        val host = FakeHost(listOf(systemUnavailable, cunnyAvailable))
        val controller = RealtimeSuperResolutionController(host)

        // Strict SYSTEM fails without changing host state
        val rejected = assertIs<RealtimeSRSelectionOutcome.Rejected>(
            controller.select(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)),
        )
        assertIs<OnDeviceAIError.BackendUnavailable>(rejected.error)
        assertTrue(host.applied.isEmpty())

        // Priority SYSTEM -> cunny falls through and marks fellBack=true
        val priority = assertIs<RealtimeSRSelectionOutcome.Applied>(
            controller.select(
                BackendPreference.Priority(
                    order = listOf(
                        BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                        BackendPreference.Explicit("cunny"),
                    ),
                ),
            ),
        )
        assertEquals(RealtimeSRBackends.CUNNY, priority.backend.backendId)
        assertTrue(priority.fellBack)

        // If player skips enhancement on a frame, status marks fellBackToOriginal=true
        assertTrue(controller.reportPresented(priority.generation, 1L, null, enhancementRequested = false))
        assertTrue(controller.status().fellBackToOriginal)

        // Disabling clears fellBackToOriginal
        val disabled = assertIs<RealtimeSRSelectionOutcome.Disabled>(controller.disable())
        assertFalse(controller.status().enabled)
        assertFalse(controller.status().fellBackToOriginal)
        assertEquals(disabled.generation, controller.status().generation)

        // Explicit FALLBACK_ORIGINAL resolves cleanly to original
        val fallback = assertIs<RealtimeSRSelectionOutcome.Disabled>(
            controller.select(
                BackendPreference.ByKind(
                    CapabilityProviderKind.SYSTEM,
                    fallback = FallbackPolicy.FALLBACK_ORIGINAL,
                ),
            ),
        )
        assertEquals(fallback.generation, controller.status().generation)
        assertTrue(controller.status().fellBackToOriginal)
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsWithoutApplying() {
        val host = FakeHost(listOf(systemAvailable))
        val controller = RealtimeSuperResolutionController(host)
        assertTrue(controller.isAvailable())
        assertTrue(controller.isAvailable(BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)))
        assertFalse(controller.isAvailable(BackendPreference.Explicit("missing")))
        // isAvailable must NOT trigger applyBackend (distinguishes it from select())
        assertTrue(host.applied.isEmpty())
    }

    @Test
    fun listBackendsReturnsAllWhileAvailableBackendsFiltersOnlyAvailable() {
        val unavailable = systemAvailable.copy(
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.REQUIRES_OS_VERSION,
        )
        val host = FakeHost(listOf(cunnyAvailable, unavailable))
        val controller = RealtimeSuperResolutionController(host)

        val listed = controller.listBackends()
        assertEquals(2, listed.size)
        val listedUnavailable = listed.single { it.backendId == RealtimeSRBackends.SYSTEM }
        assertEquals(CapabilityStatus.UNAVAILABLE, listedUnavailable.status)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, listedUnavailable.unavailableReason)

        val available = controller.availableBackends()
        assertEquals(listOf(RealtimeSRBackends.CUNNY), available.map { it.backendId })

        val rejected = assertIs<RealtimeSRSelectionOutcome.Rejected>(
            controller.select(BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)),
        )
        val error = assertIs<OnDeviceAIError.BackendUnavailable>(rejected.error)
        assertEquals(RealtimeSRBackends.SYSTEM, error.backendId)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, error.reason)
        assertFalse(controller.isAvailable(BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)))
    }
}
