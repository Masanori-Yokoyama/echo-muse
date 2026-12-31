package jp.nuits.echomuse.wake

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class MfccExtractorTest {

    private val extractor = MfccExtractor()

    @Test
    fun silenceAndTooShortInputReturnEmptyWithoutCrashing() {
        assertTrue(extractor.extract(ShortArray(0)).isEmpty())
        assertTrue(extractor.extract(ShortArray(100)).isEmpty())
        assertTrue(extractor.extract(ShortArray(24_000)).isEmpty()) // 1 second of zeros
    }

    @Test
    fun constantDcSignalDoesNotProduceNaNOrInfinity() {
        val dc = ShortArray(24_000) { 1000 }
        val frames = extractor.extract(dc)
        for (frame in frames) {
            assertEquals(extractor.featureDim, frame.size)
            for (v in frame) {
                assertTrue("Expected finite value, got $v", v.isFinite())
            }
        }
    }

    @Test
    fun syntheticSpeechLikeSignalExtractsFiniteCmvnNormalizedFeatures() {
        val pcm = synthesizeChirp(durationMs = 800, startHz = 250.0, endHz = 1800.0)
        val frames = extractor.extract(pcm)
        assertTrue("Expected >= 50 frames, got ${frames.size}", frames.size >= 50)
        assertEquals(24, frames[0].size)

        for (frame in frames) {
            for (v in frame) {
                assertTrue("Expected finite MFCC value, got $v", v.isFinite())
            }
        }

        // Verify CMVN: each dimension's mean is close to 0.
        for (d in 0 until extractor.featureDim) {
            val mean = frames.map { it[d].toDouble() }.average()
            assertEquals("Dimension $d mean should be ~0", 0.0, mean, 1e-3)
        }
    }

    @Test
    fun amplitudeScalingInvariantDueToCmvn() {
        val quiet = synthesizeChirp(durationMs = 700, startHz = 300.0, endHz = 1500.0, amplitude = 4000.0)
        val loud = synthesizeChirp(durationMs = 700, startHz = 300.0, endHz = 1500.0, amplitude = 20000.0)
        val fQuiet = extractor.extract(quiet)
        val fLoud = extractor.extract(loud)
        assertEquals(fQuiet.size, fLoud.size)
        val dist = DtwMatcher.distance(fQuiet, fLoud)
        assertTrue("Expected small distance across volume change, got $dist", dist < 0.05f)
    }

    companion object {
        fun synthesizeChirp(
            durationMs: Int,
            startHz: Double,
            endHz: Double,
            sampleRate: Int = MfccExtractor.DEFAULT_SAMPLE_RATE,
            amplitude: Double = 14000.0,
        ): ShortArray {
            val n = sampleRate * durationMs / 1000
            var phase = 0.0
            return ShortArray(n) { i ->
                val t = i.toDouble() / n
                val freq = startHz + (endHz - startHz) * t
                phase += 2.0 * PI * freq / sampleRate
                val s = amplitude * (0.7 * sin(phase) + 0.3 * sin(2.0 * phase))
                s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }
}
