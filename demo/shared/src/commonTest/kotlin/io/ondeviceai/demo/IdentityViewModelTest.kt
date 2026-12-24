/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.identity.IdentityBackendProvider
import io.ondeviceai.kmp.identity.IdentityCalibrationState
import io.ondeviceai.kmp.identity.IdentityClient
import io.ondeviceai.kmp.identity.IdentityVerificationPayload
import io.ondeviceai.kmp.identity.IdentityVerificationRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class IdentityViewModelTest {
    private class FakeIdentityBackend(
        override val backendId: String = "fake.identity",
        override val engineFamily: String = "fake",
        override val calibrationState: IdentityCalibrationState = IdentityCalibrationState.CALIBRATED,
    ) : IdentityBackendProvider {
        override val kind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = CapabilityStatus.AVAILABLE,
            requiresModelAssets = true,
        )
        override suspend fun verify(request: IdentityVerificationRequest) =
            IdentityVerificationPayload(outcome = io.ondeviceai.kmp.identity.IdentityVerificationOutcome.MATCH)
        override suspend fun close() = Unit
    }

    @Test
    fun emptyClientRemainsUnverifiedAndUnavailable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = IdentityViewModel(
            client = IdentityClient(),
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        vm.refreshBackends()
        advanceUntilIdle()
        assertFalse(vm.state.available)
        assertTrue(vm.state.calibrationState == "UNVERIFIED")
        assertTrue(vm.navigationIdle)
        vm.leavePage()
        assertTrue(vm.navigationIdle)
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun registeredCalibratedClientCanRefreshAvailabilityButRemainsGuarded() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = IdentityViewModel(
            client = IdentityClient(listOf(FakeIdentityBackend())),
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        vm.refreshBackends()
        advanceUntilIdle()
        assertTrue(vm.state.available)
        assertTrue(vm.state.calibrationState == "CALIBRATED")
        vm.close()
        advanceUntilIdle()
    }

    @Test
    fun unverifiedBackendIsNeverReportedReady() {
        val status = identityCapabilityStatus(
            IdentityViewState(
                calibrationState = "UNVERIFIED",
                backends = listOf(
                    CapabilityBackendInfo(
                        backendId = "opencv.identity.android",
                        engineFamily = "opencv",
                        kind = CapabilityProviderKind.MODEL,
                        status = CapabilityStatus.AVAILABLE,
                    ),
                ),
                available = true,
                queried = true,
            ),
        )
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_BACKEND, status.kind)
        assertEquals("UNVERIFIED", status.detail)

        val empty = identityCapabilityStatus(
            IdentityViewState(available = false, queried = true),
        )
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_BACKEND, empty.kind)
        assertEquals("BACKEND_NOT_LINKED", empty.detail)
    }
}
