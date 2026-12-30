/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.ondeviceai.kmp.multimodal.mlx

import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.MultimodalGenerationEvent
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SYNTHETIC_MODEL_DIR = "/synthetic/model"
private const val SYNTHETIC_IMAGE = "/synthetic/input.png"
private const val SYNTHETIC_VIDEO = "/synthetic/input.mp4"
private const val SYNTHETIC_PROMPT = "synthetic prompt"
private const val SYNTHETIC_OUTPUT = "synthetic output"
private const val SYNTHETIC_PARTIAL = "synthetic partial"
private const val SYNTHETIC_MODEL_ID = "synthetic-model"
private const val SYNTHETIC_MODEL_REVISION = "synthetic-model-rev"
private const val SYNTHETIC_RUNTIME_REVISION = "synthetic-runtime-rev"

private const val FAKE_STATUS_OK = 0
private const val FAKE_STATUS_CANCELLED = 4

private typealias CString = CPointer<ByteVar>?
private typealias Handle = COpaquePointer?
private typealias UpdateFn = CFunction<(Handle, Int, CString) -> Unit>
private typealias DoneFn = CFunction<(Handle, Int, CString, CString, CString, CString) -> Unit>
private typealias RuntimeCreate = CFunction<(CString) -> Handle>
private typealias RuntimeRelease = CFunction<(Handle) -> Unit>
private typealias OperationStart = CFunction<(
    Handle, Int, CString, CString, Int, Handle, CPointer<UpdateFn>?, CPointer<DoneFn>,
) -> Handle>
private typealias VideoStart = CFunction<(
    Handle, CString, CString, Int, Handle, CPointer<UpdateFn>?, CPointer<DoneFn>,
) -> Handle>
private typealias HandleOperation = CFunction<(Handle) -> Unit>

private enum class FakeMode { RETURN_NULL, SYNC_SUCCESS, UPDATE_CANCEL }

/**
 * Global fake native state used by staticCFunction trampolines. All phases are driven from a
 * single test on the single Kotlin/Native thread, so these globals are never accessed concurrently.
 */
private object FakeNative {
    // Opaque sentinels; never dereferenced.
    val libraryToken: COpaquePointer = staticCFunction(::fakeReleaseRuntime).reinterpret<ByteVar>()
    val runtimeToken: COpaquePointer = staticCFunction(::fakeReleaseRuntime).reinterpret<ByteVar>()
    val taskToken: COpaquePointer = staticCFunction(::fakeReleaseRuntime).reinterpret<ByteVar>()

    var mode: FakeMode = FakeMode.RETURN_NULL
    var loadAttempts: Int = 0
    var createCalls: Int = 0
    var releaseRuntimeCalls: Int = 0
    var videoStartAvailable: Boolean = true
    var startCalls: Int = 0
    var imageGenerationCalls: Int = 0
    var videoStartCalls: Int = 0
    var cancelCalls: Int = 0
    var releaseOperationCalls: Int = 0
    var updateCalls: Int = 0
    var doneCalls: Int = 0
    var lastModelSource: String? = null
    var lastOperation: Int = -1
    var lastImage: String? = null
    var lastPrompt: String? = null
    var lastMaxTokens: Int = -1
    var lastVideoPath: String? = null
    var lastVideoPrompt: String? = null
    var lastVideoMaxTokens: Int = -1

    private var ctx: Handle = null
    private var update: CPointer<UpdateFn>? = null
    private var done: CPointer<DoneFn>? = null

    fun reset(mode: FakeMode) {
        this.mode = mode
        loadAttempts = 0
        createCalls = 0
        releaseRuntimeCalls = 0
        videoStartAvailable = true
        startCalls = 0
        imageGenerationCalls = 0
        videoStartCalls = 0
        cancelCalls = 0
        releaseOperationCalls = 0
        updateCalls = 0
        doneCalls = 0
        lastModelSource = null
        lastOperation = -1
        lastImage = null
        lastPrompt = null
        lastMaxTokens = -1
        lastVideoPath = null
        lastVideoPrompt = null
        lastVideoMaxTokens = -1
        ctx = null
        update = null
        done = null
    }

    fun bind(ctx: Handle, update: CPointer<UpdateFn>?, done: CPointer<DoneFn>) {
        this.ctx = ctx
        this.update = update
        this.done = done
    }

    fun emitUpdate(sequence: Int, text: String) {
        val fn = update ?: return
        updateCalls++
        memScoped {
            fn.invoke(ctx, sequence, text.cstr.getPointer(this))
        }
    }

