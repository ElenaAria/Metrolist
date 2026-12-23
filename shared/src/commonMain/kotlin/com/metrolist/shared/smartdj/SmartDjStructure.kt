/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Bars and sections of a song, from the features and the beat grid. A DJ mixes on bars and phrases and
 * hands over between sections, so these decide where a transition may start and where a song may enter.
 */

package com.metrolist.shared.smartdj

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What a stretch of a song is, as far as its sound tells. */
enum class SmartDjSectionKind {
    /** Before the song first gets going. */
    INTRO,

    /** The normal level: verses and grooves. */
    VERSE,

    /** Rises into a peak. */
    BUILD,

    /** The loudest and fullest parts: a chorus or a drop. */
    PEAK,

    /** Clearly thinner than its surroundings: a breakdown or bridge. */
    BREAK,

    /** After the last full section. */
    OUTRO,
}

/**
 * One section between two bar lines.
 *
 * @property level loudness and fullness against the song's fullest section, which is 1; a third is about 4 dB
 * @property energyDb mean loudness
 * @property drums share of beats that carry a kick or a low hit, 0..1
 */
data class SmartDjSection(
    val startMs: Long,
    val endMs: Long,
    val kind: SmartDjSectionKind,
    val level: Float,
    val energyDb: Float,
    val drums: Float,
) {
    val lengthMs: Long get() = endMs - startMs
}

/** The beats of a song with the bars they form. */
internal class SmartDjBars(
    val beats: SmartDjBeats,
    /** Index of the first downbeat among the beats, 0..3. */
    val phase: Int,
    /** 0..1, how clearly the downbeat stands out from the other candidates. */
    val confidence: Float,
)

internal object SmartDjStructure {
    private const val HOP_MS = SmartDjSpectrum.HOP_MS
    private const val EARLY_MS = 60.0
    private const val ACCENT_WEIGHT = 0.5
    private const val CHORD_WEIGHT = 1.0
    private const val CHANGE_WEIGHT = 0.15
    private const val LOW_WEIGHT = 0.15
    private const val SNARE_WEIGHT = 0.15
    private const val MIN_BARS = 8
    private const val MAX_SECTION_BARS = 64
    private const val SECTION_COST = 5.0
    private const val DB_STEP = 4f
    private const val FLUX_STEPS = 2.5f

    /** The low end makes or breaks a section for a DJ, so its two features count more than the others. */
    private const val LOW_END = 1.6f

    /** Distances between sections, in feature steps of about 4 dB. */
    private const val BODY_GAP = 1.1f
    private const val FLAT_SPAN = 0.07f
    private const val PEAK_SHARE = 0.4f
    private const val STEP = 0.4f
    private const val LEVEL_RANGE = 3f
    private const val RISE = 0.15

    /** Times of all beats, from the grid or the tracked ones, moved by [shift] of a beat. */
    fun beatTimes(
        beats: SmartDjBeats,
        durationMs: Double,
        shift: Double = 0.0,
    ): DoubleArray {
        beats.times?.let { times ->
            return DoubleArray(times.size) { i ->
                val next = if (i < times.lastIndex) times[i + 1] - times[i] else beats.periodMs.toFloat()
                times[i] + shift * next
            }
        }
        // A first beat a few milliseconds before 0 is still the first beat.
        var anchor = beats.anchorMs + shift * beats.periodMs
        while (anchor >= beats.periodMs - EARLY_MS) anchor -= beats.periodMs
        while (anchor < -EARLY_MS) anchor += beats.periodMs
        val count = max(0, ((durationMs - anchor) / beats.periodMs).toInt() + 1)
        return DoubleArray(count) { anchor + it * beats.periodMs }
    }

