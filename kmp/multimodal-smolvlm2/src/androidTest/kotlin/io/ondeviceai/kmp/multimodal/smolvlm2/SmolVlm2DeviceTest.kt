/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.kmp.multimodal.smolvlm2

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.OnDeviceAIError
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.MultimodalGenerationEvent
import io.ondeviceai.kmp.multimodal.MultimodalGenerationResult
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.After
import org.junit.Before
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val TAG = "ODAI-SmolVLM2-Test"
private const val VIDEO_QUESTION =
    "What is the animal doing, and what is it eating from? Answer in one short sentence using only what is visible in the video."
private const val IMAGE_QUESTION = "What is the animal doing? Answer in one short sentence."

private data class Fixtures(val modelDir: File, val videoFile: File, val imageFile: File)
private data class Generation(val firstTokenMs: Long?, val completedMs: Long, val result: MultimodalGenerationResult)

private fun fixtures(): Fixtures {
    val filesDir = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    val modelDir = filesDir.resolve("smolvlm2-model")
    val videoFile = filesDir.resolve("n01.mp4")
    val imageFile = filesDir.resolve("n01.png")
    assertTrue(modelDir.isDirectory, "missing weights dir $modelDir (provision via adb run-as)")
    assertTrue(videoFile.isFile, "missing video fixture $videoFile")
    assertTrue(imageFile.isFile, "missing image fixture $imageFile")
    return Fixtures(modelDir, videoFile, imageFile)
}

private fun exact(acceleration: AndroidSmolVlm2Acceleration): BackendPreference =
    BackendPreference.Explicit(acceleration.backendId)

private fun expectVulkan(): Boolean =
    InstrumentationRegistry.getArguments().getString("expectVulkan") == "true"

private fun cpuThreadsFromArguments(default: Int = 4): Int =
    InstrumentationRegistry.getArguments().getString("cpuThreads")?.toIntOrNull()?.takeIf { it in 1..8 } ?: default

private fun cpuBackend(modelDir: File, cpuThreads: Int = cpuThreadsFromArguments(4)) =
    createAndroidSmolVlm2Backend(modelDir, AndroidSmolVlm2Acceleration.CPU, cpuThreads)

private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

private suspend fun assertBackendAvailability(
    client: MultimodalClient,
    backendId: String,
    expectAvailable: Boolean,
    expectStatus: String,
) {
    val preference = BackendPreference.Explicit(backendId)
    assertEquals(expectAvailable, client.isAvailable(preference))
    assertEquals(expectStatus, client.listBackends().single { it.backendId == backendId }.status.name)
}

private suspend fun collectGeneration(
    startNanos: Long,
    section: String,
    flow: Flow<MultimodalGenerationEvent>,
): Generation {
    var firstTokenMs: Long? = null
    var prefix = ""
    var updates = 0
    var completedMs: Long? = null
    var completed: MultimodalGenerationResult? = null
    flow.collect { event ->
        when (event) {
            is MultimodalGenerationEvent.Update -> {
                val text = event.update.text
                updates++
                if (firstTokenMs == null && text.isNotBlank()) firstTokenMs = elapsedMs(startNanos)
                assertTrue(text.startsWith(prefix), "non-cumulative update at sequence ${event.update.sequence}")
                prefix = text
            }
            is MultimodalGenerationEvent.Completed -> {
                completedMs = elapsedMs(startNanos)
                completed = event.result
            }
        }
    }
    val result = assertNotNull(completed, "$section: missing Completed event")
    val totalMs = assertNotNull(completedMs)
    assertTrue(updates >= 1, "$section: expected at least one Update")
    assertTrue(result.text.trim().isNotEmpty(), "$section: empty final text")
    assertTrue(totalMs >= (firstTokenMs ?: 0L), "$section: non-monotonic timing")
    Log.i(TAG, "$section: ttft=${firstTokenMs ?: -1}ms total=${totalMs}ms updates=$updates backend=${result.actualBackendId}")
    Log.i(TAG, "$section RAW ANSWER: ${result.text}")
    return Generation(firstTokenMs, totalMs, result)
}

class SmolVlm2TestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply { text = "SmolVLM2 device test in progress" })
    }
}

class SmolVlm2DeviceTest {
    private var foreground: Activity? = null

