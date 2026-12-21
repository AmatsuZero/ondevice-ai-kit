package io.ondeviceai.kmp.core

interface FrameSRBackend {
    val backendId: String
    val kind: CapabilityProviderKind

    suspend fun availability(): CapabilityBackendInfo

    fun support(frame: FrameBuffer): FrameSupport

    /** Returns false when rejected; once accepted, the backend owns the input lease until callback completion. */
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean

    suspend fun close()
}