    /**
     * Decides which quarter of the grid period is the beat and which of four beats starts the bar, both at once.
     * Hats and off-beat bass often carry more onsets than the drums, but the harmony moves on the downbeat.
     */
    fun bars(
        features: SmartDjFeatures,
        beats: SmartDjBeats,
    ): SmartDjBars {
        val durationMs = features.hops.toDouble() * HOP_MS
        val accents = SmartDjBeatTracker.accents(features)
        var best = SmartDjBars(beats, 0, 0f)
        var bestScore = Double.NEGATIVE_INFINITY
        var second = Double.NEGATIVE_INFINITY
        for (quarter in 0 until 4) {
            val times = beatTimes(beats, durationMs, quarter / 4.0)
            if (times.size < 16) continue
            val evidence = evidence(features, times)
            val accent = ln(peaksAt(accents, times).average() + 1e-3)
            val scores = barScores(evidence)
            for (phase in 0 until 4) {
                val score = scores[phase] + ACCENT_WEIGHT * accent
                if (score > bestScore) {
                    second = bestScore
                    bestScore = score
                    val moved =
                        if (beats.times != null) {
                            SmartDjBeats(
                                beats.periodMs,
                                times.first(),
                                beats.confidence,
                                beats.stability,
                                FloatArray(times.size) { times[it].toFloat() },
                            )
                        } else {
                            SmartDjBeats(beats.periodMs, times.first(), beats.confidence, beats.stability)
                        }
                    best = SmartDjBars(moved, phase, 0f)
                } else if (score > second) {
                    second = score
                }
            }
        }
        if (bestScore == Double.NEGATIVE_INFINITY) return best
        val confidence = if (second == Double.NEGATIVE_INFINITY) 0.0 else (bestScore - second) / 0.25
        return SmartDjBars(SmartDjBeatTracker.settle(best.beats, features), best.phase, confidence.toFloat().coerceIn(0f, 1f))
    }

    internal class BeatEvidence(
        val chord: FloatArray,
        val change: FloatArray,
        val low: FloatArray,
        val snare: FloatArray,
    )

    fun evidence(
        features: SmartDjFeatures,
        times: DoubleArray,
    ): BeatEvidence {
        val lowRise = SmartDjBeatTracker.rises(features.groups[0])
        val midRise = SmartDjBeatTracker.rises(features.groups[3])
        return BeatEvidence(
            chord = chordChanges(features, times),
            change = levelChanges(features, times),
            low = peaksAt(lowRise, times),
            snare = peaksAt(midRise, times),
        )
    }

    private fun peaksAt(
        values: FloatArray,
        times: DoubleArray,
    ): FloatArray =
        FloatArray(times.size) { beat ->
            val at = (times[beat] / HOP_MS).roundToInt()
            var peak = 0f
            for (i in max(0, at - 3)..min(values.lastIndex, at + 3)) peak = max(peak, values[i])
            peak
        }

    /** How much the harmony after a beat differs from the harmony before it, 0..1. */
    private fun chordChanges(
        features: SmartDjFeatures,
        times: DoubleArray,
    ): FloatArray {
        val frames = features.chromaFrames
        val result = FloatArray(times.size)
        if (frames < 4) return result

        fun mean(
            fromMs: Double,
            toMs: Double,
        ): FloatArray {
            val sum = FloatArray(12)
            // A frame spans two hops, so the frames next to the beat hear both sides and are left out.
            val from =
                kotlin.math
                    .ceil(fromMs / features.chromaFrameMs)
                    .toInt()
                    .coerceIn(0, frames - 1)
            val to = (toMs / features.chromaFrameMs).toInt().coerceIn(from, frames - 1)
            for (frame in from..to) for (pitch in 0 until 12) sum[pitch] += features.chroma[frame * 12 + pitch]
            return sum
        }
        for (beat in 2 until times.size - 2) {
            val half = features.chromaFrameMs / 2
            val before = mean(times[beat - 2] + half, times[beat] - half)
            val after = mean(times[beat] + half, times[beat + 2] - half)
            result[beat] = 1f - correlation(before, after)
        }
        return result
    }