    @Before
    fun showTestActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        foreground = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, SmolVlm2TestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        instrumentation.waitForIdleSync()
        Log.i(TAG, "test activity started")
    }

    @After
    fun closeTestActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync { foreground?.finish() }
        foreground = null
    }
    @Test
    fun cpuVideoGeneration(): Unit = runBlocking {
        val (modelDir, videoFile, _) = fixtures()
        val cpu = AndroidSmolVlm2Acceleration.CPU
        val client = MultimodalClient(
            listOf(cpuBackend(modelDir)),
            defaultBackendId = cpu.backendId,
        )
        try {
            val preference = exact(cpu)
            assertBackendAvailability(client, cpu.backendId, true, "AVAILABLE")
            val start = System.nanoTime()
            val generation = collectGeneration(
                startNanos = start,
                section = "video-cpu",
                flow = client.generateVideoAsFlow(
                    request = MultimodalVideoRequest(videoFile.absolutePath, VIDEO_QUESTION, 64),
                    preference = preference,
                ),
            )
            assertEquals(cpu.backendId, generation.result.actualBackendId)
        } finally {
            client.close()
        }
    }

    @Test
    fun cpuImageGeneration(): Unit = runBlocking {
        val (modelDir, _, imageFile) = fixtures()
        val cpu = AndroidSmolVlm2Acceleration.CPU
        val client = MultimodalClient(
            listOf(cpuBackend(modelDir)),
            defaultBackendId = cpu.backendId,
        )
        try {
            val preference = exact(cpu)
            assertBackendAvailability(client, cpu.backendId, true, "AVAILABLE")
            val start = System.nanoTime()
            val generation = collectGeneration(
                startNanos = start,
                section = "image-cpu",
                flow = client.generateImageAsFlow(
                    request = MultimodalImageRequest(imageFile.absolutePath, IMAGE_QUESTION, 32),
                    preference = preference,
                ),
            )
            assertEquals(cpu.backendId, generation.result.actualBackendId)
        } finally {
            client.close()
        }
    }

    @Test
    fun vulkanImageGeneration(): Unit = runBlocking {
        val (modelDir, _, imageFile) = fixtures()
        val vulkan = AndroidSmolVlm2Acceleration.VULKAN
        val client = MultimodalClient(
            listOf(
                cpuBackend(modelDir),
                createAndroidSmolVlm2Backend(modelDir, vulkan),
            ),
            defaultBackendId = AndroidSmolVlm2Acceleration.CPU.backendId,
        )
        try {
            val preference = exact(vulkan)
            if (expectVulkan()) {
                assertBackendAvailability(client, vulkan.backendId, true, "AVAILABLE")
                val start = System.nanoTime()
                val generation = collectGeneration(
                    startNanos = start,
                    section = "image-vulkan",
                    flow = client.generateImageAsFlow(
                        request = MultimodalImageRequest(imageFile.absolutePath, IMAGE_QUESTION, 32),
                        preference = preference,
                    ),
                )
                assertEquals(vulkan.backendId, generation.result.actualBackendId)
            } else {
                assertBackendAvailability(client, vulkan.backendId, false, "UNAVAILABLE")
                val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                    client.generateImageAsFlow(
                        request = MultimodalImageRequest(imageFile.absolutePath, IMAGE_QUESTION, 32),
                        preference = preference,
                    ).collect { }
                }
                assertEquals(UnavailableReason.BACKEND_NOT_LINKED, error.reason)
                Log.i(TAG, "image-vulkan: CPU-only build fails explicitly; CPU not used as fallback")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun missingWeightsFails(): Unit = runBlocking {
        val filesDir = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        val absentModelDir = filesDir.resolve("smolvlm2-missing-${UUID.randomUUID()}")
        assertFalse(absentModelDir.exists())
        val (_, _, imageFile) = fixtures()
        val cpu = AndroidSmolVlm2Acceleration.CPU
        val client = MultimodalClient(
            listOf(cpuBackend(absentModelDir)),
            defaultBackendId = cpu.backendId,
        )
        try {
            val preference = exact(cpu)
            assertBackendAvailability(client, cpu.backendId, false, "REQUIRES_ASSETS")
            val error = assertFailsWith<OnDeviceAIError.BackendUnavailable> {
                client.generateImageAsFlow(
                    request = MultimodalImageRequest(imageFile.absolutePath, IMAGE_QUESTION, 32),
                    preference = preference,
                ).collect { }
            }
            assertEquals(UnavailableReason.MISSING_ASSETS, error.reason)
            Log.i(TAG, "missing-weights: reason=${error.reason}")
        } finally {
            client.close()
        }
    }

    @Test
    fun cancelVideoThenImageOnSameClient(): Unit = runBlocking {
        val (modelDir, videoFile, imageFile) = fixtures()
        val cpu = AndroidSmolVlm2Acceleration.CPU
        val client = MultimodalClient(
            listOf(cpuBackend(modelDir)),
            defaultBackendId = cpu.backendId,
        )
        try {
            val preference = exact(cpu)
            assertBackendAvailability(client, cpu.backendId, true, "AVAILABLE")
            val start = System.nanoTime()
            val job = launch {
                client.generateVideoAsFlow(
                    request = MultimodalVideoRequest(videoFile.absolutePath, VIDEO_QUESTION, 64),
                    preference = preference,
                ).collect { event ->
                    if (event is MultimodalGenerationEvent.Completed) {
                        fail("cancelled video must not emit Completed")
                    }
                }
            }
            delay(8_000)
            // 30 s budget covers the longest CPU encode (~6 s) and media startup during join.
            withTimeout(30_000) { job.cancelAndJoin() }
            Log.i(TAG, "cancel-video: cancelled after ${elapsedMs(start)}ms; inspect device logs for native cancellation phase, not elapsed time")
            val retry = collectGeneration(
                startNanos = System.nanoTime(),
                section = "image-cpu-retry",
                flow = client.generateImageAsFlow(
                    request = MultimodalImageRequest(imageFile.absolutePath, IMAGE_QUESTION, 32),
                    preference = preference,
                ),
            )
            assertEquals(cpu.backendId, retry.result.actualBackendId)
        } finally {
            client.close()
        }
    }
}
