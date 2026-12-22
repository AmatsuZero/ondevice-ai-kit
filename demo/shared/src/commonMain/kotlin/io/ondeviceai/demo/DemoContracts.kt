/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.realtimesr.RealtimeSRBackends

/** Host-provided actions for face detection & benchmark UI controls. */
interface DemoActions {
    fun selectPhoto()
    fun startCamera()
    fun stopCamera()
    fun runBenchmark()
    fun exportReport(json: String)
}

/** Demo UI mode enum for realtime super-resolution playback controls. */
enum class DemoRealtimeSRMode {
    ORIGINAL,
    AUTO,
    SYSTEM,
    CUNNY,
    SPATIAL,
    LITERT,
    ;

    fun toBackendId(): String? = when (this) {
        ORIGINAL -> null
        AUTO, CUNNY -> RealtimeSRBackends.CUNNY
        SPATIAL -> RealtimeSRBackends.SPATIAL
        SYSTEM -> RealtimeSRBackends.SYSTEM
        LITERT -> RealtimeSRBackends.LITERT
    }

    fun toPreference(): BackendPreference? = when (this) {
        ORIGINAL -> null
        AUTO -> BackendPreference.Auto
        CUNNY -> BackendPreference.Explicit(RealtimeSRBackends.CUNNY)
        SPATIAL -> BackendPreference.Explicit(RealtimeSRBackends.SPATIAL)
        SYSTEM -> BackendPreference.Explicit(RealtimeSRBackends.SYSTEM)
        LITERT -> BackendPreference.Explicit(RealtimeSRBackends.LITERT)
    }

    companion object {
        fun fromBackendId(backendId: String?): DemoRealtimeSRMode? = when (backendId) {
            null -> ORIGINAL
            RealtimeSRBackends.CUNNY -> CUNNY
            RealtimeSRBackends.SPATIAL -> SPATIAL
            RealtimeSRBackends.SYSTEM -> SYSTEM
            RealtimeSRBackends.LITERT -> LITERT
            else -> null
        }
    }
}

/** Lightweight Demo-scoped error representation derived from [OnDeviceAIError] or platform failures. */
data class DemoFailure(
    val code: String,
    val detail: String? = null,
) {
    val reason: String? get() = detail

    companion object {
        fun fromThrowable(error: Throwable): DemoFailure = when (error) {
            is OnDeviceAIError.Closed -> DemoFailure("CLOSED", error.message)
            is OnDeviceAIError.Busy -> DemoFailure("BUSY", error.message)
            is OnDeviceAIError.BackendNotRegistered -> DemoFailure("BACKEND_NOT_REGISTERED", error.backendId)
            is OnDeviceAIError.BackendUnavailable -> DemoFailure("BACKEND_UNAVAILABLE", error.reason.name)
            is OnDeviceAIError.InvalidInput -> DemoFailure("INVALID_INPUT", error.detail)
            is OnDeviceAIError.UnsupportedOption -> DemoFailure("UNSUPPORTED_OPTION", "${error.option}: ${error.detail}")
            is OnDeviceAIError.PlatformFailure -> DemoFailure("PLATFORM_FAILURE", "${error.domain}:${error.code}:${error.detail}")
            else -> DemoFailure("FAILED", error.message)
        }
    }
}

/** Demo UI input choice for ASR requests. */
sealed interface DemoSpeechInput {
    data object Microphone : DemoSpeechInput
    data class AudioFile(val reference: String) : DemoSpeechInput
}
