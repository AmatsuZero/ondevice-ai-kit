/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.OnDeviceAIContext

internal actual fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState =
    IdentityCalibrationState.UNVERIFIED
