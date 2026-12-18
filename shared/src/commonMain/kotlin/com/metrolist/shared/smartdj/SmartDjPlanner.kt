/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The musical decisions of a Smart DJ transition, kept free of players and audio so they stay testable.
 */

package com.metrolist.shared.smartdj

import kotlin.math.abs
import kotlin.math.roundToLong

/** How Smart DJ blends two songs. */
enum class SmartDjMixMode {
    /** Outro-aware timing, DJ fade curves, bass swap and echo-out. */
    SMART,

    /** Everything in [SMART], plus tempo matching and beat alignment of the incoming song. */
    BEATMATCH,
}

/** How Smart DJ picks what plays next. */
enum class SmartDjSource {
    /** Recommendations that follow the seed song. */
    RECOMMENDATIONS,

    /** Recommendations, with three candidates offered before each transition. */
    CHOICES,

    /** The user's own songs or playlist, ordered for smooth tempo steps. */
    PLAYLIST,
}

data class SmartDjTransition(
    val fadeMs: Long,
    val prerollMs: Long,
    val bassSwap: Boolean,
    val echoOut: Boolean,
    val beatmatch: Boolean,
    val style: SmartDjTransitionStyle = SmartDjTransitionStyle.BLEND,
    /** True when the user started it, so its timing is not tied to the end of the song. */
    val manual: Boolean = false,
)

object SmartDjPlanner {
    const val SMART_FADE_MS = 9_000L
    const val MIN_FADE_MS = 3_000L
    const val MAX_FADE_MS = 20_000L
    const val BEATMATCH_PREROLL_MS = 8_000L
    const val OUTRO_SEARCH_MS = 35_000L
    const val OUTRO_DROP_DB = 9f
    const val MIN_HEARD_FOR_OUTRO_MS = 30_000L
    const val MIN_CONFIDENCE = 0.15f
    const val MAX_TEMPO_SHIFT = 0.08
    const val MAX_PHASE_NUDGE = 0.04
    const val MIN_NUDGE_MS = 1_500L
    const val TEMPO_RELEASE_MS = 8_000L
    const val VINYL_STOP_MS = 2_500L
    const val CUT_MS = 800L
    const val CUT_PREROLL_MS = 1_500L

    private fun confidentBpm(profile: SmartDjTrackProfile?): Double? = profile?.bpm?.takeIf { profile.confidence >= MIN_CONFIDENCE }

    /** Beat-aligned fade length: 16 beats in Smart mode, 32 in beatmatch mode. */
    fun fadeMs(
        mode: SmartDjMixMode,
        outgoing: SmartDjTrackProfile?,
    ): Long {
        val bpm = confidentBpm(outgoing) ?: return SMART_FADE_MS
        val beats = if (mode == SmartDjMixMode.BEATMATCH) 32 else 16
        return (beats * 60_000.0 / bpm).roundToLong().coerceIn(MIN_FADE_MS, MAX_FADE_MS)
    }

    fun prerollMs(mode: SmartDjMixMode): Long = if (mode == SmartDjMixMode.BEATMATCH) BEATMATCH_PREROLL_MS else 0L

    private fun beatsMs(
        beats: Int,
        bpm: Double?,
        fallbackMs: Long,
    ): Long = bpm?.let { (beats * 60_000.0 / it).roundToLong() } ?: fallbackMs

    /** Fade length of [style]; blends follow the beat-aligned [fadeMs], the effects are shorter. */
    fun styleFadeMs(
        style: SmartDjTransitionStyle,
        mode: SmartDjMixMode,
        outgoing: SmartDjTrackProfile?,
    ): Long {
        val bpm = confidentBpm(outgoing)
        return when (style) {
            SmartDjTransitionStyle.BLEND -> fadeMs(mode, outgoing)
            SmartDjTransitionStyle.FILTER_SWEEP -> beatsMs(16, bpm, SMART_FADE_MS).coerceIn(MIN_FADE_MS, 12_000L)
            SmartDjTransitionStyle.ECHO_OUT -> beatsMs(8, bpm, 5_000L).coerceIn(MIN_FADE_MS, 8_000L)
            SmartDjTransitionStyle.VINYL_STOP -> VINYL_STOP_MS
            SmartDjTransitionStyle.CUT -> CUT_MS
        }
    }

    /** Muted head start of the incoming song: beatmatching needs its beat grid, a cut needs it rolling. */
    fun stylePrerollMs(
        style: SmartDjTransitionStyle,
        mode: SmartDjMixMode,
    ): Long =
        when {
            style == SmartDjTransitionStyle.CUT -> CUT_PREROLL_MS

            mode == SmartDjMixMode.BEATMATCH &&
                (style == SmartDjTransitionStyle.BLEND || style == SmartDjTransitionStyle.FILTER_SWEEP) -> BEATMATCH_PREROLL_MS

            else -> 0L
        }

