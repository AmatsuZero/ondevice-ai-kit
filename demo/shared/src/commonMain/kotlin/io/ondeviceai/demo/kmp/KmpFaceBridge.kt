package io.ondeviceai.demo.kmp

import io.ondeviceai.binding.BridgeAvailability
import io.ondeviceai.binding.BridgeBackendSelection
import io.ondeviceai.binding.BridgeBox
import io.ondeviceai.binding.BridgeFace
import io.ondeviceai.binding.BridgeFaceResult
import io.ondeviceai.binding.BridgeTask
import io.ondeviceai.binding.FaceBridge
import io.ondeviceai.binding.FaceCallback
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.face.FaceDetectionClient
import io.ondeviceai.kmp.face.FaceDetectionRequest
import io.ondeviceai.kmp.face.FaceDetectionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/**
 * Unified KMP SDK [FaceDetectionClient] adapter implementing [FaceBridge].
 */
class KmpFaceBridge(
    private val client: FaceDetectionClient,
    private val defaultBackendId: String,
    private val minimumOS: String?,
    private val resolveInputPath: (String) -> String?,
    private val onInputFinished: (String) -> Unit = {},
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : FaceBridge {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var closed = false
    var onResult: ((FaceDetectionResult) -> Unit)? = null

    override fun backendId(): String = defaultBackendId

    override fun availability(): BridgeAvailability = BridgeAvailability(
        available = !closed,
        reason = if (closed) "closed" else null,
        backendId = defaultBackendId,
        minimumOS = minimumOS,
    )

    override fun detect(
        inputId: String,
        selection: BridgeBackendSelection,
        callback: FaceCallback,
    ): BridgeTask {
        if (closed) {
            onInputFinished(inputId)
            callback.onError("closed")
            return NoOpBridgeTask
        }
        val imagePath = resolveInputPath(inputId)
        if (imagePath.isNullOrBlank()) {
            onInputFinished(inputId)
            callback.onError("missingInput")
            return NoOpBridgeTask
        }
        val preference = selection.backendId?.let { BackendPreference.Explicit(it) } ?: BackendPreference.Auto
        val job = scope.launch {
            try {
                val mark = TimeSource.Monotonic.markNow()
                val native = withContext(workDispatcher) {
                    client.detect(FaceDetectionRequest(imagePath = imagePath, landmarks = true), preference)
                }
                val elapsedMs = mark.elapsedNow().inWholeMicroseconds / 1000.0
                onResult?.invoke(native)
                callback.onResult(
                    BridgeFaceResult(
                        frameId = native.frameId,
                        width = native.orientedWidth,
                        height = native.orientedHeight,
                        backendId = native.actualBackendId,
                        faces = native.faces.map { face ->
                            BridgeFace(
                                box = BridgeBox(face.box.x, face.box.y, face.box.width, face.box.height),
                                yaw = face.yaw,
                                pitch = face.pitch,
                                roll = face.roll,
                                quality = face.quality,
                                confidence = face.confidence,
                                landmarks = emptyList(),
                                topology = face.landmarkTopology,
                            )
                        },
                        elapsedMs = elapsedMs,
                        benchmarkJson = null,
                    ),
                )
            } catch (_: CancellationException) {
                callback.onCancelled()
            } catch (error: Throwable) {
                callback.onError(error.message ?: error::class.simpleName ?: "face error")
            } finally {
                onInputFinished(inputId)
            }
        }
        return JobBridgeTask(job)
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.launch {
            runCatching { withContext(workDispatcher) { client.close() } }
            scope.cancel()
        }
    }
}
