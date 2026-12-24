/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.multimodal.MultimodalClient
import java.nio.file.Files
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
}
