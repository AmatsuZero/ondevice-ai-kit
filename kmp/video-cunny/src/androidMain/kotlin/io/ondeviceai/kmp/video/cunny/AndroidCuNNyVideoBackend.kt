/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.video.cunny

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.view.Surface
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.realtimesr.GlesCuNNyShaderEngine
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.kmp.video.VideoOutputInfo
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Android 平台实现：创建基于 OpenGL ES 3.1 与离屏 EGL 的 CuNNy 2× 离线视频超分后端。 */
actual fun createCuNNyVideoBackend(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): VideoBackendProvider {
    val root = if (!outputDirPath.isNullOrBlank()) {
        File(outputDirPath)
    } else {
        File(context.applicationContext.cacheDir, "odai-video-cunny")
    }
    return AndroidCuNNyVideoBackend(context.applicationContext, root)
}

/**
 * Android 平台 CuNNy 2× 离线视频文件超分后端实现（GLES 3.1 + EGL + MediaCodec/MediaMuxer）。
 *
 * @param appContext 应用级 Android [Context]。
 * @param outputRoot 输出临时文件的根目录。
 */
class AndroidCuNNyVideoBackend(
    private val appContext: Context,
    private val outputRoot: File,
) : VideoBackendProvider {
    override val backendId: String = CuNNyVideoBackends.BACKEND_ID
    override val engineFamily: String = CuNNyVideoBackends.ENGINE_FAMILY
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER
    override val supportedScaleFactors: List<Int> = listOf(2)
    override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(
        VideoAudioPolicy.PRESERVE,
        VideoAudioPolicy.DISCARD,
    )
    override val requiresModelAssets: Boolean = false

    private val mutex = Mutex()
    @Volatile private var closed = false

    override suspend fun availability(): CapabilityBackendInfo = withContext(Dispatchers.IO) {
        when {
            closed -> CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.CLOSED,
                minimumOS = "26",
            )
            hasBrokenAvcEncoder(Build.FINGERPRINT) || !supportsGles31(appContext) -> CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.UNSUPPORTED_DEVICE,
                minimumOS = "26",
            )
            else -> CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
                minimumOS = "26",
            )
        }
    }

    override suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputLease = mutex.withLock {
        if (closed) throw OnDeviceAIError.Closed()
        if (request.scaleFactor != 2) {
            throw OnDeviceAIError.UnsupportedOption("scaleFactor", "CuNNy supports 2x only")
        }
        if (hasBrokenAvcEncoder(Build.FINGERPRINT) || !supportsGles31(appContext)) {
            throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.UNSUPPORTED_DEVICE)
        }
        val inputFile = File(request.inputPath)
        if (!inputFile.isFile) {
            throw OnDeviceAIError.InvalidInput("input file does not exist: ${request.inputPath}")
        }
        withContext(Dispatchers.Default) {
            outputRoot.mkdirs()
            val workDir = File(outputRoot, "odai-cunny-${UUID.randomUUID()}").apply { mkdirs() }
            val outFile = File(workDir, "output.mp4")
            try {
                val info = transcodeWithGlesCuNNy(inputFile, outFile, request.audioPolicy, onProgress)
                object : VideoOutputLease {
                    override val outputPath: String = outFile.path
                    override val info: VideoOutputInfo = info
                    override suspend fun release() {
                        withContext(Dispatchers.IO) {
                            workDir.deleteRecursively()
                        }
                    }
                }
            } catch (error: Throwable) {
                workDir.deleteRecursively()
                throw error
            }
        }
    }

    override suspend fun close() {
        closed = true
        mutex.withLock { }
    }

    private suspend fun transcodeWithGlesCuNNy(
        inputFile: File,
        outputFile: File,
        audioPolicy: VideoAudioPolicy,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputInfo {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.path)
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (videoTrackIndex < 0 && mime.startsWith("video/")) videoTrackIndex = i
            else if (audioTrackIndex < 0 && mime.startsWith("audio/")) audioTrackIndex = i
        }
        if (videoTrackIndex < 0) {
            extractor.release()
            throw OnDeviceAIError.InvalidInput("input has no video track")
        }

        val inputFormat = extractor.getTrackFormat(videoTrackIndex)
        val inW = inputFormat.getInteger(MediaFormat.KEY_WIDTH)
        val inH = inputFormat.getInteger(MediaFormat.KEY_HEIGHT)
        val outW = inW * 2
        val outH = inH * 2
        val fps = if (inputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            inputFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceAtLeast(1)
        } else 30
        val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
            inputFormat.getLong(MediaFormat.KEY_DURATION)
        } else 0L
        val rotation = if (inputFormat.containsKey(MediaFormat.KEY_ROTATION)) {
            inputFormat.getInteger(MediaFormat.KEY_ROTATION)
        } else 0
        val estimatedFrames = if (durationUs > 0L) ((durationUs / 1_000_000.0) * fps).toInt().coerceAtLeast(1) else null

        val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (outW * outH * 4).coerceIn(2_000_000, 20_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderSurface = encoder.createInputSurface()
        encoder.start()

        val egl = OffscreenEgl(encoderSurface)
        val cunny = GlesCuNNyShaderEngine(appContext.assets, spatialOnly = false)
        var blit: GlesQuadBlit? = null
        var decoder: MediaCodec? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        val muxer = MediaMuxer(outputFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        if (rotation in listOf(0, 90, 180, 270)) {
            muxer.setOrientationHint(rotation)
        }
        var muxerStarted = false
        var muxVideoTrack = -1
        var muxAudioTrack = -1
        var frameCount = 0
        var lastPtsUs = 0L

        try {
            egl.makeCurrent()
            cunny.prepare(inW, inH)
            val quadBlit = GlesQuadBlit(inW, inH).also { blit = it }
            val oesTex = quadBlit.oesTexture
            surfaceTexture = SurfaceTexture(oesTex).apply { setDefaultBufferSize(inW, inH) }
            val frameReady = Object()
            var frameAvailable = false
            surfaceTexture.setOnFrameAvailableListener {
                synchronized(frameReady) {
                    frameAvailable = true
                    frameReady.notifyAll()
                }
            }
            decoderSurface = Surface(surfaceTexture)

            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw OnDeviceAIError.InvalidInput("missing video MIME")
            inputFormat.setInteger(MediaFormat.KEY_ROTATION, 0)
            decoder = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, decoderSurface, null, 0)
                start()
            }
            extractor.selectTrack(videoTrackIndex)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            val ctx = currentCoroutineContext()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) encoder.signalEndOfInputStream()
                while (true) {
                    val outIndex = encoder.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioPolicy == VideoAudioPolicy.PRESERVE && audioTrackIndex >= 0) {
                                muxAudioTrack = muxer.addTrack(extractor.getTrackFormat(audioTrackIndex))
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                        outIndex >= 0 -> {
                            val encoded = encoder.getOutputBuffer(outIndex)
                            if (encoded != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                                encoded.position(encInfo.offset)
                                encoded.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxVideoTrack, encoded, encInfo)
                            }
                            encoder.releaseOutputBuffer(outIndex, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }
            }

            while (!decoderDone) {
                ctx.ensureActive()
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
                if (outIdx >= 0) {
                    val render = decInfo.size > 0
                    val ptsUs = decInfo.presentationTimeUs
                    decoder.releaseOutputBuffer(outIdx, render)
                    if (render) {
                        synchronized(frameReady) {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (!frameAvailable && System.nanoTime() < deadline) {
                                frameReady.wait(10)
                            }
                            frameAvailable = false
                        }
                        surfaceTexture.updateTexImage()
                        val rgbTex = quadBlit.copyOesToRgb()
                        val srTex = cunny.dispatch(rgbTex)
                        quadBlit.drawToScreen(srTex, outW, outH)
                        egl.setPresentationTime(ptsUs * 1000L)
                        egl.swapBuffers()
                        frameCount += 1
                        lastPtsUs = ptsUs
                        onProgress?.invoke(VideoProcessingProgress(frameCount, estimatedFrames?.coerceAtLeast(frameCount)))
                        drainEncoder(endOfStream = false)
                    }
                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderDone = true
                    }
                }
            }
            drainEncoder(endOfStream = true)

            var writtenAudio = 0
            if (muxerStarted && muxAudioTrack >= 0 && audioPolicy == VideoAudioPolicy.PRESERVE && audioTrackIndex >= 0) {
                val audioExtractor = MediaExtractor()
                try {
                    audioExtractor.setDataSource(inputFile.path)
                    audioExtractor.selectTrack(audioTrackIndex)
                    val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)
                    val audioDurationUs =
                        if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) audioFormat.getLong(MediaFormat.KEY_DURATION) else -1L
                    val buffer = ByteBuffer.allocateDirect(256 * 1024)
                    val info = MediaCodec.BufferInfo()
                    var firstAudioSampleTimeUs: Long? = null
                    var lastAudioSampleTimeUs = -1L
                    while (true) {
                        ctx.ensureActive()
                        buffer.clear()
                        val sampleSize = audioExtractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val sampleTimeUs = audioExtractor.sampleTime
                        info.offset = 0
                        info.size = sampleSize
                        info.presentationTimeUs = sampleTimeUs
                        info.flags = if (audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                        } else {
                            0
                        }
                        muxer.writeSampleData(muxAudioTrack, buffer, info)
                        if (firstAudioSampleTimeUs == null) firstAudioSampleTimeUs = sampleTimeUs
                        lastAudioSampleTimeUs = sampleTimeUs
                        audioExtractor.advance()
                    }
                    val maxAudioDurationUs = if (durationUs > 0L) durationUs else audioDurationUs
                    if (shouldWriteExplicitCuNNyAudioEndOfStream(firstAudioSampleTimeUs, lastAudioSampleTimeUs, audioDurationUs, maxAudioDurationUs)) {
                        info.set(0, 0, audioDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        muxer.writeSampleData(muxAudioTrack, buffer, info)
                    }
                    writtenAudio = 1
                } finally {
                    audioExtractor.release()
                }
            }

            if (frameCount <= 0) throw OnDeviceAIError.InvalidInput("decoded zero frames")
            val durationSec = ((if (durationUs > 0L) durationUs else lastPtsUs) / 1_000_000.0).coerceAtLeast(0.001)
            return VideoOutputInfo(outW, outH, frameCount, durationSec, writtenAudio)
        } finally {
            runCatching { decoder?.stop(); decoder?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { cunny.close() }
            runCatching { blit?.close() }
            runCatching { egl.release() }
            runCatching { encoder.stop(); encoder.release() }
            runCatching { encoderSurface.release() }
            runCatching { if (muxerStarted) muxer.stop(); muxer.release() }
            runCatching { extractor.release() }
        }
    }
}

