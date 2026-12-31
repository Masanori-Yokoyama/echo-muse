package jp.nuits.echomuse.wake

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Two-stage on-device custom wake-word engine:
 * 1. Lightweight 40 ms RMS VAD + fixed ring buffer runs continuously with minimal CPU cost.
 * 2. MFCC extraction + Sakoe-Chiba DTW runs only when a plausible utterance ends (0.36s..2.0s).
 *
 * Temporary PCM buffers are explicitly zero-cleared immediately after feature extraction.
 */
class CustomWakeEngine(
    private val extractor: MfccExtractor = MfccExtractor(),
    private val frameSamples: Int = DEFAULT_FRAME_SAMPLES,
) {
    data class DetectionEvent(
        val triggered: Boolean,
        val score: Float,
        val minDistance: Float,
        val meanDistance: Float,
        val utteranceMs: Int,
    )

    enum class CaptureIssue {
        TOO_SHORT,
        TOO_QUIET,
        TOO_NOISY,
        EXTRACTION_FAILED,
    }

    data class UtteranceCapture(
        val features: List<FloatArray>? = null,
        val issue: CaptureIssue? = null,
        val utteranceMs: Int = 0,
        val peakRms: Float = 0f,
    )

    private val ringBuffer = ShortArray(MAX_BUFFER_FRAMES * frameSamples)
    private var ringWriteFrame = 0
    private var totalFramesSeen = 0

    // Adaptive ambient noise floor (RMS in normalized 0..1 scale)
    private var noiseFloor = INITIAL_NOISE_FLOOR
    private var speechActive = false
    private var onsetFrames = 0
    private var speechFrames = 0
    private var silenceFrames = 0
    private var utterancePeakRms = 0f
    private var cooldownFramesRemaining = 0

    fun reset() {
        ringBuffer.fill(0)
        ringWriteFrame = 0
        totalFramesSeen = 0
        noiseFloor = INITIAL_NOISE_FLOOR
        speechActive = false
        onsetFrames = 0
        speechFrames = 0
        silenceFrames = 0
        utterancePeakRms = 0f
        cooldownFramesRemaining = 0
    }

    fun startCooldown(frames: Int = COOLDOWN_FRAMES) {
        cooldownFramesRemaining = max(cooldownFramesRemaining, frames)
        clearSpeechState()
    }

    /**
     * Feeds a single 40 ms PCM frame in standby/test detection mode.
     * Returns a [DetectionEvent] only when a completed utterance is evaluated.
     */
    fun feedForDetection(
        frame: ShortArray,
        length: Int,
        profile: CustomWakeProfile?,
        thresholdOverride: Float? = null,
    ): DetectionEvent? {
        if (profile == null || !profile.isRegistered) return null
        if (cooldownFramesRemaining > 0) {
            cooldownFramesRemaining--
            writeFrame(frame, length)
            return null
        }

        val captured = feedVadAndCapture(frame, length) ?: return null
        val features = captured.features ?: return null
        val match = DtwMatcher.match(features, profile.templates)
        if (!match.isValid) return null

        val effectiveThreshold = thresholdOverride ?: profile.threshold
        val hit = match.score <= effectiveThreshold
        if (hit) {
            startCooldown()
            ringBuffer.fill(0)
        }
        return DetectionEvent(
            triggered = hit,
            score = match.score,
            minDistance = match.minDistance,
            meanDistance = match.meanDistance,
            utteranceMs = captured.utteranceMs,
        )
    }

    /**
     * Feeds a single 40 ms PCM frame during enrollment / verification capture.
     * Returns an [UtteranceCapture] once an utterance completes (or fails quality validation).
     */
    fun feedForEnrollment(frame: ShortArray, length: Int): UtteranceCapture? {
        return feedVadAndCapture(frame, length)
    }

    private fun feedVadAndCapture(frame: ShortArray, length: Int): UtteranceCapture? {
        val validLen = min(length, frameSamples).coerceAtMost(frame.size)
        if (validLen <= 0) return null

        writeFrame(frame, validLen)
        val rms = computeRms(frame, validLen)
        val startThreshold = max(MIN_SPEECH_RMS, noiseFloor * START_SNR_RATIO)
        val continueThreshold = max(MIN_CONTINUE_RMS, noiseFloor * CONTINUE_SNR_RATIO)

        if (!speechActive) {
            if (rms >= startThreshold) {
                onsetFrames++
                if (rms > utterancePeakRms) utterancePeakRms = rms
                if (onsetFrames >= ONSET_FRAMES_REQUIRED) {
                    speechActive = true
                    speechFrames = onsetFrames
                    silenceFrames = 0
                }
            } else {
                onsetFrames = 0
                utterancePeakRms = 0f
                // Adapt quickly on initial frames, then slowly track ambient noise floor.
                val alpha = if (totalFramesSeen <= FAST_ADAPT_FRAMES) NOISE_EMA_ALPHA_FAST else NOISE_EMA_ALPHA
                noiseFloor = (noiseFloor * (1f - alpha) + rms * alpha)
                    .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
            }
            return null
        }

        speechFrames++
        if (rms > utterancePeakRms) utterancePeakRms = rms

        if (rms >= continueThreshold) {
            silenceFrames = 0
        } else {
            silenceFrames++
        }

        val reachedSilenceEnd = silenceFrames >= END_SILENCE_FRAMES
        val reachedMaxLength = speechFrames >= MAX_UTTERANCE_FRAMES
        if (!reachedSilenceEnd && !reachedMaxLength) {
            return null
        }

        val activeFrames = (speechFrames - if (reachedSilenceEnd) silenceFrames else 0).coerceAtLeast(0)
        val utteranceMs = activeFrames * FRAME_DURATION_MS
        val peak = utterancePeakRms
        val currentNoise = noiseFloor

        val extractFrames = (activeFrames + PRE_ROLL_FRAMES + POST_ROLL_FRAMES)
            .coerceAtMost(min(totalFramesSeen, MAX_BUFFER_FRAMES))
        val trailingTrimFrames = if (reachedSilenceEnd) (silenceFrames - POST_ROLL_FRAMES).coerceAtLeast(0) else 0

        clearSpeechState()

        if (activeFrames < MIN_UTTERANCE_FRAMES) {
            return UtteranceCapture(issue = CaptureIssue.TOO_SHORT, utteranceMs = utteranceMs, peakRms = peak)
        }
        if (peak < MIN_VALID_PEAK_RMS) {
            return UtteranceCapture(issue = CaptureIssue.TOO_QUIET, utteranceMs = utteranceMs, peakRms = peak)
        }
        if (currentNoise > HIGH_NOISE_FLOOR_THRESHOLD && peak < currentNoise * 1.8f) {
            return UtteranceCapture(issue = CaptureIssue.TOO_NOISY, utteranceMs = utteranceMs, peakRms = peak)
        }

        val pcm = copyRecentFrames(extractFrames, skipTrailingFrames = trailingTrimFrames)
        val features = try {
            extractor.extract(pcm, pcm.size)
        } finally {
            // Explicitly wipe temporary raw PCM from memory immediately after extraction.
            pcm.fill(0)
        }

        if (features.isEmpty()) {
            return UtteranceCapture(issue = CaptureIssue.EXTRACTION_FAILED, utteranceMs = utteranceMs, peakRms = peak)
        }
        return UtteranceCapture(features = features, utteranceMs = utteranceMs, peakRms = peak)
    }

    private fun clearSpeechState() {
        speechActive = false
        onsetFrames = 0
        speechFrames = 0
        silenceFrames = 0
        utterancePeakRms = 0f
    }

    private fun writeFrame(frame: ShortArray, length: Int) {
        val base = ringWriteFrame * frameSamples
        System.arraycopy(frame, 0, ringBuffer, base, length)
        if (length < frameSamples) {
            ringBuffer.fill(0, base + length, base + frameSamples)
        }
        ringWriteFrame = (ringWriteFrame + 1) % MAX_BUFFER_FRAMES
        totalFramesSeen = min(totalFramesSeen + 1, MAX_BUFFER_FRAMES)
    }

    private fun copyRecentFrames(frameCount: Int, skipTrailingFrames: Int): ShortArray {
        val count = frameCount.coerceIn(0, MAX_BUFFER_FRAMES)
        val out = ShortArray(count * frameSamples)
        val endIndex = ((ringWriteFrame - skipTrailingFrames) % MAX_BUFFER_FRAMES + MAX_BUFFER_FRAMES) % MAX_BUFFER_FRAMES
        var readIndex = ((endIndex - count) % MAX_BUFFER_FRAMES + MAX_BUFFER_FRAMES) % MAX_BUFFER_FRAMES
        for (i in 0 until count) {
            System.arraycopy(ringBuffer, readIndex * frameSamples, out, i * frameSamples, frameSamples)
            readIndex = (readIndex + 1) % MAX_BUFFER_FRAMES
        }
        return out
    }

    companion object {
        const val DEFAULT_FRAME_SAMPLES = 960 // 40 ms at 24 kHz
        const val FRAME_DURATION_MS = 40

        private const val MAX_BUFFER_FRAMES = 65 // 2.6 seconds
        private const val PRE_ROLL_FRAMES = 4 // 160 ms
        private const val POST_ROLL_FRAMES = 2 // 80 ms
        private const val ONSET_FRAMES_REQUIRED = 2 // 80 ms
        private const val END_SILENCE_FRAMES = 7 // 280 ms (tolerates brief pause in "Hey, Muse")
        private const val MIN_UTTERANCE_FRAMES = 8 // 320 ms
        private const val MAX_UTTERANCE_FRAMES = 50 // 2000 ms
        private const val COOLDOWN_FRAMES = 38 // ~1.52 s

        private const val FAST_ADAPT_FRAMES = 8
        private const val INITIAL_NOISE_FLOOR = 0.002f
        private const val MIN_NOISE_FLOOR = 0.0005f
        private const val MAX_NOISE_FLOOR = 0.15f
        private const val NOISE_EMA_ALPHA_FAST = 0.35f
        private const val NOISE_EMA_ALPHA = 0.05f
        private const val MIN_SPEECH_RMS = 0.0045f
        private const val MIN_CONTINUE_RMS = 0.0028f
        private const val MIN_VALID_PEAK_RMS = 0.006f
        private const val HIGH_NOISE_FLOOR_THRESHOLD = 0.08f
        private const val START_SNR_RATIO = 2.0f
        private const val CONTINUE_SNR_RATIO = 1.4f

        internal fun computeRms(frame: ShortArray, length: Int): Float {
            if (length <= 0) return 0f
            var sum = 0.0
            for (i in 0 until length) {
                val v = frame[i] / 32768.0
                sum += v * v
            }
            return sqrt(sum / length).toFloat()
        }
    }
}
