/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The map of one song: its tempo, beat grid, bars and sections, so a transition can be planned before
 * either song reaches it.
 */

package com.metrolist.shared.smartdj

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The structure of one song. Times are media positions in milliseconds.
 *
 * @property firstAudioMs end of the leading silence
 * @property introEndMs where the song first gets going
 * @property outroStartMs where its last full section ends
 * @property lastAudioMs start of the trailing silence
 * @property dropMs the clearest entry of a full section after a thinner one in the first half, if the song has one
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
    /** 0..1: how much of the song keeps to its beat grid; low for rubato, live or unquantized music. */
    val tempoStability: Float = 0f,
    /** Start of the first peak section after the song has been going for a while, usually the chorus. */
    val chorusMs: Long? = null,
    val key: SmartDjKey? = null,
    val keyConfidence: Float = 0f,
    /** Every beat of a song whose tempo moves, in milliseconds, or null when one grid fits the whole song. */
    val beatTimes: FloatArray? = null,
    /** Index of the first beat that starts a bar of four, 0..3, or null when the bars are unknown. */
    val downbeat: Int? = null,
    /** The song from start to end, split between bar lines; empty when it has no usable grid. */
    val sections: List<SmartDjSection> = emptyList(),
) {
    val genre: SmartDjGenre by lazy { SmartDjGenre.classify(this) }

    /** Share of beats with a kick or another low hit in the full sections, 0..1. */
    val drums: Float by lazy {
        val body = sections.filter { it.kind == SmartDjSectionKind.PEAK || it.kind == SmartDjSectionKind.VERSE }
        val length = body.sumOf { it.lengthMs }
        if (length <= 0L) 0f else (body.sumOf { it.drums.toDouble() * it.lengthMs } / length).toFloat()
    }

    /** True when a beat grid can be trusted for alignment and tempo matching. */
    val steadyGrid: Boolean get() = hasGrid && tempoStability >= SmartDjGenre.STEADY_TEMPO

    /** Mean vocal score over [fromMs]..[toMs]. */
    fun vocalBetween(
        fromMs: Long,
        toMs: Long,
    ): Float = meanBetween(vocalDb, fromMs, toMs)

    /** Mean loudness over [fromMs]..[toMs], in dB. */
    fun energyBetween(
        fromMs: Long,
        toMs: Long,
    ): Float = if (energyDb.isEmpty()) typicalEnergyDb else meanBetween(energyDb, fromMs, toMs)

    private fun meanBetween(
        values: FloatArray,
        fromMs: Long,
        toMs: Long,
    ): Float {
        if (values.isEmpty()) return 0f
        val from = (fromMs / 1000).toInt().coerceIn(0, values.lastIndex)
        val to = (toMs / 1000).toInt().coerceIn(from, values.lastIndex)
        var sum = 0f
        for (i in from..to) sum += values[i]
        return sum / (to - from + 1)
    }

    val beatPeriodMs: Double? get() = bpm?.let { 60_000.0 / it }

    val hasGrid: Boolean get() = bpm != null && beatAnchorMs != null && confidence >= SmartDjPlanner.MIN_CONFIDENCE

    fun sectionAt(ms: Long): SmartDjSection? = sections.lastOrNull { it.startMs <= ms }

    /** Media time of the beat with [index], counted from the first beat of the song; negative indices lie before it. */
    fun beatTime(index: Int): Double {
        val period = beatPeriodMs ?: 0.0
        val times = beatTimes ?: return (beatAnchorMs ?: 0.0) + index * period
        return when {
            index < 0 -> times.first() + index * period
            index > times.lastIndex -> times.last() + (index - times.lastIndex) * period
            else -> times[index].toDouble()
        }
    }

    /** The inverse of [beatTime], with the fraction of the beat that has passed. */
    fun beatPosition(ms: Double): Double {
        val period = beatPeriodMs ?: return 0.0
        val times = beatTimes ?: return (ms - (beatAnchorMs ?: 0.0)) / period
        if (ms <= times.first()) return (ms - times.first()) / period
        if (ms >= times.last()) return times.lastIndex + (ms - times.last()) / period
        var low = 0
        var high = times.lastIndex
        while (high - low > 1) {
            val middle = (low + high) / 2
            if (times[middle] <= ms) low = middle else high = middle
        }
        return low + (ms - times[low]) / (times[high] - times[low])
    }

    /**
     * Moves [ms] to a beat; without a grid it is returned unchanged. Multiples of four beats are bars, and longer
     * phrases count from the start of the section they lie in, because every section starts a new phrase.
     */
    fun snap(
        ms: Long,
        beats: Int = 1,
        mode: SnapMode = SnapMode.NEAREST,
    ): Long {
        if (!hasGrid) return ms
        val at = beatPosition(ms.toDouble())
        val bar = downbeat ?: 0
        if (beats % 4 != 0) return timeOf(step(at, 0, beats, mode))
        if (beats == 4 || sections.isEmpty()) return timeOf(step(at, bar, beats, mode))
        // A hair of tolerance keeps a time that was rounded to milliseconds in the section it starts.
        val index = sections.indexOfLast { it.startMs <= ms + 2 }.coerceAtLeast(0)
        val start = beatPosition(sections[index].startMs.toDouble()).roundToInt()
        val inside = step(at, start, beats, mode)
        val next = sections.getOrNull(index + 1)?.let { beatPosition(it.startMs.toDouble()).roundToInt() } ?: return timeOf(inside)
        return timeOf(
            when (mode) {
                SnapMode.FLOOR -> inside
                SnapMode.CEIL -> minOf(inside, next)
                SnapMode.NEAREST -> if (inside > next || next - at < kotlin.math.abs(at - inside)) next else inside
            },
        )
    }

    private fun step(
        at: Double,
        base: Int,
        beats: Int,
        mode: SnapMode,
    ): Int {
        val index = (at - base) / beats
        val snapped =
            when (mode) {
                SnapMode.NEAREST -> index.roundToInt()

                // Millisecond rounding must not push a time that lies on a beat to its neighbour.
                SnapMode.FLOOR -> floor(index + ROUNDING_BEATS).toInt()

                SnapMode.CEIL -> ceil(index - ROUNDING_BEATS).toInt()
            }
        return base + snapped * beats
    }

    private fun timeOf(beat: Int): Long = beatTime(beat).roundToLong().coerceIn(0L, durationMs)

    enum class SnapMode { NEAREST, FLOOR, CEIL }

    private companion object {
        const val ROUNDING_BEATS = 0.004
    }
}
