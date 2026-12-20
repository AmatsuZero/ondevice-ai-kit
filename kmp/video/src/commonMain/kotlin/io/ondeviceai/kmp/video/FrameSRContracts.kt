package io.ondeviceai.kmp.video

import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.FrameBuffer

data class FrameSRResult(
    val output: FrameBuffer?,
    val actualBackendId: String?,
    val fellBack: Boolean,
)

data class FrameSRStatus(
    val enabled: Boolean,
    val preferredBackendId: String?,
    val preferredKind: CapabilityProviderKind?,
    val presentedBackendId: String?,
    val fellBackToOriginal: Boolean,
    val generation: Long,
)
