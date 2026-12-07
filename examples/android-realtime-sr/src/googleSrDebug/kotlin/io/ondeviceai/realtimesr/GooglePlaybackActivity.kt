package io.ondeviceai.realtimesr

import android.app.Activity
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Status
import com.google.android.gms.media.effect.enhancement.Enhancement
import com.google.android.gms.media.effect.enhancement.EnhancementCallback
import com.google.android.gms.media.effect.enhancement.EnhancementMode
import com.google.android.gms.media.effect.enhancement.EnhancementOptions
import com.google.android.gms.media.effect.enhancement.EnhancementSession
import com.google.android.gms.media.effect.enhancement.EnhancementSessionCallback
import com.google.android.gms.media.effect.enhancement.EnhancementStatusCode
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Debug-only playback experiment for the Google Play services media-enhancement Surface API.
 *
 * The ordinary decoder starts first. Google is only tried after an explicit button press and
 * only for a 960x540 AVC/AAC BT.709 SDR document. A configured session or callback is not
 * treated as proof of visible enhanced presentation.
 */
class GooglePlaybackActivity : Activity(), TextureView.SurfaceTextureListener {
    private enum class ActivePlayer { NONE, ORIGINAL, GOOGLE }

    private data class Eligibility(val allowed: Boolean, val detail: String)

