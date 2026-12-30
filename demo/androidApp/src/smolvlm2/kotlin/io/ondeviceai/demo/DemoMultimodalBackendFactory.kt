package io.ondeviceai.demo

import androidx.activity.ComponentActivity
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.smolvlm2.AndroidSmolVlm2Acceleration
import io.ondeviceai.kmp.multimodal.smolvlm2.createAndroidSmolVlm2Backend
import kotlinx.coroutines.CoroutineScope
import java.io.File

internal object DemoMultimodalBackendFactory {
    const val enabled = true

    fun create(
        context: ComponentActivity,
        inputs: MultimodalInputStore,
        scope: CoroutineScope,
        canImport: () -> Boolean,
        onImported: () -> Unit,
    ): DemoMultimodalRuntime {
        val modelDirectory = File(context.noBackupFilesDir, "smolvlm2/model")
        fun backend(acceleration: AndroidSmolVlm2Acceleration) = createAndroidSmolVlm2Backend(
            modelDirectory,
            acceleration,
            cpuThreads = BuildConfig.ODAI_DEMO_SMOLVLM2_CPU_THREADS,
        )
        val cpu = backend(AndroidSmolVlm2Acceleration.CPU)
        fun client(cpuBackend: MultimodalBackendProvider) = MultimodalClient(
            backends = listOf(cpuBackend, backend(AndroidSmolVlm2Acceleration.VULKAN)),
            defaultBackendId = cpuBackend.backendId,
        )
        val modelSetup = SmolVlm2DemoModelImport(
            activity = context,
            scope = scope,
            modelDirectory = modelDirectory,
            canImport = canImport,
            onImported = onImported,
        )
        return DemoMultimodalRuntime(
            client = client(cpu),
            videoClient = client(backend(AndroidSmolVlm2Acceleration.CPU)),
            initialBackendId = cpu.backendId,
            modelSetup = modelSetup,
        )
    }
}
