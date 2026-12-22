/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.face.FaceDetectionClient
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class MlKitFaceBackendPluginTest {
    @Test
    fun mlKitPluginReportsBundledModelBackendOnAndroid() = runTest {
        val plugin = createMlKitFaceBackend() ?: return@runTest
        val client = FaceDetectionClient(listOf(plugin))
        try {
            val info = client.listBackends().single()
            assertEquals("android.mlkit.face.bundled", info.backendId)
            assertEquals("mlkit", info.engineFamily)
            assertEquals(CapabilityProviderKind.MODEL, info.kind)
            assertEquals(CapabilityStatus.AVAILABLE, info.status)
        } finally {
            client.close()
        }
    }
}
