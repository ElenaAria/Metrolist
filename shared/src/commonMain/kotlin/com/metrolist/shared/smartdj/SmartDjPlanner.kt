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
    ): SmartDjTransition? {
        if (remainingMs <= 0L || durationMs <= 0L) return null
        val preroll = prerollMs(mode)
        val planned = fadeMs(mode, outgoing).coerceAtMost(durationMs / 3)
        val atEnd = remainingMs <= planned + preroll
        val inOutro =
            outgoing != null &&
                remainingMs <= OUTRO_SEARCH_MS + preroll &&
                remainingMs > MIN_FADE_MS + preroll &&
                outgoing.heardMs >= MIN_HEARD_FOR_OUTRO_MS &&
                outgoing.typicalEnergyDb - outgoing.recentEnergyDb >= OUTRO_DROP_DB
        if (!atEnd && !inOutro) return null
        // A short song or a late start leaves less room than planned; skip the preroll before the fade.
        val room = remainingMs - preroll
        val usePreroll = preroll > 0L && room >= MIN_FADE_MS
        val fade =
            (
                if (usePreroll) {
                    minOf(
                        planned,
                        room,
                    )
                } else {
                    minOf(planned, remainingMs)
                }
            ).coerceAtLeast(MIN_FADE_MS.coerceAtMost(remainingMs))
        return SmartDjTransition(
            fadeMs = fade,
            prerollMs = if (usePreroll) preroll else 0L,
            bassSwap = true,
            echoOut = !inOutro || mode == SmartDjMixMode.BEATMATCH,
            beatmatch = mode == SmartDjMixMode.BEATMATCH && usePreroll,
        )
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
