package io.ondeviceai.demo

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import io.ondeviceai.kmp.identity.IdentityBackendProvider
import io.ondeviceai.kmp.identity.opencv.openOpenCvIdentityBackend
import io.ondeviceai.modelstore.*
import io.ondeviceai.opencvidentity.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

internal object DemoIdentityBackendFactory {
    fun create(
        activity: ComponentActivity,
        scope: CoroutineScope,
        onBackendReady: OnIdentityBackendReady,
    ): DemoIdentityRuntime = OpenCvIdentityDemoRuntime(activity, scope, onBackendReady)
}

private class OpenCvIdentityDemoRuntime(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val onBackendReady: OnIdentityBackendReady,
) : DemoIdentityRuntime {
    override var busy by mutableStateOf(true); private set
    private var setupStatus by mutableStateOf("正在检查身份模型…")
    private val diagnostics = IdentityDiagnosticPresenter()
    override val status: String get() = diagnostics.message ?: setupStatus
    override var modelReady by mutableStateOf(false); private set
    private var providerAttached by mutableStateOf(false)
    override val backendReady: Boolean get() = providerAttached
    private var closed = false
    private var job: Job? = null
    private val models = ModelStore(File(activity.noBackupFilesDir, "opencv-identity/models"),
        ModelCompatibility(OpenCvIdentityModel.BACKEND_ID, OpenCvIdentityModel.VERSION, Build.VERSION.SDK_INT.toString(),
            Build.SUPPORTED_ABIS.first()))
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (closed) return@registerForActivityResult
        if (uri == null) { busy = false; return@registerForActivityResult }
        job = scope.launch {
            val staging = File(activity.noBackupFilesDir, "opencv-identity/import-${UUID.randomUUID()}")
            try {
                setupStatus = "正在校验并安装 YuNet/SFace…"
                withContext(Dispatchers.IO) {
                    check(staging.mkdirs())
                    activity.contentResolver.openInputStream(uri).use { input ->
                        IdentityModelBundle.unpack(requireNotNull(input), staging,
                            OpenCvIdentityModel.manifest().files.associate { it.path to it.bytes }) { ensureActive() }
                    }
                    models.install(OpenCvIdentityModel.manifest(), staging)
                }
                modelReady = true
                attachBackend()
            } catch (error: CancellationException) { throw error }
            catch (failure: Exception) {
                diagnostics.report(OpenCvIdentityDiagnostic.from(OpenCvIdentityStage.MODEL_IMPORT, failure))
                setupStatus = diagnostics.message ?: "本机注册准备失败"
            }
            finally {
                withContext(NonCancellable + Dispatchers.IO) { staging.deleteRecursively() }
                busy = false
            }
        }
    }

    init {
        job = scope.launch {
            try {
                modelReady = withContext(Dispatchers.IO) {
                    models.status(OpenCvIdentityModel.ref) == ModelStatus.INSTALLED
                }
                if (modelReady) {
                    setupStatus = "正在通过 SDK 注册身份后端…"
                    attachBackend()
                } else {
                    setupStatus = "请导入固定版本 YuNet/SFace ZIP 模型包"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                setupStatus = "身份模型状态检查失败"
            } finally { busy = false }
        }
    }

    private suspend fun attachBackend() {
        if (closed || providerAttached) return
        val provider = try {
            openOpenCvIdentityBackend(models, diagnostics::report)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            setupStatus = diagnostics.message ?: "身份后端注册失败"
            return
        }
        if (closed) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { provider.close() } }
            return
        }
        providerAttached = true
        onBackendReady(provider)
        setupStatus = "身份后端已通过 SDK 注册；保持未校准，不能输出核验结论"
    }
    override fun importModels() {
        if (closed || busy || providerAttached) return
        busy = true
        diagnostics.clear()
        if (modelReady) {
            job = scope.launch {
                try {
                    setupStatus = "正在重试注册身份后端…"
                    attachBackend()
                } finally { busy = false }
            }
            return
        }
        try { launcher.launch(arrayOf("application/zip", "application/octet-stream")) }
        catch (_: Exception) { busy = false; setupStatus = "无法打开模型选择器" }
    }
    override fun stop() = Unit
    override fun close() {
        if (closed) return
        closed = true; job?.cancel()
    }
}

/** Observable safe messages are read directly by the Identity controls, including mid-session failures. */
internal class IdentityDiagnosticPresenter {
    var latest by mutableStateOf<OpenCvIdentityDiagnostic?>(null)
        private set
    val message: String? get() {
        val failure = latest ?: return null
        return when (failure.stage) {
            OpenCvIdentityStage.ALIGNMENT -> "人脸对齐失败，请选择清晰的正面单人照"
            OpenCvIdentityStage.EMBEDDING -> "人脸特征提取失败，请检查模型包与设备兼容性"
            OpenCvIdentityStage.DETECTION -> "人脸检测失败，请重新选择清晰图片"
            OpenCvIdentityStage.IMAGE_DECODE -> "无法解码图片，请使用支持的图片格式"
            else -> when (failure.kind) {
                OpenCvIdentityFailureKind.MODEL_INTEGRITY -> "模型哈希校验失败，请使用固定版本模型包"
                OpenCvIdentityFailureKind.IO -> "模型读取失败，请重新选择文件并检查可用空间"
                OpenCvIdentityFailureKind.RUNTIME_LINKAGE -> "设备无法加载身份运行库，请检查设备兼容性"
                OpenCvIdentityFailureKind.NATIVE -> "身份模型加载失败，请检查模型兼容性"
                OpenCvIdentityFailureKind.INVALID_INPUT -> "模型包或会话参数不兼容，请检查文件格式"
                else -> "本机注册准备失败，请稍后重试"
            }
        }
    }
    fun report(value: OpenCvIdentityDiagnostic) { latest = value }
    fun clear() { latest = null }
}