    private fun correlation(
        a: FloatArray,
        b: FloatArray,
    ): Float {
        val meanA = a.average().toFloat()
        val meanB = b.average().toFloat()
        var ab = 0f
        var aa = 0f
        var bb = 0f
        for (i in a.indices) {
            ab += (a[i] - meanA) * (b[i] - meanB)
            aa += (a[i] - meanA) * (a[i] - meanA)
            bb += (b[i] - meanB) * (b[i] - meanB)
        }
        val scale = sqrt(aa * bb)
        return if (scale <= 1e-12f) 1f else ab / scale
    }

    /** How much the sound of the next eight beats differs from the last eight, over all band groups, in dB. */
    private fun levelChanges(
        features: SmartDjFeatures,
        times: DoubleArray,
    ): FloatArray {
        val sums =
            features.groups.map { group ->
                DoubleArray(group.size + 1).also { for (i in group.indices) it[i + 1] = it[i] + group[i] }
            }

        fun db(
            group: Int,
            from: Double,
            to: Double,
        ): Double {
            val a = (from / HOP_MS).roundToInt().coerceIn(0, features.hops)
            val b = (to / HOP_MS).roundToInt().coerceIn(a, features.hops)
            return if (b == a) -70.0 else 10.0 * log10((sums[group][b] - sums[group][a]) / (b - a) + 1e-7)
        }
        return FloatArray(times.size) { beat ->
            if (beat < 4 || beat + 4 >= times.size) return@FloatArray 0f
            val from = times[max(0, beat - 8)]
            val to = times[min(times.lastIndex, beat + 8)]
            var total = 0.0
            for (group in sums.indices) total += abs(db(group, times[beat], to) - db(group, from, times[beat]))
            (total / sums.size).toFloat()
        }
    }

    private fun barScores(evidence: BeatEvidence): DoubleArray {
        fun phaseMeans(values: FloatArray): DoubleArray =
            DoubleArray(4) { phase ->
                var sum = 0.0
                var count = 0
                for (beat in phase until values.size step 4) {
                    sum += values[beat]
                    count++
                }
                if (count == 0) 0.0 else sum / count
            }

        val chord = phaseMeans(evidence.chord)
        val change = phaseMeans(FloatArray(evidence.change.size) { peakOf(evidence.change, it) })
        val low = phaseMeans(evidence.low)
        val snare = phaseMeans(evidence.snare)
        return DoubleArray(4) { phase ->
            CHORD_WEIGHT * ln(chord[phase] + 0.1) +
                CHANGE_WEIGHT * change[phase] / (change.max() + 1.0) +
                LOW_WEIGHT * low[phase] / (low.max() + 1e-6) -
                SNARE_WEIGHT * snare[phase] / (snare.max() + 1e-6)
        }
    }

    /** A value counts only where it is the largest within four beats to each side, squared so clear changes lead. */
    private fun peakOf(
        values: FloatArray,
        at: Int,
    ): Float {
        for (i in max(0, at - 4)..min(values.lastIndex, at + 4)) if (values[i] > values[at]) return 0f
        return values[at] * values[at]
    }

    /** Features of one bar, scaled so that about 4 dB or a clear change in rhythm counts as one step. */
    private class BarFeatures(
        val startMs: Double,
        val endMs: Double,
        val values: FloatArray,
        val energyDb: Float,
        val drums: Float,
    )

    /** Splits the song into sections between bar lines and names them. */
    fun sections(
        features: SmartDjFeatures,
        bars: SmartDjBars,
    ): List<SmartDjSection> {
        val measured = measureBars(features, bars)
        if (measured.size < MIN_BARS) return emptyList()
        val boundaries = segment(measured)
        return name(measured, boundaries)
    }

