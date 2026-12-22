/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

package io.ondeviceai.kmp.voiceeffects

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.voiceeffects.VoiceEffectsClient as NativeVoiceEffectsClient
import io.ondeviceai.voiceeffects.VoiceEffectsError as NativeVoiceEffectsError
import io.ondeviceai.voiceeffects.VoiceEffectsFailureCode as NativeFailureCode
import io.ondeviceai.voiceeffects.VoiceEffectsPreset as NativePreset
import io.ondeviceai.voiceeffects.VoiceEffectsRequest as NativeRequest
import io.ondeviceai.voiceeffects.WindowedPitchVoiceEffectsBackend
import java.io.File

internal actual fun platformDefaultVoiceEffectsBackends(
    context: OnDeviceAIContext,
    outputDirPath: String?,
): List<VoiceEffectsBackendProvider> {
    val dir = if (!outputDirPath.isNullOrBlank()) {
        File(outputDirPath)
    } else {
        File(context.applicationContext.cacheDir, "odai-voice-effects")
    }
    dir.mkdirs()
    return listOf(AndroidWindowedPitchVoiceEffectsProvider(dir))
}

/**
 * Android 平台默认离线变声后端实现，基于 [WindowedPitchVoiceEffectsBackend]（DSP，`kind = SHADER`）。
 *
 * @param outputDirectory 输出临时音频文件的根目录。
 */
class AndroidWindowedPitchVoiceEffectsProvider(
    outputDirectory: File,
) : VoiceEffectsBackendProvider {
    private val nativeClient = NativeVoiceEffectsClient(WindowedPitchVoiceEffectsBackend(), outputDirectory)
    @Volatile private var closed = false

    override val backendId: String = "android.windowed-pitch"
    override val engineFamily: String = "windowed-pitch"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SHADER
    override val requiresModelAssets: Boolean = false

    override suspend fun availability(): CapabilityBackendInfo = CapabilityBackendInfo(
        backendId = backendId,
        engineFamily = engineFamily,
        kind = kind,
        status = if (closed) CapabilityStatus.UNAVAILABLE else CapabilityStatus.AVAILABLE,
        unavailableReason = if (closed) UnavailableReason.CLOSED else null,
        minimumOS = "26",
        offline = true,
    )

    override suspend fun process(request: VoiceEffectsRequest): VoiceEffectsOutputLease {
        val nativePreset = when (request.preset) {
            VoiceEffectsPreset.ORIGINAL -> NativePreset.ORIGINAL
            VoiceEffectsPreset.HIGH -> NativePreset.HIGH
            VoiceEffectsPreset.LOW -> NativePreset.LOW
        }
        return try {
            val out = nativeClient.process(NativeRequest(File(request.inputPath), nativePreset))
            object : VoiceEffectsOutputLease {
                override val outputId: String = out.id
                override val outputPath: String = out.audioFile.path
                override val sampleRate: Int = out.sampleRate
                override val frameCount: Long = out.frameCount
                override val durationSeconds: Double = out.durationSeconds
                override suspend fun release() {
                    nativeClient.releaseOutput(out.id)
                }
            }
        } catch (error: NativeVoiceEffectsError) {
            throw when (error.code) {
                NativeFailureCode.CLOSED -> OnDeviceAIError.Closed()
                NativeFailureCode.BUSY -> OnDeviceAIError.Busy()
                NativeFailureCode.INVALID_INPUT -> OnDeviceAIError.InvalidInput(error.message ?: "invalid input")
                NativeFailureCode.UNSUPPORTED_INPUT -> OnDeviceAIError.UnsupportedOption("audio", error.message ?: "unsupported input")
                NativeFailureCode.BACKEND_UNAVAILABLE -> OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.UNSUPPORTED_DEVICE)
                NativeFailureCode.PLATFORM -> OnDeviceAIError.PlatformFailure("android.voiceeffects", 1, error.message, error)
            }
        }
    }

    override suspend fun close() {
        closed = true
        nativeClient.close()
    }
}
