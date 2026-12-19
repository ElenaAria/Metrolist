/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Musical key detection for Smart DJ: a chromagram of the whole song is matched against major and
 * minor key profiles, and keys are compared on the Camelot wheel DJs use for harmonic mixing.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A key as its pitch class of the tonic (0 = C) and mode.
 *
 * @property camelotNumber 1..12 on the Camelot wheel
 * @property camelotLetter 'A' for minor, 'B' for major
 */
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

    private companion object {
        val NAMES = listOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    }
}

/**
 * Accumulates a chromagram from mono audio with Goertzel filters on four octaves (C3..B6), on every
 * other frame to keep whole-song analysis fast, then picks the best Krumhansl-Kessler key.
 */
class SmartDjKeyDetector(
    sampleRate: Int,
) {
    private val decimation = max(1, sampleRate / TARGET_RATE)
    private val rate = sampleRate.toDouble() / decimation
    private val frame = DoubleArray(FRAME)
    private var fill = 0
    private var decimationSum = 0.0
    private var decimationCount = 0
    private var frameIndex = 0
    private val chroma = DoubleArray(12)
    private val coefficients =
        DoubleArray(BINS) { bin ->
            val midi = FIRST_MIDI + bin
            val hz = 440.0 * 2.0.pow((midi - 69) / 12.0)
            2.0 * cos(2.0 * PI * hz / rate)
        }
    private val window = DoubleArray(FRAME) { 0.5 - 0.5 * cos(2.0 * PI * it / (FRAME - 1)) }
    private val bins = DoubleArray(BINS)

    fun accept(mono: Double) {
        decimationSum += mono
        decimationCount++
        if (decimationCount < decimation) return
        frame[fill++] = decimationSum / decimationCount
        decimationSum = 0.0
        decimationCount = 0
        if (fill == FRAME) {
            if (frameIndex % 2 == 0) analyzeFrame()
            frameIndex++
            fill = 0
        }
    }

    private fun analyzeFrame() {
        var total = 0.0
        for (bin in 0 until BINS) {
            val coefficient = coefficients[bin]
            var s1 = 0.0
            var s2 = 0.0
            for (i in 0 until FRAME) {
                val s = frame[i] * window[i] + coefficient * s1 - s2
                s2 = s1
                s1 = s
            }
            val power = s1 * s1 + s2 * s2 - coefficient * s1 * s2
            bins[bin] = sqrt(max(0.0, power))
            total += bins[bin]
        }
        if (total <= 1e-9) return
        for (bin in 0 until BINS) chroma[(FIRST_MIDI + bin) % 12] += bins[bin] / total
    }

    /** The detected key and a 0..1 confidence, or null for silence or atonal material. */
    fun finish(): Pair<SmartDjKey, Float>? {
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

    private companion object {
        const val TARGET_RATE = 11_025
        const val FRAME = 4_096
        const val FIRST_MIDI = 48
        const val BINS = 48
        val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
        val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    }
}