    private fun minFadeMs(style: SmartDjTransitionStyle): Long =
        when (style) {
            SmartDjTransitionStyle.VINYL_STOP -> VINYL_STOP_MS
            SmartDjTransitionStyle.CUT -> CUT_MS
            else -> MIN_FADE_MS
        }

    /**
     * Decides whether the next transition starts now. It starts early when the outgoing song drops into a
     * quiet outro, otherwise when the planned fade (plus the muted preroll) reaches the end.
     *
     * @return the transition to run, or null to keep waiting
     */
    fun startNow(
        mode: SmartDjMixMode,
        remainingMs: Long,
        durationMs: Long,
        outgoing: SmartDjTrackProfile?,
        style: SmartDjTransitionStyle = SmartDjTransitionStyle.BLEND,
    ): SmartDjTransition? {
        if (remainingMs <= 0L || durationMs <= 0L) return null
        val preroll = stylePrerollMs(style, mode)
        val minFade = minFadeMs(style)
        val planned = styleFadeMs(style, mode, outgoing).coerceAtMost(maxOf(minFade, durationMs / 3))
        val atEnd = remainingMs <= planned + preroll
        val inOutro =
            outgoing != null &&
                remainingMs <= OUTRO_SEARCH_MS + preroll &&
                remainingMs > MIN_FADE_MS + preroll &&
                outgoing.heardMs >= MIN_HEARD_FOR_OUTRO_MS &&
                outgoing.typicalEnergyDb - outgoing.recentEnergyDb >= OUTRO_DROP_DB
        if (!atEnd && !inOutro) return null
        return shape(mode, style, remainingMs, planned, preroll, minFade, inOutro, manual = false)
    }

    /** A transition the user starts now with "Mix now" or the crossfader. */
    fun manual(
        mode: SmartDjMixMode,
        style: SmartDjTransitionStyle,
        remainingMs: Long,
        outgoing: SmartDjTrackProfile?,
    ): SmartDjTransition? {
        if (remainingMs <= 0L) return null
        val preroll = stylePrerollMs(style, mode)
        val minFade = minFadeMs(style)
        return shape(mode, style, remainingMs, styleFadeMs(style, mode, outgoing), preroll, minFade, inOutro = false, manual = true)
    }

    private fun shape(
        mode: SmartDjMixMode,
        style: SmartDjTransitionStyle,
        remainingMs: Long,
        planned: Long,
        preroll: Long,
        minFade: Long,
        inOutro: Boolean,
        manual: Boolean,
    ): SmartDjTransition {
        // A short song or a late start leaves less room than planned; skip the preroll before the fade.
        val room = remainingMs - preroll
        val usePreroll = preroll > 0L && room >= minFade
        val fade = minOf(planned, if (usePreroll) room else remainingMs).coerceAtLeast(minFade.coerceAtMost(remainingMs))
        val blend = style == SmartDjTransitionStyle.BLEND
        return SmartDjTransition(
            fadeMs = fade,
            prerollMs = if (usePreroll) preroll else 0L,
            bassSwap = blend,
            echoOut = blend && (!inOutro || mode == SmartDjMixMode.BEATMATCH),
            beatmatch = mode == SmartDjMixMode.BEATMATCH && usePreroll && preroll >= BEATMATCH_PREROLL_MS,
            style = style,
            manual = manual,
        )
    }

    /**
     * Picks the next transition style. Matching tempos favour long blends and filter sweeps; far-apart
     * tempos favour effects that hide the change. Recent styles are less likely, so sets stay varied.
     *
     * @param incomingBpm a tempo learned when the incoming song played before, if any
     * @param recent styles of the last transitions, newest last
     * @param roll a uniform random number in 0..1
     */
    fun chooseStyle(
        mode: SmartDjMixMode,
        outgoing: SmartDjTrackProfile?,
        incomingBpm: Double?,
        recent: List<SmartDjTransitionStyle>,
        roll: Double,
    ): SmartDjTransitionStyle {
        val outgoingBpm = confidentBpm(outgoing)
        val matchable = outgoingBpm != null && incomingBpm != null && tempoMatch(outgoingBpm, incomingBpm) != null
        val farApart = outgoingBpm != null && incomingBpm != null && !matchable
        val weights =
            SmartDjTransitionStyle.entries.associateWith { style ->
                val base =
                    when {
                        matchable || (mode == SmartDjMixMode.BEATMATCH && !farApart) -> {
                            when (style) {
                                SmartDjTransitionStyle.BLEND -> 4.0
                                SmartDjTransitionStyle.FILTER_SWEEP -> 3.0
                                SmartDjTransitionStyle.CUT -> 1.5
                                SmartDjTransitionStyle.ECHO_OUT -> 1.0
                                SmartDjTransitionStyle.VINYL_STOP -> 0.4
                            }
                        }

                        farApart -> {
                            when (style) {
                                SmartDjTransitionStyle.ECHO_OUT -> 3.0
                                SmartDjTransitionStyle.VINYL_STOP -> 2.0
                                SmartDjTransitionStyle.FILTER_SWEEP -> 1.5
                                SmartDjTransitionStyle.BLEND -> 1.0
                                SmartDjTransitionStyle.CUT -> 0.3
                            }
                        }

                        else -> {
                            when (style) {
                                SmartDjTransitionStyle.BLEND -> 3.0
                                SmartDjTransitionStyle.FILTER_SWEEP -> 2.0
                                SmartDjTransitionStyle.ECHO_OUT -> 1.5
                                SmartDjTransitionStyle.VINYL_STOP -> 0.7
                                SmartDjTransitionStyle.CUT -> 0.5
                            }
                        }
                    }
                val last = recent.lastOrNull()
                val repeatPenalty =
                    when {
                        style == last && style != SmartDjTransitionStyle.BLEND -> 0.0
                        style in recent.takeLast(3) -> 0.4
                        else -> 1.0
                    }
                base * repeatPenalty
            }
        val total = weights.values.sum()
        var target = roll.coerceIn(0.0, 0.999999) * total
        for ((style, weight) in weights) {
            target -= weight
            if (target < 0) return style
        }
        return SmartDjTransitionStyle.BLEND
    }

