/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.smolvlm2

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.multimodal.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeAssets(private val model: File, private val projector: File, private val valid: Boolean = true) :
    SmolVlm2AssetChecker {
    override suspend fun verifiedAssets(modelDirectory: File): SmolVlm2VerifiedAssets? =
        if (valid) SmolVlm2VerifiedAssets(model, projector) else null
}

private class FakeMedia(private val image: SmolVlm2MediaPayload, private val video: SmolVlm2MediaPayload) : SmolVlm2MediaLoader {
    var imageCalls = 0
    var videoCalls = 0
    var lastPath: String? = null
    override suspend fun loadImage(path: String, prompt: String): SmolVlm2MediaPayload {
        imageCalls++; lastPath = path; return image
    }
    override suspend fun loadVideo(path: String, prompt: String): SmolVlm2MediaPayload {
        videoCalls++; lastPath = path; return video
    }
}

private data class FakeCall(
    val vulkan: Boolean, val modelPath: ByteArray, val projectorPath: ByteArray,
    val systemPrompt: ByteArray, val userPrompt: ByteArray, val frames: SmolVlm2Frames,
    val maxTokens: Int, val callback: SmolVlm2NativeCallback,
    val cpuThreads: Int = 4,
)

private class FakeRuntime(
    private val probeResult: (Boolean) -> Int = { SMOLVLM2_OK },
    private val onGenerate: (FakeCall) -> Int = { call ->
        call.callback.onPiece("done".toByteArray(StandardCharsets.UTF_8))
        SMOLVLM2_OK
    },
) : SmolVlm2Runtime {
    var probeCalls = 0
    var generateCalls = 0
    var lastCall: FakeCall? = null
    override fun probe(vulkan: Boolean): Int { probeCalls++; return probeResult(vulkan) }
    override fun generate(
        vulkan: Boolean, modelPath: ByteArray, projectorPath: ByteArray,
        systemPrompt: ByteArray, userPrompt: ByteArray, framesRgb: Array<ByteArray>,
        widths: IntArray, heights: IntArray, maxTokens: Int, cpuThreads: Int, callback: SmolVlm2NativeCallback,
    ): Int {
        generateCalls++
        val call = FakeCall(vulkan, modelPath, projectorPath, systemPrompt, userPrompt,
            SmolVlm2Frames(framesRgb, widths, heights), maxTokens, callback, cpuThreads)
        lastCall = call
        return onGenerate(call)
    }
}

