/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Whole-song analysis for Smart DJ: decoded PCM of a complete song goes in, and a map of its tempo,
 * beat grid and structure comes out, so a transition can be planned before either song reaches it.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The structure of one song. Times are media positions in milliseconds.
 *
 * @property firstAudioMs end of the leading silence
 * @property introEndMs where the song first reaches its typical loudness
 * @property outroStartMs where the song last leaves its typical loudness
 * @property lastAudioMs start of the trailing silence
 * @property dropMs the strongest early rise in loudness, if the song has one
 * @property energyDb loudness per second
 */
class SmartDjSongMap(
    val durationMs: Long,
    val bpm: Double?,
    val confidence: Float,
    val beatAnchorMs: Double?,
    val firstAudioMs: Long,
    val introEndMs: Long,
    val outroStartMs: Long,
    val lastAudioMs: Long,
    val dropMs: Long?,
    val typicalEnergyDb: Float,
    val energyDb: FloatArray,
) {
    val beatPeriodMs: Double? get() = bpm?.let { 60_000.0 / it }

    val hasGrid: Boolean get() = bpm != null && beatAnchorMs != null && confidence >= SmartDjPlanner.MIN_CONFIDENCE

    /** Moves [ms] to the nearest grid line every [beats] beats; without a grid it is returned unchanged. */
    fun snap(
        ms: Long,
        beats: Int = 1,
        mode: SnapMode = SnapMode.NEAREST,
    ): Long {
        val period = beatPeriodMs ?: return ms
        val anchor = beatAnchorMs ?: return ms
        if (!hasGrid) return ms
        val step = period * beats
        val index = (ms - anchor) / step
        val snapped =
            when (mode) {
                SnapMode.NEAREST -> index.roundToInt()
                SnapMode.FLOOR -> floor(index).toInt()
                SnapMode.CEIL -> ceil(index).toInt()
            }
        return (anchor + snapped * step).roundToInt().toLong().coerceIn(0L, durationMs)
    }

    enum class SnapMode { NEAREST, FLOOR, CEIL }
}

