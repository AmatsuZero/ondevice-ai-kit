package io.ondeviceai.demo

import io.ondeviceai.binding.VideoBridgeAudioPolicy
import io.ondeviceai.binding.VideoBridgeFailureCode
import io.ondeviceai.demo.kmp.KmpVideoBridge
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendProvider
import io.ondeviceai.kmp.video.VideoOutputInfo
import io.ondeviceai.kmp.video.VideoOutputLease
import io.ondeviceai.kmp.video.VideoProcessingProgress
import io.ondeviceai.kmp.video.VideoSuperResolutionClient
import io.ondeviceai.kmp.video.VideoSuperResolutionRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class KmpVideoBridgeAndPreferenceTest {

    @Test
    fun kmpVideoBridgeSupportsExplicitSystemShaderAndModelSelection() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val systemBackend = StubVideoProvider(
            backendId = "apple.videotoolbox.sr",
            engineFamily = "system",
            kind = CapabilityProviderKind.SYSTEM,
            supportedScaleFactors = listOf(4),
            available = false,
            unavailableReason = UnavailableReason.REQUIRES_OS_VERSION,
        )
        val cunnyBackend = StubVideoProvider(
            backendId = "cunny.x2",
            engineFamily = "cunny",
            kind = CapabilityProviderKind.SHADER,
            supportedScaleFactors = listOf(2),
            available = true,
        )
        val modelBackend = StubVideoProvider(
            backendId = "litert.esrgan.x4",
            engineFamily = "esrgan",
            kind = CapabilityProviderKind.MODEL,
            supportedScaleFactors = listOf(4),
            available = true,
        )
        val client = VideoSuperResolutionClient(listOf(systemBackend, cunnyBackend, modelBackend))
        val bridge = KmpVideoBridge(
            client = client,
            resolveInputPath = { token -> if (token == "tok-1") "/tmp/sample.mp4" else null },
            mainDispatcher = dispatcher,
            workDispatcher = dispatcher,
        )
        val vm = VideoViewModel(bridge)

        vm.refreshBackends()
        assertEquals(3, vm.state.backends.size)
        assertEquals(3, vm.state.descriptors.size)
        // Auto selects first available backend's scale factor (cunny.x2 -> 2x)
        assertEquals(2, vm.state.scaleFactor)

        vm.selectVideo("tok-1", "sample.mp4")

        // 1) Explicit CuNNy shader selection -> runs cunny.x2 at 2x
        vm.selectPreference(BackendPreference.ByKind(CapabilityProviderKind.SHADER))
        assertEquals(2, vm.state.scaleFactor)
        vm.process()
        assertEquals(VideoPhase.SUCCEEDED, vm.state.phase)
        assertEquals("cunny.x2", vm.state.output?.backendId)
        assertEquals(640, vm.state.output?.width)
        assertNotNull(bridge.outputPath(vm.state.output!!.reference))

        // 2) Switching to MODEL -> auto-switches to 4x, retires previous output, runs litert.esrgan.x4
        val prevLease = cunnyBackend.lastLease!!
        vm.selectPreference(BackendPreference.ByKind(CapabilityProviderKind.MODEL))
        assertEquals(4, vm.state.scaleFactor)
        assertNull(vm.state.output)
        assertEquals(1, prevLease.releaseCount)

        vm.process()
        assertEquals(VideoPhase.SUCCEEDED, vm.state.phase)
        assertEquals("litert.esrgan.x4", vm.state.output?.backendId)
        assertEquals(1280, vm.state.output?.width)

        // 3) Strict SYSTEM selection when unavailable -> fails strictly without silent fallback
        vm.selectPreference(BackendPreference.ByKind(CapabilityProviderKind.SYSTEM))
        assertEquals(4, vm.state.scaleFactor)
        vm.process()
        assertEquals(VideoPhase.FAILED, vm.state.phase)
        assertEquals(VideoBridgeFailureCode.BACKEND_UNAVAILABLE, vm.state.failure?.code)

        // 4) Strict scale mismatch (asking CuNNy for 4x) -> fails with UNSUPPORTED_SCALE_FACTOR
        vm.selectPreference(BackendPreference.Explicit("cunny.x2"))
        vm.selectScaleFactor(4)
        vm.process()
        assertEquals(VideoPhase.FAILED, vm.state.phase)
        assertEquals(VideoBridgeFailureCode.UNSUPPORTED_SCALE_FACTOR, vm.state.failure?.code)

        vm.close()
        bridge.disposeScope()
    }
}

private class StubVideoLease(
    override val outputPath: String,
    width: Int,
    height: Int,
) : VideoOutputLease {
    override val info: VideoOutputInfo = VideoOutputInfo(
        width = width,
        height = height,
        frameCount = 24,
        durationSeconds = 1.0,
        audioTrackCount = 1,
    )
    var releaseCount = 0
    override suspend fun release() {
        releaseCount++
    }
}

private class StubVideoProvider(
    override val backendId: String,
    override val engineFamily: String,
    override val kind: CapabilityProviderKind,
    override val supportedScaleFactors: List<Int>,
    private val available: Boolean,
    private val unavailableReason: UnavailableReason? = null,
) : VideoBackendProvider {
    override val supportedAudioPolicies: List<VideoAudioPolicy> = listOf(VideoAudioPolicy.PRESERVE, VideoAudioPolicy.DISCARD)
    var lastLease: StubVideoLease? = null
    private var counter = 0

    override suspend fun availability(): CapabilityBackendInfo = CapabilityBackendInfo(
        backendId = backendId,
        engineFamily = engineFamily,
        kind = kind,
        status = if (available) CapabilityStatus.AVAILABLE else CapabilityStatus.UNAVAILABLE,
        unavailableReason = unavailableReason,
        minimumOS = if (kind == CapabilityProviderKind.SYSTEM) "26.0" else "15.0",
    )

    override suspend fun process(
        request: VideoSuperResolutionRequest,
        onProgress: ((VideoProcessingProgress) -> Unit)?,
    ): VideoOutputLease {
        onProgress?.invoke(VideoProcessingProgress(12, 24))
        onProgress?.invoke(VideoProcessingProgress(24, 24))
        val lease = StubVideoLease(
            outputPath = "/tmp/$backendId-out-${++counter}.mp4",
            width = 320 * request.scaleFactor,
            height = 180 * request.scaleFactor,
        )
        lastLease = lease
        return lease
    }

    override suspend fun close() = Unit
}
