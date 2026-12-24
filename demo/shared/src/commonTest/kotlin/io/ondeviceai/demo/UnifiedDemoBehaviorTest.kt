package io.ondeviceai.demo

import kotlin.test.*

class UnifiedDemoBehaviorTest {
    @Test fun delayedOrFailedHostPreparationNeverReportsReady() {
        assertEquals(DemoCapabilityAvailabilityKind.PREPARING, demoHostAvailability(DemoHostState.PREPARING).kind)
        assertEquals(DemoCapabilityAvailabilityKind.FAILED, demoHostAvailability(DemoHostState.FAILED).kind)
        assertEquals(DemoCapabilityAvailabilityKind.READY, demoHostAvailability(DemoHostState.READY).kind)
    }

    @Test fun terminalRecordsRequireExplicitSaveIncludingCancellationAndCannotBeSavedTwice() {
        val model = UnifiedDemoModel()
        for (outcome in DemoRecordOutcome.entries) {
            model.recordTerminal(DemoCapabilityId.FACE_DETECTION, "test", 1, outcome, "人脸检测")
            val count = model.records.snapshot().size
            assertTrue(model.canSaveRecord(DemoCapabilityId.FACE_DETECTION))
            assertEquals(count, model.records.snapshot().size)
            model.saveRecord(DemoCapabilityId.FACE_DETECTION)
            model.saveRecord(DemoCapabilityId.FACE_DETECTION)
            assertEquals(count + 1, model.records.snapshot().size)
            assertEquals(outcome, model.records.snapshot().last().outcome)
        }
    }

    @Test fun availabilitySeparatesMissingHostModelPermissionAndBackend() {
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_HOST, demoAvailability(hostPresent = false).kind)
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_MODEL, demoAvailability(reason = "modelMissing").kind)
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_MODEL, demoAvailability(reason = "MISSING_ASSETS").kind)
        assertEquals(DemoCapabilityAvailabilityKind.PERMISSION_REQUIRED, demoAvailability(reason = "microphonePermissionDenied").kind)
        assertEquals(DemoCapabilityAvailabilityKind.UNSUPPORTED, demoAvailability(reason = "unsupportedOS").kind)
        assertEquals(DemoCapabilityAvailabilityKind.MISSING_BACKEND, demoAvailability(queried = true).kind)
        assertEquals(DemoCapabilityAvailabilityKind.READY, demoAvailability(available = true).kind)
    }

    @Test fun searchAndCategoryPersistAcrossDetailNavigation() {
        val model = UnifiedDemoModel()
        model.search = "语音"
        model.category = "语音"
        assertEquals(listOf(DemoCapabilityId.ASR, DemoCapabilityId.TTS), model.filteredCatalog.map { it.id })
        model.openCapability(DemoCapabilityId.ASR)
        model.back()
        assertEquals("语音", model.search)
        assertEquals("语音", model.category)
    }

    @Test fun videoUnderstandingIsAlwaysClientDrivenAndAllowsSavingCancellation() {
        val video = defaultDemoCatalog.first { it.id == DemoCapabilityId.VIDEO_UNDERSTANDING }
        assertFalse(video.frozen)
        assertFalse(video.previewOnly)
        assertEquals(DemoCapabilityAvailabilityKind.NOT_QUERIED, video.status.kind)

        val model = UnifiedDemoModel()
        model.updateStatus(
            DemoCapabilityId.VIDEO_UNDERSTANDING,
            DemoCapabilityStatus(DemoCapabilityAvailabilityKind.MISSING_BACKEND, "BACKEND_NOT_LINKED"),
        )
        assertEquals(
            DemoCapabilityAvailabilityKind.MISSING_BACKEND,
            model.descriptor(DemoCapabilityId.VIDEO_UNDERSTANDING).status.kind,
        )
        model.recordTerminal(
            DemoCapabilityId.VIDEO_UNDERSTANDING,
            "test",
            1,
            DemoRecordOutcome.CANCELLED,
            "用户取消",
        )
        assertTrue(model.canSaveRecord(DemoCapabilityId.VIDEO_UNDERSTANDING))
        assertTrue(model.records.snapshot().isEmpty())
        model.saveRecord(DemoCapabilityId.VIDEO_UNDERSTANDING)
        assertEquals(DemoRecordOutcome.CANCELLED, model.records.snapshot().single().outcome)
    }

    @Test fun identityRecordsRequireExplicitSaveAndCannotClaimExecutedSuccess() {
        val model = UnifiedDemoModel()
        model.recordTerminal(
            DemoCapabilityId.IDENTITY_LIVENESS,
            "test",
            1,
            DemoRecordOutcome.FAILED,
            "未校准或未授权",
        )
        assertTrue(model.records.snapshot().isEmpty())
        assertTrue(model.canSaveRecord(DemoCapabilityId.IDENTITY_LIVENESS))
        model.saveRecord(DemoCapabilityId.IDENTITY_LIVENESS)
        assertEquals(1, model.records.snapshot().size)
        model.recordTerminal(DemoCapabilityId.TTS, "test", 2, DemoRecordOutcome.COMPLETED, "完成")
        assertEquals(1, model.records.snapshot().size)
        model.saveRecord(DemoCapabilityId.TTS)
        assertEquals(2, model.records.snapshot().size)
    }
}
