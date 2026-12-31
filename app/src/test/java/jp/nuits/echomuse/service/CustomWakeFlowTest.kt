package jp.nuits.echomuse.service

import jp.nuits.echomuse.wake.CustomWakeEngine
import jp.nuits.echomuse.wake.CustomWakeStore
import jp.nuits.echomuse.wake.MfccExtractor
import jp.nuits.echomuse.wake.MfccExtractorTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CustomWakeFlowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fiveStepEnrollmentPersistsOnlyNumericFeaturesAndSupportsDelete() {
        val dir = tempFolder.newFolder("musegadget")
        val extractor = MfccExtractor()
        val s1 = extractor.extract(MfccExtractorTest.synthesizeChirp(780, 300.0, 2100.0))
        val s2 = extractor.extract(MfccExtractorTest.synthesizeChirp(820, 310.0, 2140.0))
        val s3 = extractor.extract(MfccExtractorTest.synthesizeChirp(840, 295.0, 2060.0))
        val pos = extractor.extract(MfccExtractorTest.synthesizeChirp(800, 305.0, 2120.0))
        val neg = extractor.extract(MfccExtractorTest.synthesizeChirp(800, 2400.0, 350.0))

        val ready = EchoMuseUiState(isPaired = true, hasSdkToken = true, hasMicPermission = true, wakeTuning = true)
        EchoMuseRuntime.attachStoreForTest(null, testStoreDir = dir, initialState = ready)
        try {
            assertTrue(EchoMuseRuntime.beginCustomWakeEnrollment())
            assertEquals(EnrollmentStep.SAMPLE_1, EchoMuseRuntime.state.value.customWakeEnrollment?.step)

            EchoMuseRuntime.handleEnrollmentCapture(CustomWakeEngine.UtteranceCapture(features = s1, utteranceMs = 780))
            assertEquals(EnrollmentStep.SAMPLE_2, EchoMuseRuntime.state.value.customWakeEnrollment?.step)

            EchoMuseRuntime.handleEnrollmentCapture(CustomWakeEngine.UtteranceCapture(features = s2, utteranceMs = 820))
            assertEquals(EnrollmentStep.SAMPLE_3, EchoMuseRuntime.state.value.customWakeEnrollment?.step)

            EchoMuseRuntime.handleEnrollmentCapture(CustomWakeEngine.UtteranceCapture(features = s3, utteranceMs = 840))
            assertEquals(EnrollmentStep.POSITIVE_TEST, EchoMuseRuntime.state.value.customWakeEnrollment?.step)

            EchoMuseRuntime.handleEnrollmentCapture(CustomWakeEngine.UtteranceCapture(features = pos, utteranceMs = 800))
            val afterPos = EchoMuseRuntime.state.value.customWakeEnrollment!!
            assertTrue("Positive verification should pass", afterPos.positivePassed)
            assertEquals(EnrollmentStep.NEGATIVE_TEST, afterPos.step)

            EchoMuseRuntime.handleEnrollmentCapture(CustomWakeEngine.UtteranceCapture(features = neg, utteranceMs = 800))
            val afterNeg = EchoMuseRuntime.state.value.customWakeEnrollment!!
            assertTrue("Negative verification should pass", afterNeg.negativePassed)
            assertEquals(EnrollmentStep.READY_TO_SAVE, afterNeg.step)
            assertTrue(afterNeg.canSave)

            assertTrue(EchoMuseRuntime.commitCustomWakeEnrollment())
            assertNull(EchoMuseRuntime.state.value.customWakeEnrollment)
            assertTrue(EchoMuseRuntime.state.value.customWakeRegistered)
            assertTrue(EchoMuseRuntime.state.value.customWakeEnabled)

            // Verify only JSON feature file exists on disk (no raw audio files).
            val files = dir.listFiles().orEmpty()
            assertEquals(1, files.size)
            assertEquals(CustomWakeStore.FILE_NAME, files[0].name)

            // Toggle and threshold adjustments persist.
            EchoMuseRuntime.setCustomWakeEnabled(false)
            assertFalse(EchoMuseRuntime.state.value.customWakeEnabled)
            EchoMuseRuntime.setCustomWakeThreshold(0.85f)
            assertEquals(0.85f, EchoMuseRuntime.state.value.customWakeThreshold, 1e-4f)

            val reloaded = CustomWakeStore(dir).load()
            assertNotNull(reloaded)
            assertFalse(reloaded!!.enabled)
            assertEquals(0.85f, reloaded.threshold, 1e-4f)
            assertEquals(3, reloaded.templates.size)

            // Delete removes profile and resets state.
            EchoMuseRuntime.deleteCustomWakeProfile()
            assertFalse(EchoMuseRuntime.state.value.customWakeRegistered)
            assertNull(CustomWakeStore(dir).load())
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, initialState = EchoMuseUiState())
        }
    }

    @Test
    fun callDiagnosticsAllowsModelCustomAndManualTriggerEvents() {
        assertEquals("call wake_model", CallDiagnostics.message("call", WakeTriggerSource.WAKEWORD_MODEL.diagnosticEvent))
        assertEquals("call wake_custom", CallDiagnostics.message("call", WakeTriggerSource.WAKEWORD_CUSTOM.diagnosticEvent))
        assertEquals("call manual", CallDiagnostics.message("call", WakeTriggerSource.TAP.diagnosticEvent))
    }
}
