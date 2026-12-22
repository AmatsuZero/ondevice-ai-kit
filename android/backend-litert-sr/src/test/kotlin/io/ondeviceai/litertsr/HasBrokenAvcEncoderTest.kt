/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.litertsr

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HasBrokenAvcEncoderTest {
    private val broken = "Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.009.B6/9767327:userdebug/dev-keys"

    @Test
    fun exactBrokenFingerprintIsQuarantined() {
        assertTrue(hasBrokenAvcEncoder(broken))
    }

    @Test
    fun physicalGenericDeviceIsNotQuarantined() {
        assertFalse(hasBrokenAvcEncoder("Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.009.B6/9767327:user/release-keys"))
    }

    @Test
    fun differentBuildIsNotQuarantined() {
        assertFalse(hasBrokenAvcEncoder("Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.010.A1/1234567:userdebug/dev-keys"))
    }

    @Test
    fun nullFingerprintIsNotQuarantined() {
        assertFalse(hasBrokenAvcEncoder(null))
    }

    @Test
    fun explicitAudioEosOnlyWrittenForZeroOriginShortTailTrack() {
        // 48 kHz stereo 1 s = 47 AUs, last AU at ~981333 us (< 1_000_000 us)
        assertTrue(AndroidSrMedia.shouldWriteExplicitAudioEndOfStream(0L, 981_333L, 1_000_000L, 1_000_000L))
        // Non-zero-origin audio must not synthesize an EOS at audioDurationUs
        assertFalse(AndroidSrMedia.shouldWriteExplicitAudioEndOfStream(166_667L, 981_333L, 1_000_000L, 1_000_000L))
        // Missing duration or already at/past end
        assertFalse(AndroidSrMedia.shouldWriteExplicitAudioEndOfStream(0L, 1_000_000L, 1_000_000L, 1_000_000L))
        assertFalse(AndroidSrMedia.shouldWriteExplicitAudioEndOfStream(0L, 981_333L, -1L, 1_000_000L))
        assertFalse(AndroidSrMedia.shouldWriteExplicitAudioEndOfStream(null, -1L, 1_000_000L, 1_000_000L))
    }
}
