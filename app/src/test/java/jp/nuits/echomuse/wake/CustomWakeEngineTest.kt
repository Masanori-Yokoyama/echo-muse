package jp.nuits.echomuse.wake

import org.junit.Assert.*
import org.junit.Test

class CustomWakeEngineTest {

    private val frameSize = CustomWakeEngine.DEFAULT_FRAME_SAMPLES

    private fun feedFrames(
        pcm: ShortArray,
        action: (ShortArray, Int) -> Unit,
    ) {
        val frame = ShortArray(frameSize)
        var offset = 0
        while (offset < pcm.size) {
            val len = minOf(frameSize, pcm.size - offset)
            System.arraycopy(pcm, offset, frame, 0, len)
            if (len < frameSize) frame.fill(0, len, frameSize)
            action(frame, frameSize)
            offset += frameSize
        }
    }

    @Test
    fun vadDetectsRegisteredUtteranceAndRejectsDifferentUtterance() {
        val engine = CustomWakeEngine()
        val silence = ShortArray(frameSize * 12) // 480 ms silence
        val targetWave = MfccExtractorTest.synthesizeChirp(durationMs = 800, startHz = 300.0, endHz = 2100.0)
        val otherWave = MfccExtractorTest.synthesizeChirp(durationMs = 800, startHz = 2300.0, endHz = 300.0)

        // Capture 3 templates via enrollment mode.
        val templates = mutableListOf<List<FloatArray>>()
        repeat(3) {
            engine.reset()
            var captured: CustomWakeEngine.UtteranceCapture? = null
            feedFrames(silence + targetWave + silence) { frame, len ->
                val res = engine.feedForEnrollment(frame, len)
                if (res != null) captured = res
            }
            assertNotNull("Expected enrollment capture", captured)
            assertNull("Unexpected capture issue: ${captured?.issue}", captured?.issue)
            templates.add(captured!!.features!!)
        }

        val cal = DtwMatcher.calibrate(templates)
        val profile = CustomWakeProfile(
            enabled = true,
            threshold = cal.initialThreshold,
            calibratedThreshold = cal.initialThreshold,
            templates = templates,
        )

        // Positive detection.
        engine.reset()
        var positiveEvent: CustomWakeEngine.DetectionEvent? = null
        feedFrames(silence + targetWave + silence) { frame, len ->
            val ev = engine.feedForDetection(frame, len, profile)
            if (ev != null) positiveEvent = ev
        }
        assertNotNull("Expected detection event for target utterance", positiveEvent)
        assertTrue("Target utterance should trigger (score=${positiveEvent?.score}, th=${profile.threshold})", positiveEvent!!.triggered)

        // Negative detection.
        engine.reset()
        var negativeEvent: CustomWakeEngine.DetectionEvent? = null
        feedFrames(silence + otherWave + silence) { frame, len ->
            val ev = engine.feedForDetection(frame, len, profile)
            if (ev != null) negativeEvent = ev
        }
        if (negativeEvent != null) {
            assertFalse("Different utterance must not trigger (score=${negativeEvent?.score}, th=${profile.threshold})", negativeEvent!!.triggered)
        }
    }

    @Test
    fun shortNoiseBurstIsRejectedAsTooShort() {
        val engine = CustomWakeEngine()
        val silence = ShortArray(frameSize * 10)
        val shortClick = MfccExtractorTest.synthesizeChirp(durationMs = 120, startHz = 500.0, endHz = 1200.0)

        var captured: CustomWakeEngine.UtteranceCapture? = null
        feedFrames(silence + shortClick + silence) { frame, len ->
            val res = engine.feedForEnrollment(frame, len)
            if (res != null) captured = res
        }
        assertNotNull(captured)
        assertEquals(CustomWakeEngine.CaptureIssue.TOO_SHORT, captured!!.issue)
        assertNull(captured!!.features)
    }
}
