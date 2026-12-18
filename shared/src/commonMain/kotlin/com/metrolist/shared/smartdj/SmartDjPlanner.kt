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
    /** Where the incoming song enters, from a mapped plan; null starts it where it was prepared. */
    val cueInMs: Long? = null,
    /** Tempo factor and matched incoming tempo from a mapped plan, when both beat grids are known. */
    val plannedTempo: Double? = null,
    val plannedIncomingBpm: Double? = null,
)

/** Why Smart DJ suggests a mapped transition; shown to the user. */
enum class SmartDjMixReason {
    /** The incoming intro plays over the outgoing outro. */
    INTRO_OVER_OUTRO,

    /** The cut lands on the incoming song's drop. */
    DROP_ON_CUT,

    /** The incoming tempo is matched to the outgoing one. */
    TEMPO_MATCHED,

    /** The tempos are too far apart to match, so the style hides the change. */
    TEMPO_FAR,

    /** Leading or trailing silence is skipped. */
    SKIPS_SILENCE,

    /** The mix starts on a phrase boundary of the outgoing song. */
    PHRASE_ALIGNED,
}

/**
 * A transition planned from two song maps: where the fade starts in the outgoing song, how long it
 * lasts, and where the incoming song enters.
 */
data class SmartDjMixPlan(
    val style: SmartDjTransitionStyle,
    val mixOutMs: Long,
    val fadeMs: Long,
    val cueInMs: Long,
    /** Incoming tempo factor in beatmatch mode, or null to keep both tempos. */
    val tempo: Double?,
    val matchedIncomingBpm: Double?,
    val reasons: List<SmartDjMixReason>,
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
    private const val DEFAULT_BEAT_MS = 500.0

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
     * Plans the best transition between two mapped songs. The fade starts on a phrase boundary near the
     * outgoing outro; a long incoming intro is laid over that outro so the incoming song's full energy
     * arrives as the outgoing one ends, a cut lands on the incoming drop, and far-apart tempos get a
     * style that hides the change.
     */
    fun bestTransition(
        mode: SmartDjMixMode,
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        override: SmartDjTransitionStyle?,
        recent: List<SmartDjTransitionStyle>,
        roll: Double,
    ): SmartDjMixPlan {
        val reasons = mutableListOf<SmartDjMixReason>()
        val outgoingBpm = outgoing.bpm.takeIf { outgoing.hasGrid }
        val incomingBpm = incoming.bpm.takeIf { incoming.hasGrid }
        val match = if (outgoingBpm != null && incomingBpm != null) tempoMatch(outgoingBpm, incomingBpm) else null
        val farApart = outgoingBpm != null && incomingBpm != null && match == null
        val beatMs = outgoing.beatPeriodMs.takeIf { outgoing.hasGrid } ?: DEFAULT_BEAT_MS
        val introMs = (incoming.introEndMs - incoming.firstAudioMs).coerceAtLeast(0L)
        val outroMs = (outgoing.lastAudioMs - outgoing.outroStartMs).coerceAtLeast(0L)
        val lastRecent = recent.lastOrNull()
        val shortOutro = outroMs < 16 * beatMs
        val style =
            override ?: when {
                farApart && lastRecent != SmartDjTransitionStyle.ECHO_OUT && (shortOutro || roll < 0.6) -> SmartDjTransitionStyle.ECHO_OUT
                farApart && lastRecent != SmartDjTransitionStyle.VINYL_STOP -> SmartDjTransitionStyle.VINYL_STOP
                farApart -> SmartDjTransitionStyle.FILTER_SWEEP
                incoming.dropMs != null && roll < 0.25 && lastRecent != SmartDjTransitionStyle.CUT -> SmartDjTransitionStyle.CUT
                introMs >= 8 * beatMs -> SmartDjTransitionStyle.BLEND
                lastRecent == SmartDjTransitionStyle.FILTER_SWEEP -> SmartDjTransitionStyle.BLEND
                else -> SmartDjTransitionStyle.FILTER_SWEEP
            }
        if (farApart) reasons += SmartDjMixReason.TEMPO_FAR

        val fadeMs =
            when (style) {
                SmartDjTransitionStyle.BLEND -> {
                    // As many whole 8-beat bars of the incoming intro as fit, 16 to 32 beats.
                    val introBeats = ((introMs / beatMs) / 8).toInt() * 8
                    (introBeats.coerceIn(16, 32) * beatMs).roundToLong()
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    (16 * beatMs).roundToLong()
                }

                SmartDjTransitionStyle.ECHO_OUT -> {
                    (8 * beatMs).roundToLong()
                }

                SmartDjTransitionStyle.VINYL_STOP -> {
                    VINYL_STOP_MS
                }

                SmartDjTransitionStyle.CUT -> {
                    CUT_MS
                }
            }.coerceIn(minFadeMs(style), MAX_FADE_MS)

        // The fade starts on the phrase boundary at or before the outro, and must end before the trailing silence.
        val phraseBeats = if (outgoing.durationMs > 150_000L) 32 else 16
        val latestStart = (outgoing.lastAudioMs - fadeMs).coerceAtLeast(0L)
        // A long, DJ-friendly outro carries the whole fade; otherwise the fade takes the last loud phrase.
        val snapMode = if (outroMs >= fadeMs) SmartDjSongMap.SnapMode.NEAREST else SmartDjSongMap.SnapMode.FLOOR
        var mixOut = outgoing.snap(outgoing.outroStartMs, phraseBeats, snapMode)
        if (mixOut > latestStart || mixOut < outgoing.durationMs * 2 / 5) {
            mixOut = outgoing.snap(latestStart, 1, SmartDjSongMap.SnapMode.FLOOR).coerceAtMost(latestStart)
        } else if (outgoing.hasGrid) {
            reasons += SmartDjMixReason.PHRASE_ALIGNED
        }
        if (outgoing.durationMs - outgoing.lastAudioMs >= 2_000L || incoming.firstAudioMs >= 1_000L) {
            reasons += SmartDjMixReason.SKIPS_SILENCE
        }

        val tempo = if (mode == SmartDjMixMode.BEATMATCH) match?.first else null
        // Incoming media time that passes during the fade, at the matched tempo.
        val incomingFadeMs = (fadeMs * (tempo ?: 1.0)).roundToLong()
        val cueIn =
            when (style) {
                SmartDjTransitionStyle.BLEND -> {
                    if (introMs >= incomingFadeMs / 2) reasons += SmartDjMixReason.INTRO_OVER_OUTRO
                    maxOf(incoming.firstAudioMs, incoming.introEndMs - incomingFadeMs)
                }

                SmartDjTransitionStyle.CUT -> {
                    val drop = incoming.dropMs
                    if (drop != null) {
                        reasons += SmartDjMixReason.DROP_ON_CUT
                        (drop - incomingFadeMs / 2).coerceAtLeast(0L)
                    } else {
                        incoming.firstAudioMs
                    }
                }

                SmartDjTransitionStyle.VINYL_STOP -> {
                    val impact = incoming.dropMs ?: incoming.introEndMs
                    maxOf(incoming.firstAudioMs, impact - incomingFadeMs / 2)
                }

                SmartDjTransitionStyle.ECHO_OUT -> {
                    maxOf(incoming.firstAudioMs, incoming.introEndMs - incomingFadeMs / 2)
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    incoming.firstAudioMs
                }
            }.let { incoming.snap(it, 1) }.coerceIn(0L, (incoming.durationMs - fadeMs).coerceAtLeast(0L))
        if (tempo != null) reasons += SmartDjMixReason.TEMPO_MATCHED
        return SmartDjMixPlan(
            style = style,
            mixOutMs = mixOut,
            fadeMs = fadeMs,
            cueInMs = cueIn,
            tempo = tempo,
            matchedIncomingBpm = match?.second,
            reasons = reasons.distinct(),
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
