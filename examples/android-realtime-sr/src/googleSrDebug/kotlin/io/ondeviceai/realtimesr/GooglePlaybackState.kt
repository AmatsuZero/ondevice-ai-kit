package io.ondeviceai.realtimesr

/**
 * Platform-independent state for the opt-in Google playback experiment.
 *
 * Source and request lifetimes are intentionally separate. A new Google request gets a new
 * token but does not invalidate the original decoder that continues while availability is
 * checked. No state is evidence that an enhanced frame was visibly presented.
 */
internal class GooglePlaybackState {
    enum class Route { ORIGINAL, CHECKING, GOOGLE_DECODER_CONNECTED, CLOSED }

    data class Snapshot(val positionUs: Long, val wasPlaying: Boolean)
    data class View(
        val generation: Long,
        val route: Route,
        val googleRequested: Boolean,
        val decoderConnected: Boolean,
        val callbackCount: Int,
        val visiblePresentationKnown: Boolean,
        val fallback: Snapshot?
    )

    private var generation = 0L
    private var requestSequence = 0L
    private var activeRequest: Long? = null
    private var route = Route.ORIGINAL
    private var googleRequested = false
    private var decoderConnected = false
    private var callbackCount = 0
    private var fallback: Snapshot? = null
    private var closed = false

    fun sourceOrSurfaceChanged(): Long = resetSource(Route.ORIGINAL)
    fun isSourceCurrent(token: Long): Boolean = !closed && token == generation

    fun requestGoogle(snapshot: Snapshot): Long? {
        if (closed || route != Route.ORIGINAL) return null
        val token = ++requestSequence
        activeRequest = token
        googleRequested = true
        decoderConnected = false
        callbackCount = 0
        fallback = snapshot
        route = Route.CHECKING
        return token
    }

    fun isRequestCurrent(token: Long): Boolean = !closed && activeRequest == token
    fun moduleNotReady(token: Long): Snapshot? = failGoogle(token)

    fun captureFallback(token: Long, snapshot: Snapshot): Boolean {
        if (!isRequestCurrent(token) || route != Route.CHECKING) return false
        fallback = snapshot
        return true
    }

    fun decoderConnected(token: Long): Boolean {
        if (!isRequestCurrent(token) || route != Route.CHECKING) return false
        route = Route.GOOGLE_DECODER_CONNECTED
        decoderConnected = true
        return true
    }

    fun decoderFailed(token: Long): Snapshot? = failGoogle(token)

    fun callbackReceived(token: Long): Boolean {
        if (!isRequestCurrent(token) || route != Route.GOOGLE_DECODER_CONNECTED) return false
        callbackCount += 1
        return true
    }

    fun useOriginal() {
        if (closed) return
        activeRequest = null
        route = Route.ORIGINAL
        googleRequested = false
        decoderConnected = false
        callbackCount = 0
        fallback = null
    }

    fun close() {
        generation += 1
        activeRequest = null
        closed = true
        route = Route.CLOSED
        googleRequested = false
        decoderConnected = false
        callbackCount = 0
        fallback = null
    }

    fun view(): View = View(
        generation = generation,
        route = route,
        googleRequested = googleRequested,
        decoderConnected = decoderConnected,
        callbackCount = callbackCount,
        visiblePresentationKnown = false,
        fallback = fallback
    )

    private fun failGoogle(token: Long): Snapshot? {
        if (!isRequestCurrent(token) || (route != Route.CHECKING && route != Route.GOOGLE_DECODER_CONNECTED)) return null
        val resume = fallback
        activeRequest = null
        route = Route.ORIGINAL
        googleRequested = false
        decoderConnected = false
        fallback = null
        return resume
    }

    private fun resetSource(nextRoute: Route): Long {
        generation += 1
        activeRequest = null
        closed = false
        route = nextRoute
        googleRequested = false
        decoderConnected = false
        callbackCount = 0
        fallback = null
        return generation
    }
}
