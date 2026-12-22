/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.face.FaceBackendProvider

/** iOS 平台空实现：返回 `null`（iOS 默认由 `:kmp:kmp-face` 提供 Apple Vision 后端）。 */
actual fun createMlKitFaceBackend(): FaceBackendProvider? = null
