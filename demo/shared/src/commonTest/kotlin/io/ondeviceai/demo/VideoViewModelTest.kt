package io.ondeviceai.demo

import io.ondeviceai.binding.*
import io.ondeviceai.demo.kmp.PreferenceAwareVideoBridge
import io.ondeviceai.kmp.core.BackendPreference
import io.ondeviceai.kmp.core.BackendResolver
import io.ondeviceai.kmp.core.CapabilityBackendInfo
import io.ondeviceai.kmp.core.CapabilityProviderKind
import io.ondeviceai.kmp.core.CapabilityStatus
import io.ondeviceai.kmp.core.UnavailableReason
import io.ondeviceai.kmp.video.VideoAudioPolicy
import io.ondeviceai.kmp.video.VideoBackendDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoViewModelTest {
    @Test fun changingOutputConfigurationRetiresPreviousResult() {
        val bridge = FakeVideoBridge().apply { synchronous = true }
        val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process()
        assertTrue(model.state.output != null)
        model.selectAudioPolicy(VideoBridgeAudioPolicy.DISCARD)
        assertNull(model.state.output)
        assertEquals(listOf("out-1"), bridge.releases)
    }
    @Test fun recordsUseRealTerminalOnceAndNeverKeepMedia() {
        val bridge = FakeVideoBridge()
        val model = VideoViewModel(bridge)
        val outcomes = mutableListOf<DemoRecordOutcome>()
        model.onTerminal = { _, outcome, _ -> outcomes += outcome }
        model.selectVideo("input", "private-file-name.mov")
        model.process(); model.cancel()
        assertTrue(outcomes.isEmpty())
        bridge.callbacks[0].onResult(output("late"))
        bridge.callbacks[0].onCancelled()
        assertEquals(listOf(DemoRecordOutcome.CANCELLED), outcomes)
        assertNull(model.state.output)
    }

    @Test fun importDisablesProcessingUntilPublished() {
        val bridge = FakeVideoBridge()
        val model = VideoViewModel(bridge)
        model.selectVideo("token", "clip.mp4")
        model.setImporting(true)
        assertFalse(model.state.controlsEnabled)
        model.process()
        assertTrue(bridge.requests.isEmpty())
        model.setImporting(false)
        model.process()
        assertEquals(1, bridge.requests.size)
    }

    @Test fun synchronousTerminalDoesNotLeaveBusyHandle() {
        val bridge = FakeVideoBridge().apply { synchronous = true }
        val model = VideoViewModel(bridge)
        model.selectVideo("input", "fixture.mov")
        model.process()
        assertEquals(VideoPhase.SUCCEEDED, model.state.phase)
        model.process()
        assertEquals(2, bridge.requests.size)
        assertEquals(listOf("out-1"), bridge.releases)
        assertEquals(0, bridge.tasks.sumOf { it.cancels })
    }

    @Test fun cancellationWaitsForTerminalAndDiscardsLateSuccess() {
        val bridge = FakeVideoBridge(); val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process(); model.cancel()
        assertEquals(VideoPhase.CANCELLING, model.state.phase)
        model.process()
        assertEquals(1, bridge.requests.size)
        bridge.callbacks[0].onResult(output("late"))
        assertEquals(VideoPhase.CANCELLED, model.state.phase)
        assertNull(model.state.output)
        assertEquals(listOf("late"), bridge.releases)
        model.process()
        assertEquals(2, bridge.requests.size)
    }

    @Test fun oldProgressCannotChangeNextOperationOrReviveCancelledPage() {
        val bridge = FakeVideoBridge(); val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process()
        bridge.callbacks[0].onCancelled(); model.process()
        bridge.callbacks[0].onProgress(VideoBridgeProgress(48, 48))
        assertNull(model.state.progress)
        bridge.callbacks[1].onProgress(VideoBridgeProgress(1, 48))
        assertEquals(1, model.state.progress?.completedFrames)
        model.background()
        bridge.callbacks[1].onProgress(VideoBridgeProgress(2, 48))
        assertEquals(1, model.state.progress?.completedFrames)
        bridge.callbacks[1].onResult(output("background-output"))
        assertNull(model.state.output)
        assertEquals(listOf("background-output"), bridge.releases)
        assertEquals(2, bridge.requests.size)
    }

    @Test fun queryGenerationIgnoresLateResultsAndCloseRejectsNewWork() {
        val bridge = FakeVideoBridge(); val model = VideoViewModel(bridge)
        model.refreshBackends(); model.refreshBackends()
        bridge.queries[0].onFailure(VideoBridgeFailure(VideoBridgeFailureCode.PLATFORM, null, "test", 1))
        assertTrue(model.state.refreshing)
        bridge.queries[1].onResult(emptyList())
        assertFalse(model.state.refreshing)
        model.close(); model.refreshBackends(); model.process()
        assertEquals(2, bridge.queries.size)
        assertTrue(model.state.closed)
        assertEquals(VideoBridgeFailureCode.CLOSED, model.state.failure?.code)
    }

    @Test fun outputIsReleasedOnReplacementLeaveAndCloseOnlyOnce() {
        val bridge = FakeVideoBridge().apply { synchronous = true }
        val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process(); model.process()
        model.leavePage(); model.leavePage(); model.close()
        assertEquals(listOf("out-1", "out-2"), bridge.releases)
    }

    @Test fun failedReleaseRetainsReferenceForExplicitRetryAfterClose() {
        val bridge = FakeVideoBridge().apply { synchronous = true; failRelease = true }
        val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process(); model.close()
        assertEquals(VideoBridgeFailureCode.PLATFORM, model.state.releaseFailure?.code)
        bridge.failRelease = false
        model.retryReleases()
        assertEquals(listOf("out-1", "out-1"), bridge.releases)
        assertNull(model.state.releaseFailure)
        assertEquals(0, model.state.pendingReleases)
    }

    @Test fun strictSelectionAndAudioPolicyReachBridgeUnchanged() {
        val bridge = FakeVideoBridge(); val model = VideoViewModel(bridge)
        model.selectVideo("token", "user selected.mov")
        model.selectBackend(VideoBridgeSelection.Explicit("missing"))
        model.selectAudioPolicy(VideoBridgeAudioPolicy.DISCARD); model.process()
        assertEquals(VideoBridgeSelection.Explicit("missing"), bridge.selections.single())
        assertEquals(VideoBridgeAudioPolicy.DISCARD, bridge.requests.single().audioPolicy)
        assertEquals("token", bridge.requests.single().inputReference)
        assertEquals(4, bridge.requests.single().scaleFactor)
    }

    @Test fun closeDuringWorkReleasesLateOutputAndNeverRestarts() {
        val bridge = FakeVideoBridge(); val model = VideoViewModel(bridge)
        model.selectVideo("input", null); model.process(); model.close()
        bridge.callbacks[0].onResult(output("after-close"))
        assertNull(model.state.output)
        assertEquals(listOf("after-close"), bridge.releases)
        assertEquals(1, bridge.requests.size)
    }

    @Test fun refreshBackendsExposesGenericAvailabilityInState() {
        val bridge = FakeVideoBridge().apply {
            lastDescriptors = listOf(
                videoDescriptor("shader.x4", CapabilityProviderKind.SHADER, CapabilityStatus.AVAILABLE),
                videoDescriptor(
                    "vendor.x4",
                    CapabilityProviderKind.VENDOR,
                    CapabilityStatus.UNAVAILABLE,
                    UnavailableReason.BACKEND_NOT_LINKED,
                ),
            )
        }
        val model = VideoViewModel(bridge)
        model.refreshBackends()
        bridge.queries[0].onResult(emptyList())
        assertTrue(model.state.defaultAvailable)
        assertFalse(model.state.vendorAvailable)
    }

    @Test fun refreshBackendsReportsVendorAvailabilityWhenBrandBackendLinked() {
        val bridge = FakeVideoBridge().apply {
            lastDescriptors = listOf(
                videoDescriptor("vendor.x4", CapabilityProviderKind.VENDOR, CapabilityStatus.AVAILABLE),
            )
        }
        val model = VideoViewModel(bridge)
        model.refreshBackends()
        bridge.queries[0].onResult(emptyList())
        assertTrue(model.state.vendorAvailable)
    }

    @Test fun refreshBackendsCallsPublicIsAvailableForAutoAndVendor() {
        val bridge = FakeVideoBridge().apply {
            lastDescriptors = listOf(
                videoDescriptor("shader.x4", CapabilityProviderKind.SHADER, CapabilityStatus.AVAILABLE),
            )
        }
        val model = VideoViewModel(bridge)
        model.refreshBackends()
        bridge.queries[0].onResult(emptyList())
        assertEquals(
            listOf(BackendPreference.Auto, BackendPreference.ByKind(CapabilityProviderKind.VENDOR)),
            bridge.availabilityPreferences,
        )
        assertTrue(model.state.defaultAvailable)
        assertFalse(model.state.vendorAvailable)
    }

    @Test fun availabilityIsPublishedOnlyAfterBothPublicApiCallbacks() {
        val bridge = FakeVideoBridge().apply { synchronousAvailability = false }
        val model = VideoViewModel(bridge)
        model.refreshBackends()
        bridge.queries[0].onResult(emptyList())
        assertEquals(2, bridge.availabilityCallbacks.size)
        assertTrue(model.state.refreshing)
        bridge.availabilityCallbacks[0](true)
        assertTrue(model.state.refreshing)
        assertFalse(model.state.defaultAvailable)
        bridge.availabilityCallbacks[1](false)
        assertFalse(model.state.refreshing)
        assertTrue(model.state.defaultAvailable)
        assertFalse(model.state.vendorAvailable)
    }
}

