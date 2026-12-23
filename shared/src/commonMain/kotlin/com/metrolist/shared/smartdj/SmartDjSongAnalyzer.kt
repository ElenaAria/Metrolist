/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Whole-song analysis for Smart DJ: decoded PCM of a complete song goes in, and its map comes out.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Accumulates a complete song and builds its [SmartDjSongMap].
 *
 * @param startMs media time of the first sample, for files whose audio does not start at 0
 */
class SmartDjSongAnalyzer(
    private val sampleRate: Int,
    private val channels: Int,
    private val startMs: Double = 0.0,
) {
    private val spectrum = SmartDjSpectrum(sampleRate)
    private val hopFrames = max(1, sampleRate / HOPS_PER_SECOND)
    private val power = SmartDjFloats(INITIAL_HOPS)
    private val lowPower = SmartDjFloats(INITIAL_HOPS)
    private val midPower = SmartDjFloats(INITIAL_HOPS)
    private val midHighPass = SmartDjBiquad().apply { coefficients = SmartDjBiquadCoefficients.highPass(sampleRate.toDouble(), 300.0) }
    private val midLowPass = SmartDjBiquad().apply { coefficients = SmartDjBiquadCoefficients.lowPass(sampleRate.toDouble(), 3_400.0) }
    private val midSample = FloatArray(1)
    private var hopFill = 0
    private var hopSumFull = 0.0
    private var hopSumLow = 0.0
    private var hopSumMid = 0.0
    private var lowState = 0.0
    private val lowCoefficient = 1.0 - exp(-2.0 * PI * LOW_BAND_HZ / sampleRate)

    /** Feeds interleaved 16-bit samples in playback order. */
    fun accept(
        samples: ShortArray,
        count: Int,
    ) {
        val frames = count / channels
        val scale = 1f / (channels * 32768f)
        var index = 0
        for (frame in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += samples[index + c]
            index += channels
            val mono = sum * scale
            spectrum.accept(mono)
            lowState += lowCoefficient * (mono - lowState)
            midSample[0] = mono
            midHighPass.process(midSample, 0, 1, 1)
            midLowPass.process(midSample, 0, 1, 1)
            hopSumFull += mono * mono
            hopSumLow += lowState * lowState
            hopSumMid += midSample[0] * midSample[0]
            hopFill++
            if (hopFill == hopFrames) {
                power.add((hopSumFull / hopFill).toFloat())
                lowPower.add((hopSumLow / hopFill).toFloat())
                midPower.add((hopSumMid / hopFill).toFloat())
                hopFill = 0
                hopSumFull = 0.0
                hopSumLow = 0.0
                hopSumMid = 0.0
            }
        }
    }

    fun finish(): SmartDjSongMap {
        val hops = power.size
        val durationMs = hops * 1000L / HOPS_PER_SECOND
        val seconds = max(1, (hops + HOPS_PER_SECOND - 1) / HOPS_PER_SECOND)
        val energy = FloatArray(seconds) { second -> meanDb(power, second * HOPS_PER_SECOND, (second + 1) * HOPS_PER_SECOND) }
        val audible = energy.filter { it > AUDIBLE_DB }.sorted()
        val typical = if (audible.isEmpty()) SILENCE_DB else audible[audible.size / 2]
        val silence = maxOf(AUDIBLE_DB, typical - SILENCE_BELOW_TYPICAL_DB)
        val (firstAudio, lastAudio) = audibleRange(silence)

        val features = spectrum.finish()
        val tracked = SmartDjBeatTracker.track(features)?.takeIf { it.confidence >= SmartDjPlanner.MIN_CONFIDENCE }
        val bars = tracked?.let { SmartDjStructure.bars(features, it) }
        val sections = bars?.let { SmartDjStructure.sections(features, it) }.orEmpty()
        val body = sections.filter { it.kind == SmartDjSectionKind.VERSE || it.kind == SmartDjSectionKind.PEAK }
        val smoothed = FloatArray(seconds) { i -> mean(energy, i - 1, i + 1) }
        val loud = typical - LOUD_BELOW_TYPICAL_DB
        val firstSecond = (firstAudio / 1000).toInt()
        val lastSecond = ((lastAudio + 999) / 1000).toInt().coerceIn(firstSecond + 1, seconds.coerceAtLeast(firstSecond + 1))
        // Bar lines are exact; without a grid the loudness per second has to do.
        val introEnd =
            body.firstOrNull()?.startMs
                ?: ((firstSecond until lastSecond).firstOrNull { smoothed.getOrElse(it) { SILENCE_DB } >= loud } ?: firstSecond) * 1000L
        val outroStart =
            body.lastOrNull()?.endMs
                ?: (((firstSecond until lastSecond).lastOrNull { smoothed.getOrElse(it) { SILENCE_DB } >= loud } ?: (lastSecond - 1)) + 1) *
                1000L
        val key = SmartDjKeyDetector.detect(features.chroma)
        val beats = bars?.beats

        fun media(ms: Long): Long = (ms + startMs).roundToLong()
        return SmartDjSongMap(
            durationMs = media(durationMs),
            bpm = beats?.let { 60_000.0 / it.periodMs },
            confidence = beats?.confidence ?: 0f,
            beatAnchorMs = beats?.let { it.anchorMs + startMs },
            firstAudioMs = media(firstAudio),
            introEndMs = media(maxOf(introEnd, firstAudio)),
            outroStartMs = media(outroStart.coerceIn(firstAudio, lastAudio)),
            lastAudioMs = media(lastAudio),
            dropMs =
                (
                    if (sections.isEmpty()) {
                        findDrop(
                            smoothed,
                            (introEnd / 1000).toInt(),
                            lastSecond,
                        )
                    } else {
                        sectionDrop(sections, durationMs)
                    }
                )?.let(::media),
            typicalEnergyDb = typical,
            energyDb = energy,
            vocalDb = vocals(seconds, energy, silence),
            bassShare = bassShare(),
            onsetDensity = onsetDensity(features, (lastAudio - firstAudio) / 1000f),
            tempoStability = beats?.stability ?: 0f,
            chorusMs =
                sections
                    .firstOrNull {
                        it.kind == SmartDjSectionKind.PEAK && it.startMs > introEnd + CHORUS_AFTER_MS
                    }?.let { media(it.startMs) },
            key = key?.first,
            keyConfidence = key?.second ?: 0f,
            beatTimes = beats?.times?.let { times -> FloatArray(times.size) { (times[it] + startMs).toFloat() } },
            downbeat = bars?.takeIf { it.confidence > 0f }?.phase,
            sections = sections.map { it.copy(startMs = media(it.startMs), endMs = media(it.endMs)) },
        )
    }

    private fun meanDb(
        values: SmartDjFloats,
        from: Int,
        until: Int,
    ): Float {
        val end = minOf(values.size, until)
        if (end <= from) return SILENCE_DB
        var sum = 0.0
        for (hop in from until end) sum += values.values[hop]
        return powerToDb(sum / (end - from))
    }

    /** Media range between the leading and the trailing silence, judged over 50 ms. */
    private fun audibleRange(silenceDb: Float): Pair<Long, Long> {
        fun heard(hop: Int) = meanDb(power, max(0, hop - 2), hop + 3) > silenceDb
        val first = (0 until power.size).firstOrNull(::heard) ?: return 0L to power.size * 1000L / HOPS_PER_SECOND
        val last = (power.size - 1 downTo first).first(::heard)
        return max(0, first - 1) * 1000L / HOPS_PER_SECOND to minOf(power.size, last + 3) * 1000L / HOPS_PER_SECOND
    }

    /** The entry of a full section after a thinner one, in the first half of the song, with the largest step up. */
    private fun sectionDrop(
        sections: List<SmartDjSection>,
        durationMs: Long,
    ): Long? =
        sections
            .zipWithNext()
            .filter { (before, after) ->
                after.kind == SmartDjSectionKind.PEAK && before.kind != SmartDjSectionKind.PEAK &&
                    after.startMs <= maxOf(durationMs * 6 / 10, 60_000L) &&
                    (after.level - before.level >= DROP_LEVEL || after.drums - before.drums >= DROP_DRUMS)
            }.maxByOrNull { (before, after) -> after.level - before.level + (after.drums - before.drums) }
            ?.second
            ?.startMs

    /** The second with the strongest rise of the next 4 s over the previous 4 s, early in a song without a grid. */
    private fun findDrop(
        smoothed: FloatArray,
        introEnd: Int,
        lastAudio: Int,
    ): Long? {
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
        return best?.let { it * 1000L }
    }

    private fun bassShare(): Float {
        var low = 0.0
        var full = 0.0
        for (hop in 0 until power.size) {
            low += lowPower.values[hop]
            full += power.values[hop]
        }
        return if (full <= 1e-12) 0f else (low / full).toFloat()
    }

    private fun vocals(
        seconds: Int,
        energy: FloatArray,
        silence: Float,
    ): FloatArray {
        val share =
            FloatArray(seconds) { second ->
                var mid = 0.0
                var full = 0.0
                for (hop in second * HOPS_PER_SECOND until minOf(power.size, (second + 1) * HOPS_PER_SECOND)) {
                    mid += midPower.values[hop]
                    full += power.values[hop]
                }
                if (full <= 1e-12 || energy[second] <= silence) Float.NaN else (10.0 * log10(maxOf(mid, 1e-12) / full)).toFloat()
            }
        // Syllables make the mid band flicker 3..8 times a second; sustained instruments do not.
        val flicker =
            FloatArray(seconds) { second ->
                val from = second * HOPS_PER_SECOND
                val until = minOf(power.size, from + HOPS_PER_SECOND)
                if (until - from < 10 || share[second].isNaN()) {
                    Float.NaN
                } else {
                    var sum = 0.0
                    var squares = 0.0
                    for (hop in from until until) {
                        val db = powerToDb(midPower.values[hop].toDouble()).toDouble()
                        sum += db
                        squares += db * db
                    }
                    val count = until - from
                    val mean = sum / count
                    sqrt(maxOf(0.0, squares / count - mean * mean)).toFloat()
                }
            }
        val medianShare = median(share)
        val medianFlicker = median(flicker)
        return FloatArray(seconds) {
            if (share[it].isNaN() || flicker[it].isNaN()) 0f else share[it] - medianShare + (flicker[it] - medianFlicker)
        }
    }

    /** Local peaks of the onset curve clearly above the song's usual rise, per audible second. */
    private fun onsetDensity(
        features: SmartDjFeatures,
        audibleSeconds: Float,
    ): Float {
        val curve = features.flux
        val rising = curve.filter { it > 0f }
        if (rising.isEmpty() || audibleSeconds < 1f) return 0f
        val mean = rising.average()
        val deviation = sqrt(rising.sumOf { (it - mean) * (it - mean) } / rising.size)
        val threshold = (mean + 1.5 * deviation).toFloat()
        var strong = 0
        var last = -PEAK_SPACING_HOPS
        for (hop in 1 until curve.size - 1) {
            val value = curve[hop]
            if (value < threshold || value < curve[hop - 1] || value < curve[hop + 1] || hop - last < PEAK_SPACING_HOPS) continue
            strong++
            last = hop
        }
        return strong / audibleSeconds
    }

    private fun median(values: FloatArray): Float {
        val finite = values.filter { !it.isNaN() }.sorted()
        return if (finite.isEmpty()) 0f else finite[finite.size / 2]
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

    private companion object {
        const val HOPS_PER_SECOND = 100
        const val INITIAL_HOPS = 24_000
        const val LOW_BAND_HZ = 150.0
        const val SILENCE_DB = -90f
        const val AUDIBLE_DB = -60f
        const val SILENCE_BELOW_TYPICAL_DB = 30f
        const val LOUD_BELOW_TYPICAL_DB = 4f
        const val DROP_RISE_DB = 5f
        const val MAX_DROP_SECOND = 120
        const val DROP_LEVEL = 0.12f
        const val DROP_DRUMS = 0.4f
        const val CHORUS_AFTER_MS = 4_000L
        const val PEAK_SPACING_HOPS = 8

        fun powerToDb(power: Double): Float = if (power <= 1e-9) SILENCE_DB else (10.0 * log10(power)).toFloat().coerceAtLeast(SILENCE_DB)
    }
}
