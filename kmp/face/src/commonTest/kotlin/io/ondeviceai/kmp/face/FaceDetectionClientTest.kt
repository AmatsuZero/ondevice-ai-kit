/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.face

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

class FaceDetectionClientTest {
    private class FakeFaceBackend(
        override val backendId: String,
        override val engineFamily: String,
        override val kind: CapabilityProviderKind,
        private val status: CapabilityStatus = CapabilityStatus.AVAILABLE,
        private val unavailableReason: UnavailableReason? = null,
    ) : FaceBackendProvider {
        override suspend fun availability() = CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = status,
            unavailableReason = unavailableReason,
        )

        override suspend fun detect(request: FaceDetectionRequest) = FaceDetectionPayload(
            frameId = "frame-1",
            orientedWidth = 640,
            orientedHeight = 480,
            faces = listOf(FaceObservation(FaceBox(0.1, 0.2, 0.3, 0.4), "semantic")),
        )

        override suspend fun close() = Unit
    }

    @Test
    fun callerSelectsSystemVisionOrModelMlKitExplicitly() = runTest {
        val vision = FakeFaceBackend("apple.vision.face", "vision", CapabilityProviderKind.SYSTEM)
        val mlkit = FakeFaceBackend("android.mlkit.face.bundled", "mlkit", CapabilityProviderKind.MODEL)
        val client = FaceDetectionClient(listOf(vision, mlkit))

        val sysRes = client.detect(FaceDetectionRequest("/tmp/a.jpg"), BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals("apple.vision.face", sysRes.actualBackendId)
        assertEquals(1, sysRes.faces.size)

        val modelRes = client.detect(FaceDetectionRequest("/tmp/a.jpg"), BackendPreference.Explicit("mlkit"))
        assertEquals("android.mlkit.face.bundled", modelRes.actualBackendId)

        client.close()
        assertFailsWith<OnDeviceAIError.Closed> { client.listBackends() }
    }

    @Test
    fun isAvailableReflectsRegisteredBackendsAndFollowsPreference() = runTest {
        val vision = FakeFaceBackend("apple.vision.face", "vision", CapabilityProviderKind.SYSTEM)
        val mlkit = FakeFaceBackend("android.mlkit.face.bundled", "mlkit", CapabilityProviderKind.MODEL)
        val client = FaceDetectionClient(listOf(vision, mlkit))
        val systemPreference = BackendPreference.ByKind(CapabilityProviderKind.SYSTEM)

        assertTrue(client.isAvailable())
        assertTrue(client.isAvailable(systemPreference))
        assertTrue(client.isAvailable(BackendPreference.Explicit("apple.vision.face")))
        assertFalse(client.isAvailable(BackendPreference.Explicit("nonexistent")))

        val selected = BackendResolver.resolve(client.listBackends(), systemPreference)
        assertIs<BackendResolution.Selected>(selected)
        assertEquals("apple.vision.face", selected.backend.backendId)

        client.close()
    }

    @Test
    fun conformsToUnifiedCapabilityProtocols() = runTest {
        val provider = FakeFaceBackend("apple.vision.face", "vision", CapabilityProviderKind.SYSTEM)
        val client = FaceDetectionClient(listOf(provider))
        val result = client.detect(FaceDetectionRequest("/tmp/a.jpg"))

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
        val available = FakeFaceBackend("apple.vision.face", "vision", CapabilityProviderKind.SYSTEM)
        val unavailable = FakeFaceBackend(
            backendId = "android.face.unavailable",
            engineFamily = "unavailable",
            kind = CapabilityProviderKind.SYSTEM,
            status = CapabilityStatus.UNAVAILABLE,
            unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
        )
        val requiresAssets = FakeFaceBackend(
            backendId = "android.mlkit.face.unbundled",
            engineFamily = "mlkit",
            kind = CapabilityProviderKind.MODEL,
            status = CapabilityStatus.REQUIRES_ASSETS,
            unavailableReason = UnavailableReason.MISSING_ASSETS,
        )
        val client = FaceDetectionClient(listOf(available, unavailable, requiresAssets))

        assertEquals(
            listOf("apple.vision.face", "android.face.unavailable", "android.mlkit.face.unbundled"),
            client.listBackends().map { it.backendId },
        )
        assertEquals(
            listOf("apple.vision.face"),
            client.availableBackends().map { it.backendId },
        )

        client.close()
    }
}