class AndroidSmolVlm2BackendTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private lateinit var imageFile: File
    private lateinit var videoFile: File
    private lateinit var modelFile: File
    private lateinit var projectorFile: File

    @Before
    fun setUp(): Unit = run {
        imageFile = temporaryFolder.newFile("sample.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
        videoFile = temporaryFolder.newFile("sample.mp4").apply { writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18)) }
        modelFile = temporaryFolder.newFile("SmolVLM2-500M-Video-Instruct-Q8_0.gguf").apply { writeBytes(byteArrayOf(1)) }
        projectorFile = temporaryFolder.newFile("mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf").apply { writeBytes(byteArrayOf(2)) }
    }

    private fun backend(
        acceleration: AndroidSmolVlm2Acceleration,
        runtime: SmolVlm2Runtime,
        media: SmolVlm2MediaLoader,
        assets: SmolVlm2AssetChecker = FakeAssets(modelFile, projectorFile),
        deviceStatus: () -> UnavailableReason? = { null },
        cpuThreads: Int = 4,
    ): AndroidSmolVlm2Backend = AndroidSmolVlm2Backend(temporaryFolder.root, acceleration, runtime, media, assets, deviceStatus, cpuThreads)

    private fun eightFrames(): SmolVlm2Frames = SmolVlm2Frames(
        Array(8) { ByteArray(12) { it.toByte() } }, IntArray(8) { 2 }, IntArray(8) { 2 },
    )
    private fun imagePayload() = SmolVlm2MediaPayload(SMOLVLM2_IMAGE_SYSTEM_PROMPT, imageUserPrompt("Describe"),
        SmolVlm2Frames(arrayOf(ByteArray(12)), intArrayOf(2), intArrayOf(2)))
    private fun videoPayload() = SmolVlm2MediaPayload(SMOLVLM2_VIDEO_SYSTEM_PROMPT,
        videoUserPrompt("Describe", 4_000_000L, (0 until 8).map { it * 500_000L }), eightFrames())
    private fun media() = FakeMedia(imagePayload(), videoPayload())

    @Test
    fun bothAccelerationsRegisterAndExplicitSelectionUsesCorrespondingNativeBackend(): Unit = runBlocking {
        val cpu = FakeRuntime(); val vulkan = FakeRuntime(); val m = media()
        val client = MultimodalClient(listOf(
            backend(AndroidSmolVlm2Acceleration.CPU, cpu, m),
            backend(AndroidSmolVlm2Acceleration.VULKAN, vulkan, m),
        ))
        val infos = client.listBackends()
        assertEquals(2, infos.size)
        assertEquals("smolvlm2.android.cpu", infos[0].backendId)
        assertEquals("smolvlm2.android.vulkan", infos[1].backendId)
        assertTrue(infos.all { it.engineFamily == "smolvlm2" && it.kind == CapabilityProviderKind.MODEL })
        assertTrue(infos.all { it.status == CapabilityStatus.AVAILABLE && it.offline && it.requiresModelAssets && it.minimumOS == "Android 9 / API 28" })
        assertTrue(client.isAvailable(BackendPreference.Explicit("smolvlm2.android.vulkan")))
        val request = MultimodalImageRequest(imageFile.absolutePath, "Describe")
        val cpuResult = client.generateImage(request, BackendPreference.Explicit("smolvlm2.android.cpu"))
        val vulkanResult = client.generateImage(request, BackendPreference.Explicit("smolvlm2.android.vulkan"))
        assertEquals("smolvlm2.android.cpu", cpuResult.actualBackendId)
        assertEquals("smolvlm2.android.vulkan", vulkanResult.actualBackendId)
        assertFalse(cpu.lastCall!!.vulkan)
        assertTrue(vulkan.lastCall!!.vulkan)
        assertEquals("ggml-org/SmolVLM2-500M-Video-Instruct-GGUF", cpuResult.model.modelId)
        client.close()
    }

    @Test
    fun disabledVulkanRefusesExplicitSelectionWithoutCpuFallback(): Unit = runBlocking {
        val cpu = FakeRuntime(); val vulkan = FakeRuntime(probeResult = { SMOLVLM2_NOT_LINKED }); val m = media()
        val vulkanBackend = backend(AndroidSmolVlm2Acceleration.VULKAN, vulkan, m)
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, cpu, m), vulkanBackend))
        val info = client.listBackends().first { it.backendId == "smolvlm2.android.vulkan" }
        assertEquals(CapabilityStatus.UNAVAILABLE, info.status)
        assertEquals(UnavailableReason.BACKEND_NOT_LINKED, info.unavailableReason)
        assertFalse(client.isAvailable(BackendPreference.Explicit("smolvlm2.android.vulkan")))
        assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe"), BackendPreference.Explicit("smolvlm2.android.vulkan"))
        }
        val direct = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
            vulkanBackend.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe"), null)
        }
        assertEquals(UnavailableReason.BACKEND_NOT_LINKED, direct.reason)
        assertEquals(0, cpu.generateCalls)
        assertEquals("smolvlm2.android.cpu", client.generateImage(
            MultimodalImageRequest(imageFile.absolutePath, "Describe"), BackendPreference.Explicit("smolvlm2.android.cpu"),
        ).actualBackendId)
        client.close()
    }

    @Test
    fun missingAssetsAndDeviceChecksMapToDistinctReasons(): Unit = runBlocking {
        val runtime = FakeRuntime(); val m = media()
        val missing = backend(AndroidSmolVlm2Acceleration.CPU, runtime, m, FakeAssets(modelFile, projectorFile, valid = false))
        val info = missing.availability()
        assertEquals(CapabilityStatus.REQUIRES_ASSETS, info.status)
        assertEquals(UnavailableReason.MISSING_ASSETS, info.unavailableReason)
        val client = MultimodalClient(listOf(missing))
        assertFailsWith<OnDeviceAIError.BackendUnavailable> { client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) }
        assertEquals(0, runtime.generateCalls)
        val old = backend(AndroidSmolVlm2Acceleration.CPU, runtime, m, deviceStatus = { UnavailableReason.REQUIRES_OS_VERSION })
        val probeCallsBefore = runtime.probeCalls
        assertEquals(UnavailableReason.REQUIRES_OS_VERSION, old.availability().unavailableReason)
        assertEquals(probeCallsBefore, runtime.probeCalls)
        val unsupported = FakeRuntime(probeResult = { SMOLVLM2_UNSUPPORTED_DEVICE })
        val badDevice = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, unsupported, m)))
        val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> { badDevice.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) }
        assertEquals(UnavailableReason.UNSUPPORTED_DEVICE, error.reason)
        assertEquals(0, unsupported.generateCalls)
        client.close(); badDevice.close()
    }

    @Test
    fun cpuVideoAndImageDispatchPassAbsolutePathsAndMediaPayloads(): Unit = runBlocking {
        val runtime = FakeRuntime(); val m = media()
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, runtime, m)))
        val video = client.generateVideo(
            MultimodalVideoRequest(videoFile.absolutePath, "What happens?", 64),
            BackendPreference.Explicit("smolvlm2.android.cpu"),
        )
        assertEquals("smolvlm2.android.cpu", video.actualBackendId)
        assertEquals(8, runtime.lastCall!!.frames.rgb.size)
        assertEquals(64, runtime.lastCall!!.maxTokens)
        assertEquals(8, runtime.lastCall!!.userPrompt.decodeToString().split("<__media__>").size - 1)
        assertEquals(SMOLVLM2_VIDEO_SYSTEM_PROMPT, String(runtime.lastCall!!.systemPrompt, StandardCharsets.UTF_8))
        assertEquals(videoFile.absolutePath, m.lastPath)
        assertEquals(1, m.videoCalls)
        val image = client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe"))
        assertEquals(1, runtime.lastCall!!.frames.rgb.size)
        assertEquals(1, runtime.lastCall!!.userPrompt.decodeToString().split("<__media__>").size - 1)
        assertEquals(imageFile.absolutePath, m.lastPath)
        assertEquals("done", image.text)
        client.close()
    }

    @Test
    fun splitCjkUtf8PiecesEmitCleanStableCumulativeSnapshots(): Unit = runBlocking {
        val text = "你好世界"
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val pieces = listOf(0..1, 2..4, 5..6, 7..9, 10..11).map { bytes.copyOfRange(it.first, it.last + 1) }
        val runtime = FakeRuntime { call -> pieces.forEach(call.callback::onPiece); SMOLVLM2_OK }
        val updates = mutableListOf<MultimodalTextUpdate>()
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, runtime, media())))
        val result = client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) { updates.add(it) }
        assertEquals(text, result.text)
        assertEquals(listOf(0, 1, 2, 3), updates.map { it.sequence })
        assertEquals(listOf("你", "你好", "你好世", "你好世界"), updates.map { it.text })
        assertTrue(updates.none { '\uFFFD' in it.text })
        client.close()
    }

    @Test
    fun malformedUtf8ByteUsesReplacementOnlyForInvalidBytes(): Unit = runBlocking {
        val runtime = FakeRuntime { call ->
            call.callback.onPiece(byteArrayOf(0x41, 0xFF.toByte()))
            call.callback.onPiece("B".toByteArray(StandardCharsets.UTF_8))
            SMOLVLM2_OK
        }
        val updates = mutableListOf<MultimodalTextUpdate>()
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, runtime, media())))
        val result = client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) { updates.add(it) }
        assertEquals("A\uFFFDB", result.text)
        assertEquals(listOf("A\uFFFD", "A\uFFFDB"), updates.map { it.text })
        assertEquals(1, result.text.count { it == '\uFFFD' })
        client.close()
    }

    @Test
    fun cancellationObservedByNativeCallbackAndClientCanRetry(): Unit = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val first = AtomicBoolean(true)
        val runtime = FakeRuntime { call ->
            if (!first.getAndSet(false)) {
                call.callback.onPiece("done".toByteArray(StandardCharsets.UTF_8))
                SMOLVLM2_OK
            } else {
                ready.complete(Unit)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (System.nanoTime() < deadline) {
                    if (call.callback.isCancelled()) { cancelled.set(true); return@FakeRuntime SMOLVLM2_CANCELLED }
                    Thread.sleep(1)
                }
                call.callback.onPiece("late".toByteArray(StandardCharsets.UTF_8))
                SMOLVLM2_OK
            }
        }
        val updates = mutableListOf<MultimodalTextUpdate>()
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, runtime, media())))
        val job = async(Dispatchers.Default) {
            client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) { updates.add(it) }
        }
        withTimeout(2_000) { ready.await() }
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertTrue(cancelled.get())
        assertTrue(updates.isEmpty())
        assertEquals("done", client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")).text)
        client.close()
        assertFailsWith<OnDeviceAIError.Closed> { client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) }
        assertEquals(2, runtime.generateCalls)
    }

    @Test
    fun invalidPromptsAndNativeFailuresAreRejectedOrSurfaced(): Unit = runBlocking {
        val rejected = FakeRuntime()
        val client = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, rejected, media())))
        for (p in listOf("x".repeat(4097), "a\u0000b", "use <__media__>", "<|im_start|>", "<end_of_utterance>")) {
            assertFailsWith<OnDeviceAIError.InvalidInput> { client.generateImage(MultimodalImageRequest(imageFile.absolutePath, p)) }
        }
        assertFailsWith<OnDeviceAIError.InvalidInput> { client.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe", 257)) }
        assertFailsWith<IllegalArgumentException> { MultimodalImageRequest(imageFile.absolutePath, "Describe", 0) }
        assertEquals(0, rejected.generateCalls)
        val failing = FakeRuntime { SMOLVLM2_RUNTIME_FAILURE }
        val failClient = MultimodalClient(listOf(backend(AndroidSmolVlm2Acceleration.CPU, failing, media())))
        val error = assertFailsWith<OnDeviceAIError.PlatformFailure> { failClient.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe")) }
        assertEquals(SMOLVLM2_DOMAIN, error.domain)
        assertEquals(SMOLVLM2_RUNTIME_FAILURE, error.code)
        client.close(); failClient.close()
    }

    @Test
    fun videoPromptUsesCeilTimeLabelsAndEightMediaMarkers(): Unit = runBlocking {
        assertEquals("0:00:00", formatCeilHms(0L))
        assertEquals("0:00:01", formatCeilHms(500_000L))
        assertEquals("0:01:00", formatCeilHms(59_500_000L))
        val expected = buildString {
            append("You are provided the following series of 8 frames from a 0:00:04 [H:MM:SS] video.\n\n")
            append("Frame from 0:00:00:<__media__>\nFrame from 0:00:01:<__media__>\n")
            append("Frame from 0:00:01:<__media__>\nFrame from 0:00:02:<__media__>\n")
            append("Frame from 0:00:02:<__media__>\nFrame from 0:00:03:<__media__>\n")
            append("Frame from 0:00:03:<__media__>\nFrame from 0:00:04:<__media__>\n\nDescribe")
        }
        assertEquals(expected, videoUserPrompt("Describe", 4_000_000L, (0 until 8).map { it * 500_000L }))
        assertEquals("<__media__>\nDescribe", imageUserPrompt("Describe"))
        assertEquals("You are a helpful assistant that can understand videos. Describe what type of video this is and what's happening in it.",
            SMOLVLM2_VIDEO_SYSTEM_PROMPT)
    }

    @Test
    fun cpuThreadsBudgetReachesRuntimeAndInvalidPublicArgumentsFailBeforeLoading(): Unit = runBlocking {
        val configured = FakeRuntime(); val m = media()
        val eight = backend(AndroidSmolVlm2Acceleration.CPU, configured, m, cpuThreads = 8)
        eight.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe"), null)
        assertEquals(8, configured.lastCall!!.cpuThreads)
        eight.close()
        val defaulted = FakeRuntime()
        val four = backend(AndroidSmolVlm2Acceleration.CPU, defaulted, m)
        four.generateImage(MultimodalImageRequest(imageFile.absolutePath, "Describe"), null)
        assertEquals(4, defaulted.lastCall!!.cpuThreads)
        four.close()
        for (threads in listOf(0, -1, 9)) {
            assertFailsWith<IllegalArgumentException> {
                createAndroidSmolVlm2Backend(temporaryFolder.root, AndroidSmolVlm2Acceleration.CPU, threads)
            }
            assertFailsWith<IllegalArgumentException> {
                backend(AndroidSmolVlm2Acceleration.CPU, FakeRuntime(), m, cpuThreads = threads)
            }
        }
    }
}
