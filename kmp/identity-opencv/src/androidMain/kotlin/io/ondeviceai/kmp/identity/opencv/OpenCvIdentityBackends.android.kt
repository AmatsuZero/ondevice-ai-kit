/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.identity.opencv

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.core.toKmpReason
import io.ondeviceai.kmp.core.toKmpStatus
import io.ondeviceai.kmp.identity.IdentityBackendProvider
import io.ondeviceai.kmp.identity.IdentityCalibrationState
import io.ondeviceai.kmp.identity.IdentityVerificationPayload
import io.ondeviceai.kmp.identity.IdentityVerificationRequest
import io.ondeviceai.modelstore.ModelStore
import io.ondeviceai.opencvidentity.OpenCvIdentityBackend
import io.ondeviceai.opencvidentity.OpenCvIdentityDiagnostic

/**
 * 将原生 Android [OpenCvIdentityBackend] 适配为统一 KMP [IdentityBackendProvider]。
 *
 * 严格保持安全边界：[calibrationState] 固定为 [IdentityCalibrationState.UNVERIFIED]，
 * 且 [verify] 始终显式抛出 [OnDeviceAIError.BackendUnavailable]（[UnavailableReason.MISSING_ASSETS]）。
 */
class OpenCvIdentityBackendAdapter(
    private val delegate: OpenCvIdentityBackend,
) : IdentityBackendProvider {
    override val backendId: String
        get() = delegate.backendId

    override val engineFamily: String = OpenCvIdentityPlugin.ENGINE_FAMILY

    override val kind: CapabilityProviderKind = CapabilityProviderKind.MODEL

    override val calibrationState: IdentityCalibrationState = IdentityCalibrationState.UNVERIFIED

    override suspend fun availability(): CapabilityBackendInfo {
        val native = delegate.availability()
        val nativeUnavailable = native.status != io.ondeviceai.core.CapabilityStatus.AVAILABLE
        return CapabilityBackendInfo(
            backendId = native.backendId,
            engineFamily = engineFamily,
            kind = kind,
            status = if (nativeUnavailable) native.status.toKmpStatus() else CapabilityStatus.UNAVAILABLE,
            unavailableReason = if (nativeUnavailable) {
                native.reason?.toKmpReason() ?: UnavailableReason.MISSING_ASSETS
            } else {
                UnavailableReason.MISSING_ASSETS
            },
            minimumOS = native.minOS,
            offline = native.offline,
            requiresModelAssets = true,
        )
    }

    override suspend fun verify(request: IdentityVerificationRequest): IdentityVerificationPayload {
        throw OnDeviceAIError.BackendUnavailable(backendId, UnavailableReason.MISSING_ASSETS)
    }

    override suspend fun close() = delegate.close()
}

/**
 * 打开 OpenCV 身份诊断原型后端并封装为 KMP [IdentityBackendProvider]（保持 `UNVERIFIED` 安全边界）。
 */
suspend fun openOpenCvIdentityBackend(
    store: ModelStore,
    diagnostic: (OpenCvIdentityDiagnostic) -> Unit = {},
): IdentityBackendProvider = OpenCvIdentityBackendAdapter(OpenCvIdentityBackend.open(store, diagnostic))
