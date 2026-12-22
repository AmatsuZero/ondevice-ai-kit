/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.cunny

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidCuNNyVideoGuardTest {
    private val broken = "Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.009.B6/9767327:userdebug/dev-keys"

    @Test
    fun exactBrokenFingerprintIsQuarantinedForCuNNy() {
        assertTrue(hasBrokenAvcEncoder(broken))
        assertFalse(hasBrokenAvcEncoder("Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.009.B6/9767327:user/release-keys"))
        assertFalse(hasBrokenAvcEncoder(null))
    }

    @Test
    fun explicitCuNNyAudioEosHandlesZeroOriginAndNonZeroOrigin() {
        assertTrue(shouldWriteExplicitCuNNyAudioEndOfStream(0L, 981_333L, 1_000_000L, 1_000_000L))
        assertFalse(shouldWriteExplicitCuNNyAudioEndOfStream(166_667L, 981_333L, 1_000_000L, 1_000_000L))
        assertFalse(shouldWriteExplicitCuNNyAudioEndOfStream(0L, 1_000_000L, 1_000_000L, 1_000_000L))
        assertFalse(shouldWriteExplicitCuNNyAudioEndOfStream(0L, 981_333L, -1L, 1_000_000L))
    }
}
