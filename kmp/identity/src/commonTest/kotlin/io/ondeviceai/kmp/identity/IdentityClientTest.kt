/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityBackendProvider
import io.ondeviceai.kmp.core.CapabilityClient
import io.ondeviceai.kmp.core.CapabilityExecutionMetadata
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IdentityClientTest {
    @Test
    fun emptyRegistrationRemainsUnavailableAndUnverified() = runTest {
        val client = IdentityClient()
        assertFalse(client.isAvailable())
        assertTrue(client.availableBackends().isEmpty())
        assertEquals(IdentityCalibrationState.UNVERIFIED, client.calibrationState)
        client.close()
    }

    private class FakeIdentityBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val calibrationState: IdentityCalibrationState,
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
    ) : IdentityBackendProvider {
        override val kind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
            requiresModelAssets = true,
        )
        override suspend fun verify(request: IdentityVerificationRequest) = IdentityVerificationPayload(
            outcome = IdentityVerificationOutcome.MATCH,
            score = 0.88,
            threshold = 0.75,
            metric = "cosine",
        )
        override suspend fun close() = Unit
    }

    @Test
    fun unverifiedBackendIsStrictlyRejectedWhileCalibratedBackendCanBeSelectedExplicitly() = runTest {
        val unverified = FakeIdentityBackend("opencv.sface", "opencv", IdentityCalibrationState.UNVERIFIED)
        val calibrated = FakeIdentityBackend("prod.faceid.v1", "prod-faceid", IdentityCalibrationState.CALIBRATED)
        val client = IdentityClient(listOf(unverified, calibrated))
        val req = IdentityVerificationRequest("/tmp/p.jpg", "tpl-1", "grant-1", "pol-1")

        val rejected = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            client.verify(req, BackendPreference.Explicit("opencv"))
        }
        assertEquals(UnavailableReason.MISSING_ASSETS, rejected.reason)

        val result = client.verify(req, BackendPreference.Explicit("prod-faceid"))
        assertEquals("prod.faceid.v1", result.actualBackendId)
        assertEquals(IdentityVerificationOutcome.MATCH, result.outcome)
        assertEquals(0.88, result.score)

        client.close()
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val unverified = FakeIdentityBackend("opencv.sface", "opencv", IdentityCalibrationState.UNVERIFIED)
        val calibrated = FakeIdentityBackend("prod.faceid.v1", "prod-faceid", IdentityCalibrationState.CALIBRATED)
        val client = IdentityClient(listOf(unverified, calibrated))
        val calibratedPreference = BackendPreference.Explicit("prod-faceid")

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(calibratedPreference))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends(), calibratedPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("prod.faceid.v1", selected.backend.backendId)

        client.close()
    }

    @Test
    fun conformsToUnifiedCapabilityProtocols() = runTest {
        val provider = FakeIdentityBackend("prod.faceid.v1", "prod-faceid", IdentityCalibrationState.CALIBRATED)
        val client = IdentityClient(listOf(provider))
        val result = client.verify(IdentityVerificationRequest("/tmp/p.jpg", "tpl-1", "grant-1", "pol-1"))

        val providerAsAny: Any = provider
        val clientAsAny: Any = client
        val resultAsAny: Any = result
        assertTrue(providerAsAny is CapabilityBackendProvider)
        assertTrue(clientAsAny is CapabilityClient)
        assertTrue(resultAsAny is CapabilityExecutionMetadata)

        client.close()
    }

    @Test
    fun listBackendsRetainsUnavailableWhileAvailableBackendsFiltersOnlyAvailable() = runTest {
        val available = FakeIdentityBackend("prod.faceid.v1", "prod-faceid", IdentityCalibrationState.CALIBRATED)
        val unavailable = FakeIdentityBackend(
            backendId = "prod.faceid.unavailable",
            engineFamily = "prod-faceid-old",
            calibrationState = IdentityCalibrationState.CALIBRATED,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val requiresAssets = FakeIdentityBackend(
            backendId = "opencv.sface",
            engineFamily = "opencv",
            calibrationState = IdentityCalibrationState.UNVERIFIED,
            status = CapabilityStatus.REQUIRES_ASSETS,
            unavailableReason = UnavailableReason.MISSING_ASSETS,
        )
        val client = IdentityClient(listOf(available, unavailable, requiresAssets))

        assertEquals(
            listOf("prod.faceid.v1", "prod.faceid.unavailable", "opencv.sface"),
            client.listBackends().map { it.backendId },
        )
        assertEquals(
            listOf("prod.faceid.v1"),
            client.availableBackends().map { it.backendId },
        )

        client.close()
    }
}
