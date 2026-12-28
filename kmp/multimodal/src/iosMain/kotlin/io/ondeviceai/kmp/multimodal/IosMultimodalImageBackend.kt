/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * 由 Swift opt-in 宿主提供的多模态图像运行时桥接协议。
 *
 * 所有方法均为非抛出调用；KMP 侧不依赖 MLX，模型资产、推理与生命周期管理均由 Swift 宿主负责。
 * [startImage] 必须始终返回非空的 [IosMultimodalCancellation]，
 * 且必须恰好投递一次终结回调 [IosMultimodalImageCompletion.complete]，
 * 即使 [IosMultimodalCancellation.cancel] 在原生工作开始前被调用。
 */
interface IosMultimodalImageRuntime {
    /** 查询当前运行时可用性，必须恰好回调一次 [completion]。 */
    fun availability(completion: IosMultimodalAvailabilityCompletion)

    /** 启动单图生成；即使请求在启动前或执行中被取消，也必须恰好调用一次终结回调。 */
    fun startImage(
        request: MultimodalImageRequest,
        updates: IosMultimodalUpdateReceiver,
        completion: IosMultimodalImageCompletion,
    ): IosMultimodalCancellation

    /** 关闭运行时并释放模型租约；必须在租约释放完成后调用 [completion]。 */
    fun close(completion: IosMultimodalCloseCompletion)
}

/** 可用性查询回调；[complete] 传入 `null` 表示就绪，非空 [reason] 表示不可用或已关闭。 */
interface IosMultimodalAvailabilityCompletion {
    fun complete(reason: UnavailableReason?)
}

/** 流式累计文本更新回调；终结回调之后或调用方取消之后的迟到更新会被 KMP 侧忽略。 */
interface IosMultimodalUpdateReceiver {
    fun receive(update: MultimodalTextUpdate)
}

/**
 * 单图生成的终结回调。
 *
 * 调用 [complete] 表示原生侧工作与图片输入读取均已结束（包括取消之后）；
 * 传输层必须恰好调用本回调一次，即便 [IosMultimodalCancellation.cancel] 在原生工作开始前被调用。
 * KMP 侧只有在此回调到达后才释放图片输入租约并向调用方传播取消。
 *
 * @param payload 成功时的生成载荷，成功时必须非空。
 * @param reason 不可用或已关闭原因；[payload] 为 `null` 且该值非空时映射为 [OnDeviceAIError.BackendUnavailable]。
 * @param invalidImage 输入图片不合法，映射为 [OnDeviceAIError.InvalidInput]；
 * 其余情况映射为通用的安全 [OnDeviceAIError.PlatformFailure]。
 */
interface IosMultimodalImageCompletion {
    fun complete(
        payload: MultimodalTextPayload?,
        reason: UnavailableReason?,
        invalidImage: Boolean,
    )
}

/** 请求取消句柄；调用 [cancel] 后传输层仍须恰好投递一次 [IosMultimodalImageCompletion]。 */
interface IosMultimodalCancellation {
    fun cancel()
}

/**
 * 关闭终结回调。
 *
 * [complete] 表示原生侧模型租约已释放；[IosMultimodalImageBackend.close] 会等待此回调。
 */
interface IosMultimodalCloseCompletion {
    fun complete()
}

/**
 * 将 opt-in Swift 宿主运行时 [IosMultimodalImageRuntime] 适配为 KMP [MultimodalBackendProvider]。
 *
 * 仅支持单图生成，不提供视频能力；可用性完全由 Swift 回调构造，不在此处硬编码。
 * 取消时会调用 [IosMultimodalCancellation.cancel]，并在 [NonCancellable] 中等待
 * [IosMultimodalImageCompletion.complete] 之后才向上传播取消，
 * 以确保 Kotlin 侧在原生工作与输入读取结束之后才释放输入租约。
 */
class IosMultimodalImageBackend(
    private val runtime: IosMultimodalImageRuntime,
) : MultimodalBackendProvider {
    override val backendId: String = "mlx.smolvlm2-500m"
    override val engineFamily: String = "mlx"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL
    override val supportsVideo: Boolean = false

    override suspend fun availability(): CapabilityBackendInfo {
        val context = currentCoroutineContext()
        context.ensureActive()
        val deferred = CompletableDeferred<UnavailableReason?>()
        runtime.availability(object : IosMultimodalAvailabilityCompletion {
            override fun complete(reason: UnavailableReason?) {
                deferred.complete(reason)
            }
        })
        val reason = deferred.await()
        context.ensureActive()
        return CapabilityBackendInfo(
            backendId = backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (reason == null) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
            unavailableReason = reason,
            minimumOS = null,
            offline = true,
            requiresModelAssets = kind == CapabilityProviderKind.MODEL,
        )
    }

    override suspend fun generateImage(
        request: MultimodalImageRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)?,
    ): MultimodalTextPayload {
        val context = currentCoroutineContext()
        context.ensureActive()
        val callerJob = context.job
        val terminal = CompletableDeferred<NativeImageResult>()
        val updates = object : IosMultimodalUpdateReceiver {
            override fun receive(update: MultimodalTextUpdate) {
                if (callerJob.isActive && !terminal.isCompleted) {
                    runCatching { onUpdate?.invoke(update) }
                }
            }
        }
        val completion = object : IosMultimodalImageCompletion {
            override fun complete(
                payload: MultimodalTextPayload?,
                reason: UnavailableReason?,
                invalidImage: Boolean,
            ) {
                terminal.complete(
                    when {
                        payload != null -> NativeImageResult.Success(payload)
                        reason != null -> NativeImageResult.Unavailable(reason)
                        invalidImage -> NativeImageResult.InvalidImage
                        else -> NativeImageResult.Failure
                    },
                )
            }
        }
        val cancellation = runtime.startImage(request, updates, completion)
        val result = try {
            val completed = terminal.await()
            context.ensureActive()
            completed
        } catch (cancelled: CancellationException) {
            if (!terminal.isCompleted) {
                runCatching { cancellation.cancel() }
                withContext(NonCancellable) {
                    terminal.await()
                }
            }
            throw cancelled
        }
        return when (result) {
            is NativeImageResult.Success -> result.payload
            is NativeImageResult.Unavailable -> throw OnDeviceAIError.BackendUnavailable(backendId, result.reason)
            NativeImageResult.InvalidImage -> throw OnDeviceAIError.InvalidInput("invalid image")
            NativeImageResult.Failure -> throw OnDeviceAIError.PlatformFailure(
                domain = "ios.multimodal",
                code = -1,
                detail = "native image generation failed",
            )
        }
    }

    override suspend fun close() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val closed = CompletableDeferred<Unit>()
        runtime.close(object : IosMultimodalCloseCompletion {
            override fun complete() {
                closed.complete(Unit)
            }
        })
        withContext(NonCancellable) {
            closed.await()
        }
    }
}

private sealed interface NativeImageResult {
    data class Success(val payload: MultimodalTextPayload) : NativeImageResult
    data class Unavailable(val reason: UnavailableReason) : NativeImageResult
    data object InvalidImage : NativeImageResult
    data object Failure : NativeImageResult
}
