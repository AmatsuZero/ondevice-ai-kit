/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.ondeviceai.kmp.face

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIContext
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.face.cbridge.odai_face_availability
import io.ondeviceai.kmp.face.cbridge.odai_face_close
import io.ondeviceai.kmp.face.cbridge.odai_face_create_default
import io.ondeviceai.kmp.face.cbridge.odai_face_destroy
import io.ondeviceai.kmp.face.cbridge.odai_face_detect_file
import io.ondeviceai.kmp.face.cbridge.odai_face_handle_t
import io.ondeviceai.kmp.face.cbridge.odai_face_observation_t
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.get
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual fun platformDefaultFaceBackends(context: OnDeviceAIContext): List<FaceBackendProvider> {
    val handle = odai_face_create_default() ?: return emptyList()
    return listOf(IosAppleVisionFaceProvider(handle))
}

private class IosAppleVisionFaceProvider(
    handle: odai_face_handle_t,
) : FaceBackendProvider {
    private val lock = NSLock()
    private var handle: odai_face_handle_t? = handle
    private var closed = false

    override val backendId: String = "apple.vision.face"
    override val engineFamily: String = "vision"
    override val kind: CapabilityProviderKind = CapabilityProviderKind.SYSTEM
    override val requiresModelAssets: Boolean = false

    override suspend fun availability(): CapabilityBackendInfo {
        val current = currentHandleOrNull()
            ?: return CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.UNAVAILABLE,
                unavailableReason = UnavailableReason.CLOSED,
                minimumOS = "15.0",
            )
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            odai_face_availability(current, ref.asCPointer(), staticCFunction(::onFaceAvailability))
        }
    }

    override suspend fun detect(request: FaceDetectionRequest): FaceDetectionPayload {
        val current = currentHandleOrNull() ?: throw OnDeviceAIError.Closed()
        return suspendCancellableCoroutine { cont ->
            val ref = StableRef.create(cont)
            odai_face_detect_file(
                current,
                request.imagePath,
                if (request.landmarks) 1 else 0,
                ref.asCPointer(),
                staticCFunction(::onFaceDetectResult),
            )
        }
    }

    override suspend fun close() {
        val target: odai_face_handle_t? = lock.withLock {
            if (closed) return@withLock null
            closed = true
            handle
        }
        if (target == null) return
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val ref = StableRef.create(cont)
                odai_face_close(target, ref.asCPointer(), staticCFunction(::onFaceClosed))
            }
        } finally {
            lock.withLock {
                if (handle == target) {
                    handle = null
                    odai_face_destroy(target)
                }
            }
        }
    }

    private fun currentHandleOrNull(): odai_face_handle_t? = lock.withLock {
        if (closed) null else handle
    }
}

private fun onFaceAvailability(
    ctx: COpaquePointer?,
    backendId: CPointer<ByteVar>?,
    status: Int,
    unavailableReason: Int,
    minOs: CPointer<ByteVar>?,
    offline: Int,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<CapabilityBackendInfo>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    cont.resume(
        CapabilityBackendInfo(
            backendId = backendId?.toKString() ?: "apple.vision.face",
            engineFamily = "vision",
            kind = CapabilityProviderKind.SYSTEM,
            status = when (status) {
                0 -> CapabilityStatus.AVAILABLE
                2 -> CapabilityStatus.REQUIRES_ASSETS
                else -> CapabilityStatus.UNAVAILABLE
            },
            unavailableReason = mapReason(unavailableReason),
            minimumOS = minOs?.toKString(),
            offline = offline != 0,
        ),
    )
}

private fun onFaceDetectResult(
    ctx: COpaquePointer?,
    frameId: CPointer<ByteVar>?,
    backendId: CPointer<ByteVar>?,
    orientedWidth: Int,
    orientedHeight: Int,
    faces: CPointer<odai_face_observation_t>?,
    faceCount: Int,
    errorCode: Int,
    unavailableReason: Int,
    errorDetail: CPointer<ByteVar>?,
) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<FaceDetectionPayload>>()
    val cont = ref.get()
    ref.dispose()
    if (!cont.isActive) return
    if (errorCode != 0) {
        val detail = errorDetail?.toKString() ?: "face error"
        cont.resumeWithException(
            when (errorCode) {
                1 -> CancellationException(detail)
                2 -> OnDeviceAIError.Closed()
                4 -> OnDeviceAIError.InvalidInput(detail)
                5 -> OnDeviceAIError.BackendNotRegistered(detail)
                6 -> OnDeviceAIError.BackendUnavailable(detail, mapReason(unavailableReason) ?: UnavailableReason.UNSUPPORTED_DEVICE)
                else -> OnDeviceAIError.PlatformFailure("ios.face", errorCode, detail)
            },
        )
        return
    }
    val list = buildList {
        if (faces != null && faceCount > 0) {
            for (i in 0 until faceCount) {
                val obs = faces[i]
                add(
                    FaceObservation(
                        box = FaceBox(obs.x, obs.y, obs.width, obs.height),
                        landmarkTopology = obs.topology?.toKString() ?: "unknown",
                        yaw = if (obs.has_yaw != 0) obs.yaw else null,
                        pitch = if (obs.has_pitch != 0) obs.pitch else null,
                        roll = if (obs.has_roll != 0) obs.roll else null,
                        quality = if (obs.has_quality != 0) obs.quality else null,
                        confidence = if (obs.has_confidence != 0) obs.confidence else null,
                        trackingId = obs.tracking_id?.toKString(),
                    ),
                )
            }
        }
    }
    cont.resume(
        FaceDetectionPayload(
            frameId = frameId?.toKString() ?: "",
            orientedWidth = orientedWidth,
            orientedHeight = orientedHeight,
            faces = list,
        ),
    )
}

private fun onFaceClosed(ctx: COpaquePointer?) {
    if (ctx == null) return
    val ref = ctx.asStableRef<CancellableContinuation<Unit>>()
    val cont = ref.get()
    ref.dispose()
    if (cont.isActive) cont.resume(Unit)
}

private fun mapReason(code: Int): UnavailableReason? = when (code) {
    0 -> UnavailableReason.REQUIRES_OS_VERSION
    1 -> UnavailableReason.BACKEND_NOT_LINKED
    2 -> UnavailableReason.PERMISSION_DENIED
    3 -> UnavailableReason.UNSUPPORTED_DEVICE
    4 -> UnavailableReason.MISSING_ASSETS
    5 -> UnavailableReason.CLOSED
    else -> null
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