    /**
     * The incoming song's tempo factor that matches the outgoing tempo, trying half and double time.
     *
     * @return the factor and the incoming tempo it treats as matched, or null beyond [MAX_TEMPO_SHIFT]
     */
    fun tempoMatch(
        outgoingBpm: Double,
        incomingBpm: Double,
    ): Pair<Double, Double>? {
        if (outgoingBpm <= 0.0 || incomingBpm <= 0.0) return null
        val matched = listOf(incomingBpm, incomingBpm * 2, incomingBpm / 2).minBy { abs(outgoingBpm / it - 1.0) }
        val ratio = outgoingBpm / matched
        return if (abs(ratio - 1.0) <= MAX_TEMPO_SHIFT) ratio to matched else null
    }

    /**
     * Output-time offset between the next incoming beat and the next outgoing beat, in -T/2..T/2 where T is
     * the shared beat period. Positive means the incoming beat lands late.
     */
    fun phaseErrorMs(
        outgoingAnchorMs: Double,
        outgoingPeriodMs: Double,
        outgoingPositionMs: Double,
        outgoingSpeed: Double,
        incomingAnchorMs: Double,
        incomingPeriodMs: Double,
        incomingPositionMs: Double,
        incomingSpeed: Double,
    ): Double {
        val untilOutgoing = positiveModulo(outgoingAnchorMs - outgoingPositionMs, outgoingPeriodMs) / outgoingSpeed
        val untilIncoming = positiveModulo(incomingAnchorMs - incomingPositionMs, incomingPeriodMs) / incomingSpeed
        val period = outgoingPeriodMs / outgoingSpeed
        var error = positiveModulo(untilIncoming - untilOutgoing, period)
        if (error > period / 2) error -= period
        return error
    }

    /**
     * A temporary speed factor and duration that cancels [phaseErrorMs]: running faster pulls a late beat
     * forward. The nudge stays within [MAX_PHASE_NUDGE] so it is not audible as a pitch bend.
     */
    fun phaseNudge(phaseErrorMs: Double): Pair<Double, Long>? {
        if (abs(phaseErrorMs) < 8.0) return null
        val durationMs = maxOf(MIN_NUDGE_MS, (abs(phaseErrorMs) / MAX_PHASE_NUDGE).roundToLong())
        return (1.0 + phaseErrorMs / durationMs) to durationMs
    }

    private fun positiveModulo(
        value: Double,
        modulus: Double,
    ): Double {
        if (modulus <= 0.0) return 0.0
        val result = value % modulus
        return if (result < 0) result + modulus else result
    }

    /**
     * Orders [songs] so each step changes tempo as little as possible, starting from [startIndex].
     * Songs without a known tempo keep their relative order after the known ones.
     */
    fun <T> orderByTempo(
        songs: List<T>,
        startIndex: Int,
        tempoOf: (T) -> Double?,
    ): List<T> {
        if (songs.size <= 2) return songs
        val first = songs[startIndex.coerceIn(0, songs.lastIndex)]
        val known = songs.filter { it !== first && tempoOf(it) != null }.toMutableList()
        val unknown = songs.filter { it !== first && tempoOf(it) == null }
        val ordered = mutableListOf(first)
        var currentBpm = tempoOf(first)
        while (known.isNotEmpty()) {
            val next =
                if (currentBpm == null) {
                    known.first()
                } else {
                    val reference = currentBpm
                    known.minBy { candidate ->
                        val bpm = checkNotNull(tempoOf(candidate))
                        minOf(abs(bpm - reference), abs(bpm * 2 - reference), abs(bpm / 2 - reference))
                    }
                }
            known.remove(next)
            ordered += next
            currentBpm = tempoOf(next)
        }
        return ordered + unknown
    }
}
