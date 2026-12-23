/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Tempo and beat positions of a whole song. Most produced music runs on a fixed tempo, so one grid is
 * fitted over all of it and then checked window by window; a song that leaves the grid gets its beats
 * tracked one by one instead.
 */

package com.metrolist.shared.smartdj

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * @property periodMs beat length, the mean one when the tempo drifts
 * @property anchorMs time of the first beat of the grid, from 0 on
 * @property confidence 0..1, how much the song repeats at the beat period
 * @property stability 0..1, the share of the song whose beats sit on the grid
 * @property times every beat of a song that does not keep to the grid, or null
 */
internal class SmartDjBeats(
    val periodMs: Double,
    val anchorMs: Double,
    val confidence: Float,
    val stability: Float,
    val times: FloatArray? = null,
)

internal object SmartDjBeatTracker {
    private const val HOP_MS = SmartDjSpectrum.HOP_MS
    private const val HOPS_PER_MINUTE = 60_000.0 / HOP_MS
    private const val MIN_HOPS = 8_000 / HOP_MS
    private const val PREFERRED_BPM = 120.0
    private const val PRIOR_OCTAVES = 0.9
    private const val LOW_WEIGHT = 1.5f
    private const val MAX_NOVELTY = 4f

    /** Beats per window when the grid is checked along the song. */
    private const val WINDOW_BEATS = 12

    /** A window agrees with the grid when its own best phase is this close to it. */
    private const val ON_GRID_MS = 22.0
    private const val MIN_WINDOW_STRENGTH = 0.25f

    /** Largest drift over the whole song that rounding the tempo may cause. */
    private const val MAX_ROUNDING_DRIFT_MS = 30.0
    private const val STEADY = 0.67f

    fun track(features: SmartDjFeatures): SmartDjBeats? {
        if (features.hops < MIN_HOPS) return null
        val novelty = novelty(features) ?: return null
        val correlation = autocorrelation(novelty)
        val coarse = coarsePeriod(correlation) ?: return null
        // Half-time beats alternate kick and snare, so the song may repeat every two or four beats rather than every one.
        val confidence = listOf(1, 2, 4).maxOf { correlation.at(coarse * it) / correlation[0] }.coerceIn(0f, 1f)
        var period = refinePeriod(correlation, coarse)
        var offset = bestOffset(novelty, period, 0, novelty.size)
        // The windows measure how far the song runs off the grid; a straight line through that is a tempo error.
        repeat(3) {
            val line = fitLine(windowPhases(novelty, period, offset)) ?: return@repeat
            offset += line.first
            period *= 1.0 + line.second
        }
        roundTempo(novelty, period, offset)?.let { (rounded, moved) ->
            period = rounded
            offset = moved
        }
        val windows = windowPhases(novelty, period, offset)
        val total = windows.sumOf { it.strength.toDouble() }
        val onGrid = windows.filter { abs(it.shift) * HOP_MS <= ON_GRID_MS }.sumOf { it.strength.toDouble() }
        // Windows without any beat would land on a quarter of a beat by chance this often.
        val chance = 8 * ON_GRID_MS / (period * HOP_MS)
        val stability = if (total <= 0.0) 0f else ((onGrid / total - chance) / (1 - chance)).toFloat().coerceIn(0f, 1f)
        if (stability < STEADY) {
            trackDrifting(novelty, period, confidence, stability)?.let { return it }
        }
        return SmartDjBeats(period * HOP_MS, offset * HOP_MS, confidence, stability)
    }

    /**
     * Moves the grid onto the attacks of its beats; call it once the beat is known, not an off-beat. The first beat
     * of a song that starts at once can end up a few milliseconds before 0.
     */
    fun settle(
        beats: SmartDjBeats,
        features: SmartDjFeatures,
    ): SmartDjBeats {
        val shift = attackShift(features.attack, beats)
        val times = beats.times?.let { times -> FloatArray(times.size) { (times[it] + shift).toFloat() } }
        return SmartDjBeats(beats.periodMs, beats.anchorMs + shift, beats.confidence, beats.stability, times)
    }

