package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.OnDeviceAIContext

internal actual fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState =
    IdentityCalibrationState.UNVERIFIED
