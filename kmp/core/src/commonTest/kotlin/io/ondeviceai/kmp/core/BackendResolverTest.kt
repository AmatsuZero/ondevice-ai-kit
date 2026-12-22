/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BackendResolverTest {
    private val systemUnavailable = CapabilityBackendInfo(
        backendId = "apple.videotoolbox.sr",
        engineFamily = "system",
        kind = CapabilityProviderKind.SYSTEM,
        status = CapabilityStatus.UNAVAILABLE,
        unavailableReason = UnavailableReason.REQUIRES_OS_VERSION,
        minimumOS = "iOS26",
    )
    private val systemAvailable = systemUnavailable.copy(
        status = CapabilityStatus.AVAILABLE,
        unavailableReason = null,
    )
    private val modelAvailable = CapabilityBackendInfo(
        backendId = "litert.esrgan.x4",
        engineFamily = "esrgan",
        kind = CapabilityProviderKind.MODEL,
        status = CapabilityStatus.AVAILABLE,
        minimumOS = "26",
        requiresModelAssets = true,
    )
    private val shaderCunnyAvailable = CapabilityBackendInfo(
        backendId = "cunny.x2",
        engineFamily = "cunny",
        kind = CapabilityProviderKind.SHADER,
        status = CapabilityStatus.AVAILABLE,
    )
    private val vendorAvailable = CapabilityBackendInfo(
        backendId = "xiaomi.superres.vendor",
        engineFamily = "xiaomi",
        kind = CapabilityProviderKind.VENDOR,
        status = CapabilityStatus.AVAILABLE,
    )

    @Test
    fun byKindVendorSelectsBrandBackend() {
        val backends = listOf(shaderCunnyAvailable, vendorAvailable)
        val result = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.VENDOR))
        assertEquals(vendorAvailable, assertIs<BackendResolution.Selected>(result).backend)
    }

    @Test
    fun byKindSelectsSystemOrModelStrictly() {
        val backends = listOf(systemAvailable, modelAvailable, shaderCunnyAvailable)

        val systemResult = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals(systemAvailable, assertIs<BackendResolution.Selected>(systemResult).backend)

        val modelResult = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.MODEL))
        assertEquals(modelAvailable, assertIs<BackendResolution.Selected>(modelResult).backend)

        val shaderResult = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.SHADER))
        assertEquals(shaderCunnyAvailable, assertIs<BackendResolution.Selected>(shaderResult).backend)
    }

    @Test
    fun byKindRejectsWithoutSilentSwitchWhenUnavailable() {
        val backends = listOf(systemUnavailable, modelAvailable)

        val rejected = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        val error = assertIs<OnDeviceAIError.BackendUnavailable>(assertIs<BackendResolution.Rejected>(rejected).error)
        assertEquals("apple.videotoolbox.sr", error.backendId)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, error.reason)
    }

    @Test
    fun explicitMatchesExactBackendIdOrEngineFamily() {
        val backends = listOf(systemAvailable, modelAvailable, shaderCunnyAvailable)

        val byId = BackendResolver.resolve(backends, BackendPreference.Explicit("litert.esrgan.x4"))
        assertEquals(modelAvailable, assertIs<BackendResolution.Selected>(byId).backend)

        val byFamily = BackendResolver.resolve(backends, BackendPreference.Explicit("CuNNy"))
        assertEquals(shaderCunnyAvailable, assertIs<BackendResolution.Selected>(byFamily).backend)

        val missing = BackendResolver.resolve(backends, BackendPreference.Explicit("nonexistent"))
        val error = assertIs<OnDeviceAIError.BackendNotRegistered>(assertIs<BackendResolution.Rejected>(missing).error)
        assertEquals("nonexistent", error.backendId)
    }

    @Test
    fun priorityFallsThroughInCallerOrderAndMarksFellBack() {
        val backends = listOf(systemUnavailable, shaderCunnyAvailable, modelAvailable)
        val pref = BackendPreference.Priority(
            order = listOf(
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                BackendPreference.Explicit("cunny"),
            ),
        )

        val selected = assertIs<BackendResolution.Selected>(BackendResolver.resolve(backends, pref))
        assertEquals("cunny.x2", selected.backend.backendId)
        assertEquals(true, selected.fellBack)
    }

    @Test
    fun fallbackOriginalAppliesOnlyWhenExplicitlyAllowed() {
        val backends = listOf(systemUnavailable)

        val strict = BackendResolver.resolve(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertIs<BackendResolution.Rejected>(strict)

        val degradable = BackendResolver.resolve(
            backends,
            BackendPreference.ByKind(CapabilityProviderKind.SYSTEM, fallback = FallbackPolicy.FALLBACK_ORIGINAL),
        )
        assertEquals(BackendResolution.FallbackOriginal, degradable)
    }

    @Test
    fun autoRespectsPinnedDefaultWithoutSilentSwitch() {
        val backends = listOf(systemUnavailable, modelAvailable)

        val pinned = BackendResolver.resolve(backends, BackendPreference.Auto, defaultBackendId = systemUnavailable.backendId)
        assertIs<BackendResolution.Rejected>(pinned)

        val unpinned = BackendResolver.resolve(backends, BackendPreference.Auto, defaultBackendId = null)
        assertEquals(modelAvailable, assertIs<BackendResolution.Selected>(unpinned).backend)
    }

    @Test
    fun invalidPreferencesAreRejectedUpfront() {
        assertFailsWith<IllegalArgumentException> { BackendPreference.Explicit("   ") }
        assertFailsWith<IllegalArgumentException> { BackendPreference.Priority(emptyList()) }
    }

    @Test
    fun isAvailableReflectsResolveAcrossPreferences() {
        val backends = listOf(systemUnavailable, modelAvailable, shaderCunnyAvailable)
        // Auto unpinned picks first available
        assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Auto))
        // Explicit available / unavailable / unregistered
        assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Explicit("litert.esrgan.x4")))
        assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Explicit("apple.videotoolbox.sr")))
        assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Explicit("nonexistent")))
        // ByKind available / unavailable
        assertTrue(BackendResolver.isAvailable(backends, BackendPreference.ByKind(CapabilityProviderKind.MODEL)))
        assertFalse(BackendResolver.isAvailable(backends, BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)))
        // Priority reaches a later available candidate
        assertTrue(
            BackendResolver.isAvailable(
                backends,
                BackendPreference.Priority(
                    listOf(
                        BackendPreference.ByKind(CapabilityProviderKind.SYSTEM),
                        BackendPreference.Explicit("cunny"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun isAvailableIsFalseForFallbackOriginalAndEmptyList() {
        assertTrue(
            !BackendResolver.isAvailable(
                listOf(systemUnavailable),
                BackendPreference.ByKind(CapabilityProviderKind.SYSTEM, fallback = FallbackPolicy.FALLBACK_ORIGINAL),
            ),
        )
        assertFalse(BackendResolver.isAvailable(emptyList(), BackendPreference.Auto))
    }

    @Test
    fun isAvailableRespectsPinnedDefault() {
        val backends = listOf(systemUnavailable, modelAvailable)
        assertFalse(BackendResolver.isAvailable(backends, BackendPreference.Auto, defaultBackendId = systemUnavailable.backendId))
        assertTrue(BackendResolver.isAvailable(backends, BackendPreference.Auto, defaultBackendId = modelAvailable.backendId))
    }
}