    /** Onset strength with the slow parts removed and every section brought to the same level. */
    private fun novelty(features: SmartDjFeatures): FloatArray? {
        val raw = FloatArray(features.hops) { features.flux[it] + LOW_WEIGHT * features.lowFlux[it] }
        val mean = smartDjMovingAverage(raw, 40)
        val rising = FloatArray(raw.size) { max(0f, raw[it] - mean[it]) }
        val squares = FloatArray(raw.size) { rising[it] * rising[it] }
        val global = sqrt(squares.average()).toFloat()
        if (global <= 1e-4f) return null
        val local = smartDjMovingAverage(squares, 600)
        return smartDjSmooth(FloatArray(raw.size) { min(MAX_NOVELTY, rising[it] / max(sqrt(local[it]), global * 0.2f)) }, 1.0)
    }

    private fun autocorrelation(novelty: FloatArray): FloatArray {
        var size = 1
        while (size < novelty.size * 2) size *= 2
        val fft = SmartDjFft(size)
        val re = FloatArray(size)
        val im = FloatArray(size)
        val mean = novelty.average().toFloat()
        for (i in novelty.indices) re[i] = novelty[i] - mean
        fft.transform(re, im)
        for (i in 0 until size) {
            re[i] = re[i] * re[i] + im[i] * im[i]
            im[i] = 0f
        }
        fft.transform(re, im)
        // Long lags overlap less of the song, so each lag is averaged over what it covers.
        val lags = novelty.size * 3 / 4
        return FloatArray(lags) { re[it] / size / (novelty.size - it) }
    }

    private fun FloatArray.at(position: Double): Float {
        val lower = position.toInt()
        if (lower < 0 || lower >= lastIndex) return 0f
        val fraction = (position - lower).toFloat()
        return this[lower] + (this[lower + 1] - this[lower]) * fraction
    }

    private fun comb(
        correlation: FloatArray,
        period: Double,
        multiples: Int,
    ): Double {
        var sum = 0.0
        var count = 0
        for (k in 1..multiples) {
            val lag = period * k
            if (lag >= correlation.size - 1) break
            sum += correlation.at(lag)
            count++
        }
        return if (count == 0) 0.0 else sum / count
    }

    private fun coarsePeriod(correlation: FloatArray): Double? {
        val shortest = HOPS_PER_MINUTE / SmartDjAnalyzer.MAX_BPM
        val longest = HOPS_PER_MINUTE / SmartDjAnalyzer.MIN_BPM
        var best = 0.0
        var bestScore = 0.0
        var period = shortest
        while (period <= longest) {
            val octaves = ln(HOPS_PER_MINUTE / period / PREFERRED_BPM) / ln(2.0)
            val score = comb(correlation, period, 8) * exp(-0.5 * (octaves / PRIOR_OCTAVES).pow(2))
            if (score > bestScore) {
                bestScore = score
                best = period
            }
            period += 0.05
        }
        return best.takeIf { bestScore > 0.0 }
    }

    /** Longer and longer combs pin the period down: an error of one hop after 256 beats is 0.01 %. */
    private fun refinePeriod(
        correlation: FloatArray,
        coarse: Double,
    ): Double {
        var period = coarse
        var multiples = 16
        while (multiples * period < correlation.size * 0.9 && multiples <= 1_024) {
            var best = period
            var bestScore = Double.NEGATIVE_INFINITY
            val step = 0.1 / multiples
            for (i in -14..14) {
                val candidate = period + i * step
                val score = comb(correlation, candidate, multiples)
                if (score > bestScore) {
                    bestScore = score
                    best = candidate
                }
            }
            period = best
            multiples *= 2
        }
        return period
    }

    /** The grid offset, in hops from the start of the song, that collects the most onset strength in a range. */
    private fun bestOffset(
        novelty: FloatArray,
        period: Double,
        from: Int,
        until: Int,
    ): Double {
        var best = 0.0
        var bestSum = Double.NEGATIVE_INFINITY
        var offset = 0.0
        while (offset < period) {
            var sum = 0.0
            var position = offset + period * kotlin.math.ceil((from - offset) / period)
            while (position < until) {
                sum += novelty.at(position)
                position += period
            }
            if (sum > bestSum) {
                bestSum = sum
                best = offset
            }
            offset += 0.25
        }
        return best
    }