    fun emitDone(
        status: Int,
        text: String? = null,
        modelId: String? = null,
        modelRevision: String? = null,
        runtimeRevision: String? = null,
    ) {
        val fn = done ?: return
        doneCalls++
        memScoped {
            fn.invoke(
                ctx,
                status,
                text?.cstr?.getPointer(this),
                modelId?.cstr?.getPointer(this),
                modelRevision?.cstr?.getPointer(this),
                runtimeRevision?.cstr?.getPointer(this),
            )
        }
    }
}

private fun fakeCreateRuntime(modelSource: CString): Handle {
    FakeNative.createCalls++
    FakeNative.lastModelSource = modelSource?.toKString()
    return FakeNative.runtimeToken
}

private fun fakeReleaseRuntime(runtime: Handle) {
    FakeNative.releaseRuntimeCalls++
}

private fun fakeStartOperation(
    runtime: Handle,
    operation: Int,
    image: CString,
    prompt: CString,
    maxTokens: Int,
    ctx: Handle,
    update: CPointer<UpdateFn>?,
    done: CPointer<DoneFn>,
): Handle {
    FakeNative.startCalls++
    FakeNative.lastOperation = operation
    if (operation == 1) FakeNative.imageGenerationCalls++
    return fakeGenerate(image?.toKString(), prompt?.toKString(), maxTokens, ctx, update, done)
}

private fun fakeStartVideo(
    runtime: Handle,
    video: CString,
    prompt: CString,
    maxTokens: Int,
    ctx: Handle,
    update: CPointer<UpdateFn>?,
    done: CPointer<DoneFn>,
): Handle {
    FakeNative.videoStartCalls++
    FakeNative.lastVideoPath = video?.toKString()
    FakeNative.lastVideoPrompt = prompt?.toKString()
    FakeNative.lastVideoMaxTokens = maxTokens
    return fakeGenerate(FakeNative.lastVideoPath, FakeNative.lastVideoPrompt, maxTokens, ctx, update, done)
}

private fun fakeGenerate(
    path: String?,
    prompt: String?,
    maxTokens: Int,
    ctx: Handle,
    update: CPointer<UpdateFn>?,
    done: CPointer<DoneFn>,
): Handle {
    FakeNative.lastImage = path
    FakeNative.lastPrompt = prompt
    FakeNative.lastMaxTokens = maxTokens
    if (FakeNative.mode != FakeMode.RETURN_NULL) FakeNative.bind(ctx, update, done)
    return when (FakeNative.mode) {
        FakeMode.RETURN_NULL -> null
        FakeMode.SYNC_SUCCESS -> {
            FakeNative.emitUpdate(sequence = 0, text = SYNTHETIC_PARTIAL)
            FakeNative.emitDone(
                status = FAKE_STATUS_OK,
                text = SYNTHETIC_OUTPUT,
                modelId = SYNTHETIC_MODEL_ID,
                modelRevision = SYNTHETIC_MODEL_REVISION,
                runtimeRevision = SYNTHETIC_RUNTIME_REVISION,
            )
            FakeNative.taskToken
        }
        FakeMode.UPDATE_CANCEL -> {
            FakeNative.emitUpdate(sequence = 0, text = SYNTHETIC_PARTIAL)
            FakeNative.taskToken
        }
    }
}

private fun fakeCancelOperation(operation: Handle) {
    FakeNative.cancelCalls++
    FakeNative.emitDone(status = FAKE_STATUS_CANCELLED)
}

private fun fakeReleaseOperation(operation: Handle) {
    FakeNative.releaseOperationCalls++
}

private fun fakeApi(): NativeApi = NativeApi(
    handle = FakeNative.libraryToken,
    createRuntime = staticCFunction(::fakeCreateRuntime),
    releaseRuntime = staticCFunction(::fakeReleaseRuntime),
    startOperation = staticCFunction(::fakeStartOperation),
    cancelOperation = staticCFunction(::fakeCancelOperation),
    releaseOperation = staticCFunction(::fakeReleaseOperation),
    startVideo = if (FakeNative.videoStartAvailable) staticCFunction(::fakeStartVideo) else null,
)

class MlxMultimodalBackendTest {
    @Test
    fun fakeNativeLifecycle(): Unit = runBlocking {
        val request = MultimodalImageRequest(
            imagePath = SYNTHETIC_IMAGE,
            prompt = SYNTHETIC_PROMPT,
            maxOutputTokens = 4,
        )

        // (1) A null start must not poison subsequent calls, and a synchronous terminal is valid.
        FakeNative.reset(FakeMode.RETURN_NULL)
        val provider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { true },
            libraryLoader = {
                FakeNative.loadAttempts++
                fakeApi()
            },
        )
        val nullStart = runCatching { provider.generateImage(request, null) }
        assertEquals("native operation_start returned null", nullStart.exceptionOrNull()?.message)
        assertEquals(1, FakeNative.startCalls)
        assertEquals(0, FakeNative.cancelCalls)
        assertEquals(0, FakeNative.releaseOperationCalls)
        assertEquals(SYNTHETIC_MODEL_DIR, FakeNative.lastModelSource)

