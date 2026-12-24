/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package io.ondeviceai.demo

import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.kmp.video.VideoOutputInfo
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VideoHostTest {
    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class FakeBackend : VideoBackendProvider {
        override val backendId = "fake.video"
        override val engineFamily = "fake"
        override val kind = CapabilityProviderKind.SHADER
        override val supportedScaleFactors = listOf(2)
        override val supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE)
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, null, "26", true)
        override suspend fun process(request: VideoSuperResolutionRequest, onProgress: ((VideoProcessingProgress) -> Unit)?): VideoOutputLease =
            object : VideoOutputLease {
                override val outputPath = "/tmp/out.mp4"
                override val info = VideoOutputInfo(640, 480, 1, 1.0, 0)
                override suspend fun release() = Unit
            }
        override suspend fun close() = Unit
    }

    @Test
    fun selectAndClearVideoTracksInputReference() {
        val released = mutableListOf<String>()
        var replyFn: ((String?, String?) -> Unit)? = null
        val host = VideoHost(
            client = VideoSuperResolutionClient(listOf(FakeBackend())),
            resolveInputPath = { "/tmp/$it.mp4" },
            selectFile = { replyFn = it },
            releaseInput = { released += it },
        )
        host.selectVideoFile()
        replyFn?.invoke("ref-1", "clip.mp4")
        assertEquals("ref-1", host.model.state.inputReference)
        host.clearVideoFile()
        assertNull(host.model.state.inputReference)
        assertEquals(listOf("ref-1"), released)
        assertTrue(host.model.state.controlsEnabled)
    }
}
