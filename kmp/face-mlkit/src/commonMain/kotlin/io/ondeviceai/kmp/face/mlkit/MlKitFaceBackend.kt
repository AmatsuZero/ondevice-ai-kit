package io.ondeviceai.kmp.face.mlkit

import io.ondeviceai.kmp.face.FaceBackendProvider

/**
 * Optional bundled ML Kit face detector plugin (`backendId = "android.mlkit.face.bundled"`,
 * `engineFamily = "mlkit"`, `kind = MODEL`).
 * Returns a [FaceBackendProvider] on Android and `null` on iOS for clean `commonMain` wiring.
 */
expect fun createMlKitFaceBackend(): FaceBackendProvider?
