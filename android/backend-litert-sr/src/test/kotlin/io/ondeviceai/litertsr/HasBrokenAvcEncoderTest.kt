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
}