private fun output(token: String) = VideoBridgeOutput(token, "test", 1280, 720, 48, 2.0, 1)
private fun videoDescriptor(
    id: String,
    kind: CapabilityProviderKind,
    status: CapabilityStatus,
    reason: UnavailableReason? = null,
) = VideoBackendDescriptor(
    info = CapabilityBackendInfo(id, id, kind, status, reason),
    supportedScaleFactors = listOf(2, 4),
    supportedAudioPolicies = listOf(VideoAudioPolicy.PRESERVE),
)
private class FakeVideoTask : BridgeTask { var cancels = 0; override fun cancel() { cancels++ } }
private class FakeVideoBridge : PreferenceAwareVideoBridge {
    var synchronous = false; var failRelease = false; var synchronousAvailability = true
    val tasks = mutableListOf<FakeVideoTask>()
    val callbacks = mutableListOf<VideoBridgeProcessCallback>()
    val queries = mutableListOf<VideoBridgeBackendsCallback>()
    val requests = mutableListOf<VideoBridgeRequest>()
    val selections = mutableListOf<VideoBridgeSelection>()
    val releases = mutableListOf<String>()
    val availabilityPreferences = mutableListOf<BackendPreference>()
    val availabilityCallbacks = mutableListOf<(Boolean) -> Unit>()
    override var lastDescriptors: List<VideoBackendDescriptor> = emptyList()
    override fun queryBackends(callback: VideoBridgeBackendsCallback): BridgeTask {
        queries += callback; return FakeVideoTask()
    }
    override fun isAvailable(preference: BackendPreference, callback: (Boolean) -> Unit): BridgeTask {
        availabilityPreferences += preference
        if (synchronousAvailability) {
            callback(BackendResolver.isAvailable(lastDescriptors.map { it.info }, preference))
        } else {
            availabilityCallbacks += callback
        }
        return FakeVideoTask()
    }
    override fun process(request: VideoBridgeRequest, selection: VideoBridgeSelection, callback: VideoBridgeProcessCallback): BridgeTask {
        requests += request; selections += selection; callbacks += callback
        val task = FakeVideoTask(); tasks += task
        if (synchronous) callback.onResult(output("out-${requests.size}"))
        return task
    }
    override fun processWithPreference(
        request: VideoBridgeRequest,
        preference: BackendPreference,
        callback: VideoBridgeProcessCallback,
    ): BridgeTask {
        val selection = when (preference) {
            is BackendPreference.Explicit -> VideoBridgeSelection.Explicit(preference.id)
            else -> VideoBridgeSelection.Default
        }
        return process(request, selection, callback)
    }
    override fun releaseOutput(reference: String, callback: VideoBridgeReleaseCallback) {
        releases += reference
        if (failRelease) callback.onFailure(VideoBridgeFailure(VideoBridgeFailureCode.PLATFORM, null, "test", 1))
        else callback.onReleased()
    }
    override fun close(callback: VideoBridgeCloseCallback) { callback.onClosed() }
}
