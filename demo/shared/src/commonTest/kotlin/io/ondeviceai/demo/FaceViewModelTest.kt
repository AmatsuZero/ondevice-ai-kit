/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.face.FaceBackendProvider
import io.ondeviceai.kmp.face.FaceBox
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.FaceDetectionPayload
import io.ondeviceai.kmp.face.FaceDetectionRequest
import io.ondeviceai.kmp.face.FaceObservation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FaceViewModelTest {
    private class FakeFaceBackend : FaceBackendProvider {
        override val backendId = "fake.face"
        override val engineFamily = "fake"
        override val kind = CapabilityProviderKind.SYSTEM
        var closed = false

        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = CapabilityStatus.AVAILABLE,
            unavailableReason = null,
            minimumOS = "15",
            offline = true,
        )

        override suspend fun detect(request: FaceDetectionRequest) = FaceDetectionPayload(
            frameId = "frame-1",
            orientedWidth = 640,
            orientedHeight = 480,
            faces = listOf(FaceObservation(FaceBox(0.1, 0.2, 0.3, 0.4), "none")),
        )

        override suspend fun close() {
            closed = true
        }
    }

    @Test
    fun detectUpdatesResultAndReleasesInput() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backend = FakeFaceBackend()
        val finished = mutableListOf<String>()
        val vm = FaceViewModel(
            client = FaceDetectionClient(listOf(backend)),
            resolveInputPath = { if (it == "img-1") "/tmp/img.jpg" else null },
            onInputFinished = { finished += it },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.detect("img-1")
        advanceUntilIdle()

        assertFalse(vm.state.busy)
        assertNull(vm.state.error)
        assertNotNull(vm.state.result)
        assertEquals(1, vm.state.result?.faces?.size)
        assertEquals(listOf("img-1"), finished)
        vm.close()
        advanceUntilIdle()
        assertTrue(backend.closed)
    }

    @Test
    fun invalidInputReportsErrorAndReleasesToken() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val finished = mutableListOf<String>()
        val vm = FaceViewModel(
            client = FaceDetectionClient(listOf(FakeFaceBackend())),
            resolveInputPath = { null },
            onInputFinished = { finished += it },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )

        vm.detect("missing")
        assertEquals("invalidInput", vm.state.error)
        assertEquals(listOf("missing"), finished)
    }
}
