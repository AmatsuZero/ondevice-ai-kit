/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import io.ondeviceai.face.FacePoint
import io.ondeviceai.face.ImageGeometry
import io.ondeviceai.face.ImageInput
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.FaceDetectionResult
import io.ondeviceai.kmp.identity.IdentityClient
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.face.mlkit.createMlKitFaceBackend
import io.ondeviceai.kmp.speech.SpeechClient
import io.ondeviceai.kmp.speech.system.createSystemAsrBackend
import io.ondeviceai.kmp.speech.system.createSystemTtsBackend
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.cunny.createCuNNyVideoBackend
import io.ondeviceai.kmp.video.litert.createLiteRtEsrganVideoBackend
import io.ondeviceai.mlkit.MLKitFaceDetector
import io.ondeviceai.systemasr.AndroidAsrResources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : ComponentActivity(), DemoActions {
    private val detector = MLKitFaceDetector()
    private val faceInputs = mutableMapOf<String, Pair<File, () -> Unit>>()
    private lateinit var faceModel: FaceViewModel
    private var speechHostState by mutableStateOf<SpeechHost?>(null)
    private var speechHost: SpeechHost
        get() = checkNotNull(speechHostState) { "speechHost not initialized" }
        set(value) { speechHostState = value }
    private var terminalSink: DemoTerminalObserver? = null
    private var speechPickerReply: ((String?, String?, Boolean) -> Unit)? = null
    private val speechAudioPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val reply = speechPickerReply
        speechPickerReply = null
        if (reply != null) lifecycleScope.launch {
            if (uri == null) {
                reply(null, null, false)
                return@launch
            }
            val displayName = try {
                withContext(Dispatchers.IO) {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "Selected audio"
            reply(uri.toString(), displayName, false)
        }
    }

    private lateinit var videoHost: VideoHost
    private lateinit var voiceHost: VoiceEffectsHost
    private var unifiedModel: UnifiedDemoModel? = null
    private var unifiedCleaning by mutableStateOf(false)
    private lateinit var playbackHost: PlaybackEnhancementHost
    private var playbackPickerEpoch = 0L
    private val playbackPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (::playbackHost.isInitialized) {
            val name = runCatching {
                uri?.let { selected ->
                    contentResolver.query(selected, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }
            }.getOrNull()
            playbackHost.picked(uri, name, playbackPickerEpoch)
        }
    }

    private var multimodalHost: MultimodalHost? = null
    private var videoUnderstandingHost: MultimodalHost? = null
    private var multimodalPickerReply: ((File?) -> Unit)? = null
    private var multimodalPickerFailure: (() -> Unit)? = null
    private var multimodalPickerVideo = false
    private var multimodalImport: Job? = null
    private val multimodalPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val reply = multimodalPickerReply; multimodalPickerReply = null
        val failure = multimodalPickerFailure; multimodalPickerFailure = null
        val video = multimodalPickerVideo; multimodalPickerVideo = false
        if (reply != null) {
            if (uri == null) reply(null)
            else multimodalImport = lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        } ?: "selected-image"
                        val copy = MultimodalPickerCopy.create(
                            File(cacheDir, "multimodal-picker-${UUID.randomUUID()}"),
                            name,
                            open = { checkNotNull(contentResolver.openInputStream(uri)) },
                            checkpoint = { ensureActive() },
                        )
                        try {
                            withContext(Dispatchers.Main.immediate) {
                                reply(copy.file)
                                if (video) videoUnderstandingHost?.awaitImports()
                                else multimodalHost?.awaitImports()
                            }
                        } finally {
                            copy.close()
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    failure?.invoke()
                } finally {
                    multimodalImport = null
                }
            }
        }
    }

    private var videoInputs: VideoInputStore? = null
    private var videoImport: Job? = null
    private val videoModelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && ::videoHost.isInitialized && videoHost.model.state.controlsEnabled) {
            videoHost.model.setImporting(true)
            videoImport = lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val copy = MultimodalPickerCopy.create(
                            File(cacheDir, "sr-model-${UUID.randomUUID()}"),
                            "ESRGAN.tflite",
                            5_000_000,
                            open = { checkNotNull(contentResolver.openInputStream(uri)) },
                            checkpoint = { ensureActive() },
                        )
                        try {
                            DemoVideoBackendFactory.install(copy.file, File(noBackupFilesDir, "video-sr/ESRGAN.tflite"))
                        } finally {
                            copy.close()
                        }
                    }
                    videoHost.model.refreshBackends()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    message = "超分模型导入失败，请选择官方 ESRGAN.tflite"
                    videoHost.model.inputFailed()
                } finally {
                    videoHost.model.setImporting(false)
                    videoImport = null
                }
            }
        }
    }

    private var videoPickerReply: ((String?, String?) -> Unit)? = null
    private val videoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val reply = videoPickerReply; videoPickerReply = null
        val store = videoInputs
        if (reply != null) {
            if (uri == null) reply(null, null)
            else if (store == null) reply(null, null)
            else {
                videoHost.model.setImporting(true)
                videoImport = lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            } ?: "video"
                            val imported = store.import(name, open = { checkNotNull(contentResolver.openInputStream(uri)) }, checkpoint = { ensureActive() })
                            var delivered = false
                            try {
                                withContext(Dispatchers.Main.immediate) { reply(imported.reference, imported.displayName); delivered = true }
                            } finally {
                                if (!delivered) store.remove(imported.reference)
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        videoHost.model.inputFailed()
                    } finally {
                        videoHost.model.setImporting(false)
                        videoImport = null
                    }
                }
            }
        }
    }

    private val speechPermission: androidx.activity.result.ActivityResultLauncher<String> = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        speechPermissionGate.complete(granted)
    }
    private val speechPermissionGate: SpeechPermissionGate = SpeechPermissionGate { speechPermission.launch(Manifest.permission.RECORD_AUDIO) }
    private var identityModel by mutableStateOf(IdentityViewModel())
    private var identityRuntime: DemoIdentityRuntime? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var previewView: PreviewView? = null
    private var cameraRunning by mutableStateOf(false)
    private var photo by mutableStateOf<Bitmap?>(null)
    private var result by mutableStateOf<FaceDetectionResult?>(null)
    private var report by mutableStateOf<String?>(null)
    private var message by mutableStateOf<String?>(null)
    private var benchmark: Job? = null
    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> if (uri != null) loadPhoto(uri) }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enableCamera() else faceModel.permissionDenied()
    }
    private val reportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) lifecycleScope.launch(Dispatchers.IO) {
            try { contentResolver.openOutputStream(uri)?.use { it.write((report ?: "").toByteArray()) } }
            catch (error: Exception) { withContext(Dispatchers.Main) { message = error.message } }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val aiContext = OnDeviceAIContext(applicationContext)
        identityModel = IdentityViewModel(IdentityClient.create(aiContext))
        val faceClient = FaceDetectionClient.create(
            context = aiContext,
            extraBackends = listOfNotNull(createMlKitFaceBackend()),
        )
        faceModel = FaceViewModel(
            client = faceClient,
            resolveInputPath = { ref -> faceInputs[ref]?.first?.absolutePath },
            onInputFinished = { ref ->
                faceInputs.remove(ref)?.let { (file, done) ->
                    runCatching { file.delete() }
                    done()
                }
            },
            defaultBackendId = "android.mlkit.face.bundled",
        ).also { it.onResult = { detected -> result = detected } }

        identityRuntime = DemoIdentityBackendFactory.create(this, lifecycleScope) { provider ->
            val previous = identityModel
            identityModel = IdentityViewModel(
                IdentityClient.create(aiContext, extraBackends = listOf(provider)),
            ).also { it.refreshBackends() }
            previous.close()
        }

        val store = VideoInputStore(File(cacheDir, "video-input-${UUID.randomUUID()}"))
        videoInputs = store
        val videoOutDir = File(cacheDir, "video-output").apply { mkdirs() }.absolutePath
        val modelFile = File(noBackupFilesDir, "video-sr/ESRGAN.tflite").absolutePath
        val videoClient = VideoSuperResolutionClient.create(
            context = aiContext,
            extraBackends = listOfNotNull(
                createCuNNyVideoBackend(aiContext, videoOutDir),
                if (DemoVideoBackendFactory.enabled) createLiteRtEsrganVideoBackend(modelFile, videoOutDir) else null,
            ),
        )
        videoHost = VideoHost(
            client = videoClient,
            resolveInputPath = store::filePath,
            selectFile = { reply ->
                if (videoPickerReply != null || videoImport?.isActive == true) reply(null, null)
                else { videoPickerReply = reply; videoPicker.launch("video/*") }
            },
            openOutput = { exportVideo(it, false) },
            shareOutput = { exportVideo(it, true) },
            releaseInput = { videoInputs?.remove(it) },
            closeInputs = { videoInputs?.close() },
            importModel = if (DemoVideoBackendFactory.enabled) ({ videoModelPicker.launch(arrayOf("*/*")) }) else null,
        )

        val selectMultimodal: (String, Boolean, (File?) -> Unit, () -> Unit) -> Unit = { mime, video, reply, failure ->
            if (multimodalPickerReply != null || multimodalImport?.isActive == true) reply(null)
            else {
                multimodalPickerReply = reply
                multimodalPickerFailure = failure
                multimodalPickerVideo = video
                try { multimodalPicker.launch(arrayOf(mime)) }
                catch (error: Exception) {
                    multimodalPickerReply = null
                    multimodalPickerFailure = null
                    multimodalPickerVideo = false
                    throw error
                }
            }
        }
        val multimodalInputs = MultimodalInputStore(File(cacheDir, "multimodal-input-${UUID.randomUUID()}"))
        val multimodalRuntime = DemoMultimodalBackendFactory.create(
            this,
            multimodalInputs,
            lifecycleScope,
            canImport = {
                multimodalHost?.model?.state?.controlsEnabled == true &&
                    videoUnderstandingHost?.model?.state?.controlsEnabled == true
            },
            onImported = {
                multimodalHost?.model?.refreshBackends()
                videoUnderstandingHost?.model?.refreshBackends()
            },
        )
        multimodalHost = MultimodalHost(
            store = multimodalInputs,
            client = multimodalRuntime.client,
            selectFile = { reply, failure -> selectMultimodal("image/*", false, reply, failure) },
            importScope = lifecycleScope,
            modelSetup = multimodalRuntime.modelSetup,
            initialBackendId = multimodalRuntime.initialBackendId,
            canSelectInput = {
                multimodalPickerReply == null && multimodalImport?.isActive != true &&
                    multimodalRuntime.modelSetup?.modelSetupBusy != true
            },
        )
        val videoUnderstandingInputs = MultimodalInputStore(
            File(cacheDir, "multimodal-video-input-${UUID.randomUUID()}"),
        )
        videoUnderstandingHost = MultimodalHost(
            store = videoUnderstandingInputs,
            client = multimodalRuntime.videoClient ?: MultimodalClient(emptyList()),
            selectFile = { _, failure -> failure() },
            videoStore = videoUnderstandingInputs,
            selectVideo = { reply, failure -> selectMultimodal("video/*", true, reply, failure) },
            importScope = lifecycleScope,
            capabilityId = DemoCapabilityId.VIDEO_UNDERSTANDING,
            initialBackendId = multimodalRuntime.initialBackendId.takeIf { multimodalRuntime.videoClient != null },
            canSelectInput = {
                multimodalPickerReply == null && multimodalImport?.isActive != true &&
                    multimodalRuntime.modelSetup?.modelSetupBusy != true
            },
        )

        val speechResources = AndroidAsrResources(this)
        val speechResourceHost = AsrResourceHost(
            lifecycleScope,
            speechResources.canObserveDownload,
            query = speechResources::check,
            requestDownload = speechResources::download,
            canStart = { speechHost.canManageAsrResources },
        )
        val initialSpeechClient = SpeechClient.create(
            context = aiContext,
            extraAsrBackends = listOfNotNull(createSystemAsrBackend(aiContext)),
        )
        speechHost = SpeechHost(
            client = initialSpeechClient,
            hasPermission = { ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
            requestPermission = speechPermissionGate::request,
            openSettings = { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
            asrResources = speechResourceHost,
            launchAudioPicker = { reply ->
                check(speechPickerReply == null) { "audio picker already active" }
                speechPickerReply = reply
                try { speechAudioPicker.launch(arrayOf("audio/*")) }
                catch (error: Exception) {
                    if (speechPickerReply === reply) speechPickerReply = null
                    throw error
                }
            },
            supportsFileInput = DemoOfflineAsrFactory.defaultBackendId != null,
        )
        lifecycleScope.launch {
            val tts = runCatching { createSystemTtsBackend(aiContext) }.getOrNull()
            val extraAsr = runCatching { DemoOfflineAsrFactory.create(this@MainActivity) }.getOrDefault(emptyList())
            val asr = buildList {
                createSystemAsrBackend(aiContext)?.let(::add)
                addAll(extraAsr)
            }
            val fullClient = SpeechClient.create(
                context = aiContext,
                extraTtsBackends = listOfNotNull(tts),
                extraAsrBackends = asr,
                defaultAsrBackendId = DemoOfflineAsrFactory.defaultBackendId,
            )
            if (isDestroyed || isFinishing) {
                runCatching { fullClient.close() }
                return@launch
            }
            val previous = speechHostState
            val fullHost = SpeechHost(
                client = fullClient,
                hasPermission = { ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                requestPermission = speechPermissionGate::request,
                openSettings = { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
                asrResources = speechResourceHost,
                launchAudioPicker = { reply ->
                    check(speechPickerReply == null) { "audio picker already active" }
                    speechPickerReply = reply
                    try { speechAudioPicker.launch(arrayOf("audio/*")) }
                    catch (error: Exception) {
                        if (speechPickerReply === reply) speechPickerReply = null
                        throw error
                    }
                },
                supportsFileInput = extraAsr.isNotEmpty(),
            )
            fullHost.model.onTerminal = terminalSink
            speechHost = fullHost
            previous?.close()
        }

        voiceHost = VoiceEffectsHost(this)
        playbackHost = PlaybackEnhancementHost(this) {
            playbackPickerEpoch = playbackHost.selectionEpoch
            playbackPicker.launch(arrayOf("video/*"))
        }

        setContent {
            val unifiedModel = remember {
                UnifiedDemoModel(onLeave = ::leaveUnifiedCapability, isIdle = ::unifiedDemoIdle).also { this@MainActivity.unifiedModel = it }
            }
            val bindings = remember {
                object : UnifiedDemoBindings {
                    override val platformLabel get() = "Android"
                    override val faceModel get() = this@MainActivity.faceModel
                    override val faceActions get() = this@MainActivity
                    override val identityModel get() = this@MainActivity.identityModel
                    override val identitySetup get() = identityRuntime
                    override val speechModel get() = speechHost.model
                    override val speechActions get() = speechHost
                    override val videoModel get() = videoHost.model
                    override val videoActions get() = videoHost
                    override val multimodalModel get() = multimodalHost?.model
                    override val multimodalActions get() = multimodalHost
                    override val videoUnderstandingModel get() = videoUnderstandingHost?.model
                    override val videoUnderstandingActions get() = videoUnderstandingHost
                    override val voiceEffectsModel get() = voiceHost.model
                    override val voiceEffectsActions get() = voiceHost
                    override val realtimeSr: RealtimeSRDemoActions get() = playbackHost
                    override val playbackEnhancement get() = playbackHost
                    override val nowMillis get() = System.currentTimeMillis()
                    override fun setRecordSink(sink: DemoTerminalObserver?) {
                        terminalSink = sink
                        this@MainActivity.faceModel.onTerminal = sink
                        speechHost.model.onTerminal = sink
                        videoHost.model.onTerminal = sink
                        multimodalHost?.model?.onTerminal = sink
                        videoUnderstandingHost?.model?.onTerminal = sink
                        voiceHost.model.onTerminal = sink
                    }
                    override fun enterCapability(id: DemoCapabilityId) {
                        if (id == DemoCapabilityId.VOICE_EFFECTS) voiceHost.foreground()
                        if (id == DemoCapabilityId.PLAYBACK_ENHANCEMENT) playbackHost.enter()
                    }
                    override fun retryCleanup() { videoHost.model.retryReleases(); voiceHost.model.retryReleases() }
                    override fun modelSetup(id: DemoCapabilityId) = unifiedModelSetup(id)
                    override fun status(id: DemoCapabilityId) = capabilityStatus(id)
                    override fun openVoiceEffects() { this@MainActivity.unifiedModel?.openCapability(DemoCapabilityId.VOICE_EFFECTS) }
                    override fun leaveCapability(id: DemoCapabilityId) = leaveUnifiedCapability(id)
                }
            }
            BackHandler(enabled = unifiedModel.route != UnifiedDemoRoute.Explore) {
                if (unifiedModel.route.topLevel() == unifiedModel.route) unifiedModel.navigateTopLevel(DemoTab.EXPLORE)
                else unifiedModel.back()
            }
            UnifiedDemoTheme {
                UnifiedDemoScreen(
                    model = unifiedModel,
                    bindings = bindings,
                    modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                    playbackContent = {
                        AndroidView(
                            factory = { playbackHost.surfaceView },
                            modifier = Modifier.fillMaxSize(),
                            onRelease = { playbackHost.leave() },
                        )
                    },
                    facePreview = {
                        Box(Modifier.fillMaxWidth().height(240.dp).background(Color.Black).testTag("face-preview")) {
                            if (cameraRunning) AndroidView(
                                factory = { context -> PreviewView(context).also { previewView = it; bindCamera(it) } },
                                modifier = Modifier.fillMaxSize(),
                            ) else photo?.let { Image(it.asImageBitmap(), "selected image", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            val current = result
                            if (current != null) Canvas(Modifier.fillMaxSize()) {
                                val transform = ImageGeometry.preview(
                                    current.orientedWidth,
                                    current.orientedHeight,
                                    size.width.toDouble(),
                                    size.height.toDouble(),
                                    cameraRunning,
                                )
                                for (face in current.faces) {
                                    val point = transform.apply(FacePoint(face.box.x, face.box.y))
                                    val width = (face.box.width * kotlin.math.abs(transform.scaleX)).toFloat()
                                    val height = (face.box.height * transform.scaleY).toFloat()
                                    drawRect(
                                        Color.Green,
                                        Offset((if (transform.scaleX < 0) point.x - width else point.x).toFloat(), point.y.toFloat()),
                                        Size(width, height),
                                        style = Stroke(3f),
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    private fun unifiedDemoIdle(): Boolean =
        !unifiedCleaning && (!::playbackHost.isInitialized || playbackHost.idle) && (!::voiceHost.isInitialized || voiceHost.idle) &&
            (speechHostState?.model?.state?.controlsEnabled != false) &&
            (!::videoHost.isInitialized || (videoHost.model.state.controlsEnabled && videoHost.model.state.pendingReleases == 0)) &&
            (multimodalHost?.model?.state?.controlsEnabled != false) &&
            (videoUnderstandingHost?.model?.state?.controlsEnabled != false) &&
            multimodalHost?.modelSetupBusy != true &&
            identityRuntime?.busy != true && identityModel.navigationIdle &&
            !cameraRunning

    private fun leaveUnifiedCapability(id: DemoCapabilityId) {
        when (id) {
            DemoCapabilityId.ASR, DemoCapabilityId.TTS -> speechHostState?.leavePage()
            DemoCapabilityId.VOICE_EFFECTS -> voiceHost.leavePage()
            DemoCapabilityId.FACE_DETECTION -> { stopCamera(); faceModel.cancel(); identityModel.cancel() }
            DemoCapabilityId.IMAGE_UNDERSTANDING -> { multimodalHost?.cancelModelSetup(); multimodalHost?.leaveMultimodalPage() }
            DemoCapabilityId.FILE_SUPER_RESOLUTION -> if (::videoHost.isInitialized) videoHost.leavePage()
            DemoCapabilityId.PLAYBACK_ENHANCEMENT -> playbackHost.leave()
            DemoCapabilityId.VIDEO_UNDERSTANDING -> {
                multimodalHost?.cancelModelSetup()
                videoUnderstandingHost?.leaveMultimodalPage()
            }
            DemoCapabilityId.IDENTITY_LIVENESS -> identityModel.leavePage()
        }
        unifiedCleaning = true
        lifecycleScope.launch {
            try {
                if (id == DemoCapabilityId.FILE_SUPER_RESOLUTION) { videoImport?.cancelAndJoin(); videoHost.model.setImporting(false) }
                if (id == DemoCapabilityId.IMAGE_UNDERSTANDING) { multimodalImport?.cancelAndJoin(); multimodalHost?.awaitImports() }
                if (id == DemoCapabilityId.VIDEO_UNDERSTANDING) { multimodalImport?.cancelAndJoin(); videoUnderstandingHost?.awaitImports() }
            } finally {
                unifiedCleaning = false
            }
        }
    }

    private fun capabilityStatus(id: DemoCapabilityId): DemoCapabilityStatus = when (id) {
        DemoCapabilityId.ASR -> speechStatus(speechHost.model.state.asr)
        DemoCapabilityId.TTS -> speechStatus(speechHost.model.state.tts)
        DemoCapabilityId.VOICE_EFFECTS -> DemoCapabilityStatus(DemoCapabilityAvailabilityKind.READY, "本机离线转换")
        DemoCapabilityId.FACE_DETECTION -> if (faceModel.isAvailable) {
            DemoCapabilityStatus(DemoCapabilityAvailabilityKind.READY, faceModel.backendLabel)
        } else {
            DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_BACKEND)
        }
        DemoCapabilityId.IMAGE_UNDERSTANDING -> multimodalStatus()
        DemoCapabilityId.FILE_SUPER_RESOLUTION -> videoStatus()
        DemoCapabilityId.PLAYBACK_ENHANCEMENT -> DemoCapabilityStatus(
            DemoCapabilityAvailabilityKind.READY,
            "CMP 内嵌实时播放器；增强选项由当前可用的 SDK 逐帧后端提供",
        )
        DemoCapabilityId.VIDEO_UNDERSTANDING ->
            videoUnderstandingHost?.model?.state?.let(::multimodalCapabilityStatus)
                ?: DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_HOST, "视频理解 Host 未接入")
        DemoCapabilityId.IDENTITY_LIVENESS -> identityCapabilityStatus(identityModel.state)
    }

    private fun unifiedModelSetup(id: DemoCapabilityId): UnifiedDemoModelActions? = when (id) {
        DemoCapabilityId.FILE_SUPER_RESOLUTION -> (if (::videoHost.isInitialized) videoHost else null)?.let { host ->
            object : UnifiedDemoModelActions {
                override val status get() = host.videoProfileDescription
                override val busy get() = host.model.state.importing
                override val canPrepare get() = host.canImportVideoModel
                override fun prepare() = host.importVideoModel()
                override fun cancel() { videoImport?.cancel() }
            }
        }
        DemoCapabilityId.IMAGE_UNDERSTANDING, DemoCapabilityId.VIDEO_UNDERSTANDING ->
            multimodalHost?.takeIf {
                it.supportsModelSetup &&
                    (id == DemoCapabilityId.IMAGE_UNDERSTANDING || videoUnderstandingHost?.model?.showBackendPicker == true)
            }?.let { host ->
            object : UnifiedDemoModelActions {
                override val status get() = host.modelSetupStatus ?: when {
                    host.model.state.refreshing -> "正在检查本地模型…"
                    host.model.state.available -> "模型已安装，可返回能力页体验或重新导入"
                    else -> "尚未导入模型，可准备本机模型包"
                }
                override val busy get() = host.modelSetupBusy
                override val canPrepare get() = !host.modelSetupBusy &&
                    host.model.state.controlsEnabled &&
                    videoUnderstandingHost?.model?.state?.controlsEnabled != false
                override fun prepare() = host.selectModelBundle()
                override fun cancel() = host.cancelModelSetup()
            }
        }
        DemoCapabilityId.IDENTITY_LIVENESS -> identityRuntime?.let { runtime ->
            object : UnifiedDemoModelActions {
                override val status get() = runtime.status
                override val busy get() = runtime.busy
                override val canPrepare get() = !runtime.backendReady && !runtime.busy
                override fun prepare() = runtime.importModels()
                override fun cancel() = Unit
            }
        }
        else -> null
    }

    private fun speechStatus(state: SpeechBackendState): DemoCapabilityStatus = when {
        state.backends.isEmpty() && state.failure == null -> DemoCapabilityStatus(DemoCapabilityAvailabilityKind.NOT_QUERIED)
        state.backends.any { it.status == CapabilityStatus.AVAILABLE } -> DemoCapabilityStatus(DemoCapabilityAvailabilityKind.READY)
        else -> DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_BACKEND, state.failure?.reason)
    }

    private fun multimodalStatus(): DemoCapabilityStatus {
        val host = multimodalHost ?: return DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_HOST, "图像理解 Host 未接入")
        return multimodalCapabilityStatus(host.model.state)
    }

    private fun videoStatus(): DemoCapabilityStatus = when {
        videoHost.model.state.descriptors.any { it.info.status == CapabilityStatus.AVAILABLE } ->
            DemoCapabilityStatus(DemoCapabilityAvailabilityKind.READY)
        videoHost.model.state.descriptors.isEmpty() && videoHost.model.state.queryFailure == null ->
            DemoCapabilityStatus(DemoCapabilityAvailabilityKind.NOT_QUERIED)
        else -> DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_BACKEND, videoHost.model.state.queryFailure?.reason)
    }

    override fun selectPhoto() {
        stopCamera()
        faceModel.cancel()
        photoPicker.launch("image/*")
    }

    private fun enqueueBitmapDetection(bitmap: Bitmap, rotation: Int = 0, streaming: Boolean = false, onDone: () -> Unit = {}) {
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                val out = File.createTempFile("face-", ".png", cacheDir)
                val target = if (rotation == 0) bitmap else Bitmap.createBitmap(
                    bitmap,
                    0,
                    0,
                    bitmap.width,
                    bitmap.height,
                    Matrix().apply { postRotate(rotation.toFloat()) },
                    true,
                )
                out.outputStream().use { target.compress(Bitmap.CompressFormat.PNG, 100, it) }
                out
            }
            val ref = UUID.randomUUID().toString()
            faceInputs[ref] = file to onDone
            if (streaming) faceModel.detectFrame(ref) else faceModel.detect(ref)
        }
    }

    private fun loadPhoto(uri: Uri) {
        lifecycleScope.launch {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "invalid image" }
                    val options = BitmapFactory.Options().apply { inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight) }
                    val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: error("invalid image")
                    val orientation = contentResolver.openFileDescriptor(uri, "r")?.use {
                        ExifInterface(it.fileDescriptor).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                    } ?: ExifInterface.ORIENTATION_NORMAL
                    val matrix = Matrix()
                    when (orientation) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(-1f, -1f)
                        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
                        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
                    }
                    Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                }
                photo = bitmap
                result = null
                report = null
                enqueueBitmapDetection(bitmap)
            } catch (error: Exception) {
                message = error.message
            }
        }
    }

    override fun startCamera() {
        cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun enableCamera() {
        stopCamera()
        cameraRunning = true
        previewView?.let { bindCamera(it) }
    }

    private fun bindCamera(view: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!cameraRunning) return@addListener
            try {
                provider = future.get()
                provider?.unbindAll()
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setTargetResolution(android.util.Size(640, 480))
                    .build()
                analysis.setAnalyzer(cameraExecutor) { frame ->
                    try {
                        val bitmap = frame.toBitmap()
                        val rotation = frame.imageInfo.rotationDegrees
                        lifecycleScope.launch(Dispatchers.Main.immediate) {
                            if (cameraRunning) enqueueBitmapDetection(bitmap, rotation, streaming = true) { frame.close() }
                            else frame.close()
                        }
                    } catch (_: Exception) {
                        frame.close()
                    }
                }
                provider?.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
            } catch (error: Exception) {
                message = error.message
                cameraRunning = false
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun stopCamera() {
        cameraRunning = false
        provider?.unbindAll()
        result = null
        benchmark?.cancel()
        benchmark = null
    }

    override fun runBenchmark() {
        stopCamera()
        faceModel.cancel()
        val bitmap = photo ?: run { message = "先选择图片"; return }
        benchmark = lifecycleScope.launch {
            try {
                val warm = mutableListOf<Double>()
                val samples = mutableListOf<Double>()
                repeat(35) { index ->
                    ensureActive()
                    val start = System.nanoTime()
                    detector.detect(ImageInput(bitmap))
                    val elapsed = (System.nanoTime() - start) / 1e6
                    if (index < 5) warm += elapsed else samples += elapsed
                }
                val bytes = ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                report = JSONObject()
                    .put("schemaVersion", 1)
                    .put("runId", UUID.randomUUID().toString())
                    .put("device", Build.MODEL)
                    .put("OS", Build.VERSION.RELEASE)
                    .put("sdkCommit", BuildConfig.ODAI_SDK_COMMIT)
                    .put("capability", "face")
                    .put("actualBackend", faceModel.backendLabel)
                    .put("fixtureHash", hash)
                    .put("units", "ms")
                    .put("timingsMs", JSONObject().put("warmup", JSONArray(warm)).put("inference", JSONArray(samples)))
                    .toString(2)
                message = "Benchmark 完成：5 次预热，30 次采样"
            } catch (_: CancellationException) {
                message = "Benchmark 已取消"
            } catch (error: Exception) {
                message = error.message
            }
        }
    }

    override fun exportReport(json: String) {
        report = json
        reportPicker.launch("odai-benchmark.json")
    }

    private fun exportVideo(reference: String, share: Boolean) {
        val source = videoHost.model.outputPath(reference)?.let(::File) ?: File(reference)
        val reader = try { source.inputStream() } catch (_: Exception) { message = "无法读取视频结果"; return }
        @OptIn(ExperimentalCoroutinesApi::class)
        lifecycleScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                val copy = withContext(Dispatchers.IO) { VideoOutputExport.snapshot(reader, File(cacheDir, "video-exports")) }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.videooutputs", copy)
                val intent = if (share) Intent(Intent.ACTION_SEND).apply { type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, uri) }
                else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newRawUri("Video result", uri)
                startActivity(if (share) Intent.createChooser(intent, "分享视频") else intent)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message = "无法打开或分享视频结果"
            } finally {
                reader.close()
            }
        }
    }

    override fun onStart() {
        if (::playbackHost.isInitialized) playbackHost.foreground()
        if (::voiceHost.isInitialized && (unifiedModel?.route as? UnifiedDemoRoute.Capability)?.id == DemoCapabilityId.VOICE_EFFECTS) voiceHost.foreground()
        if (::videoHost.isInitialized) videoHost.foreground()
        super.onStart()
        speechHostState?.onForeground()
        multimodalHost?.onForeground()
        videoUnderstandingHost?.onForeground()
        if (!identityModel.state.busy) identityModel.refreshBackends()
    }

    override fun onStop() {
        if (::playbackHost.isInitialized) playbackHost.background()
        if (::voiceHost.isInitialized) voiceHost.background()
        identityRuntime?.stop()
        speechHostState?.onBackground()
        if (::videoHost.isInitialized) videoHost.background(preservePicker = videoPickerReply != null || videoImport?.isActive == true)
        multimodalHost?.background(preservePicker = multimodalPickerReply != null || multimodalImport?.isActive == true)
        videoUnderstandingHost?.background(preservePicker = multimodalPickerReply != null || multimodalImport?.isActive == true)
        super.onStop()
        if (::faceModel.isInitialized) { stopCamera(); faceModel.cancel() }
    }

    override fun onDestroy() {
        if (::playbackHost.isInitialized) playbackHost.close()
        if (::voiceHost.isInitialized) voiceHost.close()
        identityRuntime?.close()
        identityModel.close()
        multimodalPickerReply = null; multimodalPickerFailure = null; multimodalPickerVideo = false
        multimodalImport?.cancel(); multimodalHost?.close(); videoUnderstandingHost?.close()
        speechHostState?.close()
        if (::videoHost.isInitialized) videoHost.close()
        videoPickerReply = null; videoImport?.cancel()
        speechPermissionGate.clear()
        if (::faceModel.isInitialized) faceModel.close()
        faceInputs.values.toList().forEach { (file, done) -> runCatching { file.delete() }; done() }
        faceInputs.clear()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