    private fun measureBars(
        features: SmartDjFeatures,
        bars: SmartDjBars,
    ): List<BarFeatures> {
        val durationMs = features.hops.toDouble() * HOP_MS
        val times = beatTimes(bars.beats, durationMs)
        val lines = (bars.phase until times.size step 4).map { times[it] }.toMutableList()
        if (lines.size < 2) return emptyList()
        // Music before the first and after the last full bar still belongs to the song.
        if (lines.first() > bars.beats.periodMs) lines.add(0, 0.0)
        if (durationMs - lines.last() > bars.beats.periodMs) lines += durationMs
        val lowRise = SmartDjBeatTracker.rises(features.groups[0])
        val kick = percentile(peaksAt(lowRise, times), 0.8f)
        val groupSums = features.groups.map(::prefix)
        val fluxSums = listOf(features.flux, features.lowFlux, features.highFlux).map(::prefix)
        val power = prefix(features.power)
        val raw =
            (0 until lines.size - 1).map { bar ->
                val from = (lines[bar] / HOP_MS).roundToInt().coerceIn(0, features.hops - 1)
                val to = (lines[bar + 1] / HOP_MS).roundToInt().coerceIn(from + 1, features.hops)

                fun mean(sums: DoubleArray) = (sums[to] - sums[from]) / (to - from)
                val values = FloatArray(groupSums.size + fluxSums.size)
                for (group in groupSums.indices) values[group] = decibels(mean(groupSums[group]))
                for (curve in fluxSums.indices) values[groupSums.size + curve] = mean(fluxSums[curve]).toFloat()
                val inside = times.filter { it >= lines[bar] - 1 && it < lines[bar + 1] - 1 }
                val hits =
                    inside.count { beat ->
                        val at = (beat / HOP_MS).roundToInt()
                        (max(0, at - 3)..min(lowRise.lastIndex, at + 3)).any { lowRise[it] >= kick * 0.5f }
                    }
                BarFeatures(
                    lines[bar],
                    lines[bar + 1],
                    values,
                    decibels(mean(power)),
                    if (inside.isEmpty()) 0f else hits.toFloat() / inside.size,
                )
            }
        for (feature in raw.first().values.indices) {
            val top = percentile(FloatArray(raw.size) { raw[it].values[feature] }, 0.9f)
            for (bar in raw) {
                val scaled =
                    if (feature < groupSums.size) {
                        (bar.values[feature] - top).coerceIn(-20f, 4f) / DB_STEP
                    } else {
                        (bar.values[feature] / max(top, 1e-6f)).coerceIn(0f, 1.3f) * FLUX_STEPS
                    }
                val lowEnd = feature == 0 || feature == groupSums.size + 1
                bar.values[feature] = if (lowEnd) scaled * LOW_END else scaled
            }
        }
        return raw
    }

    private fun prefix(values: FloatArray): DoubleArray =
        DoubleArray(values.size + 1).also {
            for (i in values.indices) {
                it[i + 1] =
                    it[i] + values[i]
            }
        }

    private fun decibels(power: Double): Float = (10.0 * log10(power + 1e-7)).toFloat()

