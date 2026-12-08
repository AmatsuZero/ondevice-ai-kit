package io.ondeviceai.kmp.core

import android.content.Context
import io.ondeviceai.core.CapabilityStatus as NativeCapabilityStatus
import io.ondeviceai.core.UnavailableReason as NativeUnavailableReason

actual class OnDeviceAIContext(context: Context) {
    val applicationContext: Context = context.applicationContext ?: context
}

fun NativeCapabilityStatus.toKmpStatus(): CapabilityStatus = when (this) {
    NativeCapabilityStatus.AVAILABLE -> CapabilityStatus.AVAILABLE
    NativeCapabilityStatus.UNAVAILABLE -> CapabilityStatus.UNAVAILABLE
    NativeCapabilityStatus.REQUIRES_ASSETS -> CapabilityStatus.REQUIRES_ASSETS
}

fun NativeUnavailableReason.toKmpReason(): UnavailableReason = when (this) {
    NativeUnavailableReason.REQUIRES_OS_VERSION -> UnavailableReason.REQUIRES_OS_VERSION
    NativeUnavailableReason.BACKEND_NOT_LINKED -> UnavailableReason.BACKEND_NOT_LINKED
    NativeUnavailableReason.PERMISSION_DENIED -> UnavailableReason.PERMISSION_DENIED
    NativeUnavailableReason.UNSUPPORTED_DEVICE -> UnavailableReason.UNSUPPORTED_DEVICE
    NativeUnavailableReason.MISSING_ASSETS -> UnavailableReason.MISSING_ASSETS
    NativeUnavailableReason.CLOSED -> UnavailableReason.CLOSED
}
