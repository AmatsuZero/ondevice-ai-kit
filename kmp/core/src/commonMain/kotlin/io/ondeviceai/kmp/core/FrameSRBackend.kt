package io.ondeviceai.kmp.core

interface FrameSRBackend {
    val backendId: String
    val kind: CapabilityProviderKind

    suspend fun availability(): CapabilityBackendInfo

    fun support(frame: FrameBuffer): FrameSupport

    /**
     * Returns false when rejected without taking ownership of [frame].
     * Once accepted, the backend owns the [frame] input lease until its GPU/backend work reaches
     * quiescence and must release [frame] exactly once (on normal completion or during [close]).
     */
    fun submit(frame: FrameBuffer, callback: (FrameBuffer?) -> Unit): Boolean

    /**
     * Stops accepting new submissions and waits for all previously accepted GPU/backend work to
     * reach quiescence before releasing any remaining owned input leases exactly once.
     *
     * Returning normally guarantees quiescence and that every previously accepted input lease has
     * been relinquished. Implementations may either complete pending callbacks (for example with
     * `null`) or suppress them before returning, releasing any unsent output buffers. No callback
     * may be invoked after [close] returns normally.
     *
     * Throwing from [close] reports failure and does not guarantee quiescence; it gives the caller
     * no permission to release any possibly-active input lease. The backend retains responsibility
     * for releasing each accepted input lease once its work actually finishes and must not deliver
     * new frames to the caller after close failure.
     */
    suspend fun close()
}