    private fun percentile(
        values: FloatArray,
        share: Float,
    ): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sortedArray()
        return sorted[((sorted.size - 1) * share).roundToInt()]
    }

    /**
     * The split into sections with the least variation inside them. Every section costs something, and lengths that
     * are not whole phrases cost more, because music is written in groups of four and eight bars.
     *
     * @return indices of the first bar of every section, starting with 0
     */
    private fun segment(bars: List<BarFeatures>): List<Int> {
        val count = bars.size
        val dimensions = bars.first().values.size
        val sums = Array(count + 1) { DoubleArray(dimensions) }
        val squares = DoubleArray(count + 1)
        for (i in 0 until count) {
            var square = 0.0
            for (d in 0 until dimensions) {
                val value = bars[i].values[d].toDouble()
                sums[i + 1][d] = sums[i][d] + value
                square += value * value
            }
            squares[i + 1] = squares[i] + square
        }

        fun variation(
            from: Int,
            to: Int,
        ): Double {
            var square = 0.0
            for (d in 0 until dimensions) square += (sums[to][d] - sums[from][d]).let { it * it }
            return squares[to] - squares[from] - square / (to - from)
        }

        fun lengthCost(
            from: Int,
            to: Int,
        ): Double {
            val length = to - from
            // The first and the last section may be cut off by the start or the end of the recording.
            val open = from == 0 || to == count
            return when {
                length % 8 == 0 -> 0.0
                length % 4 == 0 -> 0.6
                open -> 1.2
                length % 2 == 0 -> 2.2
                else -> 3.2
            } + if (length < 4 && !open) 4.0 else 0.0
        }
        val cost = DoubleArray(count + 1) { Double.POSITIVE_INFINITY }
        val previous = IntArray(count + 1)
        cost[0] = 0.0
        for (to in 1..count) {
            for (from in max(0, to - MAX_SECTION_BARS) until to) {
                val total = cost[from] + variation(from, to) + SECTION_COST + lengthCost(from, to)
                if (total < cost[to]) {
                    cost[to] = total
                    previous[to] = from
                }
            }
        }
        val starts = mutableListOf<Int>()
        var at = count
        while (at > 0) {
            at = previous[at]
            starts += at
        }
        return starts.reversed()
    }

    private fun name(
        bars: List<BarFeatures>,
        starts: List<Int>,
    ): List<SmartDjSection> {
        class Part(
            from: Int,
            to: Int,
        ) {
            val inside = bars.subList(from, to)
            val fullness = inside.map { it.values.sum() / it.values.size }.average().toFloat()
            val energyDb = inside.map { it.energyDb }.average().toFloat()
            val drums = inside.map { it.drums }.average().toFloat()
        }
        val parts = starts.mapIndexed { index, from -> Part(from, starts.getOrElse(index + 1) { bars.size }) }
        val top = parts.maxOf { it.fullness }
        val mostDrums = parts.maxOf { it.drums }

        // A riser is loud without its drums; only a section that carries the beat belongs to the body of the song.
        fun hasDrums(part: Part) = mostDrums < 0.2f || part.drums >= mostDrums * 0.4f

        fun isBody(part: Part) = top - part.fullness <= BODY_GAP && hasDrums(part)
        val body = parts.filter(::isBody).ifEmpty { parts.filter { top - it.fullness <= BODY_GAP } }
        val bodyTop = body.maxOf { it.fullness }
        val bodySpan = bodyTop - body.minOf { it.fullness }
        // Verse and chorus often differ by a decibel or two, so the peaks are judged within the body alone.
        val peakGap = if (bodySpan < FLAT_SPAN) -1f else max(FLAT_SPAN, bodySpan * PEAK_SHARE)
        val first = parts.indexOfFirst { it in body }
        val last = parts.indexOfLast { it in body }
        return parts.mapIndexed { index, part ->
            val next = parts.getOrNull(index + 1)
            // A build leads into a section with drums; it may come in several steps.
            val leadsOn = index < last && !hasDrums(part) && (next != null && (hasDrums(next) || next.fullness - part.fullness >= STEP))
            val kind =
                when {
                    part in body -> if (bodyTop - part.fullness <= peakGap) SmartDjSectionKind.PEAK else SmartDjSectionKind.VERSE
                    leadsOn && (rises(part.inside.map { it.values }) || top - part.fullness <= BODY_GAP) -> SmartDjSectionKind.BUILD
                    index < first -> SmartDjSectionKind.INTRO
                    index > last -> SmartDjSectionKind.OUTRO
                    else -> SmartDjSectionKind.BREAK
                }
            SmartDjSection(
                startMs =
                    part.inside
                        .first()
                        .startMs
                        .toLong()
                        .coerceAtLeast(0L),
                endMs =
                    part.inside
                        .last()
                        .endMs
                        .toLong(),
                kind = kind,
                level = (1f - (top - part.fullness) / LEVEL_RANGE).coerceIn(0f, 1f),
                energyDb = part.energyDb,
                drums = part.drums,
            )
        }
    }

    /** Whether a section gains fullness towards its end. */
    private fun rises(bars: List<FloatArray>): Boolean {
        if (bars.size < 2) return false
        val half = bars.size / 2
        val before = bars.take(half).map { it.sum() / it.size }.average()
        val after = bars.drop(bars.size - half).map { it.sum() / it.size }.average()
        return after - before >= RISE
    }
}
