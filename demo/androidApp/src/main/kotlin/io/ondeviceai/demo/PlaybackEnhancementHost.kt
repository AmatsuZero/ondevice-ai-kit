/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import android.content.Context
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.FallbackPolicy
import io.ondeviceai.kmp.core.FrameBuffer
import io.ondeviceai.kmp.core.FramePixelFormat
import io.ondeviceai.kmp.core.FrameSupport
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.AndroidGlesCunnyFrameSRBackend
import io.ondeviceai.kmp.realtimesr.AndroidGlesSpatialFrameSRBackend
import io.ondeviceai.kmp.realtimesr.AndroidVulkanSpatialFrameSRBackend
import io.ondeviceai.kmp.realtimesr.GlesFrameInput
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends
import io.ondeviceai.kmp.realtimesr.VulkanFrameInput
import io.ondeviceai.kmp.video.FrameSRClient
import io.ondeviceai.realtimesr.ExternalBackendProbe
import io.ondeviceai.realtimesr.ExternalFrameProcessor
import io.ondeviceai.realtimesr.ExternalFrameResult
import io.ondeviceai.realtimesr.ExternalInputLease
import io.ondeviceai.realtimesr.PlaybackMode
import io.ondeviceai.realtimesr.RealtimePlaybackSession
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

private val CATALOG_BACKEND_IDS = listOf(
    RealtimeSRBackends.SPATIAL,
    RealtimeSRBackends.CUNNY,
    RealtimeSRBackends.VULKAN,
)

