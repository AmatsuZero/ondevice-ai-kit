package io.ondeviceai.realtimesr

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.realtimesr.GlesFrameInput
import io.ondeviceai.kmp.realtimesr.VulkanFrameInput

data class ExternalBackendProbe(
    val registeredBackends: List<CapabilityBackendInfo>,
    val availableBackendIds: Set<String>,
)

data class ExternalFrameResult(
    val output: FrameBuffer?,
    val actualBackendId: String?,
    val fellBack: Boolean,
)

interface ExternalInputLease : FrameBuffer {
    val isSessionPinned: Boolean
    val isPerFrameReleased: Boolean
    val isFullyReleased: Boolean
}

/** Injected SDK frame-processing contract; keeps standalone example free of video/coroutine deps. */
interface ExternalFrameProcessor : AutoCloseable {
    fun probeBlocking(): ExternalBackendProbe
    fun isProbed(): Boolean
    fun isBackendAvailable(backendId: String): Boolean
    fun diagnose(frame: FrameBuffer, backendId: String): FrameSupport
    fun submit(
        frame: FrameBuffer,
        backendId: String,
        timeoutMs: Long,
        generation: Long,
        callback: (ExternalFrameResult) -> Unit,
    ): Boolean
    fun createInputLease(
        width: Int,
        height: Int,
        timestampNs: Long,
        input: GlesFrameInput,
        onLeaseStateChanged: () -> Unit,
    ): ExternalInputLease
    fun createVulkanInputLease(
        width: Int,
        height: Int,
        timestampNs: Long,
        input: VulkanFrameInput,
        onLeaseStateChanged: () -> Unit,
    ): ExternalInputLease = error("Vulkan input leases are not supported by this processor")
}
