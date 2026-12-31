package jp.nuits.echomuse.wake

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Sakoe-Chiba band-constrained Dynamic Time Warping (DTW) matcher and threshold calibrator.
 */
object DtwMatcher {

    const val MIN_THRESHOLD = 0.25f
    const val MAX_THRESHOLD = 1.60f
    const val DEFAULT_THRESHOLD = 0.72f
    private const val MAX_LENGTH_RATIO = 2.3f
    private const val BAND_RATIO = 0.25f
    private const val MIN_BAND_PADDING = 6

    data class MatchResult(
        val score: Float,
        val minDistance: Float,
        val meanDistance: Float,
        val distances: List<Float>,
    ) {
        val isValid: Boolean get() = score.isFinite()
    }

    data class CalibrationResult(
        val initialThreshold: Float,
        val intraMin: Float,
        val intraMean: Float,
        val intraMax: Float,
    )

    data class VerificationFeedback(
        val passed: Boolean,
        val score: Float,
        val suggestedThreshold: Float? = null,
    )

    /**
     * Computes symmetric path-normalized Sakoe-Chiba DTW distance between two MFCC sequences.
     *
     * Uses symmetric step weights (diagonal: 2*d, horizontal/vertical: 1*d) normalized by (n + m),
     * so identical sequences yield 0.0 and uniform frame distance c yields c regardless of length.
     */
    fun distance(
        seqA: List<FloatArray>,
        seqB: List<FloatArray>,
        bandRatio: Float = BAND_RATIO,
    ): Float {
        val n = seqA.size
        val m = seqB.size
        if (n == 0 || m == 0) return Float.POSITIVE_INFINITY

        val dim = seqA[0].size
        if (dim == 0 || seqB[0].size != dim) return Float.POSITIVE_INFINITY

        val ratio = max(n, m).toFloat() / min(n, m).toFloat()
        if (ratio > MAX_LENGTH_RATIO) return Float.POSITIVE_INFINITY

        val band = max(
            abs(n - m) + MIN_BAND_PADDING,
            (max(n, m) * bandRatio).toInt(),
        )

        val inf = Float.POSITIVE_INFINITY
        var prev = FloatArray(m + 1) { inf }
        var curr = FloatArray(m + 1) { inf }
        prev[0] = 0f

        val invSqrtDim = 1f / sqrt(dim.toFloat())

        for (i in 1..n) {
            curr.fill(inf)
            val a = seqA[i - 1]
            // Center j around the scaled diagonal so unequal lengths remain reachable.
            val center = (i.toLong() * m / n).toInt()
            val jStart = max(1, center - band)
            val jEnd = min(m, center + band)

            for (j in jStart..jEnd) {
                val frameDist = rmsEuclidean(a, seqB[j - 1], invSqrtDim)
                val diag = prev[j - 1]
                val up = prev[j]
                val left = curr[j - 1]

                var best = if (diag.isFinite()) diag + 2f * frameDist else inf
                if (up.isFinite()) {
                    val c = up + frameDist
                    if (c < best) best = c
                }
                if (left.isFinite()) {
                    val c = left + frameDist
                    if (c < best) best = c
                }
                curr[j] = best
            }

            val swap = prev
            prev = curr
            curr = swap
        }

        val total = prev[m]
        if (!total.isFinite()) return Float.POSITIVE_INFINITY
        return total / (n + m).toFloat()
    }

    /**
     * Matches a query sequence against registered templates.
     * Combines minimum and mean distance (60% min, 40% mean) to stay responsive while rejecting
     * accidental single-template collisions.
     */
    fun match(query: List<FloatArray>, templates: List<List<FloatArray>>): MatchResult {
        if (query.isEmpty() || templates.isEmpty()) {
            return MatchResult(
                score = Float.POSITIVE_INFINITY,
                minDistance = Float.POSITIVE_INFINITY,
                meanDistance = Float.POSITIVE_INFINITY,
                distances = emptyList(),
            )
        }

        val distances = templates.map { template -> distance(query, template) }
        val finite = distances.filter { it.isFinite() }
        if (finite.isEmpty()) {
            return MatchResult(
                score = Float.POSITIVE_INFINITY,
                minDistance = Float.POSITIVE_INFINITY,
                meanDistance = Float.POSITIVE_INFINITY,
                distances = distances,
            )
        }

        val minDist = finite.min()
        val meanDist = finite.sum() / finite.size.toFloat()
        val combined = 0.6f * minDist + 0.4f * meanDist
        return MatchResult(
            score = combined,
            minDistance = minDist,
            meanDistance = meanDist,
            distances = distances,
        )
    }

    /**
     * Derives an initial threshold from the pairwise distances of the 3 enrollment templates.
     */
    fun calibrate(templates: List<List<FloatArray>>): CalibrationResult {
        require(templates.size >= 2) { "At least 2 templates are required for calibration" }
        val pairs = mutableListOf<Float>()
        for (i in templates.indices) {
            for (j in i + 1 until templates.size) {
                val d = distance(templates[i], templates[j])
                if (d.isFinite()) pairs.add(d)
            }
        }
        if (pairs.isEmpty()) {
            return CalibrationResult(DEFAULT_THRESHOLD, DEFAULT_THRESHOLD, DEFAULT_THRESHOLD, DEFAULT_THRESHOLD)
        }
        val intraMin = pairs.min()
        val intraMean = pairs.sum() / pairs.size.toFloat()
        val intraMax = pairs.max()
        val raw = max(intraMax * 1.25f, intraMean * 1.35f)
        return CalibrationResult(
            initialThreshold = raw.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD),
            intraMin = intraMin,
            intraMean = intraMean,
            intraMax = intraMax,
        )
    }

    /**
     * Evaluates Step 4 (positive test). If slightly above threshold, proposes a calibrated bump.
     */
    fun evaluatePositive(score: Float, currentThreshold: Float): VerificationFeedback {
        if (!score.isFinite()) return VerificationFeedback(passed = false, score = score)
        if (score <= currentThreshold) {
            return VerificationFeedback(passed = true, score = score)
        }
        val suggested = if (score <= currentThreshold * 1.30f && score * 1.08f <= MAX_THRESHOLD) {
            (score * 1.08f).coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        } else {
            null
        }
        return VerificationFeedback(passed = false, score = score, suggestedThreshold = suggested)
    }

    /**
     * Evaluates Step 5 (negative test). Must NOT trigger (score > threshold).
     * If triggered but cleanly separated from the positive score, suggests a midpoint threshold.
     */
    fun evaluateNegative(
        negativeScore: Float,
        currentThreshold: Float,
        positiveScore: Float?,
    ): VerificationFeedback {
        if (!negativeScore.isFinite()) {
            // Length mismatch or totally different pattern -> safely rejected.
            return VerificationFeedback(passed = true, score = negativeScore)
        }
        if (negativeScore > currentThreshold) {
            return VerificationFeedback(passed = true, score = negativeScore)
        }
        val suggested = if (positiveScore != null && positiveScore.isFinite() && negativeScore > positiveScore * 1.08f) {
            ((positiveScore + negativeScore) * 0.5f).coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        } else {
            null
        }
        return VerificationFeedback(passed = false, score = negativeScore, suggestedThreshold = suggested)
    }

    private fun rmsEuclidean(a: FloatArray, b: FloatArray, invSqrtDim: Float): Float {
        var sum = 0f
        for (i in a.indices) {
            val diff = a[i] - b[i]
            sum += diff * diff
        }
        return sqrt(sum) * invSqrtDim
    }
}
