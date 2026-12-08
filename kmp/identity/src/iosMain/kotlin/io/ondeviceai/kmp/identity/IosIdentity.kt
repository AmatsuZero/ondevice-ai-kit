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

fun appleIdentityBridgeAbiVersion(): Int = odai_identity_cbridge_abi_version()
