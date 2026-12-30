/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.ondeviceai.kmp.multimodal.mlx

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import io.ondeviceai.kmp.multimodal.MultimodalModelIdentity
import io.ondeviceai.kmp.multimodal.MultimodalTextPayload
import io.ondeviceai.kmp.multimodal.MultimodalTextUpdate
import kotlin.concurrent.Volatile
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSProcessInfo
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym

private const val FRAMEWORK_RELATIVE_PATH = "/ODAIKitMLXRuntime.framework/ODAIKitMLXRuntime"

private const val OP_AVAILABILITY = 0
private const val OP_IMAGE = 1
private const val OP_CLOSE = 2

private const val STATUS_OK = 0
private const val STATUS_MISSING_ASSETS = 1
private const val STATUS_UNSUPPORTED_DEVICE = 2
private const val STATUS_CANCELLED = 4
private const val STATUS_INVALID_INPUT = 5
private const val STATUS_CLOSED = 6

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

internal class NativeApi(
    val handle: COpaquePointer,
    val createRuntime: CPointer<RuntimeCreate>,
    val releaseRuntime: CPointer<RuntimeRelease>,
    val startOperation: CPointer<OperationStart>,
    val cancelOperation: CPointer<HandleOperation>,
    val releaseOperation: CPointer<HandleOperation>,
    val startVideo: CPointer<VideoStart>? = null,
)

private data class NativeReply(
    val status: Int,
    val text: String?,
    val modelId: String?,
    val modelRevision: String?,
    val runtimeRevision: String?,
)

private class CallbackContext(val onUpdate: ((MultimodalTextUpdate) -> Unit)?) {
    val terminal = CompletableDeferred<NativeReply>()
    @Volatile
    var firstCallbackException: Throwable? = null
        private set

    /** Must not throw: no Throwable may cross the C ABI callback boundary. */
    fun recordCallbackException(error: Throwable) {
        if (firstCallbackException == null) firstCallbackException = error
    }
}

/** Copies borrowed UTF-8 within the C callback and guarantees no Throwable escapes it. */
private fun decodeBorrowedCString(value: CString): String? {
    if (value == null) return null
    val raw = try {
        value.toKString()
    } catch (e: Throwable) {
        return null
    }
    return if (raw.indexOf('\u0000') >= 0) raw.replace("\u0000", "") else raw
}

/**
 * Update callback contract: must be non-blocking and must not throw; exceptions are recorded
 * and rethrown after the native terminal callback, before operation disposal.
 */
private fun onNativeUpdate(ctx: Handle, sequence: Int, text: CString) {
    val context = try {
        ctx?.asStableRef<CallbackContext>()?.get()
    } catch (e: Throwable) {
        return
    } ?: return
    val copy = try {
        decodeBorrowedCString(text)
    } catch (e: Throwable) {
        context.recordCallbackException(e)
        return
    }
    if (sequence < 0 || copy == null) return
    try {
        context.onUpdate?.invoke(MultimodalTextUpdate(sequence, copy))
    } catch (e: Throwable) {
        context.recordCallbackException(e)
    }
}

/** Terminal callback: never throws across C ABI; conversion errors fail the terminal deferred. */
private fun onNativeDone(
    ctx: Handle,
    status: Int,
    text: CString,
    modelId: CString,
    modelRevision: CString,
    runtimeRevision: CString,
) {
    val context = try {
        ctx?.asStableRef<CallbackContext>()?.get()
    } catch (e: Throwable) {
        return
    } ?: return
    val reply = try {
        NativeReply(
            status = status,
            text = decodeBorrowedCString(text),
            modelId = decodeBorrowedCString(modelId),
            modelRevision = decodeBorrowedCString(modelRevision),
            runtimeRevision = decodeBorrowedCString(runtimeRevision),
        )
    } catch (e: Throwable) {
        context.terminal.completeExceptionally(e)
        return
    }
    context.terminal.complete(reply)
}

/** Attaches a secondary failure without ever self-suppressing the primary exception. */
private fun Throwable.addSuppressedUnlessSelf(error: Throwable) {
    if (this !== error) addSuppressed(error)
}

private fun isIos18OrNewer(): Boolean =
    NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion >= 18 }

public enum class MlxRuntimeLoadState {
    NOT_ATTEMPTED,
    LOADED,
    MISSING_FRAMEWORK,
    DLOPEN_FAILED,
    ABI_MISMATCH,
}

private sealed interface NativeLoadResult {
    data class Loaded(val api: NativeApi) : NativeLoadResult
    data class Failed(val state: MlxRuntimeLoadState) : NativeLoadResult
}

