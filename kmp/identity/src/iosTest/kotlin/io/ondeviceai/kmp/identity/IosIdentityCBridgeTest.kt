package io.ondeviceai.kmp.identity

import io.ondeviceai.kmp.core.OnDeviceAIContext
import kotlin.test.Test
import kotlin.test.assertEquals

class IosIdentityCBridgeTest {
    @Test
    fun embeddedAppleIdentityBridgeDefaultsToUnverifiedSafetyState() {
        assertEquals(1, appleIdentityBridgeAbiVersion())
        val client = IdentityClient.create(OnDeviceAIContext())
        assertEquals(IdentityCalibrationState.UNVERIFIED, client.calibrationState)
    }
}
