package jp.nuits.echomuse.wake

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin 24 kHz MFCC (+ delta MFCC) feature extractor with utterance-level CMVN.
 *
 * Designed for low-overhead on-device custom wake-word matching on Echo Show 5.
 * Never persists raw PCM; callers should zero-clear any temporary PCM buffers after extraction.
 */
class MfccExtractor(
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val frameLength: Int = DEFAULT_FRAME_LENGTH,
    val frameStep: Int = DEFAULT_FRAME_STEP,
    val fftSize: Int = DEFAULT_FFT_SIZE,
    val numMelFilters: Int = DEFAULT_NUM_MEL_FILTERS,
    val numCepstra: Int = DEFAULT_NUM_CEPSTRA,
    val includeDelta: Boolean = true,
    val preEmphasis: Float = DEFAULT_PRE_EMPHASIS,
    minFreqHz: Double = DEFAULT_MIN_FREQ_HZ,
    maxFreqHz: Double = DEFAULT_MAX_FREQ_HZ,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(frameLength in 1..fftSize) { "frameLength must be in 1..fftSize" }
        require(frameStep > 0) { "frameStep must be positive" }
        require(fftSize > 0 && (fftSize and (fftSize - 1)) == 0) { "fftSize must be a power of 2" }
        require(numMelFilters >= numCepstra + 1) { "numMelFilters must exceed numCepstra" }
        require(numCepstra >= 1) { "numCepstra must be positive" }
    }

    val featureDim: Int = if (includeDelta) numCepstra * 2 else numCepstra

    private val hammingWindow: FloatArray = FloatArray(frameLength) { i ->
        (0.54 - 0.46 * cos(2.0 * PI * i / (frameLength - 1).coerceAtLeast(1))).toFloat()
    }

    private val halfFft = fftSize / 2
    private val melFilters: Array<FloatArray> = buildMelFilterBank(
        sampleRate = sampleRate,
        fftSize = fftSize,
        numFilters = numMelFilters,
        minFreqHz = minFreqHz,
        maxFreqHz = min(maxFreqHz, sampleRate / 2.0),
    )

    // Type-II DCT matrix skipping C0 (uses k = 1..numCepstra).
    private val dctMatrix: Array<FloatArray> = Array(numCepstra) { c ->
        val k = c + 1
        val scale = sqrt(2.0 / numMelFilters)
        FloatArray(numMelFilters) { m ->
            (scale * cos(PI * k * (m + 0.5) / numMelFilters)).toFloat()
        }
    }

    private val bitReverse: IntArray = buildBitReverseTable(fftSize)
    private val cosTable: FloatArray = FloatArray(halfFft) { i -> cos(-2.0 * PI * i / fftSize).toFloat() }
    private val sinTable: FloatArray = FloatArray(halfFft) { i -> sin(-2.0 * PI * i / fftSize).toFloat() }

    /**
     * Extracts CMVN-normalized MFCC feature frames from 16-bit mono PCM samples.
     * Returns an empty list if input is too short or effectively silent.
     */
    fun extract(pcm: ShortArray, length: Int = pcm.size): List<FloatArray> {
        val validLength = length.coerceIn(0, pcm.size)
        if (validLength < frameLength) return emptyList()

        val numFrames = 1 + (validLength - frameLength) / frameStep
        if (numFrames < MIN_FEATURE_FRAMES) return emptyList()

        // Normalize to [-1, 1] and apply pre-emphasis.
        val emphasized = FloatArray(validLength)
        var peakAbs = 0f
        var prev = 0f
        for (i in 0 until validLength) {
            val cur = pcm[i] / 32768f
            val absVal = if (cur < 0f) -cur else cur
            if (absVal > peakAbs) peakAbs = absVal
            emphasized[i] = cur - preEmphasis * prev
            prev = cur
        }
        if (peakAbs < SILENCE_PEAK_THRESHOLD) return emptyList()

        val real = FloatArray(fftSize)
        val imag = FloatArray(fftSize)
        val powerSpec = FloatArray(halfFft + 1)
        val logMel = FloatArray(numMelFilters)

        val staticFrames = Array(numFrames) { FloatArray(numCepstra) }

        for (f in 0 until numFrames) {
            val offset = f * frameStep
            for (i in 0 until frameLength) {
                real[i] = emphasized[offset + i] * hammingWindow[i]
                imag[i] = 0f
            }
            for (i in frameLength until fftSize) {
                real[i] = 0f
                imag[i] = 0f
            }

            fftInPlace(real, imag)

            for (bin in 0..halfFft) {
                val re = real[bin]
                val im = imag[bin]
                powerSpec[bin] = (re * re + im * im) / fftSize
            }

            for (m in 0 until numMelFilters) {
                val filter = melFilters[m]
                var energy = 0.0
                for (bin in 0..halfFft) {
                    val w = filter[bin]
                    if (w != 0f) energy += powerSpec[bin] * w
                }
                logMel[m] = ln(max(energy, LOG_FLOOR)).toFloat()
            }

            val cepstra = staticFrames[f]
            for (c in 0 until numCepstra) {
                val row = dctMatrix[c]
                var sum = 0f
                for (m in 0 until numMelFilters) {
                    sum += row[m] * logMel[m]
                }
                cepstra[c] = if (sum.isFinite()) sum else 0f
            }
        }

        val combined: List<FloatArray> = if (includeDelta) {
            appendDeltas(staticFrames)
        } else {
            staticFrames.toList()
        }

        return applyCmvn(combined)
    }

    private fun appendDeltas(staticFrames: Array<FloatArray>): List<FloatArray> {
        val n = staticFrames.size
        val denom = 10f // 2 * (1^2 + 2^2) for N=2 regression delta
        return List(n) { t ->
            val out = FloatArray(numCepstra * 2)
            val cur = staticFrames[t]
            System.arraycopy(cur, 0, out, 0, numCepstra)

            val prev1 = staticFrames[(t - 1).coerceIn(0, n - 1)]
            val next1 = staticFrames[(t + 1).coerceIn(0, n - 1)]
            val prev2 = staticFrames[(t - 2).coerceIn(0, n - 1)]
            val next2 = staticFrames[(t + 2).coerceIn(0, n - 1)]

            for (c in 0 until numCepstra) {
                val delta = ((next1[c] - prev1[c]) + 2f * (next2[c] - prev2[c])) / denom
                out[numCepstra + c] = if (delta.isFinite()) delta else 0f
            }
            out
        }
    }

    private fun applyCmvn(frames: List<FloatArray>): List<FloatArray> {
        if (frames.isEmpty()) return frames
        val dim = frames[0].size
        val count = frames.size.toDouble()
        val mean = DoubleArray(dim)
        val variance = DoubleArray(dim)

        for (frame in frames) {
            for (d in 0 until dim) {
                mean[d] += frame[d]
            }
        }
        for (d in 0 until dim) {
            mean[d] /= count
        }

        for (frame in frames) {
            for (d in 0 until dim) {
                val diff = frame[d] - mean[d]
                variance[d] += diff * diff
            }
        }
        val invStd = FloatArray(dim) { d ->
            val std = sqrt(variance[d] / count)
            if (std > CMVN_STD_FLOOR) (1.0 / std).toFloat() else 0f
        }
        val meanF = FloatArray(dim) { d -> mean[d].toFloat() }

        for (frame in frames) {
            for (d in 0 until dim) {
                val normalized = (frame[d] - meanF[d]) * invStd[d]
                frame[d] = if (normalized.isFinite()) normalized else 0f
            }
        }
        return frames
    }

    private fun fftInPlace(real: FloatArray, imag: FloatArray) {
        for (i in 0 until fftSize) {
            val j = bitReverse[i]
            if (j > i) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        var size = 2
        while (size <= fftSize) {
            val halfSize = size / 2
            val tableStep = fftSize / size
            var i = 0
            while (i < fftSize) {
                var k = 0
                for (j in i until i + halfSize) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val l = j + halfSize
                    val tpre = real[l] * wr - imag[l] * wi
                    val tpim = real[l] * wi + imag[l] * wr
                    real[l] = real[j] - tpre
                    imag[l] = imag[j] - tpim
                    real[j] += tpre
                    imag[j] += tpim
                    k += tableStep
                }
                i += size
            }
            size = size shl 1
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 24_000
        const val DEFAULT_FRAME_LENGTH = 600 // 25 ms at 24 kHz
        const val DEFAULT_FRAME_STEP = 240 // 10 ms at 24 kHz
        const val DEFAULT_FFT_SIZE = 1024
        const val DEFAULT_NUM_MEL_FILTERS = 26
        const val DEFAULT_NUM_CEPSTRA = 12 // C1..C12 (C0 excluded)
        const val DEFAULT_PRE_EMPHASIS = 0.97f
        const val DEFAULT_MIN_FREQ_HZ = 80.0
        const val DEFAULT_MAX_FREQ_HZ = 8000.0
        const val MIN_FEATURE_FRAMES = 8

        private const val SILENCE_PEAK_THRESHOLD = 1e-4f
        private const val LOG_FLOOR = 1e-10
        private const val CMVN_STD_FLOOR = 1e-5

        private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
        private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

        private fun buildMelFilterBank(
            sampleRate: Int,
            fftSize: Int,
            numFilters: Int,
            minFreqHz: Double,
            maxFreqHz: Double,
        ): Array<FloatArray> {
            val halfFft = fftSize / 2
            val minMel = hzToMel(minFreqHz)
            val maxMel = hzToMel(maxFreqHz)
            val binPoints = IntArray(numFilters + 2) { i ->
                val mel = minMel + (maxMel - minMel) * i / (numFilters + 1)
                val hz = melToHz(mel)
                ((fftSize + 1) * hz / sampleRate).toInt().coerceIn(0, halfFft)
            }

            return Array(numFilters) { m ->
                val filter = FloatArray(halfFft + 1)
                val left = binPoints[m]
                val center = binPoints[m + 1]
                val right = binPoints[m + 2]

                if (center > left) {
                    for (bin in left until center) {
                        filter[bin] = ((bin - left).toDouble() / (center - left)).toFloat()
                    }
                }
                if (right > center) {
                    for (bin in center..right) {
                        filter[bin] = ((right - bin).toDouble() / (right - center)).toFloat()
                    }
                }
                if (left == center && center == right && center in filter.indices) {
                    filter[center] = 1f
                }
                filter
            }
        }

        private fun buildBitReverseTable(size: Int): IntArray {
            val bits = Integer.numberOfTrailingZeros(size)
            return IntArray(size) { i ->
                var x = i
                var rev = 0
                for (b in 0 until bits) {
                    rev = (rev shl 1) or (x and 1)
                    x = x ushr 1
                }
                rev
            }
        }
    }
}
