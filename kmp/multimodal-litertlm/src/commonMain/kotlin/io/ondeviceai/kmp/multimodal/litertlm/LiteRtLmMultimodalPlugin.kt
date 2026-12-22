/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.litertlm

/**
 * LiteRT-LM 可选多模态后端插件标识常量。
 * 当前仅 Android 端提供原生实现（iOS 侧 MLX VLM 见 `native/apple-mlx` SwiftPM 扩展，要求 iOS 18+）。
 */
object LiteRtLmMultimodalPlugin {
    /** 后端全局唯一标识符，与 `LiteRtLmBackend.backendId` 保持一致。 */
    const val BACKEND_ID: String = "litertlm.android"

    /** 跨平台引擎家族名。 */
    const val ENGINE_FAMILY: String = "litertlm"
}