    private val state = GooglePlaybackState()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inspectionWorker: ExecutorService = Executors.newSingleThreadExecutor()
    private val releaseWorker: ExecutorService = Executors.newSingleThreadExecutor()
    private val handoff = CodecReleaseHandoff()
    private lateinit var status: TextView
    private lateinit var playButton: Button
    private lateinit var googleButton: Button
    private lateinit var prewarmButton: Button
    private lateinit var previewStage: FrameLayout
    private lateinit var originalTextureView: TextureView
    private var googleTextureView: TextureView? = null
    private var prewarmController: GooglePrewarmController? = null
    private var source: Uri? = null
    private var surface: Surface? = null
    private val retiredOutputs = mutableListOf<Pair<Surface?, SurfaceTexture>>()
    private var eligibility: Eligibility? = null
    private var player: CodecPlayer? = null
    private var activePlayer = ActivePlayer.NONE
    private var playerEpoch = 0L
    private var positionUs = 0L
    private var wantsPlay = true
    private var session: EnhancementSession? = null
    private val releasedSessions = Collections.newSetFromMap(IdentityHashMap<EnhancementSession, Boolean>())
    private var googleTimeout: Runnable? = null
    private var closing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        renderStatus("选择本地视频后先播放原画。")
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        root.addView(TextView(this).apply {
            text = "Google 视频增强实验（仅调试包）"
            textSize = 20f
            setPadding(24, 18, 24, 8)
        })
        val previewHeight = resources.displayMetrics.widthPixels * 9 / 16
        val previewBandHeight = previewHeight / 3
        previewStage = FrameLayout(this)
        originalTextureView = TextureView(this).apply {
            contentDescription = "视频预览"
            surfaceTextureListener = this@GooglePlaybackActivity
        }
        previewStage.addView(
            originalTextureView,
            FrameLayout.LayoutParams(-1, previewHeight)
        )
        root.addView(
            previewStage,
            LinearLayout.LayoutParams(-1, previewHeight + previewBandHeight)
        )
        prewarmController = GooglePrewarmController(
            this,
            onTargetCreated = { view ->
                googleTextureView = view
                val previewScale = previewBandHeight.toFloat() / previewHeight
                view.pivotX = 0f
                view.pivotY = 0f
                view.scaleX = previewScale
                view.scaleY = previewScale
                view.translationY = previewHeight.toFloat()
                previewStage.addView(
                    view,
                    FrameLayout.LayoutParams(-1, previewHeight)
                )
            },
            onTargetRetired = { view ->
                (view.parent as? ViewGroup)?.removeView(view)
                if (googleTextureView === view) googleTextureView = null
            },
            onVisibility = { visible ->
                if (!closing) placePrewarmTexture(visible, previewHeight, previewBandHeight)
            },
            onState = { detail ->
                if (!closing) renderStatus(detail)
            }
        )
        status = TextView(this).apply { setPadding(24, 12, 24, 12) }
        root.addView(status)
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        Button(this).also { button ->
            button.text = "选择视频"
            button.setOnClickListener { pickDocument() }
            controls.addView(button)
        }
        playButton = Button(this).also { button ->
            button.text = "暂停"
            button.setOnClickListener { togglePlayback() }
            controls.addView(button)
        }
        root.addView(controls)
        val routes = LinearLayout(this).apply { gravity = Gravity.CENTER }
        googleButton = Button(this).also { button ->
            button.text = "尝试 Google"
            button.isEnabled = false
            button.setOnClickListener { attemptGoogle() }
            routes.addView(button)
        }
        prewarmButton = Button(this).also { button ->
            button.text = "预热切入"
            button.isEnabled = false
            button.setOnClickListener { attemptPrewarm() }
            routes.addView(button)
        }
        Button(this).also { button ->
            button.text = "原画"
            button.setOnClickListener { returnToOriginal("已选择原画") }
            routes.addView(button)
        }
        root.addView(routes)
        setContentView(root)
    }

    private fun pickDocument() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }, PICK_VIDEO)
    }

    @Deprecated("Deprecated by Android; this isolated debug Activity intentionally avoids a new dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_VIDEO || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Providers are allowed to omit persistable permission; playback can still use this grant.
        }
        cancelPrewarm()
        source = uri
        eligibility = null
        googleButton.isEnabled = false
        positionUs = 0L
        wantsPlay = true
        clearGoogleTimeout()
        val sourceToken = state.sourceOrSurfaceChanged()
        reopenOriginal(sourceToken, "原画已请求；正在打开解码器")
        inspectEligibility(uri, sourceToken)
    }

    private fun inspectEligibility(uri: Uri, token: Long) {
        inspectionWorker.execute {
            val result = try {
                inspect(uri)
            } catch (error: Exception) {
                Eligibility(false, "无法读取媒体信息：${error.message ?: "未知错误"}")
            }
            runOnUiThread {
                if (!state.isSourceCurrent(token) || source != uri || isFinishing) return@runOnUiThread
                eligibility = result
                renderStatus(result.detail)
            }
        }
    }

    private fun inspect(uri: Uri): Eligibility {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(this, uri, null)
            var video: MediaFormat? = null
            var hasAac = false
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                when (format.getString(MediaFormat.KEY_MIME)) {
                    "video/avc" -> video = format
                    "audio/mp4a-latm" -> hasAac = true
                }
            }
            val format = video ?: return Eligibility(false, "Google 条件不满足：需要 H.264 视频轨；原画继续可用")
            if (!hasAac) return Eligibility(false, "Google 条件不满足：CodecPlayer 需要 AAC 音轨；原画继续可用")
            val width = format.integer(MediaFormat.KEY_WIDTH)
            val height = format.integer(MediaFormat.KEY_HEIGHT)
            if (width != 960 || height != 540) {
                return Eligibility(false, "Google 条件不满足：仅接受 960x540，当前 ${width}x${height}；原画继续可用")
            }
            val colorStandard = format.integer(MediaFormat.KEY_COLOR_STANDARD)
            val colorTransfer = format.integer(MediaFormat.KEY_COLOR_TRANSFER)
            if (colorStandard != COLOR_STANDARD_BT709 || colorTransfer != COLOR_TRANSFER_SDR_VIDEO) {
                return Eligibility(false, "Google 条件不满足：需要明确 BT.709 SDR；原画继续可用")
            }
            return Eligibility(true, "输入符合 Google 尝试条件：960x540 H.264/AAC、BT.709 SDR")
        } finally {
            extractor.release()
        }
    }

    private fun attemptPrewarm() {
        val uri = source ?: return
        val input = eligibility
        val sourceToken = state.view().generation
        if (!wantsPlay || activePlayer != ActivePlayer.ORIGINAL ||
            input?.allowed != true || surface?.isValid != true
        ) {
            renderStatus(input?.detail ?: "原画未播放或输入尚未就绪；预热未启动")
            return
        }
        val started = prewarmController?.start(uri, sourceToken) {
            !closing && !isFinishing && wantsPlay &&
                state.isSourceCurrent(sourceToken) && source == uri &&
                surface?.isValid == true && activePlayer == ActivePlayer.ORIGINAL
        } == true
        if (started) renderStatus("预热已请求；原画与原音继续播放")
    }

    private fun cancelPrewarm() {
        prewarmController?.cancel()
    }

    private fun placePrewarmTexture(
        fullPreview: Boolean,
        previewHeight: Int,
        previewBandHeight: Int
    ) {
        val googleView = googleTextureView ?: return
        val previewScale = previewBandHeight.toFloat() / previewHeight
        originalTextureView.pivotX = 0f
        originalTextureView.pivotY = 0f
        originalTextureView.scaleX = if (fullPreview) previewScale else 1f
        originalTextureView.scaleY = if (fullPreview) previewScale else 1f
        originalTextureView.translationY = if (fullPreview) previewHeight.toFloat() else 0f

        googleView.pivotX = 0f
        googleView.pivotY = 0f
        googleView.scaleX = if (fullPreview) 1f else previewScale
        googleView.scaleY = if (fullPreview) 1f else previewScale
        googleView.translationY = if (fullPreview) 0f else previewHeight.toFloat()
        googleView.alpha = 1f
        googleView.bringToFront()
    }

    private fun attemptGoogle() {
        cancelPrewarm()
        if (activePlayer != ActivePlayer.ORIGINAL) return
        val uri = source
        val output = surface
        val input = eligibility
        if (uri == null || output == null || input?.allowed != true) {
            renderStatus(input?.detail ?: "先选择符合条件的视频并等待 Surface 就绪；原画未改变")
            return
        }
        val sourceToken = state.view().generation
        val token = state.requestGoogle(snapshot()) ?: return
        armGoogleTimeout(token)
        renderStatus("Google 已请求；正在检查 Google Play services、设备和模块；原画继续播放")
        val availability = GoogleApiAvailability.getInstance()
        val servicesCode = availability.isGooglePlayServicesAvailable(this)
        if (servicesCode != ConnectionResult.SUCCESS) {
            googleUnavailable(token, "Google Play services 不可用：code=$servicesCode (${availability.getErrorString(servicesCode)})；原画继续播放")
            return
        }
        val client = Enhancement.getClient(this)
        client.isDeviceSupported().addOnCompleteListener { support ->
            if (!current(token)) return@addOnCompleteListener
            if (!support.isSuccessful || support.result != true) {
                googleUnavailable(token, "设备不支持 Google 视频增强；原画继续播放")
                return@addOnCompleteListener
            }
            client.isModuleInstalled().addOnCompleteListener { module ->
                if (!current(token)) return@addOnCompleteListener
                if (!module.isSuccessful || module.result != true) {
                    googleUnavailable(token, "Google 增强模块未安装或未就绪；原画继续播放")
                    return@addOnCompleteListener
                }
                createGoogleSession(client, token, sourceToken, output)
            }
        }
    }

    private fun createGoogleSession(
        client: com.google.android.gms.media.effect.enhancement.EnhancementClient,
        token: Long,
        sourceToken: Long,
        output: Surface
    ) {
        val options = EnhancementOptions(960, 540, EnhancementMode.SURFACE, false, false, false, false, true)
        val callbacks = object : EnhancementSessionCallback {
            override fun onSessionCreated(created: EnhancementSession) = runOnUiThread {
                acceptCreatedSession(created, options, output, token, sourceToken)
            }

            override fun onSessionDisconnected(status: Status) = runOnUiThread {
                if (current(token)) recoverOriginal(token, "Google 会话已断开：${status.statusMessage ?: status.statusCode}")
            }

            override fun onSessionCreationFailed(status: Status) = runOnUiThread {
                if (current(token)) googleUnavailable(token, "Google 会话创建失败：${status.statusMessage ?: status.statusCode}")
            }

            override fun onSessionDestroyed() = runOnUiThread {
                if (current(token)) recoverOriginal(token, "Google 会话已销毁")
            }
        }
        client.createSession(options, callbacks).addOnCompleteListener { created ->
            runOnUiThread {
                if (!current(token)) {
                    if (created.isSuccessful) created.result?.let(::releaseLate)
                    return@runOnUiThread
                }
                if (session != null) {
                    if (created.isSuccessful) {
                        created.result?.takeIf { it !== session }?.let(::releaseLate)
                    }
                    return@runOnUiThread
                }
                if (!created.isSuccessful) {
                    googleUnavailable(token, "Google 会话创建任务失败；原画继续播放")
                    return@runOnUiThread
                }
                val taskSession = created.result
                if (taskSession == null) {
                    googleUnavailable(token, "Google 会话创建任务未返回会话；原画继续播放")
                    return@runOnUiThread
                }
                acceptCreatedSession(taskSession, options, output, token, sourceToken)
            }
        }
    }

    private fun acceptCreatedSession(
        created: EnhancementSession,
        options: EnhancementOptions,
        output: Surface,
        token: Long,
        sourceToken: Long
    ) {
        if (session === created) return
        if (!current(token) || state.view().route != GooglePlaybackState.Route.CHECKING) {
            releaseLate(created)
            return
        }
        if (session != null) {
            releaseLate(created)
            return
        }
        // Keep the playing decoder through the capability checks and session creation.
        // Register the accepted session before teardown so duplicate delivery is harmless.
        session = created
        state.captureFallback(token, snapshot())
        renderStatus("正在释放原画解码器，随后连接 Google 输出")
        afterPlayerRelease {
            if (ownsHandoff(created, output, token, sourceToken)) {
                attachSession(created, options, output, token, sourceToken)
            } else if (current(token)) {
                recoverOriginal(token, "Google 切换时输出 Surface 已失效")
            }
        }
    }

    private fun ownsHandoff(created: EnhancementSession, output: Surface, token: Long, sourceToken: Long) =
        current(token) && state.isSourceCurrent(sourceToken) && session === created &&
            surface === output && output.isValid

    private fun attachSession(
        created: EnhancementSession,
        options: EnhancementOptions,
        output: Surface,
        token: Long,
        sourceToken: Long
    ) {
        try {
            created.setOutputSurface(output, options, object : EnhancementCallback {
                override fun onSurfaceProcessed(timestamp: Long) = runOnUiThread {
                    if (state.callbackReceived(token)) {
                        val count = state.view().callbackCount
                        // Publish the first frame promptly without laying out the status on every frame.
                        if (count == 1 || count % 60 == 0) renderStatus("收到 Google Surface 回调；可见增强仍未验证")
                    }
                }
                override fun onBitmapProcessed(bitmap: android.graphics.Bitmap) = Unit
                override fun onError(code: Int) = runOnUiThread {
                    if (current(token)) recoverOriginal(token, "Google 回调错误：${EnhancementStatusCode.getStatusCodeString(code)}")
                }
                override fun onCancelled(reason: Int) = runOnUiThread {
                    if (current(token)) recoverOriginal(token, "Google 会话取消：$reason")
                }
            })
            if (!ownsHandoff(created, output, token, sourceToken)) {
                if (current(token)) recoverOriginal(token, "Google 连接时输出 Surface 已失效")
                return
            }
            val input = created.getInputSurface()
            if (!current(token) || session !== created) return
            if (input == null) {
                recoverOriginal(token, "Google 未提供解码输入 Surface")
                return
            }
            openGoogle(input, token, sourceToken)
        } catch (error: Exception) {
            recoverOriginal(token, "Google Surface 连接失败：${error.message ?: "未知错误"}")
        }
    }

    private fun openOriginal(snapshot: GooglePlaybackState.Snapshot, token: Long, detail: String) {
        val uri = source ?: return
        val output = surface ?: return
        val epoch = ++playerEpoch
        activePlayer = ActivePlayer.ORIGINAL
        var opened: CodecPlayer? = null
        opened = CodecPlayer(this, object : CodecPlayer.Listener {
            override fun format(width: Int, height: Int, frameRate: Int, colorStandard: Int, colorRange: Int, rotation: Int, colorTransfer: Int) {
                runOnUiThread {
                    if (!playerCurrent(epoch, ActivePlayer.ORIGINAL, token)) return@runOnUiThread
                    opened?.seekTo(snapshot.positionUs)
                    if (wantsPlay) opened?.play()
                    renderStatus(detail)
                }
            }
            override fun beforeFrame(ptsUs: Long, targetNs: Long) = true
            override fun tick(mediaUs: Long) = runOnUiThread {
                if (playerCurrent(epoch, ActivePlayer.ORIGINAL, token)) {
                    positionUs = mediaUs
                    prewarmController?.updateClock(mediaUs)
                }
            }
            override fun ended() = runOnUiThread {
                if (playerCurrent(epoch, ActivePlayer.ORIGINAL, token)) {
                    cancelPrewarm()
                    renderStatus("原画播放结束")
                }
            }
            override fun error(message: String) = runOnUiThread {
                if (playerCurrent(epoch, ActivePlayer.ORIGINAL, token)) {
                    cancelPrewarm()
                    renderStatus("原画解码错误：$message")
                }
            }
        })
        player = opened
        opened?.open(uri, output)
    }

    private fun openGoogle(input: Surface, token: Long, sourceToken: Long) {
        val uri = source ?: return
        val snapshot = state.view().fallback ?: GooglePlaybackState.Snapshot(positionUs, wantsPlay)
        val epoch = ++playerEpoch
        activePlayer = ActivePlayer.GOOGLE
        var opened: CodecPlayer? = null
        opened = CodecPlayer(this, object : CodecPlayer.Listener {
            override fun format(width: Int, height: Int, frameRate: Int, colorStandard: Int, colorRange: Int, rotation: Int, colorTransfer: Int) {
                runOnUiThread {
                    if (!playerCurrent(epoch, ActivePlayer.GOOGLE, sourceToken)) return@runOnUiThread
                    if (!state.decoderConnected(token)) return@runOnUiThread
                    clearGoogleTimeout()
                    opened?.seekTo(snapshot.positionUs)
                    if (wantsPlay) opened?.play()
                    renderStatus("Google 输入 Surface 已连接；可见增强仍未验证")
                }
            }
            override fun beforeFrame(ptsUs: Long, targetNs: Long) = true
            override fun tick(mediaUs: Long) = runOnUiThread {
                if (playerCurrent(epoch, ActivePlayer.GOOGLE, sourceToken)) positionUs = mediaUs
            }
            override fun ended() = runOnUiThread { if (playerCurrent(epoch, ActivePlayer.GOOGLE, sourceToken)) renderStatus("Google 路径播放结束；可见增强仍未验证") }
            override fun error(message: String) = runOnUiThread { if (playerCurrent(epoch, ActivePlayer.GOOGLE, sourceToken)) recoverOriginal(token, "Google 解码错误：$message") }
        })
        // CodecPlayer still paces against the audio clock. Google needs the media PTS on
        // each input buffer; scheduling targets can move backwards when that clock reanchors.
        opened.textureOutput = true
        player = opened
        opened.open(uri, input)
    }

    private fun googleUnavailable(token: Long, detail: String) {
        state.moduleNotReady(token) ?: return
        finishGoogleFailure(detail)
    }

    private fun recoverOriginal(token: Long, detail: String) {
        state.decoderFailed(token) ?: return
        finishGoogleFailure(detail)
    }

    private fun finishGoogleFailure(detail: String) {
        clearGoogleTimeout()
        if (activePlayer == ActivePlayer.ORIGINAL) {
            renderStatus(detail)
            return
        }
        reopenOriginal(state.view().generation, "$detail；已单次回退原画")
    }

    private fun returnToOriginal(detail: String) {
        cancelPrewarm()
        state.useOriginal()
        clearGoogleTimeout()
        if (activePlayer == ActivePlayer.ORIGINAL) {
            renderStatus(detail)
            return
        }
        reopenOriginal(state.view().generation, detail)
    }

    private fun reopenOriginal(sourceToken: Long, detail: String) {
        renderStatus(detail)
        afterPlayerRelease {
            releaseSessionAndRetiredOutputs()
            if (!isFinishing && state.isSourceCurrent(sourceToken) && surface?.isValid == true) {
                openOriginal(snapshot(), sourceToken, detail)
            }
        }
    }

    private fun togglePlayback() {
        if (wantsPlay) cancelPrewarm()
        val current = player ?: return
        wantsPlay = !wantsPlay
        if (wantsPlay) current.play() else current.pause()
        renderStatus(if (wantsPlay) "继续播放" else "已暂停")
    }

    private fun snapshot() = GooglePlaybackState.Snapshot(positionUs, wantsPlay)

    private fun afterPlayerRelease(action: () -> Unit) {
        playerEpoch += 1
        val retiring = player
        player = null
        activePlayer = ActivePlayer.NONE
        handoff.runAfterRelease(retiring?.let { codec ->
            { done ->
                releaseWorker.execute {
                    // close waits for the CodecPlayer's worker to release the producer.
                    codec.close()
                    mainHandler.post { done() }
                }
            }
        }, action)
    }

    private fun releaseSession() {
        val owned = session ?: return
        session = null
        releaseOnce(owned)
    }

    private fun releaseSessionAndRetiredOutputs() {
        releaseSession()
        for ((output, texture) in retiredOutputs) {
            output?.release()
            texture.release()
        }
        retiredOutputs.clear()
    }

    private fun releaseLate(late: EnhancementSession) {
        // A duplicate task result can arrive while the owned session is queued for teardown.
        if (late !== session) releaseOnce(late)
    }

    private fun releaseOnce(candidate: EnhancementSession) {
        if (!releasedSessions.add(candidate)) return
        try {
            candidate.release()
        } catch (_: Exception) {
            // Release is best-effort during Activity/surface teardown.
        }
    }

    private fun current(token: Long): Boolean = !isFinishing && state.isRequestCurrent(token)
    private fun playerCurrent(epoch: Long, route: ActivePlayer, sourceToken: Long): Boolean =
        !isFinishing && state.isSourceCurrent(sourceToken) && epoch == playerEpoch && activePlayer == route

    private fun armGoogleTimeout(token: Long) {
        clearGoogleTimeout()
        googleTimeout = Runnable {
            if (current(token) && state.view().route == GooglePlaybackState.Route.CHECKING) {
                googleUnavailable(token, "Google 会话等待超时")
            }
        }.also { mainHandler.postDelayed(it, GOOGLE_TIMEOUT_MS) }
    }

    private fun clearGoogleTimeout() {
        googleTimeout?.let(mainHandler::removeCallbacks)
        googleTimeout = null
    }

    private fun renderStatus(detail: String) {
        val view = state.view()
        val requested = if (view.googleRequested) "Google" else "原画"
        val decoder = if (view.decoderConnected) "Google 输入 Surface 已连接" else "未连接"
        status.text = "请求：$requested；解码：$decoder；处理回调：${view.callbackCount}；可见增强：未验证\n$detail"
        playButton.text = if (wantsPlay) "暂停" else "播放"
        googleButton.isEnabled = eligibility?.allowed == true && surface?.isValid == true &&
            activePlayer == ActivePlayer.ORIGINAL && view.route == GooglePlaybackState.Route.ORIGINAL
        prewarmButton.isEnabled = eligibility?.allowed == true && surface?.isValid == true &&
            activePlayer == ActivePlayer.ORIGINAL && view.route == GooglePlaybackState.Route.ORIGINAL &&
            wantsPlay && !closing
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        if (closing) return
        cancelPrewarm()
        surface = Surface(texture)
        source?.let {
            val token = state.sourceOrSurfaceChanged()
            reopenOriginal(token, "Surface 已就绪，原画已请求")
            inspectEligibility(it, token)
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        // Retain this consumer until the decoder and Google session have stopped using it.
        cancelPrewarm()
        retiredOutputs.add(surface to texture)
        surface = null
        if (!closing) state.sourceOrSurfaceChanged()
        clearGoogleTimeout()
        afterPlayerRelease(::releaseSessionAndRetiredOutputs)
        googleButton.isEnabled = false
        return false
    }

    override fun onPause() {
        cancelPrewarm()
        super.onPause()
    }

    override fun onStop() {
        cancelPrewarm()
        super.onStop()
    }

    override fun onDestroy() {
        closing = true
        prewarmController?.close()
        prewarmController = null
        state.close()
        clearGoogleTimeout()
        afterPlayerRelease(::releaseSessionAndRetiredOutputs)
        releaseWorker.shutdown()
        inspectionWorker.shutdownNow()
        super.onDestroy()
    }

    private fun MediaFormat.integer(key: String): Int = if (containsKey(key)) getInteger(key) else 0

    private companion object {
        const val PICK_VIDEO = 812
        const val COLOR_STANDARD_BT709 = 1
        const val COLOR_TRANSFER_SDR_VIDEO = 3
        const val GOOGLE_TIMEOUT_MS = 10_000L
    }
}
