package io.ondeviceai.realtimesr

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import io.ondeviceai.kmp.realtimesr.RealtimeSRRendererHost
import io.ondeviceai.kmp.realtimesr.RealtimeSRSelectionOutcome
import io.ondeviceai.kmp.realtimesr.RealtimeSRStatus
import io.ondeviceai.kmp.realtimesr.RealtimeSuperResolutionController
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

/** One native pixel session shared by the standalone player and the embedded CMP host. */
class RealtimePlaybackSession(
    private val context: Context,
    private val useDirectOutput: () -> Boolean = { false },
    private val useEarlySubmit: () -> Boolean = { false },
    private val onChanged: () -> Unit = {},
    private val onFrameOffered: (Long, Long, FrameId) -> Unit = { _, _, _ -> },
    private val onMediaPosition: (Long) -> Unit = {},
    private val onRunEnded: () -> Unit = {},
    private val onRunError: (String) -> Unit = {},
    private val onSrEvent: (FrameId, String, Map<String, Any?>) -> Unit = { _, _, _ -> },
    private val externalProcessorFactory: (() -> ExternalFrameProcessor)? = null,
) {
    fun selectSource(uri: Uri) {
        if (closed) return
        sourceUri = uri
        openState.reset()
        metadataWarning = null
        metadataRequest.incrementAndGet()
        durationUs = 0L
        mediaPositionUs = 0L
        unsupportedReason = null
        savedMediaUs = 0L
        wasPlaying = true
        isPlaying = false
        lastAcceptedOrdinal = -1L
        resetRendererForMode(currentMode)
        requestOpen()
    }

    fun selectMode(mode: PlaybackMode): Boolean {
        val effectiveMode = if (externalProcessorFactory != null) {
            when (mode) {
                PlaybackMode.ORIGINAL -> PlaybackMode.ORIGINAL
                PlaybackMode.SPATIAL -> PlaybackMode.SPATIAL
                PlaybackMode.CUNNY -> PlaybackMode.CUNNY
                PlaybackMode.VULKAN -> PlaybackMode.VULKAN
                PlaybackMode.AUTO -> return false
            }
        } else mode
        if (externalProcessorFactory != null) {
            val requiredBackendId = externalBackendIdForMode(effectiveMode)
            if (requiredBackendId != null &&
                (!externalProbeComplete || requiredBackendId !in externalAvailableIds)
            ) return false
        }
        val sameMode = currentMode == effectiveMode
        val keepPreview = !isPlaying
        keepPreviewOnModeChange = keepPreview
        val accepted: Boolean
        var resetScheduled = false
        try {
            if (mode == PlaybackMode.ORIGINAL) {
                val previousMode = currentMode
                val outcome = synchronized(controllerLock) {
                    pendingMode = PlaybackMode.ORIGINAL
                    applyResetInSelect = false
                    try {
                        controller.disable().also {
                            if (it is RealtimeSRSelectionOutcome.Disabled) {
                                currentMode = PlaybackMode.ORIGINAL
                                resetScheduled = applyResetInSelect
                            }
                        }
                    } finally {
                        pendingMode = null
                        applyResetInSelect = false
                    }
                }
                accepted = outcome is RealtimeSRSelectionOutcome.Disabled
                if (accepted && !resetScheduled && ((previousMode != effectiveMode) || (sameMode && keepPreview))) {
                    resetRendererForMode(PlaybackMode.ORIGINAL)
                }
            } else {
                val preference = when (effectiveMode) {
                    PlaybackMode.AUTO -> BackendPreference.Explicit(RealtimeSRBackends.CUNNY)
                    PlaybackMode.CUNNY -> BackendPreference.Explicit(RealtimeSRBackends.CUNNY)
                    PlaybackMode.SPATIAL -> BackendPreference.Explicit(RealtimeSRBackends.SPATIAL)
                    PlaybackMode.VULKAN -> BackendPreference.Explicit(RealtimeSRBackends.VULKAN)
                    PlaybackMode.ORIGINAL -> error("unreachable")
                }
                val previousMode = currentMode
                val outcome = synchronized(controllerLock) {
                    pendingMode = effectiveMode
                    applyResetInSelect = false
                    try {
                        controller.select(preference).also {
                            if (it is RealtimeSRSelectionOutcome.Applied) {
                                currentMode = effectiveMode
                                resetScheduled = applyResetInSelect
                            }
                        }
                    } finally {
                        pendingMode = null
                        applyResetInSelect = false
                    }
                }
                accepted = outcome is RealtimeSRSelectionOutcome.Applied
                if (accepted && !resetScheduled && (previousMode != effectiveMode || (sameMode && keepPreview))) {
                    resetRendererForMode(effectiveMode)
                }
            }
        } finally {
            keepPreviewOnModeChange = false
        }
        refreshStatus()
        return accepted
    }

    private val autoCadence = AutoCadence()
    @Volatile private var autoCoolingDown = false
    @Volatile private var currentMode: PlaybackMode = PlaybackMode.ORIGINAL
    private val main = Handler(android.os.Looper.getMainLooper())
    private lateinit var worker: Handler
    private lateinit var workerThread: HandlerThread
    private lateinit var controller: RealtimeSuperResolutionController
    @Volatile private var sourceUri: Uri? = null
    @Volatile private var outputSurface: Surface? = null
    @Volatile private var codecPlayer: CodecPlayer? = null
    @Volatile private var renderer: SrRenderer? = null
    @Volatile private var started = false
    @Volatile private var codecEpoch = 0L
    @Volatile private var activeGeneration = 0L
    @Volatile private var activeControllerGeneration = 0L
    @Volatile private var hasConfirmedPresentation = false
    private var controllerOrdinalOffset = 0L
    private var lastReportedControllerOrdinal = -1L
    private var pendingMode: PlaybackMode? = null
    private var applyResetInSelect = false
    private val controllerLock = Any()
    @Volatile var mediaPositionUs = 0L
    @Volatile private var savedMediaUs = 0L
    @Volatile var durationUs = 0L
    @Volatile var isPlaying = false
    @Volatile private var wasPlaying = false
    @Volatile private var inputEligibility = InputEligibility.evaluate(0, 0, 0, 0, 0)
    @Volatile private var keepPreviewOnModeChange = false
    @Volatile private var pausedPreviewPtsUs: Long? = null
    private val openState = PlaybackOpenState()
    private val metadataRequest = AtomicLong()
    private val pendingCloses = AtomicInteger()
    private var closed = false
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var lastAcceptedOrdinal = -1L
    private val frameLock = Any()
    private val rendererLock = Any()
    private val presentationLock = Any()
    @Volatile private var activityResumed = false
    @Volatile private var enhancementAvailable = true
    @Volatile private var externalProbeComplete = externalProcessorFactory == null
    @Volatile private var externalRegisteredBackends: List<CapabilityBackendInfo> = emptyList()
    @Volatile private var externalAvailableIds: Set<String> = emptySet()
    private val swapLock = Any()
    private data class Swap(
        val eglFrameId: String,
        val backendId: String?,
        val enhancement: Boolean,
        val controllerGeneration: Long,
        val controllerOrdinal: Long,
        val submittedNs: Long
    )
    private val swaps = LinkedHashMap<FrameId, Swap>()
    private var unsupportedReason: String? = null
    private var metadataWarning: String? = null

    init {
        workerThread = HandlerThread("player-host").also { it.start() }
        worker = Handler(workerThread.looper)
        val rendererHost = object : RealtimeSRRendererHost {
            override fun registeredBackends(): List<CapabilityBackendInfo> {
                if (externalProcessorFactory != null) {
                    if (!externalProbeComplete) return emptyList()
                    val allow = !useDirectOutput() && enhancementAvailable
                    return externalRegisteredBackends.map { info ->
                        if (allow && info.backendId in externalAvailableIds) info else info.copy(
                            status = CapabilityStatus.UNAVAILABLE,
                            unavailableReason = info.unavailableReason ?: UnavailableReason.UNSUPPORTED_DEVICE,
                        )
                    }
                }
                val available = !useDirectOutput() && enhancementAvailable
                val status = if (available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE
                val reason = if (available) null else UnavailableReason.UNSUPPORTED_DEVICE
                return listOf(
                    CapabilityBackendInfo(
                        backendId = RealtimeSRBackends.CUNNY,
                        engineFamily = RealtimeSRBackends.FAMILY_CUNNY,
                        kind = CapabilityProviderKind.SHADER,
                        status = status,
                        unavailableReason = reason,
                        minimumOS = "26",
                        offline = true,
                    ),
                    CapabilityBackendInfo(
                        backendId = RealtimeSRBackends.SPATIAL,
                        engineFamily = RealtimeSRBackends.FAMILY_SPATIAL,
                        kind = CapabilityProviderKind.SHADER,
                        status = status,
                        unavailableReason = reason,
                        minimumOS = "26",
                        offline = true,
                    ),
                )
            }

            override fun applyBackend(backendId: String?, generation: Long): Boolean {
                val mode = when (backendId) {
                    RealtimeSRBackends.SPATIAL -> PlaybackMode.SPATIAL
                    RealtimeSRBackends.VULKAN -> PlaybackMode.VULKAN
                    RealtimeSRBackends.CUNNY -> if (externalProcessorFactory != null) {
                        PlaybackMode.CUNNY
                    } else if ((pendingMode ?: currentMode) == PlaybackMode.AUTO) {
                        PlaybackMode.AUTO
                    } else {
                        PlaybackMode.CUNNY
                    }
                    null -> PlaybackMode.ORIGINAL
                    else -> return false
                }
                applyResetInSelect = true
                scheduleRendererReset(mode, generation, notifyStatus = false)
                return true
            }
        }
        controller = RealtimeSuperResolutionController(rendererHost)
        if (externalProcessorFactory != null) {
            worker.post { probeExternalBackends() }
        }
        refreshStatus()
    }

    private fun probeExternalBackends() {
        val factory = externalProcessorFactory ?: return
        val probe = runCatching {
            factory().use { it.probeBlocking() }
        }.getOrElse { ExternalBackendProbe(emptyList(), emptySet()) }
        if (closed) return
        externalRegisteredBackends = probe.registeredBackends
        externalAvailableIds = probe.availableBackendIds
        externalProbeComplete = true
        main.post { refreshStatus() }
    }

    private fun resetRendererForMode(mode: PlaybackMode) {
        val controllerGen = synchronized(controllerLock) { controller.status().generation }
        scheduleRendererReset(mode, controllerGen, notifyStatus = true)
    }

    private fun scheduleRendererReset(mode: PlaybackMode, controllerGeneration: Long, notifyStatus: Boolean = true) {
        val keepPreview = keepPreviewOnModeChange
        if (!keepPreview) pausedPreviewPtsUs = null
        val nextSessionGeneration = synchronized(controllerLock) {
            if (controllerGeneration != activeControllerGeneration) {
                controllerOrdinalOffset = 0L
                lastReportedControllerOrdinal = -1L
            } else {
                controllerOrdinalOffset = maxOf(controllerOrdinalOffset, lastReportedControllerOrdinal + 1L)
            }
            activeControllerGeneration = controllerGeneration
            hasConfirmedPresentation = false
            activeGeneration += 1L
            activeGeneration
        }
        autoCadence.reset(nextSessionGeneration)
        synchronized(swapLock) { swaps.clear() }
        worker.post {
            synchronized(rendererLock) {
                val current = renderer
                current?.reset(nextSessionGeneration, keepPreview)
                if (keepPreview && current != null) {
                    val enhance = mode != PlaybackMode.ORIGINAL && inputEligibility.eligible
                    current.redrawPaused(
                        nextSessionGeneration,
                        enhance,
                        spatial = mode == PlaybackMode.SPATIAL && enhance,
                    )
                }
            }
        }
        if (notifyStatus) refreshStatus()
    }

    fun start() {
        if (closed || started) return
        started = true
        if (outputSurface?.isValid == true && sourceUri != null) requestOpen()
    }

    fun resume() {
        synchronized(presentationLock) {
            activityResumed = true
            val surface = outputSurface
            if (surface?.isValid == true) renderer?.enablePresentation(surface)
        }
    }

    fun pause() {
        synchronized(presentationLock) {
            activityResumed = false
            renderer?.disarmPresentation()
        }
    }

    fun stop() {
        if (!started) return
        started = false
        savedMediaUs = mediaPositionUs
        synchronized(presentationLock) {
            activityResumed = false
            renderer?.disarmPresentation()
        }
        closeSession()
    }

    fun close() {
        if (closed) return
        closed = true
        leave()
        workerThread.quitSafely()
    }

    fun surfaceCreated(surface: Surface) {
        synchronized(presentationLock) { outputSurface = surface }
        if (started && sourceUri != null) requestOpen()
    }

    fun surfaceChanged(surface: Surface) {
        outputSurface = surface
    }

    fun surfaceDestroyed() {
        val current = synchronized(presentationLock) {
            outputSurface = null
            renderer?.also { it.disarmPresentation() }
        }
        current?.drainPresentation()
        savedMediaUs = mediaPositionUs
        closeSession()
    }

    private fun requestOpen(directFallbackReason: String? = null) {
        pausedPreviewPtsUs = null
        refreshStatus()
        val uri = sourceUri ?: return
        val surface = outputSurface?.takeIf { it.isValid } ?: return
        resetRendererForMode(currentMode)
        val request = openState.begin()
        val token = ++codecEpoch
        worker.post {
            closeCodec()
            releaseRenderer()
            if (!openState.current(request) || !started || sourceUri != uri || outputSurface !== surface) return@post
            var player: CodecPlayer? = null
            try {
                val listener = codecListener(token, request)
                player = CodecPlayer(context.applicationContext, listener)
                codecPlayer = player
                val wantsRenderer = !useDirectOutput() && directFallbackReason == null
                var target: Surface = surface
                if (wantsRenderer) {
                    try {
                        val initiallyPresentable = synchronized(presentationLock) {
                            activityResumed && outputSurface === surface && surface.isValid
                        }
                        val ext = externalProcessorFactory?.invoke()
                        val created = try {
                            SrRenderer(
                                context.assets,
                                surface,
                                { id, stage, fields -> rendererEvent(id, stage, fields) },
                                initiallyPresentable,
                                earlySubmitReady = useEarlySubmit(),
                                externalProcessor = ext,
                            )
                        } catch (t: Throwable) {
                            runCatching { ext?.close() }
                            throw t
                        }
                        synchronized(rendererLock) { renderer = created }
                        synchronized(presentationLock) {
                            if (activityResumed && outputSurface === surface && surface.isValid) {
                                created.enablePresentation(surface)
                            } else {
                                created.disarmPresentation()
                            }
                        }
                        configuredWidth = 0
                        configuredHeight = 0
                        created.reset(activeGeneration)
                        player.textureOutput = true
                        target = created.decoderSurface
                        unsupportedReason = null
                        enhancementAvailable = true
                    } catch (e: Exception) {
                        player.textureOutput = false
                        unsupportedReason = "GLES unavailable; using direct Surface: ${e.message ?: e.javaClass.simpleName}"
                        enhancementAvailable = false
                        releaseRenderer()
                    }
                } else {
                    player.textureOutput = false
                    unsupportedReason = directFallbackReason ?:
                        "Direct Surface output; enhancement is unavailable"
                    enhancementAvailable = false
                }
                player.open(uri, target)
                if (!openState.current(request) || token != codecEpoch || !started ||
                    sourceUri != uri || outputSurface !== surface) {
                    closeCodec()
                    releaseRenderer()
                    return@post
                }
                if (savedMediaUs > 0L) player.seekTo(savedMediaUs)
                if (wasPlaying) player.play() else player.pause()
            } catch (e: Exception) {
                if (codecPlayer === player) closeCodec()
                main.post {
                    if (token == codecEpoch && openState.failed(request, e.message ?: e.javaClass.simpleName)) {
                        isPlaying = false
                        wasPlaying = false
                        refreshStatus()
                        onRunError(e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }
        updateMetadata(uri)
    }

    private fun closeSession() {
        pausedPreviewPtsUs = null
        isPlaying = false
        refreshStatus()
        resetRendererForMode(currentMode)
        openState.begin()
        ++codecEpoch
        pendingCloses.incrementAndGet()
        worker.post {
            try { closeCodec(); releaseRenderer() }
            finally { pendingCloses.decrementAndGet(); main.post { onChanged() } }
        }
    }

    private fun closeCodec() {
        val old = codecPlayer
        codecPlayer = null
        old?.close()
    }

    private fun releaseRenderer() {
        val old = synchronized(rendererLock) {
            val current = renderer
            renderer = null
            configuredWidth = 0
            configuredHeight = 0
            current
        }
        old?.close()
        synchronized(swapLock) { swaps.clear() }
    }

    private fun codecListener(token: Long, request: Long) = object : CodecPlayer.Listener {
        private var opened = false
        override fun format(width: Int, height: Int, frameRate: Int, colorStandard: Int, colorRange: Int, rotation: Int, colorTransfer: Int) {
            if (token != codecEpoch) return
            val eligibility = InputEligibility.evaluate(width, height, frameRate, colorStandard, colorTransfer)
            inputEligibility = eligibility
            val current = renderer
            if (current != null) unsupportedReason = eligibility.reason
            if (current != null && width > 0 && height > 0 && (width != configuredWidth || height != configuredHeight)) {
                synchronized(rendererLock) {
                    if (renderer === current && (width != configuredWidth || height != configuredHeight)) {
                        current.configure(width, height)
                        configuredWidth = width
                        configuredHeight = height
                    }
                }
            }
            opened = true
            main.post {
                if (token == codecEpoch && started && openState.opened(request, direct = current == null)) {
                    isPlaying = wasPlaying
                    refreshStatus()
                }
            }
        }

        override fun beforeFrame(ptsUs: Long, targetNs: Long): Boolean {
            if (token != codecEpoch) return false
            val generation = activeGeneration
            synchronized(frameLock) {
                val nominal = (ptsUs.coerceAtLeast(0L) / 1_000_000L) * 30L +
                    ((ptsUs.coerceAtLeast(0L) % 1_000_000L) * 30L + 500_000L) / 1_000_000L
                val ordinal = maxOf(nominal, lastAcceptedOrdinal + 1L).coerceAtMost(Int.MAX_VALUE.toLong())
                val id = FrameId(generation, 0, ordinal.toInt())
                val current = renderer
                val mode = currentMode
                val externalBackendId = externalBackendIdForMode(mode)
                val externalReady = externalProcessorFactory == null ||
                    (externalProbeComplete && externalBackendId != null && externalBackendId in externalAvailableIds)
                val requestedEnhancement = mode != PlaybackMode.ORIGINAL && inputEligibility.eligible && externalReady
                val autoAllowed = mode != PlaybackMode.AUTO ||
                    autoCadence.shouldTry(generation, System.nanoTime())
                updateAutoCooldown(generation, !autoAllowed)
                val enhancement = requestedEnhancement && autoAllowed
                val accepted = if (current == null) true else synchronized(rendererLock) {
                    renderer === current && current.offer(
                        id,
                        ptsUs,
                        targetNs,
                        enhancement,
                        spatial = mode == PlaybackMode.SPATIAL && enhancement,
                        vulkan = mode == PlaybackMode.VULKAN && enhancement,
                    )
                }
                if (!accepted) return false
                lastAcceptedOrdinal = ordinal
                main.post { if (token == codecEpoch && generation == activeGeneration) onFrameOffered(ptsUs, targetNs, id) }
                return true
            }
        }

        override fun tick(mediaUs: Long) {
            if (token != codecEpoch) return
            mediaPositionUs = mediaUs
            savedMediaUs = mediaUs
            val generation = activeGeneration
            main.post {
                if (token != codecEpoch || generation != activeGeneration) return@post
                onMediaPosition(mediaUs)
                onChanged()
            }
        }

        override fun ended() {
            if (token == codecEpoch) main.post { if (token == codecEpoch) { wasPlaying = false; isPlaying = false; refreshStatus(); onRunEnded() } }
        }

        override fun error(message: String) {
            if (token == codecEpoch) main.post {
                if (token != codecEpoch || !openState.current(request)) return@post
                // CodecPlayer.open reports configuration failure asynchronously.
                if (!opened && renderer != null) {
                    requestOpen("GLES output unavailable; using direct Surface: $message")
                } else if (openState.failed(request, message)) {
                    wasPlaying = false; isPlaying = false; refreshStatus(); onRunError(message)
                }
            }
        }
    }

    private fun rendererEvent(id: FrameId, stage: String, fields: Map<String, Any?>) {
        if (id.generation != activeGeneration) return
        val normalized = stage.lowercase(Locale.ROOT)
        if (normalized == "swap" && fields["pausedPreview"] != true && currentMode == PlaybackMode.AUTO) {
            val reason = fields["reason"] as? String
            val nowNs = System.nanoTime()
            autoCadence.record(
                id.generation,
                fields["enhancementRequested"] as? Boolean ?: false,
                parseBackendLabel(fields["submittedBackend"]),
                reason,
                nowNs,
                late = reason?.contains("late", ignoreCase = true) == true
            )
            updateAutoCooldown(id.generation, !autoCadence.shouldTry(id.generation, nowNs))
        }
        if (normalized == "swap" && fields["reason"] != "swap_failed" && fields["pausedPreview"] == true) {
            val ptsUs = (fields["ptsUs"] as? Number)?.toLong()
            if (ptsUs != null) {
                pausedPreviewPtsUs = ptsUs
                main.post {
                    if (id.generation == activeGeneration && pausedPreviewPtsUs == ptsUs) refreshStatus()
                }
            }
        }
        if (normalized.contains("swap")) {
            val eglId = fields["eglFrameId"]?.toString()
            val rawBackend = fields["submittedBackend"] ?: fields["backend"]
            val backendId = parseBackendId(rawBackend)
            val backendKnown = parseBackendLabel(rawBackend) != null
            if (eglId != null && backendKnown && fields["reason"] != "swap_failed") {
                val (controllerGeneration, controllerOrdinal) = synchronized(controllerLock) {
                    if (id.generation != activeGeneration) return
                    activeControllerGeneration to (controllerOrdinalOffset + id.sourceOrdinal.toLong())
                }
                synchronized(swapLock) {
                    val nowNs = System.nanoTime()
                    pruneSwaps(nowNs)
                    swaps.remove(id)
                    while (swaps.size >= MAX_PENDING_SWAPS) {
                        val iterator = swaps.entries.iterator()
                        if (!iterator.hasNext()) break
                        iterator.next()
                        iterator.remove()
                    }
                    swaps[id] = Swap(
                        eglId,
                        backendId,
                        fields["enhancementRequested"] as? Boolean ?: (
                            backendId == RealtimeSRBackends.CUNNY ||
                                backendId == RealtimeSRBackends.SPATIAL ||
                                backendId == RealtimeSRBackends.VULKAN
                        ),
                        controllerGeneration,
                        controllerOrdinal,
                        nowNs
                    )
                }
            }
        } else if (normalized.contains("display")) {
            val displayNs = (fields["displayNs"] as? Number)?.toLong() ?: 0L
            val eglId = fields["eglFrameId"]?.toString()
            if (displayNs > 0L && eglId != null) {
                val matchedSwap = synchronized(swapLock) {
                    pruneSwaps(System.nanoTime())
                    val entry = swaps.entries.firstOrNull { it.value.eglFrameId == eglId }
                    if (entry == null) null else {
                        swaps.remove(entry.key)
                        entry.key to entry.value
                    }
                }
                val accepted = matchedSwap != null && matchedSwap.first == id && synchronized(controllerLock) {
                    id.generation == activeGeneration &&
                        controller.reportPresented(
                            matchedSwap.second.controllerGeneration,
                            matchedSwap.second.controllerOrdinal,
                            matchedSwap.second.backendId,
                            matchedSwap.second.enhancement,
                        ).also { updated ->
                            if (updated) {
                                lastReportedControllerOrdinal = maxOf(
                                    lastReportedControllerOrdinal,
                                    matchedSwap.second.controllerOrdinal,
                                )
                                hasConfirmedPresentation = true
                            }
                        }
                }
                if (accepted && matchedSwap != null) {
                    srRendererUsed = matchedSwap.second.backendId == RealtimeSRBackends.CUNNY ||
                        matchedSwap.second.backendId == RealtimeSRBackends.SPATIAL ||
                        matchedSwap.second.backendId == RealtimeSRBackends.VULKAN
                    main.post {
                        if (matchedSwap.first == id && id.generation == activeGeneration) refreshStatus()
                    }
                }
            }
        }
        main.post { if (id.generation == activeGeneration) onSrEvent(id, stage, fields) }
    }

    private fun updateAutoCooldown(generation: Long, coolingDown: Boolean) {
        if (generation != activeGeneration || currentMode != PlaybackMode.AUTO || autoCoolingDown == coolingDown) return
        autoCoolingDown = coolingDown
        main.post {
            if (generation == activeGeneration && currentMode == PlaybackMode.AUTO) refreshStatus()
        }
    }

    private fun pruneSwaps(nowNs: Long) {
        val iterator = swaps.entries.iterator()
        while (iterator.hasNext()) {
            if (nowNs - iterator.next().value.submittedNs > SWAP_STALE_NS) iterator.remove()
        }
    }

    private fun parseBackendLabel(value: Any?): String? = when (val raw = value?.toString()?.uppercase(Locale.ROOT)) {
        "ORIGINAL", "CUNNY", "SPATIAL", "VULKAN", "SYSTEM", "LITERT" -> raw
        else -> when (value?.toString()) {
            RealtimeSRBackends.CUNNY -> "CUNNY"
            RealtimeSRBackends.SPATIAL -> "SPATIAL"
            RealtimeSRBackends.VULKAN -> "VULKAN"
            RealtimeSRBackends.SYSTEM -> "SYSTEM"
            RealtimeSRBackends.LITERT -> "LITERT"
            else -> null
        }
    }

    private fun parseBackendId(value: Any?): String? = when (parseBackendLabel(value)) {
        "CUNNY" -> RealtimeSRBackends.CUNNY
        "SPATIAL" -> RealtimeSRBackends.SPATIAL
        "VULKAN" -> RealtimeSRBackends.VULKAN
        "SYSTEM" -> RealtimeSRBackends.SYSTEM
        "LITERT" -> RealtimeSRBackends.LITERT
        else -> null
    }

    var statusText: String = "尚未选择视频"
        private set
    val hasVideo: Boolean get() = sourceUri != null
    /** Playback intent remains active while the decoder or surface is getting ready. */
    val isPlaybackRequested: Boolean get() = hasVideo && wasPlaying

    private fun externalBackendIdForMode(mode: PlaybackMode): String? = when (mode) {
        PlaybackMode.SPATIAL -> RealtimeSRBackends.SPATIAL
        PlaybackMode.CUNNY -> RealtimeSRBackends.CUNNY
        PlaybackMode.VULKAN -> RealtimeSRBackends.VULKAN
        PlaybackMode.ORIGINAL, PlaybackMode.AUTO -> null
    }

    val supportedModes: List<PlaybackMode>
        get() = buildList {
            add(PlaybackMode.ORIGINAL)
            if (externalProcessorFactory != null) {
                if (externalProbeComplete && !useDirectOutput() && enhancementAvailable) {
                    if (RealtimeSRBackends.SPATIAL in externalAvailableIds) add(PlaybackMode.SPATIAL)
                    if (RealtimeSRBackends.CUNNY in externalAvailableIds) add(PlaybackMode.CUNNY)
                    if (RealtimeSRBackends.VULKAN in externalAvailableIds) add(PlaybackMode.VULKAN)
                }
            } else if (!useDirectOutput() && enhancementAvailable) {
                add(PlaybackMode.AUTO)
                add(PlaybackMode.CUNNY)
                add(PlaybackMode.SPATIAL)
            }
        }
    val availableBackendIds: List<String>
        get() = if (externalProcessorFactory != null) {
            if (externalProbeComplete && !useDirectOutput() && enhancementAvailable) {
                externalRegisteredBackends.map { it.backendId }.filter { it in externalAvailableIds }
            } else emptyList()
        } else if (!useDirectOutput() && enhancementAvailable) {
            listOf(RealtimeSRBackends.CUNNY, RealtimeSRBackends.SPATIAL)
        } else emptyList()
    val selectedBackendId: String?
        get() = when (currentMode) {
            PlaybackMode.ORIGINAL -> null
            PlaybackMode.SPATIAL -> RealtimeSRBackends.SPATIAL
            PlaybackMode.CUNNY -> RealtimeSRBackends.CUNNY
            PlaybackMode.VULKAN -> RealtimeSRBackends.VULKAN
            PlaybackMode.AUTO ->
                if (externalProcessorFactory != null) null else RealtimeSRBackends.CUNNY
        }
    val selectedMode: PlaybackMode get() = currentMode
    val isPresentationConfirmed: Boolean get() = hasConfirmedPresentation
    val srStatus: RealtimeSRStatus
        get() = synchronized(controllerLock) {
            val raw = controller.status()
            val normalized = if (hasConfirmedPresentation) raw else raw.copy(
                presentedBackendId = null,
                fellBackToOriginal = false,
            )
            openState.status(selectedMode, normalized)
        }
    var srRendererUsed = false
        private set
    val cleanupPending: Boolean get() = pendingCloses.get() != 0

    fun togglePlayback() {
        if (!hasVideo) return
        val shouldPlay = if (externalProcessorFactory == null) !isPlaying else !isPlaybackRequested
        if (shouldPlay) pausedPreviewPtsUs = null
        isPlaying = shouldPlay
        wasPlaying = shouldPlay
        if (shouldPlay && durationUs > 0L && mediaPositionUs >= durationUs - 100_000L) {
            savedMediaUs = 0L
            mediaPositionUs = 0L
            requestOpen()
            return
        }
        worker.post {
            if (shouldPlay) { renderer?.setPreviewPaused(false); codecPlayer?.play() }
            else { codecPlayer?.pause(); renderer?.setPreviewPaused(true) }
        }
        refreshStatus()
    }

    fun seekTo(targetUs: Long) {
        savedMediaUs = targetUs.coerceAtLeast(0L)
        resetRendererForMode(currentMode)
        requestOpen()
    }

    fun leave() {
        started = false
        activityResumed = false
        wasPlaying = false
        isPlaying = false
        sourceUri = null
        openState.reset()
        metadataWarning = null
        metadataRequest.incrementAndGet()
        savedMediaUs = 0L
        mediaPositionUs = 0L
        durationUs = 0L
        renderer?.disarmPresentation()
        synchronized(controllerLock) {
            controller.disable()
            currentMode = PlaybackMode.ORIGINAL
            hasConfirmedPresentation = false
        }
        resetRendererForMode(PlaybackMode.ORIGINAL)
        closeSession()
    }

    private fun refreshStatus() {
        if (!::controller.isInitialized) return
        statusText = if (sourceUri == null) "尚未选择视频" else
            (openState.error ?: if (isPlaying) "播放中" else "已暂停") +
            (unsupportedReason?.let { " · $it" } ?: "") +
            (metadataWarning?.let { " · $it" } ?: "") +
            (if (currentMode == PlaybackMode.AUTO && autoCoolingDown) " · 自动模式暂时使用原画" else "") +
            (pausedPreviewPtsUs?.let { " · 暂停预览 ${formatTime(it)}" } ?: "")
        onChanged()
    }

    private fun updateMetadata(uri: Uri) {
        val request = metadataRequest.incrementAndGet()
        worker.post {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.times(1000L) ?: 0L
                main.post {
                    if (request == metadataRequest.get() && sourceUri == uri) {
                        durationUs = duration
                        metadataWarning = null
                        refreshStatus()
                    }
                }
            } catch (e: Exception) {
                main.post {
                    if (request == metadataRequest.get() && sourceUri == uri) {
                        metadataWarning = "读取视频时长失败：${e.message ?: e.javaClass.simpleName}"
                        refreshStatus()
                        onRunError(metadataWarning!!)
                    }
                }
            } finally {
                retriever.release()
            }
        }
    }

    private fun formatTime(us: Long): String {
        val seconds = us.coerceAtLeast(0L) / 1_000_000L
        return "%02d:%02d".format(Locale.ROOT, seconds / 60L, seconds % 60L)
    }

    companion object {
        private const val MAX_PENDING_SWAPS = 64
        private const val SWAP_STALE_NS = 2_000_000_000L
    }
}
