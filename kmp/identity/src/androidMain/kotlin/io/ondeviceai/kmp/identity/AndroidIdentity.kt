/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.OnDeviceAIContext

internal actual fun platformIdentityDefaultCalibration(context: OnDeviceAIContext): IdentityCalibrationState =
    IdentityCalibrationState.UNVERIFIED
