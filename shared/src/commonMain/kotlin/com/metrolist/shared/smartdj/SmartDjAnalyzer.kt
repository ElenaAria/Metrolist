/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Streaming analysis of the PCM a deck plays: loudness envelope, onset strength, tempo and beat phase.
 * It runs on the audio thread in 10 ms hops and never allocates after configuration; readers take an
 * immutable [SmartDjTrackProfile] snapshot.
 */

package com.metrolist.shared.smartdj

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * What the analyzer knows about a track so far. Times are media positions of the track in milliseconds.
 *
 * @property bpm tempo, or null until enough audio was heard
 * @property confidence 0..1 strength of the tempo peak
 * @property beatAnchorMs media time of a recent beat, null with [bpm]
 * @property analyzedMs media time of the newest analyzed audio
 * @property typicalEnergyDb running average loudness of the track
 * @property recentEnergyDb loudness of the last [RECENT_ENERGY_MS]
 */
data class SmartDjTrackProfile(
    val bpm: Double?,
    val confidence: Float,
    val beatAnchorMs: Double?,
    val analyzedMs: Long,
    val heardMs: Long,
    val typicalEnergyDb: Float,
    val recentEnergyDb: Float,
) {
    val beatPeriodMs: Double? get() = bpm?.let { 60_000.0 / it }

    companion object {
        const val RECENT_ENERGY_MS = 2_500L
    }
}

class SmartDjAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val hopFrames = max(1, sampleRate / HOPS_PER_SECOND)
    private val onset = FloatArray(HISTORY_HOPS)
    private val energyDb = FloatArray(HISTORY_HOPS)
    private var hopCount = 0L
    private var hopFill = 0
    private var hopSumFull = 0.0
    private var hopSumLow = 0.0
    private var lowState = 0.0
    private var previousLowDb = Float.NaN
    private var previousFullDb = Float.NaN
    private val lowCoefficient = 1.0 - exp(-2.0 * PI * LOW_BAND_HZ / sampleRate)
    private var baseMediaUs = 0L
    private var framesSinceBase = 0L
    private var typicalSum = 0.0
    private var typicalCount = 0L
    private var heardFrames = 0L
    private var hopsSinceEstimate = 0
    private val acf = DoubleArray(MAX_LAG + 2)

    @Volatile
    var profile: SmartDjTrackProfile = emptyProfile()
        private set

    /** Starts a new stream at [mediaTimeUs], keeping the learned tempo when the same track continues. */
    fun reset(
        mediaTimeUs: Long,
        keepTrackState: Boolean,
    ) {
        baseMediaUs = mediaTimeUs.coerceAtLeast(0L)
        framesSinceBase = 0L
        hopFill = 0
        hopSumFull = 0.0
        hopSumLow = 0.0
        lowState = 0.0
        previousLowDb = Float.NaN
        previousFullDb = Float.NaN
        hopCount = 0L
        onset.fill(0f)
        energyDb.fill(SILENCE_DB)
        hopsSinceEstimate = 0
        if (!keepTrackState) {
            typicalSum = 0.0
            typicalCount = 0L
            heardFrames = 0L
            profile = emptyProfile()
        }
    }

    /** Feeds interleaved 16-bit samples. */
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
        framesSinceBase += frames
        heardFrames += frames
    }

    private fun finishHop() {
        val fullDb = powerToDb(hopSumFull / hopFill)
        val lowDb = powerToDb(hopSumLow / hopFill)
        hopFill = 0
        hopSumFull = 0.0
        hopSumLow = 0.0
        val slot = (hopCount % HISTORY_HOPS).toInt()
        val rise =
            if (previousLowDb.isNaN()) {
                0f
            } else {
                // Kick drums carry most beats; the full band catches snares and hats in bass-light music.
                max(0f, lowDb - previousLowDb) + 0.5f * max(0f, fullDb - previousFullDb)
            }
        previousLowDb = lowDb
        previousFullDb = fullDb
        onset[slot] = if (fullDb > SILENCE_DB + 6f) rise else 0f
        energyDb[slot] = fullDb
        hopCount++
        if (fullDb > SILENCE_DB + 6f) {
            typicalSum += fullDb
            typicalCount++
        }
        hopsSinceEstimate++
        if (hopsSinceEstimate >= HOPS_PER_SECOND) {
            hopsSinceEstimate = 0
            estimate()
        }
    }

    private fun estimate() {
        val available = minOf(hopCount, HISTORY_HOPS.toLong()).toInt()
        val analyzedMs = hopMediaMs(hopCount)
        val recentHops = (SmartDjTrackProfile.RECENT_ENERGY_MS * HOPS_PER_SECOND / 1000).toInt().coerceAtMost(available)
        var recentSum = 0.0
        for (i in 1..recentHops) recentSum += dbToPower(energyDb[slotBack(i)])
        val recentDb = if (recentHops > 0) powerToDb(recentSum / recentHops) else SILENCE_DB
        val typicalDb = if (typicalCount > 0) (typicalSum / typicalCount).toFloat() else SILENCE_DB
        val heardMs = heardFrames * 1000 / sampleRate
        val tempo = if (available >= MIN_TEMPO_HOPS) tempo(available) else null
        val previous = profile
        val keepPrevious = tempo == null && previous.bpm != null
        profile =
            SmartDjTrackProfile(
                bpm = tempo?.bpm ?: previous.bpm.takeIf { keepPrevious },
                confidence = tempo?.confidence ?: if (keepPrevious) previous.confidence else 0f,
                beatAnchorMs = tempo?.anchorMs ?: previous.beatAnchorMs.takeIf { keepPrevious },
                analyzedMs = analyzedMs,
                heardMs = heardMs,
                typicalEnergyDb = typicalDb,
                recentEnergyDb = recentDb,
            )
    }

    private data class Tempo(
        val bpm: Double,
        val confidence: Float,
        val anchorMs: Double,
    )

    private fun tempo(available: Int): Tempo? {
        val window = minOf(available, TEMPO_WINDOW_HOPS)
        var mean = 0.0
        for (i in 1..window) mean += onset[slotBack(i)]
        mean /= window
        if (mean <= 1e-4) return null
        // Autocorrelation of the mean-removed onset curve over the tempo range.
        var acfMean = 0.0
        for (lag in MIN_LAG..MAX_LAG) {
            var sum = 0.0
            for (i in 1..window - lag) {
                sum += (onset[slotBack(i)] - mean) * (onset[slotBack(i + lag)] - mean)
            }
            acf[lag] = sum / (window - lag)
            acfMean += acf[lag]
        }
        acfMean /= (MAX_LAG - MIN_LAG + 1)
        var bestLag = -1
        var bestScore = Double.NEGATIVE_INFINITY
        for (lag in MIN_LAG + 1 until MAX_LAG) {
            if (acf[lag] < acf[lag - 1] || acf[lag] < acf[lag + 1]) continue
            val bpm = 60.0 * HOPS_PER_SECOND / lag
            // A log-normal prior around 120 BPM resolves half- and double-tempo ambiguity.
            val octaves = ln(bpm / PREFERRED_BPM) / ln(2.0)
            val score = acf[lag] * exp(-0.5 * (octaves / 0.9) * (octaves / 0.9))
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag < 0) return null
        val peak = acf[bestLag]
        if (peak <= 0.0) return null
        // Parabolic interpolation gives sub-hop period precision.
        val left = acf[bestLag - 1]
        val right = acf[bestLag + 1]
        val denominator = left - 2 * peak + right
        val shift = if (denominator != 0.0) (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5) else 0.0
        val coarsePeriod = bestLag + shift
        val confidence = ((peak - acfMean) / (abs(peak) + abs(acfMean) + 1e-9)).toFloat().coerceIn(0f, 1f)
        val (period, anchorHop) = refineBeatGrid(coarsePeriod, window)
        return Tempo(
            bpm = 60.0 * HOPS_PER_SECOND / period,
            confidence = confidence,
            anchorMs = hopMediaMsExact(anchorHop),
        )
    }

    /**
     * Searches period and phase together around [coarsePeriod] with a comb over the onset curve. A small
     * period error drifts the grid across the window, so phase alone would land off the newest beats.
     *
     * @return the refined period in hops and the absolute hop position of the most recent beat
     */
    private fun refineBeatGrid(
        coarsePeriod: Double,
        window: Int,
    ): Pair<Double, Double> {
        var bestPeriod = coarsePeriod
        var bestOffset = 0.0
        var bestSum = Double.NEGATIVE_INFINITY
        for (step in -REFINE_STEPS..REFINE_STEPS) {
            val period = coarsePeriod * (1.0 + step * REFINE_SPAN / REFINE_STEPS)
            var offset = 0.0
            while (offset < period) {
                var sum = 0.0
                var back = 1.0 + offset
                // Newer beats weigh more, so the grid fits where the next transition will use it.
                var weight = 1.0
                while (back <= window - 1) {
                    sum += weight * onsetBack(back)
                    back += period
                    weight *= 0.97
                }
                if (sum > bestSum) {
                    bestSum = sum
                    bestPeriod = period
                    bestOffset = offset
                }
                offset += PHASE_STEP
            }
        }
        // `onsetBack(1.0)` is the newest hop, index hopCount - 1.
        return bestPeriod to (hopCount - 1 - bestOffset)
    }

    /** Linearly interpolated onset strength [back] hops before the newest one (1.0 = newest). */
    private fun onsetBack(back: Double): Double {
        val lower = back.toInt()
        val fraction = back - lower
        val a = onset[slotBack(lower)]
        val b = onset[slotBack(lower + 1)]
        return a + (b - a) * fraction
    }

    private fun slotBack(back: Int): Int {
        val index = (hopCount - back) % HISTORY_HOPS
        return (if (index < 0) index + HISTORY_HOPS else index).toInt()
    }

    private fun hopMediaMs(hop: Long): Long = baseMediaUs / 1000 + hop * 1000 / HOPS_PER_SECOND

    private fun hopMediaMsExact(hop: Double): Double = baseMediaUs / 1000.0 + hop * 1000.0 / HOPS_PER_SECOND

    private fun emptyProfile() = SmartDjTrackProfile(null, 0f, null, baseMediaUs / 1000, 0L, SILENCE_DB, SILENCE_DB)

    companion object {
        const val HOPS_PER_SECOND = 100
        private const val HISTORY_HOPS = 15 * HOPS_PER_SECOND
        private const val TEMPO_WINDOW_HOPS = 12 * HOPS_PER_SECOND
        private const val MIN_TEMPO_HOPS = 6 * HOPS_PER_SECOND
        private const val LOW_BAND_HZ = 150.0
        private const val PREFERRED_BPM = 120.0
        private const val REFINE_STEPS = 12
        private const val REFINE_SPAN = 0.008
        private const val PHASE_STEP = 0.25
        const val MIN_BPM = 70.0
        const val MAX_BPM = 180.0
        private val MIN_LAG = (60.0 * HOPS_PER_SECOND / MAX_BPM).toInt()
        private val MAX_LAG = (60.0 * HOPS_PER_SECOND / MIN_BPM).toInt() + 1
        const val SILENCE_DB = -90f

        private fun powerToDb(power: Double): Float =
            if (power <=
                1e-9
            ) {
                SILENCE_DB
            } else {
                (10.0 * log10(power)).toFloat().coerceAtLeast(SILENCE_DB)
            }

        private fun dbToPower(db: Float): Double = 10.0.pow(db / 10.0)
    }
}