/** CMP owns navigation/controls; the reused native session owns decoding, pixels and presentation. */
class PlaybackEnhancementHost(context: Context, private val chooseVideo: () -> Unit) :
    PlaybackEnhancementDemoActions, RealtimeSRDemoActions {
    private var active = false
    private var pickerEpoch = 0L
    private val session = RealtimePlaybackSession(
        context = context,
        externalProcessorFactory = { SdkFrameProcessor(context.applicationContext) },
    )
    val surfaceView = SurfaceView(context).also { view ->
        view.contentDescription = "实时超分视频画面"
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = session.surfaceCreated(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = session.surfaceChanged(holder.surface)
            override fun surfaceDestroyed(holder: SurfaceHolder) = session.surfaceDestroyed()
        })
    }
    override val playerAvailable = true
    override val controlsAvailable = true
    override val playerDescription = "默认播放原画。增强选项取决于设备能力及片源。"
    override val hasVideo get() = session.hasVideo
    override val isPlaying get() = session.isPlaybackRequested
    override var inputName: String? = null
        private set
    override val playbackStatus get() = session.statusText
    override val availableBackends: List<DemoPlaybackBackend>
        get() {
            val available = session.availableBackendIds.toSet()
            return CATALOG_BACKEND_IDS.map { id ->
                DemoPlaybackBackend(id, backendLabel(id), id in available)
            }
        }
    override val selectedBackendId: String?
        get() = session.selectedBackendId
    override val presentation: DemoPlaybackPresentation?
        get() = if (!session.isPresentationConfirmed) null
        else DemoPlaybackPresentation(session.srStatus.presentedBackendId)
    override val fallbackToOriginal: Boolean
        get() = session.srStatus.fellBackToOriginal
    val idle get() = !session.cleanupPending
    val selectionEpoch get() = pickerEpoch

    fun enter() { active = true; session.start(); session.resume() }
    fun picked(uri: Uri?, name: String?, epoch: Long) {
        if (!active || epoch != pickerEpoch || uri == null) return
        inputName = name ?: "本地视频"
        session.selectSource(uri)
    }
    override fun openPlayer() { if (active) chooseVideo() }
    override fun togglePlayback() = session.togglePlayback()
    override fun selectBackend(backendId: String?): Boolean {
        if (!active || !hasVideo || isPlaying) return false
        return when (backendId) {
            null -> session.selectMode(PlaybackMode.ORIGINAL)
            RealtimeSRBackends.SPATIAL -> {
                if (RealtimeSRBackends.SPATIAL !in session.availableBackendIds) return false
                session.selectMode(PlaybackMode.SPATIAL)
            }
            RealtimeSRBackends.CUNNY -> {
                if (RealtimeSRBackends.CUNNY !in session.availableBackendIds) return false
                session.selectMode(PlaybackMode.CUNNY)
            }
            RealtimeSRBackends.VULKAN -> {
                if (RealtimeSRBackends.VULKAN !in session.availableBackendIds) return false
                session.selectMode(PlaybackMode.VULKAN)
            }
            else -> false
        }
    }
    override fun showOriginal() { selectBackend(null) }
    override fun showEnhancedPreview() {
        availableBackends.firstOrNull { it.available }?.let { selectBackend(it.backendId) }
    }
    fun background() { if (active) { session.pause(); session.stop() } }
    fun foreground() { if (active) { session.start(); session.resume() } }
    fun leave() { active = false; pickerEpoch++; inputName = null; session.leave() }
    fun close() { active = false; pickerEpoch++; session.close() }

    private fun backendLabel(backendId: String): String = when (backendId) {
        RealtimeSRBackends.SPATIAL -> "Spatial (OpenGL ES)"
        RealtimeSRBackends.CUNNY -> "CuNNy"
        RealtimeSRBackends.VULKAN -> "Vulkan"
        else -> backendId
    }

    internal class SdkFrameProcessor(context: Context) : ExternalFrameProcessor {
        private val sdkContext = OnDeviceAIContext(context.applicationContext)
        private val client = FrameSRClient(
            backends = listOf(
                AndroidGlesSpatialFrameSRBackend(sdkContext),
                AndroidGlesCunnyFrameSRBackend(sdkContext),
                AndroidVulkanSpatialFrameSRBackend(sdkContext),
            ),
            defaultBackendId = null,
        )
        private val lock = Any()
        private val leaseLock = java.lang.Object()
        private val activeLeases = AtomicInteger(0)
        private var probed = false
        private var availableIds: Set<String> = emptySet()
        private var closed = false

        override fun probeBlocking(): ExternalBackendProbe {
            if (synchronized(lock) { closed }) return ExternalBackendProbe(emptyList(), emptySet())
            val probe = runCatching {
                runBlocking {
                    val infos = client.listBackends()
                    val probeIds = buildSet {
                        addAll(CATALOG_BACKEND_IDS)
                        for (info in infos) add(info.backendId)
                    }
                    val available = buildSet {
                        for (backendId in probeIds) {
                            if (client.isAvailable(BackendPreference.Explicit(backendId, FallbackPolicy.STRICT))) {
                                add(backendId)
                            }
                        }
                    }
                    ExternalBackendProbe(infos, available)
                }
            }.getOrElse { ExternalBackendProbe(emptyList(), emptySet()) }
            synchronized(lock) {
                if (!closed) {
                    availableIds = probe.availableBackendIds
                    probed = true
                }
            }
            return probe
        }

        override fun isProbed(): Boolean = synchronized(lock) { probed }

        override fun isBackendAvailable(backendId: String): Boolean =
            synchronized(lock) { !closed && probed && backendId in availableIds }

        override fun diagnose(frame: FrameBuffer, backendId: String): FrameSupport {
            if (!isBackendAvailable(backendId)) {
                return FrameSupport.Unsupported(UnavailableReason.UNSUPPORTED_DEVICE, "Backend $backendId unavailable")
            }
            return client.diagnose(frame, BackendPreference.Explicit(backendId))
        }

        override fun submit(
            frame: FrameBuffer,
            backendId: String,
            timeoutMs: Long,
            generation: Long,
            callback: (ExternalFrameResult) -> Unit,
        ): Boolean {
            if (!isBackendAvailable(backendId)) return false
            return client.submit(frame, BackendPreference.Explicit(backendId), timeoutMs, generation) { result ->
                callback(ExternalFrameResult(result.output, result.actualBackendId, result.fellBack))
            }
        }

        override fun createInputLease(
            width: Int,
            height: Int,
            timestampNs: Long,
            input: GlesFrameInput,
            onLeaseStateChanged: () -> Unit,
        ): ExternalInputLease = createLeaseInternal(width, height, timestampNs, input, onLeaseStateChanged)

        override fun createVulkanInputLease(
            width: Int,
            height: Int,
            timestampNs: Long,
            input: VulkanFrameInput,
            onLeaseStateChanged: () -> Unit,
        ): ExternalInputLease = createLeaseInternal(width, height, timestampNs, input, onLeaseStateChanged)

        private fun createLeaseInternal(
            width: Int,
            height: Int,
            timestampNs: Long,
            handle: Any,
            onLeaseStateChanged: () -> Unit,
        ): ExternalInputLease {
            activeLeases.incrementAndGet()
            return TrackedInputLease(width, height, timestampNs, handle, onLeaseStateChanged) {
                if (activeLeases.decrementAndGet() == 0) {
                    synchronized(leaseLock) { leaseLock.notifyAll() }
                }
            }
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
            }
            runBlocking { client.close() }
            // client.close() waits for in-flight compute, not outstanding output/consumer-fence drain.
            // Wait monotonically for all input leases (including sessionLifetimePin released on SDK worker teardown).
            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(LEASE_DRAIN_TIMEOUT_SECONDS)
            synchronized(leaseLock) {
                while (activeLeases.get() > 0) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) {
                        throw IllegalStateException("Timed out waiting for ${activeLeases.get()} SDK input lease(s) to drain")
                    }
                    val waitMs = remainingNs / 1_000_000L
                    val waitNanos = (remainingNs % 1_000_000L).toInt()
                    leaseLock.wait(waitMs, waitNanos)
                }
            }
        }

        private class TrackedInputLease(
            override val width: Int,
            override val height: Int,
            override val timestampNs: Long,
            override val nativeHandle: Any,
            private val onStateChanged: () -> Unit,
            private val onFullyReleased: () -> Unit,
        ) : ExternalInputLease {
            override val pixelFormat: FramePixelFormat = FramePixelFormat.RGBA
            override val bytes: ByteArray? = null
            private val stateLock = Any()
            private var references = 1
            private var acquireCount = 0
            private var rootReleased = false
            private var firstChildReleased = false

            override val isSessionPinned: Boolean get() = synchronized(stateLock) { acquireCount >= 2 }
            override val isPerFrameReleased: Boolean get() = synchronized(stateLock) { firstChildReleased || references == 0 }
            override val isFullyReleased: Boolean get() = synchronized(stateLock) { references == 0 }

            override fun acquire(): FrameBuffer = synchronized(stateLock) {
                check(!rootReleased && references > 0) { "Cannot acquire a released lease" }
                references += 1
                val isFirstChild = (++acquireCount == 1)
                ChildHandle(isFirstChild)
            }

            override fun release() {
                val fullyReleased = synchronized(stateLock) {
                    if (rootReleased) return
                    rootReleased = true
                    --references == 0
                }
                if (fullyReleased) {
                    onFullyReleased()
                    onStateChanged()
                }
            }

            private inner class ChildHandle(private val isFirstChild: Boolean) : FrameBuffer {
                override val width: Int get() = this@TrackedInputLease.width
                override val height: Int get() = this@TrackedInputLease.height
                override val timestampNs: Long get() = this@TrackedInputLease.timestampNs
                override val pixelFormat: FramePixelFormat get() = this@TrackedInputLease.pixelFormat
                override val nativeHandle: Any get() = this@TrackedInputLease.nativeHandle
                override val bytes: ByteArray? get() = null
                private var released = false

                override fun acquire(): FrameBuffer = synchronized(stateLock) {
                    check(!released && references > 0) { "Cannot acquire a released handle" }
                    references += 1
                    acquireCount += 1
                    ChildHandle(isFirstChild = false)
                }

                override fun release() {
                    var notifyChanged = false
                    val fullyReleased = synchronized(stateLock) {
                        if (released) return
                        released = true
                        if (isFirstChild) {
                            firstChildReleased = true
                            notifyChanged = true
                        }
                        --references == 0
                    }
                    if (fullyReleased) onFullyReleased()
                    if (fullyReleased || notifyChanged) onStateChanged()
                }
            }
        }

        private companion object {
            const val LEASE_DRAIN_TIMEOUT_SECONDS = 15L
        }
    }
}
