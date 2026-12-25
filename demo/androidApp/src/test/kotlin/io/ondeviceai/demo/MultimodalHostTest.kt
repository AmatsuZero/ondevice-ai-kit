/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.multimodal.MultimodalBackendProvider
import io.ondeviceai.kmp.multimodal.MultimodalClient
import io.ondeviceai.kmp.multimodal.MultimodalImageRequest
import io.ondeviceai.kmp.multimodal.MultimodalModelIdentity
import io.ondeviceai.kmp.multimodal.MultimodalTextPayload
import io.ondeviceai.kmp.multimodal.MultimodalTextUpdate
import io.ondeviceai.kmp.multimodal.MultimodalVideoRequest
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MultimodalHostTest {
    @Test
    fun defaultHostRemainsPresentWhenNoMultimodalBackendIsLinked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-test")
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(emptyList()),
            selectFile = { _, _ -> },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.model.refreshBackends()
            advanceUntilIdle()
            assertTrue(host.model.state.backends.isEmpty())
            assertFalse(host.model.state.available)
            assertFalse(host.model.state.canGenerate)
            assertTrue(host.supportsModelSetup == false)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun unsupportedVideoSelectionSurfacesInputFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-video-unsupported")
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(emptyList()),
            selectFile = { _, _ -> },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.selectVideoFile()
            assertEquals("INVALID_INPUT", host.model.state.failure?.code)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearingVideoKeepsTheSelectedInputKind() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-kind")
        val source = root.resolve("clip.mp4").toFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val imageStore = MultimodalInputStore(root.resolve("image-input").toFile())
        val videoStore = MultimodalInputStore(root.resolve("video-input").toFile())
        val host = MultimodalHost(
            store = imageStore,
            client = MultimodalClient(emptyList()),
            selectFile = { _, _ -> },
            videoStore = videoStore,
            selectVideo = { reply, _ -> reply(source) },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.selectVideoFile()
            assertNotNull(host.model.state.inputReference)
            assertEquals(MultimodalInputKind.VIDEO, host.model.state.inputKind)

            host.clearImageFile()
            assertNull(host.model.state.inputReference)
            assertEquals(MultimodalInputKind.VIDEO, host.model.state.inputKind)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun failedInputImportSurfacesValidationFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-import-error")
        val source = root.resolve("missing.png").toFile()
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(emptyList()),
            selectFile = { reply, _ -> reply(source) },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.selectImageFile()
            assertEquals("INVALID_INPUT", host.model.state.failure?.code)
            assertNull(host.model.state.inputReference)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun pickerLaunchFailureSurfacesInputFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-picker-error")
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(emptyList()),
            selectFile = { _, _ -> error("picker unavailable") },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.selectImageFile()
            assertEquals("INVALID_INPUT", host.model.state.failure?.code)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun pickerFailureCallbackSurfacesInputFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-picker-callback-fail")
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(emptyList()),
            selectFile = { _, failure -> failure() },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.selectImageFile()
            assertEquals("INVALID_INPUT", host.model.state.failure?.code)
        } finally {
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearDuringGenerationKeepsInputFileAliveUntilBackendFinishes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = Files.createTempDirectory("odai-multimodal-host-lease")
        val source = root.resolve("photo.png").toFile().apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = MultimodalInputStore(root.resolve("input").toFile())
        val gate = CompletableDeferred<Unit>()
        var observedPath: String? = null
        var fileExistedAfterGate = false
        val backend = object : MultimodalBackendProvider {
            override val backendId = "fake.vlm"
            override val engineFamily = "fake"
            override val kind = CapabilityProviderKind.MODEL
            override suspend fun availability() = CapabilityBackendInfo(
                backendId = backendId,
                engineFamily = engineFamily,
                kind = kind,
                status = CapabilityStatus.AVAILABLE,
            )
            override suspend fun generateImage(
                request: MultimodalImageRequest,
                onUpdate: ((MultimodalTextUpdate) -> Unit)?,
            ): MultimodalTextPayload {
                observedPath = request.imagePath
                gate.await()
                fileExistedAfterGate = File(request.imagePath).isFile
                return MultimodalTextPayload("ok", MultimodalModelIdentity("m", "r1", "rt1"))
            }
            override suspend fun generateVideo(
                request: MultimodalVideoRequest,
                onUpdate: ((MultimodalTextUpdate) -> Unit)?,
            ) = error("unused")
            override suspend fun close() = Unit
        }
        val host = MultimodalHost(
            store = store,
            client = MultimodalClient(listOf(backend)),
            selectFile = { reply, _ -> reply(source) },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        try {
            host.model.refreshBackends()
            advanceUntilIdle()
            host.selectImageFile()
            host.model.generate()
            testScheduler.runCurrent()

            host.clearImageFile()
            val path = checkNotNull(observedPath)
            assertTrue(File(path).isFile, "input file should remain alive while backend is reading")

            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(fileExistedAfterGate, "input file was deleted before backend finished reading")
            assertFalse(File(path).exists(), "input file should be deleted after backend finishes reading")
        } finally {
            gate.complete(Unit)
            host.close()
            advanceUntilIdle()
            root.toFile().deleteRecursively()
        }
    }
}