private fun resolveApi(handle: COpaquePointer): NativeApi? {
    val create = dlsym(handle, "odai_mlx_runtime_create_v1")?.reinterpret<RuntimeCreate>()
    val release = dlsym(handle, "odai_mlx_runtime_release_v1")?.reinterpret<RuntimeRelease>()
    val start = dlsym(handle, "odai_mlx_operation_start_v1")?.reinterpret<OperationStart>()
    val cancel = dlsym(handle, "odai_mlx_operation_cancel_v1")?.reinterpret<HandleOperation>()
    val opRelease = dlsym(handle, "odai_mlx_operation_release_v1")?.reinterpret<HandleOperation>()
    if (create == null || release == null || start == null || cancel == null || opRelease == null) {
        return null
    }
    // Optional additive v1 symbol: legacy runtimes remain image-usable without it.
    val video = dlsym(handle, "odai_mlx_video_start_v1")?.reinterpret<VideoStart>()
    return NativeApi(handle, create, release, start, cancel, opRelease, video)
}

/** Process-wide single loader: dlopen is retained for process lifetime, never dlclosed. */
internal object NativeRuntimeLoader {
    private val mutex = Mutex()
    @Volatile
    private var result: NativeLoadResult? = null

    suspend fun load(): NativeApi? = mutex.withLock {
        (result ?: loadOnce().also { result = it })
            .let { (it as? NativeLoadResult.Loaded)?.api }
    }

    fun state(): MlxRuntimeLoadState = when (val cached = result) {
        null -> MlxRuntimeLoadState.NOT_ATTEMPTED
        is NativeLoadResult.Loaded -> MlxRuntimeLoadState.LOADED
        is NativeLoadResult.Failed -> cached.state
    }

    private fun loadOnce(): NativeLoadResult {
        val path = NSBundle.mainBundle.privateFrameworksPath
            ?.let { it + FRAMEWORK_RELATIVE_PATH }
            ?: return NativeLoadResult.Failed(MlxRuntimeLoadState.MISSING_FRAMEWORK)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) {
            return NativeLoadResult.Failed(MlxRuntimeLoadState.MISSING_FRAMEWORK)
        }
        val handle = dlopen(path, RTLD_NOW or RTLD_LOCAL)
            ?: return NativeLoadResult.Failed(MlxRuntimeLoadState.DLOPEN_FAILED)
        return resolveApi(handle)?.let { NativeLoadResult.Loaded(it) }
            ?: NativeLoadResult.Failed(MlxRuntimeLoadState.ABI_MISMATCH)
    }
}

private fun rejectEmbeddedNul(value: String, name: String) {
    if (value.indexOf('\u0000') >= 0) {
        throw OnDeviceAIError.InvalidInput("$name must not contain embedded NUL")
    }
}

public object MlxMultimodalBackend {
    public const val BACKEND_ID: String = "mlx.smolvlm2-500m"

    /** Cached native runtime load state; never exposes private framework paths. */
    public fun runtimeLoadState(): MlxRuntimeLoadState =
        if (isIos18OrNewer()) NativeRuntimeLoader.state() else MlxRuntimeLoadState.NOT_ATTEMPTED

    /** [modelSourceDirectory] is an absolute local directory; no dynamic library or model is loaded here. */
    public fun create(modelSourceDirectory: String): MultimodalBackendProvider {
        if (modelSourceDirectory.isBlank() || !modelSourceDirectory.startsWith("/")) {
            throw OnDeviceAIError.InvalidInput("modelSourceDirectory must be an absolute local path")
        }
        rejectEmbeddedNul(modelSourceDirectory, "modelSourceDirectory")
        return MlxBackendProvider(modelSourceDirectory)
    }
}

