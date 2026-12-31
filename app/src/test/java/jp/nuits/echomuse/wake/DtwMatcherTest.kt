package jp.nuits.echomuse.wake

import org.junit.Assert.*
import org.junit.Test

class DtwMatcherTest {

    private val extractor = MfccExtractor()

    @Test
    fun identicalSequenceHasZeroDistance() {
        val pcm = MfccExtractorTest.synthesizeChirp(durationMs = 800, startHz = 280.0, endHz = 2000.0)
        val features = extractor.extract(pcm)
        val dist = DtwMatcher.distance(features, features)
        assertEquals(0f, dist, 1e-5f)
    }

    @Test
    fun timeStretchedSignalHasLowerDistanceThanDifferentPattern() {
        val base = extractor.extract(
            MfccExtractorTest.synthesizeChirp(durationMs = 800, startHz = 300.0, endHz = 2200.0),
        )
        val slower = extractor.extract(
            MfccExtractorTest.synthesizeChirp(durationMs = 1000, startHz = 300.0, endHz = 2200.0),
        )
        val reverse = extractor.extract(
            MfccExtractorTest.synthesizeChirp(durationMs = 800, startHz = 2200.0, endHz = 300.0),
        )

        val distSamePattern = DtwMatcher.distance(base, slower)
        val distDifferentPattern = DtwMatcher.distance(base, reverse)

        assertTrue(
            "Expected time-stretched ($distSamePattern) < different pattern ($distDifferentPattern)",
            distSamePattern < distDifferentPattern * 0.6f,
        )
    }

    @Test
    fun calibrationAndPositiveNegativeEvaluationProduceConsistentThresholds() {
        val t1 = extractor.extract(MfccExtractorTest.synthesizeChirp(780, 300.0, 2100.0))
        val t2 = extractor.extract(MfccExtractorTest.synthesizeChirp(820, 310.0, 2150.0))
        val t3 = extractor.extract(MfccExtractorTest.synthesizeChirp(860, 295.0, 2050.0))
        val templates = listOf(t1, t2, t3)

        val cal = DtwMatcher.calibrate(templates)
        assertTrue(cal.initialThreshold in DtwMatcher.MIN_THRESHOLD..DtwMatcher.MAX_THRESHOLD)

        val positive = extractor.extract(MfccExtractorTest.synthesizeChirp(800, 305.0, 2120.0))
        val posMatch = DtwMatcher.match(positive, templates)
        val posEval = DtwMatcher.evaluatePositive(posMatch.score, cal.initialThreshold)
        assertTrue("Positive sample should pass: score=${posMatch.score}, th=${cal.initialThreshold}", posEval.passed)

        val negative = extractor.extract(MfccExtractorTest.synthesizeChirp(800, 2400.0, 350.0))
        val negMatch = DtwMatcher.match(negative, templates)
        val negEval = DtwMatcher.evaluateNegative(negMatch.score, cal.initialThreshold, posMatch.score)
        assertTrue("Negative sample should be rejected: score=${negMatch.score}, th=${cal.initialThreshold}", negEval.passed)
    }

    @Test
    fun negativeCollisionSuggestsMidpointWhenSeparatedFromPositive() {
        val feedback = DtwMatcher.evaluateNegative(
            negativeScore = 0.70f,
            currentThreshold = 0.80f,
            positiveScore = 0.40f,
        )
        assertFalse(feedback.passed)
        assertNotNull(feedback.suggestedThreshold)
        assertEquals(0.55f, feedback.suggestedThreshold!!, 1e-4f)
    }
}
