/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.face.FaceBackendProvider

/**
 * 创建可选的 Android bundled ML Kit 人脸检测插件（`backendId = "android.mlkit.face.bundled"`，
 * `engineFamily = "mlkit"`，`kind = MODEL`）。
 *
 * 在 Android 上返回 [FaceBackendProvider] 实例，在 iOS 上返回 `null`，便于 `commonMain` 直接通过
 * `listOfNotNull(createMlKitFaceBackend())` 安全装配。
 */
expect fun createMlKitFaceBackend(): FaceBackendProvider?
