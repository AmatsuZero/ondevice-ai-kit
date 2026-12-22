/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.identity.cbridge.odai_identity_cbridge_abi_version
import io.ondeviceai.kmp.identity.cbridge.odai_identity_default_calibration_state

internal actual fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState =
    if (odai_identity_default_calibration_state() == 1) {
        IdentityCalibrationState.CALIBRATED
    } else {
        IdentityCalibrationState.UNVERIFIED
    }

/** 返回 iOS 端内嵌 `libODAIKitIdentityCBridge.a` 静态桥接库的 ABI 版本号。 */
fun appleIdentityBridgeAbiVersion(): Int = odai_identity_cbridge_abi_version()
