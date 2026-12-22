/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.core

import io.ondeviceai.kmp.core.cbridge.odai_core_cbridge_abi_version

/**
 * iOS 平台的 [OnDeviceAIContext] 实现，无参即可构造。
 */
actual class OnDeviceAIContext() {
    /** 内嵌 `libODAIKitCoreCBridge.a` 静态桥接库的 ABI 版本号。 */
    val appleCoreAbiVersion: Int
        get() = odai_core_cbridge_abi_version()
}
