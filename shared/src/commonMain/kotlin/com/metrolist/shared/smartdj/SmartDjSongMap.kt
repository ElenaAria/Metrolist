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
import kotlin.math.sqrt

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
    /** Share of the mid band (300 Hz..3.4 kHz) per second against the song's median share, in dB; high values suggest vocals. */
    val vocalDb: FloatArray = FloatArray(0),
    /** Share of the low band (below 150 Hz) in the song's power, 0..1. */
    val bassShare: Float = 0f,
    /** Strong onsets per second over the audible part. */
    val onsetDensity: Float = 0f,
    /** 0..1: how steady the tempo stays across the song; low for rubato, live or unquantized music. */
    val tempoStability: Float = 0f,
    /** Start of the first sustained loud section after the intro, usually the chorus. */
    val chorusMs: Long? = null,
    val key: SmartDjKey? = null,
    val keyConfidence: Float = 0f,
) {
    val genre: SmartDjGenre by lazy { SmartDjGenre.classify(this) }

    /** True when a beat grid can be trusted for alignment and tempo matching. */
    val steadyGrid: Boolean get() = hasGrid && tempoStability >= SmartDjGenre.STEADY_TEMPO

    /** Mean vocal score over [fromMs]..[toMs]. */
    fun vocalBetween(
        fromMs: Long,
        toMs: Long,
    ): Float {
        if (vocalDb.isEmpty()) return 0f
        val from = (fromMs / 1000).toInt().coerceIn(0, vocalDb.lastIndex)
        val to = (toMs / 1000).toInt().coerceIn(from, vocalDb.lastIndex)
        var sum = 0f
        for (i in from..to) sum += vocalDb[i]
        return sum / (to - from + 1)
    }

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
    private var lowPower = FloatArray(INITIAL_HOPS)
    private var midPower = FloatArray(INITIAL_HOPS)
    private var hopSumMid = 0.0
    private val midHighPass = SmartDjBiquad().apply { coefficients = SmartDjBiquadCoefficients.highPass(sampleRate.toDouble(), 300.0) }
    private val midLowPass = SmartDjBiquad().apply { coefficients = SmartDjBiquadCoefficients.lowPass(sampleRate.toDouble(), 3_400.0) }
    private val midSample = FloatArray(1)
    private val keyDetector = SmartDjKeyDetector(sampleRate)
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
            midSample[0] = mono.toFloat()
            midHighPass.process(midSample, 0, 1, 1)
            midLowPass.process(midSample, 0, 1, 1)
            hopSumFull += mono * mono
            hopSumLow += lowState * lowState
            hopSumMid += midSample[0] * midSample[0]
            keyDetector.accept(mono)
            hopFill++
            if (hopFill == hopFrames) finishHop()
        }
    }

    private fun finishHop() {
        val meanPower = hopSumFull / hopFill
        val fullDb = powerToDb(meanPower)
        val lowDb = powerToDb(hopSumLow / hopFill)
        val lowMean = hopSumLow / hopFill
        val midMean = hopSumMid / hopFill
        hopFill = 0
        hopSumFull = 0.0
        hopSumLow = 0.0
        hopSumMid = 0.0
        if (hops == onset.size) {
            onset = onset.copyOf(onset.size * 2)
            power = power.copyOf(power.size * 2)
            lowPower = lowPower.copyOf(lowPower.size * 2)
            midPower = midPower.copyOf(midPower.size * 2)
        }
        lowPower[hops] = lowMean.toFloat()
        midPower[hops] = midMean.toFloat()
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
        val features = features(seconds, energy, silence, smoothed, typical, introEnd, lastAudio, grid?.first)
        val key = keyDetector.finish()
        return SmartDjSongMap(
            vocalDb = features.vocal,
            bassShare = features.bassShare,
            onsetDensity = features.onsetDensity,
            tempoStability = features.stability,
            chorusMs = features.chorus?.let { it * 1000L },
            key = key?.first,
            keyConfidence = key?.second ?: 0f,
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

    private class Features(
        val vocal: FloatArray,
        val bassShare: Float,
        val onsetDensity: Float,
        val stability: Float,
        val chorus: Int?,
    )

    private fun features(
        seconds: Int,
        energy: FloatArray,
        silence: Float,
        smoothed: FloatArray,
        typical: Float,
        introEnd: Int,
        lastAudio: Int,
        bpm: Double?,
    ): Features {
        var lowSum = 0.0
        var fullSum = 0.0
        for (hop in 0 until hops) {
            lowSum += lowPower[hop]
            fullSum += power[hop]
        }
        val midShareDb =
            FloatArray(seconds) { second ->
                var mid = 0.0
                var full = 0.0
                for (hop in second * HOPS_PER_SECOND until minOf(hops, (second + 1) * HOPS_PER_SECOND)) {
                    mid += midPower[hop]
                    full += power[hop]
                }
                if (full <= 1e-12 || energy[second] <= silence) Float.NaN else (10.0 * log10(maxOf(mid, 1e-12) / full)).toFloat()
            }
        // Syllables make the mid band flicker 3..8 times a second; sustained instruments do not.
        val midFlicker =
            FloatArray(seconds) { second ->
                val from = second * HOPS_PER_SECOND
                val until = minOf(hops, from + HOPS_PER_SECOND)
                if (until - from < 10 || midShareDb[second].isNaN()) {
                    Float.NaN
                } else {
                    var sum = 0.0
                    var squares = 0.0
                    for (hop in from until until) {
                        val db = powerToDb(midPower[hop].toDouble()).toDouble()
                        sum += db
                        squares += db * db
                    }
                    val count = until - from
                    val mean = sum / count
                    sqrt(maxOf(0.0, squares / count - mean * mean)).toFloat()
                }
            }
        val medianShare = median(midShareDb)
        val medianFlicker = median(midFlicker)
        val vocal =
            FloatArray(seconds) {
                if (midShareDb[it].isNaN() ||
                    midFlicker[it].isNaN()
                ) {
                    0f
                } else {
                    (midShareDb[it] - medianShare) + (midFlicker[it] - medianFlicker)
                }
            }
        // Strong onsets are local peaks clearly above the song's typical rise.
        val nonZero = (0 until hops).map { onset[it] }.filter { it > 0f }
        val onsetMean = if (nonZero.isEmpty()) 0.0 else nonZero.average()
        val onsetDeviation = if (nonZero.isEmpty()) 0.0 else sqrt(nonZero.sumOf { (it - onsetMean) * (it - onsetMean) } / nonZero.size)
        val threshold = (onsetMean + 1.5 * onsetDeviation).toFloat()
        var strong = 0
        var lastPeak = -PEAK_SPACING_HOPS
        for (hop in 1 until hops - 1) {
            val value = onset[hop]
            if (value < threshold || value < onset[hop - 1] || value < onset[hop + 1] || hop - lastPeak < PEAK_SPACING_HOPS) continue
            strong++
            lastPeak = hop
        }
        val audibleSeconds = energy.count { it > silence }.coerceAtLeast(1)
        return Features(
            vocal = vocal,
            bassShare = if (fullSum <= 1e-12) 0f else (lowSum / fullSum).toFloat(),
            onsetDensity = strong.toFloat() / audibleSeconds,
            stability = tempoStability(bpm),
            chorus = findChorus(smoothed, typical, introEnd, lastAudio),
        )
    }

    private fun median(values: FloatArray): Float {
        val finite = values.filter { !it.isNaN() }.sorted()
        return if (finite.isEmpty()) 0f else finite[finite.size / 2]
    }

    /** Agreement of local tempo estimates across the song with the song's tempo, 0..1. */
    private fun tempoStability(bpm: Double?): Float {
        if (bpm == null || hops < MIN_TEMPO_HOPS * 2) return 0f
        val period = 60.0 * HOPS_PER_SECOND / bpm
        val windows = 6
        val length = minOf(TEMPO_WINDOW_HOPS, hops)
        var agreeing = 0
        var measured = 0
        for (w in 0 until windows) {
            val start = ((hops - length).toLong() * w / (windows - 1)).toInt().coerceIn(0, hops - length)
            val local = tempo(start, length) ?: continue
            measured++
            val ratio = local.first / period
            // Half and double time count as the same grid.
            val folded = listOf(ratio, ratio * 2, ratio / 2).minBy { abs(it - 1.0) }
            if (abs(folded - 1.0) <= 0.015) agreeing++
        }
        return if (measured == 0) 0f else agreeing.toFloat() / windows
    }

    /** First run of at least 8 s at or above the typical loudness after the intro. */
    private fun findChorus(
        smoothed: FloatArray,
        typical: Float,
        introEnd: Int,
        lastAudio: Int,
    ): Int? {
        var runStart = -1
        for (second in maxOf(introEnd, 1) until lastAudio) {
            if (smoothed[second] >= typical + 0.5f) {
                if (runStart < 0) runStart = second
                if (second - runStart + 1 >= 8 && runStart > introEnd + 4) return runStart
            } else {
                runStart = -1
            }
        }
        return null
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

        fun tryGrid(
            period: Double,
            offset: Double,
        ) {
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
        }
        for (step in -GRID_STEPS..GRID_STEPS) {
            val period = coarsePeriod * (1.0 + step * GRID_SPAN / GRID_STEPS)
            var offset = 0.0
            while (offset < period) {
                tryGrid(period, offset)
                offset += PHASE_STEP
            }
        }
        // One coarse step moves the last beats of a four-minute song by about 60 ms, and transitions happen there.
        val coarseBest = bestPeriod
        val coarseOffset = bestOffset
        for (step in -FINE_STEPS..FINE_STEPS) {
            val period = coarseBest + coarsePeriod * step * GRID_SPAN / GRID_STEPS / FINE_STEPS
            for (shift in -FINE_PHASE_STEPS..FINE_PHASE_STEPS) {
                val offset = coarseOffset + shift * PHASE_STEP
                if (offset >= 0.0) tryGrid(period, offset)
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
        const val FINE_STEPS = 8
        const val FINE_PHASE_STEPS = 12
        const val SILENCE_DB = -90f
        const val AUDIBLE_DB = -60f
        const val SILENCE_BELOW_TYPICAL_DB = 30f
        const val LOUD_BELOW_TYPICAL_DB = 4f
        const val DROP_RISE_DB = 5f
        const val MAX_DROP_SECOND = 120
        const val PEAK_SPACING_HOPS = 8

        fun powerToDb(power: Double): Float = if (power <= 1e-9) SILENCE_DB else (10.0 * log10(power)).toFloat().coerceAtLeast(SILENCE_DB)
    }
}
