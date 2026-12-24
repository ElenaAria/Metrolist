/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Musical key detection for Smart DJ: a chromagram of the whole song is matched against major and
 * minor key profiles, and keys are compared on the Camelot wheel DJs use for harmonic mixing.
 */

package com.metrolist.shared.smartdj

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A key as its pitch class of the tonic (0 = C) and mode.
 *
 * @property camelotNumber 1..12 on the Camelot wheel
 * @property camelotLetter 'A' for minor, 'B' for major
 */
@Serializable
data class SmartDjKey(
    val tonic: Int,
    val minor: Boolean,
) {
    val camelotNumber: Int
        get() {
            // Major keys: C = 8B, each fifth up adds one; the relative minor shares the number.
            val majorTonic = if (minor) (tonic + 3) % 12 else tonic
            return ((majorTonic * 7) % 12 + 7) % 12 + 1
        }

    val camelotLetter: Char get() = if (minor) 'A' else 'B'

    val camelot: String get() = "$camelotNumber$camelotLetter"

    val name: String get() = NAMES[tonic] + if (minor) "m" else ""

    /**
     * How well two keys mix: 0 for the same key, 1 for neighbours on the wheel (a fifth apart or the
     * relative key), 2 for two steps, more for clashing keys.
     */
    fun distanceTo(other: SmartDjKey): Int {
        val steps = abs(camelotNumber - other.camelotNumber).let { minOf(it, 12 - it) }
        return steps + if (camelotLetter == other.camelotLetter) 0 else 1
    }

    fun isCompatibleWith(other: SmartDjKey): Boolean = distanceTo(other) <= 1

    internal companion object {
        private val NAMES = listOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    }
}

/** Finds the key of a song from its chroma by the best Krumhansl-Kessler profile. */
internal object SmartDjKeyDetector {
    /**
     * @param frames twelve pitch classes per frame, C first
     * @return the detected key and a 0..1 confidence, or null for silence or atonal material
     */
    fun detect(frames: FloatArray): Pair<SmartDjKey, Float>? {
        val chroma = DoubleArray(12)
        for (i in frames.indices) chroma[i % 12] += frames[i].toDouble()
        if (chroma.sum() <= 1e-9) return null
        var best: SmartDjKey? = null
        var bestScore = -2.0
        var second = -2.0
        for (minor in listOf(false, true)) {
            val profile = if (minor) MINOR else MAJOR
            for (tonic in 0 until 12) {
                val score = correlation(chroma, profile, tonic)
                if (score > bestScore) {
                    second = bestScore
                    bestScore = score
                    best = SmartDjKey(tonic, minor)
                } else if (score > second) {
                    second = score
                }
            }
        }
        val confidence = ((bestScore - second) * 4 + bestScore).toFloat().coerceIn(0f, 1f)
        return best?.let { it to confidence }
    }

    private fun correlation(
        chroma: DoubleArray,
        profile: DoubleArray,
        tonic: Int,
    ): Double {
        val chromaMean = chroma.average()
        val profileMean = profile.average()
        var numerator = 0.0
        var chromaSquares = 0.0
        var profileSquares = 0.0
        for (pitch in 0 until 12) {
            val c = chroma[pitch] - chromaMean
            val p = profile[(pitch - tonic + 12) % 12] - profileMean
            numerator += c * p
            chromaSquares += c * c
            profileSquares += p * p
        }
        val denominator = sqrt(chromaSquares * profileSquares)
        return if (denominator <= 1e-12) 0.0 else numerator / denominator
    }

    private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
}
