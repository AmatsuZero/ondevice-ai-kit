@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.core

import io.ondeviceai.kmp.core.cbridge.odai_core_cbridge_abi_version

actual class OnDeviceAIContext() {
    val appleCoreAbiVersion: Int
        get() = odai_core_cbridge_abi_version()
}
