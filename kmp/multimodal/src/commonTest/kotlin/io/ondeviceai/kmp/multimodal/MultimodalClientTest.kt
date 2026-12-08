package io.ondeviceai.kmp.multimodal

import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.OnDeviceAIError
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class MultimodalClientTest {
    private class FakeVlm(
        override val backendId: String,
        override val engineFamily: String,
        override val supportsVideo: Boolean,
    ) : MultimodalBackendProvider {
        override val kind = CapabilityProviderKind.MODEL
        override suspend fun availability() = CapabilityBackendInfo(backendId, engineFamily, kind, CapabilityStatus.AVAILABLE, requiresModelAssets = true)
        override suspend fun generateImage(request: MultimodalImageRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?): MultimodalTextPayload {
            onUpdate?.invoke(MultimodalTextUpdate(0, "partial"))
            return MultimodalTextPayload("final:$backendId", MultimodalModelIdentity("m", "r1", "rt1"))
        }
        override suspend fun generateVideo(request: MultimodalVideoRequest, onUpdate: ((MultimodalTextUpdate) -> Unit)?): MultimodalTextPayload {
            return MultimodalTextPayload("video:$backendId", MultimodalModelIdentity("m", "r1", "rt1"))
        }
        override suspend fun close() = Unit
    }

    @Test
    fun callerSelectsSpecificVlmModelAndStreamsUpdates() = runTest {
        val smol = FakeVlm("mlx.smolvlm2-500m", "smolvlm2", supportsVideo = false)
        val wemm = FakeVlm("wemm.video-2b", "wemm", supportsVideo = true)
        val client = MultimodalClient(listOf(smol, wemm))

        val events = client.generateImageAsFlow(
            MultimodalImageRequest("/tmp/a.jpg", "describe"),
            BackendPreference.Explicit("smolvlm2"),
        ).toList()
        assertEquals(2, events.size)
        assertIs<MultimodalGenerationEvent.Update>(events[0])
        val done = assertIs<MultimodalGenerationEvent.Completed>(events[1])
        assertEquals("final:mlx.smolvlm2-500m", done.result.text)

        assertFailsWith<OnDeviceAIError.UnsupportedOption> {
            client.generateVideo(MultimodalVideoRequest("/tmp/a.mp4", "what happened"), BackendPreference.Explicit("smolvlm2"))
        }

        val videoRes = client.generateVideo(MultimodalVideoRequest("/tmp/a.mp4", "what happened"), BackendPreference.Explicit("wemm"))
        assertEquals("video:wemm.video-2b", videoRes.text)

        client.close()
    }
}