private fun supportsGles31(context: Context): Boolean {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
    return manager.deviceConfigurationInfo.reqGlEsVersion >= 0x30001
}

// This single stock-emulator image crashes EGL Surface AVC encoding and emits all-black frames on I420.
// Fingerprint pins the exact image (API 28 only); all other devices stay unaffected.
internal fun hasBrokenAvcEncoder(fingerprint: String?): Boolean =
    fingerprint == "Android/sdk_gphone_arm64/generic_arm64:9/PSR1.210301.009.B6/9767327:userdebug/dev-keys"

internal fun shouldWriteExplicitCuNNyAudioEndOfStream(
    firstSampleTimeUs: Long?,
    lastSampleTimeUs: Long,
    audioDurationUs: Long,
    maxDurationUs: Long,
): Boolean = firstSampleTimeUs == 0L &&
    audioDurationUs in 1..maxDurationUs &&
    lastSampleTimeUs in 0 until audioDurationUs

private class OffscreenEgl(surface: Surface) {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: EGLContext
    private val eglSurface: EGLSurface

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
    }

    fun makeCurrent() {
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }
    }

    fun setPresentationTime(nanos: Long) {
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, nanos)
    }

    fun swapBuffers() {
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, eglSurface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}

private class GlesQuadBlit(private val width: Int, private val height: Int) : AutoCloseable {
    val oesTexture: Int
    private val rgbTexture: Int
    private val fbo: Int
    private val oesProgram: Int
    private val tex2dProgram: Int
    private val quadBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
        position(0)
    }

    init {
        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        oesTexture = ids[0]
        rgbTexture = ids[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbTexture)
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        fbo = fbos[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, rgbTexture, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        oesProgram = buildProgram(VERTEX_SRC, FRAG_OES_SRC)
        tex2dProgram = buildProgram(VERTEX_SRC, FRAG_2D_SRC)
    }

    fun copyOesToRgb(): Int {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, width, height)
        drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return rgbTexture
    }

    fun drawToScreen(texture: Int, outW: Int, outH: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        drawQuad(tex2dProgram, GLES20.GL_TEXTURE_2D, texture)
    }

    private fun drawQuad(program: Int, target: Int, tex: Int) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val uvLoc = GLES20.glGetAttribLocation(program, "aUv")
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    override fun close() {
        GLES20.glDeleteProgram(oesProgram)
        GLES20.glDeleteProgram(tex2dProgram)
        GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES20.glDeleteTextures(2, intArrayOf(oesTexture, rgbTexture), 0)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, v)
            GLES20.glAttachShader(it, f)
            GLES20.glLinkProgram(it)
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
        }
    }

    companion object {
        private const val VERTEX_SRC =
            "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv; void main() { vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }"
        private const val FRAG_OES_SRC =
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES uTex; varying vec2 vUv; void main() { gl_FragColor = texture2D(uTex, vUv); }"
        private const val FRAG_2D_SRC =
            "precision mediump float; uniform sampler2D uTex; varying vec2 vUv; void main() { gl_FragColor = texture2D(uTex, vUv); }"
    }
}