/** Accumulates a complete song and builds its [SmartDjSongMap]. */
class SmartDjSongAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val hopFrames = max(1, sampleRate / HOPS_PER_SECOND)
    private var onset = FloatArray(INITIAL_HOPS)
    private var power = FloatArray(INITIAL_HOPS)
    private var hops = 0
    private var hopFill = 0
    private var hopSumFull = 0.0
    private var hopSumLow = 0.0
    private var lowState = 0.0
    private var previousLowDb = Float.NaN
    private var previousFullDb = Float.NaN
    private val lowCoefficient = 1.0 - exp(-2.0 * PI * LOW_BAND_HZ / sampleRate)

    /** Feeds interleaved 16-bit samples in playback order. */
    fun accept(
        samples: ShortArray,
        count: Int,
    ) {
        val frames = count / channels
        var index = 0
        for (frame in 0 until frames) {
            var mono = 0.0
            for (c in 0 until channels) mono += samples[index + c]
            index += channels
            mono /= channels * 32768.0
            lowState += lowCoefficient * (mono - lowState)
            hopSumFull += mono * mono
            hopSumLow += lowState * lowState
            hopFill++
            if (hopFill == hopFrames) finishHop()
        }
    }

    private fun finishHop() {
        val meanPower = hopSumFull / hopFill
        val fullDb = powerToDb(meanPower)
        val lowDb = powerToDb(hopSumLow / hopFill)
        hopFill = 0
        hopSumFull = 0.0
        hopSumLow = 0.0
        if (hops == onset.size) {
            onset = onset.copyOf(onset.size * 2)
            power = power.copyOf(power.size * 2)
        }
        val rise = if (previousLowDb.isNaN()) 0f else max(0f, lowDb - previousLowDb) + 0.5f * max(0f, fullDb - previousFullDb)
        previousLowDb = lowDb
        previousFullDb = fullDb
        onset[hops] = if (fullDb > SILENCE_DB + 6f) rise else 0f
        power[hops] = meanPower.toFloat()
        hops++
    }

    fun finish(): SmartDjSongMap {
        val durationMs = hops * 1000L / HOPS_PER_SECOND
        val seconds = max(1, (hops + HOPS_PER_SECOND - 1) / HOPS_PER_SECOND)
        val energy =
            FloatArray(seconds) { second ->
                var sum = 0.0
                var count = 0
                for (hop in second * HOPS_PER_SECOND until minOf(hops, (second + 1) * HOPS_PER_SECOND)) {
                    sum += power[hop]
                    count++
                }
                if (count == 0) SILENCE_DB else powerToDb(sum / count)
            }
        val audible = energy.filter { it > AUDIBLE_DB }.sorted()
        val typical = if (audible.isEmpty()) SILENCE_DB else audible[audible.size / 2]
        val silence = maxOf(AUDIBLE_DB, typical - SILENCE_BELOW_TYPICAL_DB)
        val smoothed = FloatArray(seconds) { i -> mean(energy, i - 1, i + 1) }
        val firstAudio = energy.indexOfFirst { it > silence }.coerceAtLeast(0)
        val lastAudio = energy.indexOfLast { it > silence }.let { if (it < 0) seconds - 1 else it } + 1
        val loud = typical - LOUD_BELOW_TYPICAL_DB
        val introEnd = (firstAudio until lastAudio).firstOrNull { smoothed[it] >= loud } ?: firstAudio
        val outroStart = ((firstAudio until lastAudio).lastOrNull { smoothed[it] >= loud } ?: (lastAudio - 1)) + 1
        val drop = findDrop(smoothed, introEnd, lastAudio)
        val grid = beatGrid()
        return SmartDjSongMap(
            durationMs = durationMs,
            bpm = grid?.first,
            confidence = grid?.third ?: 0f,
            beatAnchorMs = grid?.second,
            firstAudioMs = firstAudio * 1000L,
            introEndMs = introEnd * 1000L,
            outroStartMs = minOf(outroStart, lastAudio) * 1000L,
            lastAudioMs = minOf(lastAudio * 1000L, durationMs),
            dropMs = drop?.let { it * 1000L },
            typicalEnergyDb = typical,
            energyDb = energy,
        )
    }

    /** The second with the strongest rise of the next 4 s over the previous 4 s, early in the song. */
    private fun findDrop(
        smoothed: FloatArray,
        introEnd: Int,
        lastAudio: Int,
    ): Int? {
        var best: Int? = null
        var bestRise = DROP_RISE_DB
        val from = maxOf(4, introEnd - 8)
        val until = minOf(lastAudio - 4, maxOf(from, minOf(MAX_DROP_SECOND, lastAudio / 2)))
        for (second in from until until) {
            val rise = mean(smoothed, second, second + 3) - mean(smoothed, second - 4, second - 1)
            if (rise > bestRise) {
                bestRise = rise
                best = second
            }
        }
        return best
    }

    private fun mean(
        values: FloatArray,
        from: Int,
        to: Int,
    ): Float {
        var sum = 0f
        var count = 0
        for (i in from.coerceAtLeast(0)..to.coerceAtMost(values.lastIndex)) {
            sum += values[i]
            count++
        }
        return if (count == 0) SILENCE_DB else sum / count
    }

    /** Tempo from three windows across the song, then one grid phase fitted over the whole song. */
    private fun beatGrid(): Triple<Double, Double, Float>? {
        if (hops < MIN_TEMPO_HOPS) return null
        val estimates =
            listOf(0.3, 0.5, 0.7).mapNotNull { at ->
                val length = minOf(TEMPO_WINDOW_HOPS, hops)
                val start = ((hops - length) * at).toInt().coerceIn(0, hops - length)
                tempo(start, length)
            }
        if (estimates.isEmpty()) return null
        val period = estimates.map { it.first }.sorted()[estimates.size / 2]
        val confidence = estimates.map { it.second }.average().toFloat()
        val (refined, anchorHop) = fitGrid(period)
        return Triple(60.0 * HOPS_PER_SECOND / refined, anchorHop * 1000.0 / HOPS_PER_SECOND, confidence)
    }

    private fun tempo(
        start: Int,
        length: Int,
    ): Pair<Double, Float>? {
        var mean = 0.0
        for (i in start until start + length) mean += onset[i]
        mean /= length
        if (mean <= 1e-4) return null
        val acf = DoubleArray(MAX_LAG + 2)
        var acfMean = 0.0
        for (lag in MIN_LAG..MAX_LAG) {
            var sum = 0.0
            for (i in start until start + length - lag) sum += (onset[i] - mean) * (onset[i + lag] - mean)
            acf[lag] = sum / (length - lag)
            acfMean += acf[lag]
        }
        acfMean /= (MAX_LAG - MIN_LAG + 1)
        var bestLag = -1
        var bestScore = Double.NEGATIVE_INFINITY
        for (lag in MIN_LAG + 1 until MAX_LAG) {
            if (acf[lag] < acf[lag - 1] || acf[lag] < acf[lag + 1]) continue
            val bpm = 60.0 * HOPS_PER_SECOND / lag
            val octaves = ln(bpm / PREFERRED_BPM) / ln(2.0)
            val score = acf[lag] * exp(-0.5 * (octaves / 0.9).pow(2))
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag < 0 || acf[bestLag] <= 0.0) return null
        val left = acf[bestLag - 1]
        val right = acf[bestLag + 1]
        val peak = acf[bestLag]
        val denominator = left - 2 * peak + right
        val shift = if (denominator != 0.0) (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5) else 0.0
        val confidence = ((peak - acfMean) / (abs(peak) + abs(acfMean) + 1e-9)).toFloat().coerceIn(0f, 1f)
        return (bestLag + shift) to confidence
    }

    /** Fits period and phase over the whole song; returns the period in hops and the first beat's hop. */
    private fun fitGrid(coarsePeriod: Double): Pair<Double, Double> {
        var bestPeriod = coarsePeriod
        var bestOffset = 0.0
        var bestSum = Double.NEGATIVE_INFINITY
        for (step in -GRID_STEPS..GRID_STEPS) {
            val period = coarsePeriod * (1.0 + step * GRID_SPAN / GRID_STEPS)
            var offset = 0.0
            while (offset < period) {
                var sum = 0.0
                var position = offset
                while (position < hops - 1) {
                    val lower = position.toInt()
                    sum += onset[lower] + (onset[lower + 1] - onset[lower]) * (position - lower)
                    position += period
                }
                if (sum > bestSum) {
                    bestSum = sum
                    bestPeriod = period
                    bestOffset = offset
                }
                offset += PHASE_STEP
            }
        }
        return bestPeriod to bestOffset
    }

    private companion object {
        const val HOPS_PER_SECOND = 100
        const val INITIAL_HOPS = 360 * HOPS_PER_SECOND
        const val TEMPO_WINDOW_HOPS = 15 * HOPS_PER_SECOND
        const val MIN_TEMPO_HOPS = 8 * HOPS_PER_SECOND
        const val LOW_BAND_HZ = 150.0
        const val PREFERRED_BPM = 120.0
        val MIN_LAG = (60.0 * HOPS_PER_SECOND / SmartDjAnalyzer.MAX_BPM).toInt()
        val MAX_LAG = (60.0 * HOPS_PER_SECOND / SmartDjAnalyzer.MIN_BPM).toInt() + 1
        const val GRID_STEPS = 16
        const val GRID_SPAN = 0.004
        const val PHASE_STEP = 0.25
        const val SILENCE_DB = -90f
        const val AUDIBLE_DB = -60f
        const val SILENCE_BELOW_TYPICAL_DB = 30f
        const val LOUD_BELOW_TYPICAL_DB = 4f
        const val DROP_RISE_DB = 5f
        const val MAX_DROP_SECOND = 120

        fun powerToDb(power: Double): Float = if (power <= 1e-9) SILENCE_DB else (10.0 * log10(power)).toFloat().coerceAtLeast(SILENCE_DB)
    }
}