        FakeNative.mode = FakeMode.SYNC_SUCCESS
        val availability = provider.availability()
        assertEquals(CapabilityStatus.AVAILABLE, availability.status)
        assertNull(availability.unavailableReason)
        assertEquals(1, FakeNative.doneCalls)

        val firstSuccess = provider.generateImage(request, onUpdate = {})
        assertEquals(SYNTHETIC_OUTPUT, firstSuccess.text)
        assertEquals(SYNTHETIC_MODEL_ID, firstSuccess.model.modelId)
        assertEquals(SYNTHETIC_MODEL_REVISION, firstSuccess.model.modelRevision)
        assertEquals(SYNTHETIC_RUNTIME_REVISION, firstSuccess.model.runtimeRevision)
        assertEquals(1, FakeNative.createCalls, "runtime is reused after a null start")
        assertEquals(2, FakeNative.releaseOperationCalls)
        assertEquals(SYNTHETIC_IMAGE, FakeNative.lastImage)
        assertEquals(SYNTHETIC_PROMPT, FakeNative.lastPrompt)
        assertEquals(4, FakeNative.lastMaxTokens)

        val client = MultimodalClient(listOf(provider))
        val events = client.generateImageAsFlow(request).toList()
        assertEquals(2, events.size)
        val update = events[0] as MultimodalGenerationEvent.Update
        assertEquals(SYNTHETIC_PARTIAL, update.update.text)
        val completed = events[1] as MultimodalGenerationEvent.Completed
        assertEquals(SYNTHETIC_OUTPUT, completed.result.text)
        client.close()
        assertEquals(1, FakeNative.releaseRuntimeCalls)

