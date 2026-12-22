/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolution
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 单图多模态问答请求参数。
 *
 * @property imagePath 待分析图片的本地文件路径，不可为空白。
 * @property prompt 提示词文本，不可为空白。
 * @property maxOutputTokens 最大生成 token 预算，必须为正数，默认 `128`。
 */
data class MultimodalImageRequest(
    val imagePath: String,
    val prompt: String,
    val maxOutputTokens: Int = 128,
) {
    init {
        require(imagePath.isNotBlank()) { "imagePath must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxOutputTokens > 0) { "maxOutputTokens must be positive" }
    }
}

/**
 * 视频多模态问答请求参数。
 *
 * @property videoPath 待分析视频的本地文件路径，不可为空白。
 * @property prompt 提示词文本，不可为空白。
 * @property maxOutputTokens 最大生成 token 预算，必须为正数，默认 `128`。
 */
data class MultimodalVideoRequest(
    val videoPath: String,
    val prompt: String,
    val maxOutputTokens: Int = 128,
) {
    init {
        require(videoPath.isNotBlank()) { "videoPath must not be blank" }
        require(prompt.isNotBlank()) { "prompt must not be blank" }
        require(maxOutputTokens > 0) { "maxOutputTokens must be positive" }
    }
}

/**
 * 参与推理的模型与运行时版本标识。
 *
 * @property modelId 模型标识符（如仓库名或内部模型 ID）。
 * @property modelRevision 模型资产修订版本（如 commit hash）。
 * @property runtimeRevision 推理运行时版本号。
 */
data class MultimodalModelIdentity(
    val modelId: String,
    val modelRevision: String,
    val runtimeRevision: String,
) {
    init {
        require(modelId.isNotBlank() && modelRevision.isNotBlank() && runtimeRevision.isNotBlank()) {
            "model identity fields must not be blank"
        }
    }
}

/**
 * 流式生成过程中的累计文本更新快照。
 *
 * @property sequence 单调递增的更新序号，从 `0` 开始。
 * @property text 截至当前的累计输出文本。
 */
data class MultimodalTextUpdate(
    val sequence: Int,
    val text: String,
) {
    init {
        require(sequence >= 0) { "sequence must be non-negative" }
    }
}

/**
 * 多模态后端返回的原始生成载荷。
 *
 * @property text 最终生成的完整文本。
 * @property model 实际执行本次推理的模型与运行时身份。
 */
data class MultimodalTextPayload(
    val text: String,
    val model: MultimodalModelIdentity,
)

/**
 * [MultimodalClient] 返回的多模态生成结果，附带实际执行后端元信息。
 *
 * @property actualBackendId 实际执行的后端 ID。
 * @property actualEngineFamily 实际执行的引擎家族。
 * @property actualKind 实际执行的后端类型。
 * @property fellBack 是否经由优先级链回退命中。
 * @property text 最终生成的完整文本。
 * @property model 实际执行本次推理的模型与运行时身份。
 */
data class MultimodalGenerationResult(
    val actualBackendId: String,
    val actualEngineFamily: String,
    val actualKind: CapabilityProviderKind,
    val fellBack: Boolean,
    val text: String,
    val model: MultimodalModelIdentity,
)

/**
 * [MultimodalClient.generateImageAsFlow] 输出的流式事件。
 */
sealed interface MultimodalGenerationEvent {
    /**
     * 增量累计文本更新事件。
     *
     * @property update 本次累计文本快照。
     */
    data class Update(val update: MultimodalTextUpdate) : MultimodalGenerationEvent

    /**
     * 生成完成事件。
     *
     * @property result 最终生成结果及后端元信息。
     */
    data class Completed(val result: MultimodalGenerationResult) : MultimodalGenerationEvent
}

/**
 * 可插拔的多模态图文/视频问答后端 SPI。
 */
interface MultimodalBackendProvider {
    /** 后端全局唯一标识符。 */
    val backendId: String

    /** 跨平台引擎家族名。 */
    val engineFamily: String

    /** 后端执行类型。 */
    val kind: CapabilityProviderKind

    /** 是否支持视频输入；默认 `false`。 */
    val supportsVideo: Boolean
        get() = false

    /** 是否依赖外部导入的模型资产；默认对 [CapabilityProviderKind.MODEL] 为 `true`。 */
    val requiresModelAssets: Boolean
        get() = kind == CapabilityProviderKind.MODEL

    /** 查询后端当前可用性。 */
    suspend fun availability(): CapabilityBackendInfo

    /** 执行单图多模态文本生成，可通过 [onUpdate] 接收累计文本回调。 */
    suspend fun generateImage(
        request: MultimodalImageRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalTextPayload

    /** 执行视频多模态文本生成；不支持视频输入的后端默认抛出 [OnDeviceAIError.UnsupportedOption]。 */
    suspend fun generateVideo(
        request: MultimodalVideoRequest,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalTextPayload {
        throw OnDeviceAIError.UnsupportedOption("media", "$backendId does not support video input")
    }

    /** 关闭后端并等待底层任务排空。 */
    suspend fun close()
}

/**
 * 跨平台多模态图文/视频问答统一门面客户端。
 * 本模块仅包含纯契约与流式调度，不强绑任何重型 VLM 运行时依赖。
 *
 * @param backends 注册的多模态后端列表，`backendId` 不可重复。
 * @param defaultBackendId 可选的默认后端 ID。
 */
class MultimodalClient(
    backends: List<MultimodalBackendProvider>,
    private val defaultBackendId: String? = null,
) {
    private val ordered = backends.toList()
    private val map = backends.associateBy { it.backendId }
    private val stateMutex = Mutex()
    private val opMutex = Mutex()
    private var closed = false
    private var busy = false

    init {
        require(map.size == ordered.size) { "duplicate multimodal backendId" }
        if (defaultBackendId != null) require(defaultBackendId in map) { "unknown defaultBackendId" }
    }

    /** 实时查询所有已注册多模态后端的可用性快照。 */
    suspend fun listBackends(): List<CapabilityBackendInfo> {
        ensureOpen()
        return ordered.map { it.availability().also { ensureOpen() } }
    }

    /** 判断指定 [preference] 下是否存在可用的多模态后端。 */
    suspend fun isAvailable(
        preference: BackendPreference = BackendPreference.Auto,
    ): Boolean = BackendResolver.isAvailable(listBackends(), preference, defaultBackendId)

    /**
     * 执行单图多模态文本生成。同一时刻仅允许一个在途生成任务，否则抛出 [OnDeviceAIError.Busy]。
     *
     * @param request 图片问答请求。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @param onUpdate 可选的流式累计文本回调。
     * @return 生成结果及实际执行后端元信息。
     */
    suspend fun generateImage(
        request: MultimodalImageRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalGenerationResult = runGeneration(preference, requireVideo = false) { provider ->
        provider.generateImage(request, onUpdate)
    }

    /**
     * 执行视频多模态文本生成；若选中后端 [MultimodalBackendProvider.supportsVideo] 为 `false`，
     * 将抛出 [OnDeviceAIError.UnsupportedOption]。
     *
     * @param request 视频问答请求。
     * @param preference 后端选择偏好，默认为 [BackendPreference.Auto]。
     * @param onUpdate 可选的流式累计文本回调。
     * @return 生成结果及实际执行后端元信息。
     */
    suspend fun generateVideo(
        request: MultimodalVideoRequest,
        preference: BackendPreference = BackendPreference.Auto,
        onUpdate: ((MultimodalTextUpdate) -> Unit)? = null,
    ): MultimodalGenerationResult = runGeneration(preference, requireVideo = true) { provider ->
        provider.generateVideo(request, onUpdate)
    }

    /**
     * 以 Kotlin [Flow] 形式流式返回单图多模态生成的 [MultimodalGenerationEvent.Update] 与
     * [MultimodalGenerationEvent.Completed] 事件。
     */
    fun generateImageAsFlow(
        request: MultimodalImageRequest,
        preference: BackendPreference = BackendPreference.Auto,
    ): Flow<MultimodalGenerationEvent> = channelFlow {
        val result = generateImage(request, preference) { update ->
            trySend(MultimodalGenerationEvent.Update(update))
        }
        send(MultimodalGenerationEvent.Completed(result))
    }

    private suspend fun runGeneration(
        preference: BackendPreference,
        requireVideo: Boolean,
        invoke: suspend (MultimodalBackendProvider) -> MultimodalTextPayload,
    ): MultimodalGenerationResult {
        stateMutex.withLock {
            if (closed) throw OnDeviceAIError.Closed()
            if (busy) throw OnDeviceAIError.Busy()
            busy = true
        }
        return opMutex.withLock {
            try {
                val infos = ordered.map { it.availability() }
                ensureOpen()
                val selected = when (val res = BackendResolver.resolve(infos, preference, defaultBackendId)) {
                    is BackendResolution.Selected -> res
                    is BackendResolution.Rejected -> throw res.error
                    BackendResolution.FallbackOriginal -> throw OnDeviceAIError.BackendUnavailable(
                        "multimodal",
                        UnavailableReason.UNSUPPORTED_DEVICE,
                    )
                }
                val provider = map.getValue(selected.backend.backendId)
                if (requireVideo && !provider.supportsVideo) {
                    throw OnDeviceAIError.UnsupportedOption("media", "${provider.backendId} does not support video input")
                }
                val payload = invoke(provider)
                MultimodalGenerationResult(
                    actualBackendId = selected.backend.backendId,
                    actualEngineFamily = selected.backend.engineFamily,
                    actualKind = selected.backend.kind,
                    fellBack = selected.fellBack,
                    text = payload.text,
                    model = payload.model,
                )
            } finally {
                stateMutex.withLock { busy = false }
            }
        }
    }

    /** 关闭客户端并等待在途生成任务结束后依次释放所有已注册后端；可重复安全调用。 */
    suspend fun close() {
        val shouldClose = stateMutex.withLock {
            if (closed) return@withLock false
            closed = true
            true
        }
        if (!shouldClose) return
        var firstError: Throwable? = null
        opMutex.withLock {
            for (backend in ordered) {
                try { backend.close() } catch (e: Throwable) { if (firstError == null) firstError = e }
            }
        }
        firstError?.let { throw it }
    }

    private suspend fun ensureOpen() {
        stateMutex.withLock { if (closed) throw OnDeviceAIError.Closed() }
    }

    companion object {
        /**
         * 创建多模态问答客户端。
         *
         * @param context 跨平台上下文句柄。
         * @param defaultBackendId 可选的默认后端 ID。
         * @param extraBackends 业务方挂载的多模态后端列表（如 MLX VLM / WeMM / LiteRT-LM）。
         */
        fun create(
            context: OnDeviceAIContext,
            defaultBackendId: String? = null,
            extraBackends: List<MultimodalBackendProvider> = emptyList(),
        ): MultimodalClient = MultimodalClient(
            backends = extraBackends,
            defaultBackendId = defaultBackendId,
        )
    }
}