    private class WindowPhase(
        /** Middle of the window, in hops. */
        val at: Double,
        /**
         * How far the window's beats sit behind the grid, in hops, modulo a quarter of a beat: a section led by
         * off-beat hats or bass keeps the same tempo and must not look like drift.
         */
        val shift: Double,
        /** How clearly the window has beats at all. */
        val strength: Float,
    )

    private fun windowPhases(
        novelty: FloatArray,
        period: Double,
        offset: Double,
    ): List<WindowPhase> {
        val result = mutableListOf<WindowPhase>()
        val beats = ((novelty.size - offset) / period).toInt()
        val steps = (period / 0.5).toInt()
        var first = 0
        while (first + WINDOW_BEATS <= beats) {
            var bestShift = 0.0
            var bestSum = Double.NEGATIVE_INFINITY
            var sum = 0.0
            for (step in 0 until steps) {
                val shift = -period / 2 + step * 0.5
                var strength = 0.0
                for (beat in first until first + WINDOW_BEATS) strength += novelty.at(offset + beat * period + shift)
                sum += strength
                if (strength > bestSum) {
                    bestSum = strength
                    bestShift = shift
                }
            }
            val mean = sum / steps
            val clarity = ((bestSum - mean) / (bestSum + 1e-6)).toFloat()
            if (bestSum / WINDOW_BEATS > MIN_WINDOW_STRENGTH) {
                val quarter = period / 4
                val folded = bestShift - (bestShift / quarter).roundToInt() * quarter
                result += WindowPhase(offset + (first + WINDOW_BEATS / 2.0) * period, folded, clarity)
            }
            first += WINDOW_BEATS / 2
        }
        return result
    }

    /** Robust line through the window phases: (shift at the start, shift per hop), or null when they do not form one. */
    private fun fitLine(windows: List<WindowPhase>): Pair<Double, Double>? {
        if (windows.size < 6) return null
        // The median slope of far-apart pairs ignores windows that locked on to an off-beat.
        val half = windows.size / 2
        val slopes =
            (0 until windows.size - half)
                .map {
                    (windows[it + half].shift - windows[it].shift) / (windows[it + half].at - windows[it].at)
                }.sorted()
        val slope = slopes[slopes.size / 2]
        val intercepts = windows.map { it.shift - slope * it.at }.sorted()
        val intercept = intercepts[intercepts.size / 2]
        val near = windows.filter { abs(it.shift - intercept - slope * it.at) < 4.0 }
        if (near.size < windows.size / 2) return intercept to slope
        var weight = 0.0
        var x = 0.0
        var y = 0.0
        for (w in near) {
            weight += w.strength
            x += w.strength * w.at
            y += w.strength * w.shift
        }
        x /= weight
        y /= weight
        var xx = 0.0
        var xy = 0.0
        for (w in near) {
            xx += w.strength * (w.at - x) * (w.at - x)
            xy += w.strength * (w.at - x) * (w.shift - y)
        }
        val fitted = if (xx > 0) xy / xx else 0.0
        return (y - fitted * x) to fitted
    }

    /**
     * Studio tempos are nearly always whole or half numbers. When one lies within what the fit can tell apart, it is
     * the better estimate: sections with softer attacks pull the line a little.
     */
    private fun roundTempo(
        novelty: FloatArray,
        period: Double,
        offset: Double,
    ): Pair<Double, Double>? {
        val bpm = HOPS_PER_MINUTE / period
        // Double time counts as well: a 181 BPM song read at 90.5 still runs on a whole number.
        val rounded = listOf(bpm.roundToInt().toDouble(), (bpm * 2).roundToInt() / 2.0).minBy { abs(it - bpm) }
        val candidate = HOPS_PER_MINUTE / rounded
        if (abs(candidate / period - 1.0) * novelty.size * HOP_MS > MAX_ROUNDING_DRIFT_MS) return null
        // Turn the grid around the middle of the song, then settle its phase again.
        val middle = ((novelty.size / 2 - offset) / period).roundToInt()
        val pivoted = offset + middle * (period - candidate)
        val shift = windowPhases(novelty, candidate, pivoted).map { it.shift }.sorted()
        if (shift.isEmpty()) return null
        return candidate to pivoted + shift[shift.size / 2]
    }