        // (2) Cancellation from update requests native cancel, drains one terminal, releases once.
        FakeNative.reset(FakeMode.UPDATE_CANCEL)
        val cancelProvider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { true },
            libraryLoader = { fakeApi() },
        )
        val cancelJob = Job()
        var cancellation: Throwable? = null
        val child = launch(cancelJob) {
            try {
                cancelProvider.generateImage(request, onUpdate = { cancelJob.cancel() })
            } catch (t: Throwable) {
                cancellation = t
            }
        }
        child.join()
        assertTrue(cancellation is CancellationException, "update cancellation must propagate")
        assertEquals(1, FakeNative.updateCalls)
        assertEquals(1, FakeNative.cancelCalls)
        assertEquals(1, FakeNative.doneCalls)
        assertEquals(1, FakeNative.releaseOperationCalls, "released exactly once before retry")

        FakeNative.mode = FakeMode.SYNC_SUCCESS
        val retry = cancelProvider.generateImage(request, null)
        assertEquals(SYNTHETIC_OUTPUT, retry.text)
        assertEquals(2, FakeNative.startCalls)
        assertEquals(1, FakeNative.cancelCalls)
        assertEquals(2, FakeNative.doneCalls)
        assertEquals(2, FakeNative.releaseOperationCalls)
        cancelProvider.close()
        assertEquals(1, FakeNative.releaseRuntimeCalls)

        // (3) The injected system-version gate prevents any component load.
        FakeNative.reset(FakeMode.SYNC_SUCCESS)
        val oldOsProvider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { false },
            libraryLoader = {
                FakeNative.loadAttempts++
                fakeApi()
            },
        )
        val blockedAvailability = oldOsProvider.availability()
        assertEquals(CapabilityStatus.UNAVAILABLE, blockedAvailability.status)
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, blockedAvailability.unavailableReason)
        val blockedGenerate = runCatching { oldOsProvider.generateImage(request, null) }
        assertTrue(blockedGenerate.exceptionOrNull() is OnDeviceAIError.BackendUnavailable)
        assertEquals(0, FakeNative.loadAttempts)
        assertEquals(0, FakeNative.createCalls)
        assertEquals(0, FakeNative.startCalls)
    }

    @Test
    fun legacyRuntimeKeepsImageAndRejectsVideo(): Unit = runBlocking {
        FakeNative.reset(FakeMode.SYNC_SUCCESS)
        FakeNative.videoStartAvailable = false
        val provider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { true },
            libraryLoader = { fakeApi() },
        )
        val availability = provider.availability()
        assertEquals(CapabilityStatus.AVAILABLE, availability.status)
        assertEquals(false, provider.supportsVideo)
        val imageRequest = MultimodalImageRequest(SYNTHETIC_IMAGE, SYNTHETIC_PROMPT, 4)
        assertEquals(SYNTHETIC_OUTPUT, provider.generateImage(imageRequest, null).text)
        assertEquals(SYNTHETIC_IMAGE, FakeNative.lastImage)
        assertEquals(1, FakeNative.imageGenerationCalls)

        val videoRequest = MultimodalVideoRequest(SYNTHETIC_VIDEO, SYNTHETIC_PROMPT, 8)
        val direct = runCatching { provider.generateVideo(videoRequest, null) }.exceptionOrNull()
        assertTrue(direct is OnDeviceAIError.UnsupportedOption)
        val client = MultimodalClient(listOf(provider))
        val viaClient = runCatching { client.generateVideo(videoRequest) }.exceptionOrNull()
        assertTrue(viaClient is OnDeviceAIError.UnsupportedOption)
        val viaFlow = runCatching { client.generateVideoAsFlow(videoRequest).toList() }.exceptionOrNull()
        assertTrue(viaFlow is OnDeviceAIError.UnsupportedOption)
        assertEquals(0, FakeNative.videoStartCalls)
        assertEquals(1, FakeNative.imageGenerationCalls)
        client.close()
        assertEquals(false, provider.supportsVideo)
    }

    @Test
    fun updatedRuntimeDispatchesVideoAndFlow(): Unit = runBlocking {
        FakeNative.reset(FakeMode.SYNC_SUCCESS)
        val provider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { true },
            libraryLoader = { fakeApi() },
        )
        assertEquals(false, provider.supportsVideo, "flag starts false without availability query")
        assertEquals(CapabilityStatus.AVAILABLE, provider.availability().status)
        assertTrue(provider.supportsVideo)
        val request = MultimodalVideoRequest(SYNTHETIC_VIDEO, "describe video", 16)
        val direct = provider.generateVideo(request, null)
        assertEquals(SYNTHETIC_OUTPUT, direct.text)
        assertEquals(SYNTHETIC_MODEL_ID, direct.model.modelId)
        assertEquals(1, FakeNative.videoStartCalls)
        assertEquals(SYNTHETIC_VIDEO, FakeNative.lastVideoPath)
        assertEquals("describe video", FakeNative.lastVideoPrompt)
        assertEquals(16, FakeNative.lastVideoMaxTokens)

        val relative = runCatching {
            provider.generateVideo(MultimodalVideoRequest("relative.mp4", SYNTHETIC_PROMPT, 4), null)
        }.exceptionOrNull()
        assertTrue(relative is OnDeviceAIError.InvalidInput)
        assertEquals(1, FakeNative.videoStartCalls)

        val client = MultimodalClient(listOf(provider))
        val events = client.generateVideoAsFlow(request).toList()
        assertEquals(2, events.size)
        val update = events[0] as MultimodalGenerationEvent.Update
        assertEquals(SYNTHETIC_PARTIAL, update.update.text)
        val completed = events[1] as MultimodalGenerationEvent.Completed
        assertEquals(SYNTHETIC_OUTPUT, completed.result.text)
        assertEquals(SYNTHETIC_MODEL_ID, completed.result.model.modelId)
        assertEquals(2, FakeNative.videoStartCalls)
        assertEquals(SYNTHETIC_VIDEO, FakeNative.lastVideoPath)
        assertEquals("describe video", FakeNative.lastVideoPrompt)
        assertEquals(16, FakeNative.lastVideoMaxTokens)
        assertEquals(0, FakeNative.imageGenerationCalls)
        client.close()
        assertEquals(false, provider.supportsVideo)
    }

    @Test
    fun videoCancelAndRetry(): Unit = runBlocking {
        FakeNative.reset(FakeMode.UPDATE_CANCEL)
        val provider = MlxBackendProvider(
            modelSourceDirectory = SYNTHETIC_MODEL_DIR,
            osVersionAtLeast18 = { true },
            libraryLoader = { fakeApi() },
        )
        val request = MultimodalVideoRequest(SYNTHETIC_VIDEO, SYNTHETIC_PROMPT, 8)
        var cancellation: Throwable? = null
        val child = launch {
            val cancelJob = checkNotNull(coroutineContext[Job])
            try {
                provider.generateVideo(request, onUpdate = { cancelJob.cancel() })
            } catch (t: Throwable) {
                cancellation = t
            }
        }
        child.join()
        assertTrue(cancellation is CancellationException)
        assertEquals(1, FakeNative.cancelCalls)
        assertEquals(1, FakeNative.releaseOperationCalls)

        FakeNative.mode = FakeMode.SYNC_SUCCESS
        val retry = provider.generateVideo(request, null)
        assertEquals(SYNTHETIC_OUTPUT, retry.text)
        assertEquals(2, FakeNative.videoStartCalls)
        assertEquals(2, FakeNative.releaseOperationCalls)
        provider.close()
        assertEquals(1, FakeNative.releaseRuntimeCalls)
    }
}
