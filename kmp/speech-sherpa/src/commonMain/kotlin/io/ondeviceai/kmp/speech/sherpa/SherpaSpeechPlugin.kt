/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.speech.sherpa

/**
 * Sherpa ONNX Whisper 可选语音识别插件标识常量。
 * 当前仅 Android 端内置原生实现（需通过 `-PsherpaMavenRepo` 提供 `sherpa-onnx` AAR）。
 */
object SherpaSpeechPlugin {
    /** 后端全局唯一标识符，与 `SherpaSession.BACKEND_ID` 保持一致。 */
    const val BACKEND_ID: String = "sherpa.onnx.whisper"

    /** 跨平台引擎家族名。 */
    const val ENGINE_FAMILY: String = "sherpa"
}
