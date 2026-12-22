/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.core

import android.content.Context
import io.ondeviceai.core.CapabilityStatus as NativeCapabilityStatus
import io.ondeviceai.core.UnavailableReason as NativeUnavailableReason

/**
 * Android 平台的 [OnDeviceAIContext] 实现。
 *
 * @param context 任意 Android [Context]，内部会提取并持有 `applicationContext`。
 */
actual class OnDeviceAIContext(context: Context) {
    /** 持有的应用级 Android [Context]。 */
    val applicationContext: Context = context.applicationContext ?: context
}

/** 将原生 Android 核心模块的 [NativeCapabilityStatus] 映射为 KMP [CapabilityStatus]。 */
fun NativeCapabilityStatus.toKmpStatus(): CapabilityStatus = when (this) {
    NativeCapabilityStatus.AVAILABLE -> CapabilityStatus.AVAILABLE
    NativeCapabilityStatus.UNAVAILABLE -> CapabilityStatus.UNAVAILABLE
    NativeCapabilityStatus.REQUIRES_ASSETS -> CapabilityStatus.REQUIRES_ASSETS
}

/** 将原生 Android 核心模块的 [NativeUnavailableReason] 映射为 KMP [UnavailableReason]。 */
fun NativeUnavailableReason.toKmpReason(): UnavailableReason = when (this) {
    NativeUnavailableReason.REQUIRES_OS_VERSION -> UnavailableReason.REQUIRES_OS_VERSION
    NativeUnavailableReason.BACKEND_NOT_LINKED -> UnavailableReason.BACKEND_NOT_LINKED
    NativeUnavailableReason.PERMISSION_DENIED -> UnavailableReason.PERMISSION_DENIED
    NativeUnavailableReason.UNSUPPORTED_DEVICE -> UnavailableReason.UNSUPPORTED_DEVICE
    NativeUnavailableReason.MISSING_ASSETS -> UnavailableReason.MISSING_ASSETS
    NativeUnavailableReason.CLOSED -> UnavailableReason.CLOSED
}