    /** Rises of the real amplitude below 2 kHz, each band group scaled to its own usual jump. */
    fun accents(features: SmartDjFeatures): FloatArray {
        val result = FloatArray(features.hops)
        for (group in 0 until 3) {
            val rise = rises(features.groups[group])
            val scale = sqrt(rise.sumOf { (it * it).toDouble() } / max(1, rise.size)).toFloat()
            if (scale <= 1e-7f) continue
            for (i in result.indices) result[i] += rise[i] / scale
        }
        return result
    }

    fun rises(power: FloatArray): FloatArray = FloatArray(power.size) { if (it < 2) 0f else max(0f, sqrt(power[it]) - sqrt(power[it - 2])) }

    /** Beats of a song with a moving tempo, by dynamic programming over the onset curve. */
    private fun trackDrifting(
        novelty: FloatArray,
        period: Double,
        confidence: Float,
        stability: Float,
    ): SmartDjBeats? {
        val score = FloatArray(novelty.size)
        val previous = IntArray(novelty.size)
        val shortest = (period * 0.7).roundToInt()
        val longest = (period * 1.4).roundToInt()
        val penalty = FloatArray(longest + 1) { if (it < shortest) 0f else (100.0 * ln(it / period).pow(2)).toFloat() }
        for (i in novelty.indices) {
            var best = 0f
            var from = -1
            for (lag in shortest..min(longest, i)) {
                val value = score[i - lag] - penalty[lag]
                if (value > best) {
                    best = value
                    from = i - lag
                }
            }
            score[i] = novelty[i] + best
            previous[i] = from
        }
        var at = (max(0, novelty.size - longest) until novelty.size).maxByOrNull { score[it] } ?: return null
        val beats = mutableListOf<Int>()
        while (at >= 0) {
            beats += at
            at = previous[at]
        }
        if (beats.size < 16) return null
        beats.reverse()
        // A short regression around every beat removes the hop raster and single misplaced beats.
        val raw = FloatArray(beats.size) { beats[it] * HOP_MS.toFloat() }
        val times =
            FloatArray(raw.size) { i ->
                val a = max(0, i - 4)
                val b = min(raw.lastIndex, i + 4)
                val n = b - a + 1
                val centre = (a + b) / 2.0
                var mean = 0.0
                for (k in a..b) mean += raw[k]
                mean /= n
                var xx = 0.0
                var xy = 0.0
                for (k in a..b) {
                    xx += (k - centre) * (k - centre)
                    xy += (k - centre) * (raw[k] - mean)
                }
                (mean + (i - centre) * xy / xx).toFloat()
            }
        val mean = (times.last() - times.first()).toDouble() / (times.size - 1)
        return SmartDjBeats(mean, times.first().toDouble(), confidence, stability, times)
    }

    /**
     * Where the attack sits relative to the grid, in milliseconds. The onset curve only resolves hops and lags the
     * sound by the analysis window; the attack envelope of all beats laid over each other shows the real edge.
     */
    private fun attackShift(
        attack: FloatArray,
        beats: SmartDjBeats,
    ): Double {
        val reach = 60
        val folded = DoubleArray(reach * 2 + 1)
        var index = 0
        while (true) {
            val at = if (beats.times != null) beats.times.getOrNull(index)?.toDouble() ?: break else beats.anchorMs + index * beats.periodMs
            index++
            val centre = at.roundToInt()
            if (centre + reach >= attack.size) break
            if (centre - reach < 0) continue
            var loudest = 0f
            for (i in centre - reach..centre + reach) loudest = max(loudest, attack[i])
            if (loudest <= 1e-9f) continue
            // Every beat counts the same, however loud its section is.
            for (i in folded.indices) folded[i] += sqrt(attack[centre - reach + i] / loudest)
        }
        var best = reach
        var bestRise = 0.0
        for (i in 6 until folded.size - 6) {
            var after = 0.0
            var before = 0.0
            for (k in 0 until 5) {
                after += folded[i + k]
                before += folded[i - 1 - k]
            }
            val rise = after - before
            if (rise > bestRise) {
                bestRise = rise
                best = i
            }
        }
        return (best - reach).toDouble()
    }
}
