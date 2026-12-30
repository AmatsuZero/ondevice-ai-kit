package io.ondeviceai.demo

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ondeviceai.kmp.multimodal.smolvlm2.androidSmolVlm2ModelFiles
import io.ondeviceai.kmp.multimodal.smolvlm2.validateAndroidSmolVlm2ModelDirectory
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.*

internal class SmolVlm2DemoModelImport(
    activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val modelDirectory: File,
    private val canImport: () -> Boolean,
    private val onImported: () -> Unit,
) : MultimodalModelSetupDemoActions {
    override val supportsModelSetup = true
    override var modelSetupBusy by mutableStateOf(false)
        private set
    override var modelSetupStatus by mutableStateOf<String?>(null)
        private set
    private var closed = false
    private var job: Job? = null
    private var pickerPending = false
    private val expectedFiles = androidSmolVlm2ModelFiles()
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (closed || !pickerPending) return@registerForActivityResult
        pickerPending = false
        if (uri == null) {
            modelSetupBusy = false
            modelSetupStatus = "未选择模型包，可重新导入"
            return@registerForActivityResult
        }
        val parent = modelDirectory.parentFile
        if (parent == null) {
            modelSetupBusy = false
            modelSetupStatus = "模型目录无效"
            return@registerForActivityResult
        }
        modelSetupStatus = "正在校验并解压模型包…"
        job = scope.launch {
            val staged = File(parent, "smolvlm2-staging-${UUID.randomUUID()}")
            var ownedStaging = false
            var backup: File? = null
            var movedToPlace = false
            var resultStatus: String? = null
            var notifyImported = false
            try {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    check(staged.mkdirs()) { "unable to create staging directory" }
                    ownedStaging = true
                    val extracted = mutableSetOf<String>()
                    activity.contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input)
                        ZipInputStream(input.buffered()).use { zip ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val entry = zip.nextEntry ?: break
                                val name = entry.name
                                val expectedSize = expectedFiles[name]
                                    ?: throw IOException("unexpected zip entry: $name")
                                if (entry.isDirectory || name.contains('/') || name.contains('\\') || name == "." || name == "..") {
                                    throw IOException("invalid zip entry: $name")
                                }
                                if (!extracted.add(name)) throw IOException("duplicate zip entry: $name")
                                val target = File(staged, name)
                                if (target.parentFile != staged) throw IOException("path escape: $name")
                                var written = 0L
                                target.outputStream().buffered().use { out ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = zip.read(buffer)
                                        if (read < 0) break
                                        written += read
                                        if (written > expectedSize) throw IOException("entry exceeds size limit: $name")
                                        out.write(buffer, 0, read)
                                    }
                                }
                                if (written != expectedSize) throw IOException("entry length mismatch: $name")
                                currentCoroutineContext().ensureActive()
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (extracted.size != expectedFiles.size || !extracted.containsAll(expectedFiles.keys)) {
                        throw IOException("model package is missing required files")
                    }
                    currentCoroutineContext().ensureActive()
                    if (!validateAndroidSmolVlm2ModelDirectory(staged)) {
                        throw IOException("model checksum verification failed")
                    }
                    currentCoroutineContext().ensureActive()
                    if (validateAndroidSmolVlm2ModelDirectory(modelDirectory)) {
                        return@withContext
                    }
                    // Check cancellation before the first rename; renames and rollback run as one synchronous transaction.
                    currentCoroutineContext().ensureActive()
                    if (modelDirectory.exists()) {
                        val targetBackup = File(parent, "smolvlm2-backup-${UUID.randomUUID()}")
                        if (!modelDirectory.renameTo(targetBackup)) {
                            throw IOException("unable to move existing model directory")
                        }
                        backup = targetBackup
                    }
                    if (!staged.renameTo(modelDirectory)) {
                        backup?.let { if (it.renameTo(modelDirectory)) backup = null }
                        throw IOException("unable to install model directory")
                    }
                    movedToPlace = true
                    ownedStaging = false
                    backup?.deleteRecursively()
                    backup = null
                }
                resultStatus = "模型已就绪，可以选择图片或视频并生成"
                notifyImported = true
            } catch (cancelled: CancellationException) {
                resultStatus = "模型准备已取消，可重新导入"
                throw cancelled
            } catch (_: Exception) {
                resultStatus = "模型包已拒绝：需要包含指定两个模型文件且校验通过"
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (ownedStaging) staged.deleteRecursively()
                    if (movedToPlace) backup?.deleteRecursively()
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    job = null
                    modelSetupBusy = false
                    if (!closed) {
                        resultStatus?.let { modelSetupStatus = it }
                        if (notifyImported) onImported()
                    }
                }
            }
        }
    }

    override fun selectModelBundle() {
        if (closed || modelSetupBusy || !canImport()) return
        modelSetupBusy = true
        pickerPending = true
        try {
            launcher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
        } catch (_: Exception) {
            pickerPending = false
            modelSetupBusy = false
            modelSetupStatus = "无法打开模型文件选择器"
        }
    }

    override fun cancelModelSetup() {
        if (job == null) {
            pickerPending = false
            modelSetupBusy = false
            return
        }
        job?.cancel()
    }

    override fun closeModelSetup() {
        closed = true
        cancelModelSetup()
    }
}