internal class MlxBackendProvider(
    private val modelSourceDirectory: String,
    private val osVersionAtLeast18: () -> Boolean = { isIos18OrNewer() },
    private val libraryLoader: suspend () -> NativeApi? = { NativeRuntimeLoader.load() },
) : MultimodalBackendProvider {
    override val backendId: String = MlxMultimodalBackend.BACKEND_ID
    override val engineFamily: String = "mlx"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL

    private val mutex = Mutex()
    private var runtime: Handle = null
    private var usedApi: NativeApi? = null
    private var closed: Boolean = false

    /**
     * Video capability of the currently loaded runtime. Callers should query `availability()`
     * (or `MultimodalClient.isAvailable`) before reading this flag; neither the constructor nor
     * this getter performs dlopen or model loading.
     */
    @Volatile
    private var videoSupported: Boolean = false
    override val supportsVideo: Boolean get() = videoSupported

    private suspend fun resolveApi(): Pair<NativeApi?, UnavailableReason?> {
        if (!osVersionAtLeast18()) return null to UnavailableReason.REQUIRES_OS_VERSION
        if (closed) return null to UnavailableReason.CLOSED
        val api = libraryLoader()
        videoSupported = api?.startVideo != null
        return if (api == null) null to UnavailableReason.BACKEND_NOT_LINKED else api to null
    }

    /** Called only under [mutex] after the gate succeeds. */
    private fun ensureRuntime(api: NativeApi): Handle {
        runtime?.let { return it }
        val created = memScoped {
            api.createRuntime(modelSourceDirectory.cstr.getPointer(this))
        }
        if (created != null) {
            runtime = created
            usedApi = api
        }
        return created
    }

    private suspend fun execute(
        api: NativeApi,
        runtime: Handle,
        operation: Int,
        path: String? = null,
        prompt: String? = null,
        maxTokens: Int = 0,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
        video: Boolean = false,
    ): NativeReply {
        val context = CallbackContext(onUpdate)
        val stable = StableRef.create(context)
        var task: Handle = null
        var primaryFailure: Throwable? = null
        try {
            // A null handle transfers no context; done may already have fired before
            // start returns, so the StableRef is disposed only in the outer finally.
            task = memScoped {
                val cPath = path?.cstr?.getPointer(this)
                val cPrompt = prompt?.cstr?.getPointer(this)
                val cCtx = stable.asCPointer()
                val cUpdate = if (onUpdate != null) staticCFunction(::onNativeUpdate) else null
                val cDone = staticCFunction(::onNativeDone)
                if (video) {
                    val startVideo = api.startVideo
                        ?: throw OnDeviceAIError.UnsupportedOption(
                            "media", "$backendId does not support video input",
                        )
                    startVideo(runtime, cPath, cPrompt, maxTokens, cCtx, cUpdate, cDone)
                } else {
                    api.startOperation(
                        runtime,
                        operation,
                        cPath,
                        cPrompt,
                        maxTokens,
                        cCtx,
                        cUpdate,
                        cDone,
                    )
                }
            }
            val startedTask = task ?: throw IllegalStateException("native operation_start returned null")
            val reply = try {
                context.terminal.await()
            } catch (e: CancellationException) {
                try {
                    withContext(NonCancellable) {
                        if (!context.terminal.isCompleted) {
                            try {
                                api.cancelOperation(startedTask)
                            } catch (cancelFailure: Throwable) {
                                e.addSuppressedUnlessSelf(cancelFailure)
                            }
                        }
                        try {
                            context.terminal.await()
                        } catch (drainFailure: Throwable) {
                            e.addSuppressedUnlessSelf(drainFailure)
                        }
                    }
                } catch (drainFailure: Throwable) {
                    e.addSuppressedUnlessSelf(drainFailure)
                }
                throw e
            }
            if (reply.status != STATUS_OK) {
                when (operation) {
                    OP_IMAGE -> throwGenerationError(reply.status)
                    OP_CLOSE -> error("MLX close failed with native status ${reply.status}")
                }
            }
            return reply
        } catch (e: Throwable) {
            primaryFailure = e
            throw e
        } finally {
            val failure = primaryFailure
            val callbackError = context.firstCallbackException
            var cleanupFailure: Throwable? = null
            try {
                task?.let { api.releaseOperation(it) }
            } catch (e: Throwable) {
                cleanupFailure = e
            } finally {
                // Sole ownership: a non-null handle has delivered its single terminal
                // callback, and a null handle transferred no context at all.
                try {
                    stable.dispose()
                } catch (e: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = e
                    else cleanupFailure.addSuppressedUnlessSelf(e)
                }
            }
            if (failure != null) {
                if (callbackError != null) failure.addSuppressedUnlessSelf(callbackError)
                if (cleanupFailure != null) failure.addSuppressedUnlessSelf(cleanupFailure)
            } else if (cleanupFailure != null) {
                if (callbackError != null) cleanupFailure.addSuppressedUnlessSelf(callbackError)
                throw cleanupFailure
            } else if (callbackError != null) {
                throw callbackError
            }
        }
    }

    private fun availabilityReason(status: Int): UnavailableReason? = when (status) {
        STATUS_OK -> null
        STATUS_MISSING_ASSETS -> UnavailableReason.MISSING_ASSETS
        STATUS_UNSUPPORTED_DEVICE -> UnavailableReason.UNSUPPORTED_DEVICE
        STATUS_CLOSED -> UnavailableReason.CLOSED
        STATUS_CANCELLED -> throw CancellationException("MLX availability cancelled")
        STATUS_INVALID_INPUT -> throw OnDeviceAIError.InvalidInput("invalid MLX availability input")
        else -> throw IllegalStateException("MLX availability failed with native status $status")
    }

    private fun throwGenerationError(status: Int): Nothing = when (status) {
        STATUS_MISSING_ASSETS -> throw OnDeviceAIError.BackendUnavailable(
            backendId, UnavailableReason.MISSING_ASSETS,
        )
        STATUS_UNSUPPORTED_DEVICE -> throw OnDeviceAIError.BackendUnavailable(
            backendId, UnavailableReason.UNSUPPORTED_DEVICE,
        )
        STATUS_CANCELLED -> throw CancellationException("MLX generation cancelled")
        STATUS_INVALID_INPUT -> throw OnDeviceAIError.InvalidInput("invalid MLX generation input")
        STATUS_CLOSED -> throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.CLOSED)
        else -> throw IllegalStateException("MLX generation failed with native status $status")
    }

    override suspend fun availability(): CapabilityBackendInfo = mutex.withLock {
        val (api, gateReason) = resolveApi()
        val reason = gateReason ?: run {
            val rt = ensureRuntime(checkNotNull(api))
            if (rt == null) {
                UnavailableReason.BACKEND_NOT_LINKED
            } else {
                availabilityReason(execute(checkNotNull(api), rt, OP_AVAILABILITY).status)
            }
        }
        CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (reason == null) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            unavailableReason = reason,
            minimumOS = "iOS 18.0",
            offline = true,
            requiresModelAssets = true,
        )
    }

    private suspend fun generate(
        path: String,
        pathName: String,
        prompt: String,
        maxTokens: Int,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
        video: Boolean,
    ): MultimodalTextPayload {
        rejectEmbeddedNul(path, pathName)
        rejectEmbeddedNul(prompt, "prompt")
        return mutex.withLock {
            val (api, gateReason) = resolveApi()
            gateReason?.let { throw OnDeviceAIError.BackendUnavailable(backendId, it) }
            val activeApi = checkNotNull(api)
            if (video && activeApi.startVideo == null) {
                throw OnDeviceAIError.UnsupportedOption("media", "$backendId does not support video input")
            }
            val rt = ensureRuntime(activeApi)
                ?: throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.BACKEND_NOT_LINKED)
            val reply = execute(
                api = activeApi,
                runtime = rt,
                operation = OP_IMAGE, // selects generation status mapping for both media kinds
                path = path,
                prompt = prompt,
                maxTokens = maxTokens,
                onUpdate = onUpdate,
                video = video,
            )
            MultimodalTextPayload(
                text = checkNotNull(reply.text) { "missing MLX generation text" },
                model = MultimodalModelIdentity(
                    modelId = checkNotNull(reply.modelId) { "missing MLX model id" },
                    modelRevision = checkNotNull(reply.modelRevision) { "missing MLX model revision" },
                    runtimeRevision = checkNotNull(reply.runtimeRevision) { "missing MLX runtime revision" },
                ),
            )
        }
    }

    override suspend fun generateImage(
        request: MultimodalImageRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload = generate(
        path = request.imagePath,
        pathName = "imagePath",
        prompt = request.prompt,
        maxTokens = request.maxOutputTokens,
        onUpdate = onUpdate,
        video = false,
    )

    /** Requires an updated runtime with the optional video symbol; older binaries fail with [OnDeviceAIError.UnsupportedOption]. */
    override suspend fun generateVideo(
        request: MultimodalVideoRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        if (!request.videoPath.startsWith("/")) {
            throw OnDeviceAIError.InvalidInput("videoPath must be an absolute local path")
        }
        return generate(
            path = request.videoPath,
            pathName = "videoPath",
            prompt = request.prompt,
            maxTokens = request.maxOutputTokens,
            onUpdate = onUpdate,
            video = true,
        )
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (closed) return@withLock
                closed = true
                videoSupported = false
                val api = usedApi ?: return@withLock
                val rt = runtime ?: return@withLock
                try {
                    execute(api, rt, OP_CLOSE)
                } finally {
                    runtime = null
                    usedApi = null
                    api.releaseRuntime(rt)
                }
            }
        }
    }
}
