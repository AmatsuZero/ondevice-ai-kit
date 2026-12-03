package io.ondeviceai.realtimesr

/**
 * A presentability gate, not proof of source-frame identity or physical presentation.
 *
 * The caller must independently verify that Google's raw processed timestamp exactly matches
 * a submitted media PTS before calling onProcessed. textureUpdatedNs and observedNs are
 * monotonic observation times, not media PTS or SurfaceTexture timestamps. contentValid must
 * also reject a zero producer timestamp and a transparent or empty target bitmap.
 *
 * A false isGoogleVisible leaves routing to the original output; this class does not control
 * either Surface or player.
 */
internal class GooglePrewarmGate(
    private val maxDriftUs: Long,
    private val maxObservationAgeNs: Long
) {
    private data class Processed(val mediaUs: Long, val observedNs: Long)

    private var sequence = 0L
    private var activeToken: Long? = null
    private var processed: Processed? = null

    var isGoogleVisible: Boolean = false
        private set

    init {
        require(maxDriftUs >= 0L) { "maxDriftUs must be non-negative" }
        require(maxObservationAgeNs >= 0L) { "maxObservationAgeNs must be non-negative" }
    }

    /** Starts a request without changing the original output; Google is not yet authorized. */
    fun begin(): Long {
        check(sequence < Long.MAX_VALUE) { "Request token sequence exhausted" }
        val token = ++sequence
        activeToken = token
        processed = null
        isGoogleVisible = false
        return token
    }

    /** Invalidates pending work and visibility. Late callbacks for prior tokens are ignored. */
    fun invalidate() {
        activeToken = null
        processed = null
        isGoogleVisible = false
    }

    /**
     * Records a callback the caller has already matched exactly to its independently tracked
     * submitted media timestamp. Only the latest callback is needed for this one-shot gate.
     */
    fun onProcessed(token: Long, submittedMediaUs: Long, observedNs: Long) {
        if (token != activeToken || submittedMediaUs < 0L || observedNs <= 0L) return
        processed = Processed(submittedMediaUs, observedNs)
    }

    /**
     * Authorizes showing Google once, only when a valid target update was observed after the
     * matching callback and both observations are recent relative to nowNs.
     */
    fun tryShow(
        token: Long,
        textureUpdatedNs: Long,
        nowNs: Long,
        currentMediaUs: Long,
        contentValid: Boolean
    ): Boolean {
        if (token != activeToken || isGoogleVisible || !contentValid) return false
        if (currentMediaUs < 0L || nowNs <= 0L || textureUpdatedNs <= 0L) return false

        val callback = processed ?: return false
        if (textureUpdatedNs <= callback.observedNs) return false
        if (!isRecent(callback.observedNs, nowNs) || !isRecent(textureUpdatedNs, nowNs)) return false
        if (distance(callback.mediaUs, currentMediaUs) > maxDriftUs) return false

        isGoogleVisible = true
        return true
    }

    private fun isRecent(observedNs: Long, nowNs: Long): Boolean =
        observedNs <= nowNs && nowNs - observedNs <= maxObservationAgeNs

    private fun distance(first: Long, second: Long): Long =
        if (first >= second) first - second else second - first
}
