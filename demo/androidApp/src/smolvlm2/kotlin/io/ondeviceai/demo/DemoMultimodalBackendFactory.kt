package io.ondeviceai.demo

import androidx.activity.ComponentActivity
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
        val cpu = createAndroidSmolVlm2Backend(
            modelDirectory,
            AndroidSmolVlm2Acceleration.CPU,
            cpuThreads = BuildConfig.ODAI_DEMO_SMOLVLM2_CPU_THREADS,
        )
        val vulkan = createAndroidSmolVlm2Backend(
            modelDirectory,
            AndroidSmolVlm2Acceleration.VULKAN,
            cpuThreads = BuildConfig.ODAI_DEMO_SMOLVLM2_CPU_THREADS,
        )
        val client = MultimodalClient(
            backends = listOf(cpu, vulkan),
            defaultBackendId = cpu.backendId,
        )
        val modelSetup = SmolVlm2DemoModelImport(
            activity = context,
            scope = scope,
            modelDirectory = modelDirectory,
            canImport = canImport,
            onImported = onImported,
        )
        return DemoMultimodalRuntime(
            client = client,
            initialBackendId = cpu.backendId,
            modelSetup = modelSetup,
        )
    }
}
