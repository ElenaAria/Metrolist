/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The musical decisions of a Smart DJ transition, kept free of players and audio so they stay testable.
 */

package com.metrolist.shared.smartdj

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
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

    /** A full DJ set: every coming song is analyzed, the best fit plays next, and songs may start and end anywhere. */
    PERFORMANCE,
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
    val genre: SmartDjGenre? = null,
    /** Volume factor for the incoming song during the fade; it rises to 1 in steps afterwards. */
    val incomingGain: Float = 1f,
    val loopMs: Long = 0L,
    val threeBand: Boolean = false,
    val earlyBassSwap: Boolean = false,
    val echoDelayMs: Int = SmartDjDeckControl.DEFAULT_ECHO_DELAY_MS,
    /** Where a performance blend hands over, or null for the gradual curves. */
    val swap: SmartDjSwap? = null,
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

    /** The two keys sit next to each other on the Camelot wheel. */
    KEY_MATCH,

    /** The keys clash, so the overlap stays short. */
    KEY_CLASH,

    /** The blend was moved or shortened so two vocals do not overlap. */
    VOCALS_AVOIDED,

    /** The incoming song enters at its chorus. */
    CHORUS_ENTRY,

    /** The outgoing song loops its last loud bars instead of its breakdown. */
    LOOPED_BUILD,

    /** The louder incoming song enters at the outgoing level, then rises. */
    LOUDNESS_MATCHED,

    /** A long live ending, such as applause, is skipped. */
    SKIPS_LIVE_ENDING,

    /** The outgoing song leaves right after its chorus or drop. */
    LEAVES_AFTER_PEAK,

    /** The outgoing build-up leads into the incoming song's drop instead of its own. */
    BUILD_INTO_DROP,

    /** The incoming song enters in its middle, at a section it is known for. */
    MID_SONG_ENTRY,

    /** The incoming song raises the energy of the set. */
    ENERGY_UP,

    /** The incoming song brings the energy of the set down for a breather. */
    ENERGY_DOWN,
}

/** Planning switches from the user's Smart DJ settings, plus what Smart DJ learned. */
data class SmartDjPlanOptions(
    val keyMatching: Boolean = true,
    val vocalAvoidance: Boolean = true,
    val genreRules: Boolean = true,
    val buildUpLoop: Boolean = true,
    val rewind: Boolean = true,
    val chorusEntry: Boolean = false,
    val loudnessMatching: Boolean = true,
    val threeBandEq: Boolean = true,
    val learning: SmartDjLearningState = SmartDjLearningState(),
)

/**
 * A transition planned from two song maps: where the fade starts in the outgoing song, how long it
 * lasts, and where the incoming song enters. Kept sets store it, so its names and defaults must stay readable.
 */
@Serializable
data class SmartDjMixPlan(
    val style: SmartDjTransitionStyle,
    val mixOutMs: Long,
    /** The last moment the fade can start and still end before the outgoing song falls silent. */
    val latestOutMs: Long,
    val fadeMs: Long,
    val cueInMs: Long,
    /** Incoming tempo factor in beatmatch mode, or null to keep both tempos. */
    val tempo: Double?,
    val matchedIncomingBpm: Double?,
    val reasons: List<SmartDjMixReason>,
    val genre: SmartDjGenre = SmartDjGenre.POP,
    /** Length of the outgoing loop during the fade, or 0. */
    val loopMs: Long = 0L,
    /** Volume factor for the incoming song during the fade; it rises to 1 in steps afterwards. */
    val incomingGain: Float = 1f,
    val threeBand: Boolean = false,
    val earlyBassSwap: Boolean = false,
    val bassSwap: Boolean = true,
    val echoOut: Boolean = false,
    val echoDelayMs: Int = SmartDjDeckControl.DEFAULT_ECHO_DELAY_MS,
    val outgoingKey: SmartDjKey? = null,
    val incomingKey: SmartDjKey? = null,
    /** Where a performance blend hands over, or null for the gradual curves. */
    val swap: SmartDjSwap? = null,
    /** Where the incoming song takes over, in its own time; it tells how much of it will have been heard. */
    val landingMs: Long = cueInMs,
    /** The section it takes over with, when its structure is known. */
    val landingKind: SmartDjSectionKind? = null,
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
    const val MAX_TEMPO_SHIFT = 0.06
    const val MAX_PHASE_NUDGE = 0.02
    const val MIN_NUDGE_MS = 1_500L

    /** How fast a song returns to its own tempo after a mix, which is not heard as a change of speed. */
    const val TEMPO_RELEASE_PER_SECOND = 0.001
    const val TEMPO_RELEASE_MS = 60_000L
    const val VINYL_STOP_MS = 2_500L
    const val CUT_MS = 800L
    const val CUT_PREROLL_MS = 1_500L

    // Audio is rendered up to 750 ms ahead, so every fade is announced to the decks before it starts.
    const val START_PREROLL_MS = 1_000L
    const val MAX_MUTED_NUDGE = 0.10
    private const val MIN_MUTED_NUDGE_MS = 300L
    private const val MIN_AUDIBLE_ERROR_MS = 8.0
    private const val ECHO_BEATS = 0.75
    private const val DEFAULT_BEAT_MS = 500.0
    const val REWIND_MS = 1_400L
    const val MIN_KEY_CONFIDENCE = 0.3f
    private const val KEY_CLASH_DISTANCE = 3
    private const val SHORT_BLEND_BEATS = 8
    private const val REWIND_LANDING = 0.56
    private const val LIVE_ENDING_MS = 25_000L
    private const val LIVE_ENDING_KEEP_MS = 4_000L
    private const val CHILL_FADE_MS = 14_000L
    private const val MAX_BLEND_MS = 30_000L
    private const val UNSTEADY_FADE_MS = 8_000L
    private const val MAX_LONG_FADE_MS = 40_000L
    private const val VOCAL_CLASH_DB = 3f
    private const val MIN_LOUDNESS_GAIN = 0.5f
    private const val AUDIBLE_GAIN = 0.97f

    // Mixes start in the last part of a song: never before this share of it, nor long before the planned fade.
    private const val EARLIEST_MIX_SHARE = 0.6
    private const val MAX_EARLY_MIX_MS = 45_000L
    private const val UNSTEADY_SEARCH_MS = 15_000L

    // A quieter moment earlier in the window must be this much quieter per second to win over a later one.
    private const val LATE_PREFERENCE_DB_PER_S = 0.15f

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
            SmartDjTransitionStyle.REWIND -> REWIND_MS
        }
    }

    /** Time between the decision to mix and the start of the fade; live beatmatching learns the incoming beat grid in it. */
    fun stylePrerollMs(
        style: SmartDjTransitionStyle,
        mode: SmartDjMixMode,
    ): Long =
        when {
            style == SmartDjTransitionStyle.CUT || style == SmartDjTransitionStyle.REWIND -> CUT_PREROLL_MS

            mode == SmartDjMixMode.BEATMATCH &&
                (style == SmartDjTransitionStyle.BLEND || style == SmartDjTransitionStyle.FILTER_SWEEP) -> BEATMATCH_PREROLL_MS

            else -> START_PREROLL_MS
        }

    private fun minFadeMs(style: SmartDjTransitionStyle): Long =
        when (style) {
            SmartDjTransitionStyle.VINYL_STOP -> VINYL_STOP_MS
            SmartDjTransitionStyle.CUT -> CUT_MS
            SmartDjTransitionStyle.REWIND -> REWIND_MS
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
        return shape(mode, style, remainingMs, planned, preroll, minFade, inOutro, manual = false, outgoing)
    }

    /** A transition the user starts now with "Mix now", or with the crossfader when [immediate]. */
    fun manual(
        mode: SmartDjMixMode,
        style: SmartDjTransitionStyle,
        remainingMs: Long,
        outgoing: SmartDjTrackProfile?,
        immediate: Boolean = false,
    ): SmartDjTransition? {
        if (remainingMs <= 0L) return null
        val preroll = if (immediate) 0L else stylePrerollMs(style, mode)
        val minFade = minFadeMs(style)
        val planned = styleFadeMs(style, mode, outgoing)
        return shape(mode, style, remainingMs, planned, preroll, minFade, inOutro = false, manual = true, outgoing)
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
        outgoing: SmartDjTrackProfile?,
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
            echoDelayMs = echoDelayMs(confidentBpm(outgoing)?.let { 60_000.0 / it } ?: DEFAULT_BEAT_MS),
        )
    }

    /** Three quarters of a beat, so the repeats fall between the beats instead of against them. */
    internal fun echoDelayMs(beatMs: Double): Int = (beatMs * ECHO_BEATS).roundToInt()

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
        // Without song maps there is no structure to land a cut, rewind or vinyl stop on, so only fades are used.
        val weights =
            SmartDjTransitionStyle.entries.associateWith { style ->
                val base =
                    when {
                        matchable || (mode == SmartDjMixMode.BEATMATCH && !farApart) -> {
                            when (style) {
                                SmartDjTransitionStyle.BLEND -> 5.0
                                SmartDjTransitionStyle.FILTER_SWEEP -> 1.5
                                SmartDjTransitionStyle.ECHO_OUT -> 0.8
                                else -> 0.0
                            }
                        }

                        farApart -> {
                            when (style) {
                                SmartDjTransitionStyle.ECHO_OUT -> 3.0
                                SmartDjTransitionStyle.BLEND -> 1.5
                                SmartDjTransitionStyle.FILTER_SWEEP -> 1.0
                                else -> 0.0
                            }
                        }

                        else -> {
                            when (style) {
                                SmartDjTransitionStyle.BLEND -> 4.0
                                SmartDjTransitionStyle.FILTER_SWEEP -> 1.0
                                SmartDjTransitionStyle.ECHO_OUT -> 1.0
                                else -> 0.0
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
     * Plans the best transition between two mapped songs, following the genre family's rules: long
     * phrase-aligned blends for electronic music, short cuts and rewinds for hip-hop, blends for pop,
     * effects that hide the change for unsteady tempos, cuts on the beat for rock and long soft fades for
     * chill music. Keys, vocals, loudness and what Smart DJ learned from the user refine the plan.
     *
     * @param outgoingGainDb playback normalization of the outgoing song, which the maps do not contain
     * @param incomingGainDb the same for the incoming song
     */
    fun bestTransition(
        mode: SmartDjMixMode,
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        override: SmartDjTransitionStyle?,
        recent: List<SmartDjTransitionStyle>,
        roll: Double,
        options: SmartDjPlanOptions = SmartDjPlanOptions(),
        outgoingGainDb: Float = 0f,
        incomingGainDb: Float = 0f,
    ): SmartDjMixPlan {
        val reasons = mutableListOf<SmartDjMixReason>()
        val genre =
            when {
                !options.genreRules -> SmartDjGenre.POP
                outgoing.genre == SmartDjGenre.UNSTEADY || incoming.genre == SmartDjGenre.UNSTEADY -> SmartDjGenre.UNSTEADY
                else -> outgoing.genre
            }
        val rules = genre.rules
        val steady = genre != SmartDjGenre.UNSTEADY && outgoing.hasGrid
        val outgoingBpm = outgoing.bpm.takeIf { steady }
        val incomingBpm = incoming.bpm.takeIf { incoming.hasGrid && genre != SmartDjGenre.UNSTEADY }
        val match = if (outgoingBpm != null && incomingBpm != null) tempoMatch(outgoingBpm, incomingBpm) else null
        val farApart = outgoingBpm != null && incomingBpm != null && match == null
        val beatMs = outgoing.beatPeriodMs.takeIf { steady } ?: DEFAULT_BEAT_MS
        val introMs = (incoming.introEndMs - incoming.firstAudioMs).coerceAtLeast(0L)

        // Long applause, feedback or room tone after the outro counts as the end of the song.
        var lastAudio = outgoing.lastAudioMs
        val liveTakes = genre == SmartDjGenre.ROCK || genre == SmartDjGenre.UNSTEADY
        if (liveTakes && lastAudio - outgoing.outroStartMs > LIVE_ENDING_MS) {
            lastAudio = outgoing.outroStartMs + LIVE_ENDING_KEEP_MS
            reasons += SmartDjMixReason.SKIPS_LIVE_ENDING
        }
        val outroMs = (lastAudio - outgoing.outroStartMs).coerceAtLeast(0L)

        val keys =
            if (options.keyMatching) {
                val a = outgoing.key.takeIf { outgoing.keyConfidence >= MIN_KEY_CONFIDENCE }
                val b = incoming.key.takeIf { incoming.keyConfidence >= MIN_KEY_CONFIDENCE }
                if (a != null && b != null) a.distanceTo(b) else null
            } else {
                null
            }
        val keyClash = keys != null && keys >= KEY_CLASH_DISTANCE
        if (keys != null && keys <= 1) reasons += SmartDjMixReason.KEY_MATCH
        if (keyClash) reasons += SmartDjMixReason.KEY_CLASH

        val style =
            override ?: chooseMappedStyle(genre, rules, farApart, keyClash, incoming, introMs, outroMs, beatMs, recent, roll, options)
        // A blend is as long as the more restrained of the two songs allows: a vocal pop song after a club track
        // does not get a club-length blend.
        val incomingMaxBeats =
            if (options.genreRules) {
                incoming.genre.rules.maxBlendBeats
                    .takeIf { it > 0 } ?: 16
            } else {
                16
            }
        val maxBlendBeats = minOf(rules.maxBlendBeats, incomingMaxBeats).coerceAtLeast(rules.minBlendBeats)
        if (farApart) reasons += SmartDjMixReason.TEMPO_FAR

        // Fade length from the genre's beat range, the incoming intro and the learned preference.
        val scale = options.learning.fadeScale
        var fadeMs =
            when (style) {
                SmartDjTransitionStyle.BLEND -> {
                    when {
                        rules.maxBlendBeats == 0 -> {
                            (if (genre == SmartDjGenre.CHILL) CHILL_FADE_MS else UNSTEADY_FADE_MS).toDouble()
                        }

                        else -> {
                            // As many whole 8-beat bars of the incoming intro as the genre allows.
                            val introBeats = ((introMs / beatMs) / 8).toInt() * 8
                            // Clashing keys overlap only briefly, even where the genre asks for longer blends.
                            val most = if (keyClash) minOf(maxBlendBeats, SHORT_BLEND_BEATS) else maxBlendBeats
                            val least = minOf(rules.minBlendBeats.coerceAtLeast(4), most)
                            // The learned preference stretches or shortens the blend, but not past the genre's range.
                            (introBeats.coerceIn(least, most) * scale.toDouble()).coerceIn(least.toDouble(), most.toDouble()) * beatMs
                        }
                    }.let { if (rules.maxBlendBeats == 0) it * scale else it }
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    (if (isTrance(outgoing, genre)) 32 else 16) * beatMs * scale
                }

                SmartDjTransitionStyle.ECHO_OUT -> {
                    8 * beatMs
                }

                SmartDjTransitionStyle.VINYL_STOP -> {
                    VINYL_STOP_MS.toDouble()
                }

                SmartDjTransitionStyle.CUT -> {
                    CUT_MS.toDouble()
                }

                SmartDjTransitionStyle.REWIND -> {
                    REWIND_MS.toDouble()
                }
            }.roundToLong().coerceIn(minFadeMs(style), if (style == SmartDjTransitionStyle.BLEND) MAX_BLEND_MS else MAX_LONG_FADE_MS)
        if (steady && style == SmartDjTransitionStyle.BLEND && rules.maxBlendBeats > 0) {
            // Whole bars of four beats, still within the longest blend.
            val bars = (fadeMs / (4 * beatMs)).roundToLong().coerceIn(1L, (MAX_BLEND_MS / (4 * beatMs)).toLong().coerceAtLeast(1L))
            fadeMs = (bars * 4 * beatMs).roundToLong()
        }

        // Where the fade starts in the outgoing song.
        val latestStart = (lastAudio - fadeMs).coerceAtLeast(0L)
        val earliestStart =
            maxOf((outgoing.durationMs * EARLIEST_MIX_SHARE).roundToLong(), latestStart - MAX_EARLY_MIX_MS).coerceAtMost(latestStart)
        val phraseBeats = if (outgoing.durationMs > 150_000L) 32 else 16
        var loopMs = 0L
        var mixOut: Long
        if (genre == SmartDjGenre.UNSTEADY || !steady) {
            // No trustworthy grid: mix at the quietest moment of the last 40 seconds that still fits.
            mixOut = quietestMoment(outgoing, (latestStart - UNSTEADY_SEARCH_MS).coerceAtLeast(earliestStart), latestStart)
        } else {
            mixOut =
                if (outroMs >= fadeMs) {
                    outgoing.snap(outgoing.outroStartMs, phraseBeats, SmartDjSongMap.SnapMode.NEAREST)
                } else {
                    outgoing.snap(minOf(outgoing.outroStartMs, latestStart), phraseBeats, SmartDjSongMap.SnapMode.FLOOR)
                }
            // A breakdown outro under a long blend: loop the last loud four bars instead of playing it. A blend that
            // ends with the first pass would never repeat them.
            val breakdown = outroMs >= 16 * beatMs && fadeMs > 17 * beatMs && genre == SmartDjGenre.ELECTRONIC
            if (options.buildUpLoop && breakdown && style == SmartDjTransitionStyle.BLEND) {
                mixOut = outgoing.snap((outgoing.outroStartMs - 16 * beatMs).toLong(), 16, SmartDjSongMap.SnapMode.FLOOR)
                loopMs = (16 * beatMs).roundToLong()
                reasons += SmartDjMixReason.LOOPED_BUILD
            }
            if (mixOut > latestStart || mixOut < earliestStart) {
                // The longest phrase that still fits: half a phrase, a bar, or at least a beat.
                mixOut =
                    sequenceOf(16, 4, 1)
                        .map { outgoing.snap(latestStart, it, SmartDjSongMap.SnapMode.FLOOR) }
                        .firstOrNull { it in earliestStart..latestStart } ?: latestStart
                loopMs = 0L
                reasons -= SmartDjMixReason.LOOPED_BUILD
            } else {
                reasons += SmartDjMixReason.PHRASE_ALIGNED
            }
        }
        // The user tends to mix earlier than planned: follow them, phrase by phrase.
        val bias = options.learning.mixOutBiasMs
        if (bias > 0L && loopMs == 0L) {
            val shifted = (mixOut - bias).coerceAtLeast(earliestStart)
            mixOut = if (steady) outgoing.snap(shifted, 8, SmartDjSongMap.SnapMode.FLOOR) else shifted
        }
        if (outgoing.durationMs - lastAudio >= 2_000L || incoming.firstAudioMs >= 1_000L) reasons += SmartDjMixReason.SKIPS_SILENCE

        val tempo =
            if (mode == SmartDjMixMode.BEATMATCH && rules.beatmatch &&
                style != SmartDjTransitionStyle.REWIND
            ) {
                match?.first
            } else {
                null
            }
        val incomingFadeMs = (fadeMs * (tempo ?: 1.0)).roundToLong()
        // The moment of the incoming song that matters, and how far into the fade it has to be heard.
        var target =
            when (style) {
                SmartDjTransitionStyle.CUT, SmartDjTransitionStyle.REWIND, SmartDjTransitionStyle.VINYL_STOP -> {
                    incoming.dropMs ?: incoming.introEndMs
                }

                SmartDjTransitionStyle.BLEND, SmartDjTransitionStyle.ECHO_OUT -> {
                    incoming.introEndMs
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    incoming.firstAudioMs
                }
            }
        var landing =
            when (style) {
                SmartDjTransitionStyle.BLEND -> incomingFadeMs
                SmartDjTransitionStyle.CUT, SmartDjTransitionStyle.VINYL_STOP, SmartDjTransitionStyle.ECHO_OUT -> incomingFadeMs / 2
                SmartDjTransitionStyle.REWIND -> (incomingFadeMs * REWIND_LANDING).roundToLong()
                SmartDjTransitionStyle.FILTER_SWEEP -> 0L
            }
        // Entering at the chorus, when the user enables it: always for hip-hop, otherwise for short styles.
        val chorus = incoming.chorusMs
        if (options.chorusEntry && chorus != null && (genre == SmartDjGenre.HIP_HOP || style != SmartDjTransitionStyle.BLEND)) {
            target = chorus
            if (style == SmartDjTransitionStyle.BLEND || style == SmartDjTransitionStyle.FILTER_SWEEP) landing = incomingFadeMs / 2
            reasons += SmartDjMixReason.CHORUS_ENTRY
        } else if (style == SmartDjTransitionStyle.BLEND && introMs >= incomingFadeMs / 2) {
            reasons += SmartDjMixReason.INTRO_OVER_OUTRO
        } else if ((style == SmartDjTransitionStyle.CUT || style == SmartDjTransitionStyle.REWIND) && incoming.dropMs != null) {
            reasons += SmartDjMixReason.DROP_ON_CUT
        }
        val snapIncoming = incoming.steadyGrid && genre != SmartDjGenre.UNSTEADY
        val overlaps = style == SmartDjTransitionStyle.BLEND || style == SmartDjTransitionStyle.FILTER_SWEEP
        // Overlapping songs meet beat on beat from the start of the fade; the other styles hit a beat where they land.
        if (snapIncoming && !overlaps) {
            target = incoming.snap(target, 1)
            // A song that is loud from its start lands on the first beat the fade can reach.
            if (target - landing < incoming.firstAudioMs) {
                target = incoming.snap(incoming.firstAudioMs + landing, 1, SmartDjSongMap.SnapMode.CEIL)
            }
        }
        var cueIn = maxOf(incoming.firstAudioMs, target - landing)
        if (snapIncoming && overlaps) cueIn = incoming.snap(cueIn, 1)
        cueIn = cueIn.coerceIn(0L, (incoming.durationMs - fadeMs).coerceAtLeast(0L))

        // Two singers at once sound like a mistake: move by a phrase or shorten the overlap.
        if (options.vocalAvoidance && style == SmartDjTransitionStyle.BLEND && outgoing.vocalDb.isNotEmpty() &&
            incoming.vocalDb.isNotEmpty()
        ) {
            val clash = vocalClash(outgoing, incoming, mixOut, cueIn, fadeMs)
            if (clash > VOCAL_CLASH_DB) {
                val phrase = (SHORT_BLEND_BEATS * beatMs).roundToLong()
                // A build-up loop belongs to its place in the song, so it is not moved.
                val alternatives =
                    if (loopMs > 0L) emptyList() else listOf(mixOut - phrase, mixOut + phrase).filter { it in earliestStart..latestStart }
                val better = alternatives.minByOrNull { vocalClash(outgoing, incoming, it, cueIn, fadeMs) }
                if (better != null && vocalClash(outgoing, incoming, better, cueIn, fadeMs) < clash - 1f) {
                    mixOut = better
                    reasons += SmartDjMixReason.VOCALS_AVOIDED
                } else if (steady) {
                    // Whole beats, and both songs keep the moment where the fade ends, so the incoming intro is not left alone.
                    val beats = if (phrase >= MIN_FADE_MS) SHORT_BLEND_BEATS else SHORT_BLEND_BEATS + 4
                    val shorter = minOf(fadeMs, (beats * beatMs).roundToLong())
                    val removed = fadeMs - shorter
                    if (removed > 0L) {
                        mixOut += removed
                        cueIn += (removed * (tempo ?: 1.0)).roundToLong()
                        cueIn = cueIn.coerceAtMost((incoming.durationMs - shorter).coerceAtLeast(0L))
                        fadeMs = shorter
                        loopMs = 0L
                        reasons -= SmartDjMixReason.LOOPED_BUILD
                        reasons += SmartDjMixReason.VOCALS_AVOIDED
                    }
                }
            }
        }
        // A cut switches in the middle of its fade, so the fade starts half its length before the beat.
        if (style == SmartDjTransitionStyle.CUT) mixOut = (mixOut - fadeMs / 2).coerceAtLeast(0L)

        val gain = incomingGain(outgoing, incoming, options, outgoingGainDb, incomingGainDb)
        if (gain < AUDIBLE_GAIN) reasons += SmartDjMixReason.LOUDNESS_MATCHED
        if (tempo != null) reasons += SmartDjMixReason.TEMPO_MATCHED
        return SmartDjMixPlan(
            style = style,
            mixOutMs = mixOut,
            latestOutMs = (lastAudio - fadeMs).coerceAtLeast(mixOut),
            fadeMs = fadeMs,
            cueInMs = cueIn,
            tempo = tempo,
            matchedIncomingBpm = match?.second,
            reasons = reasons.distinct(),
            genre = genre,
            loopMs = loopMs,
            incomingGain = gain,
            threeBand = options.threeBandEq && style == SmartDjTransitionStyle.BLEND && genre != SmartDjGenre.CHILL,
            earlyBassSwap = rules.earlyBassSwap,
            bassSwap = style == SmartDjTransitionStyle.BLEND && genre != SmartDjGenre.CHILL,
            echoOut = style == SmartDjTransitionStyle.BLEND && genre == SmartDjGenre.POP,
            echoDelayMs = echoDelayMs(beatMs),
            outgoingKey = outgoing.key.takeIf { outgoing.keyConfidence >= MIN_KEY_CONFIDENCE },
            incomingKey = incoming.key.takeIf { incoming.keyConfidence >= MIN_KEY_CONFIDENCE },
        )
    }

    /**
     * Louder incoming songs enter at the outgoing level and rise to their own afterwards. What counts is the level
     * after playback normalization, which may already have matched the songs.
     */
    fun incomingGain(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        options: SmartDjPlanOptions,
        outgoingGainDb: Float,
        incomingGainDb: Float,
    ): Float {
        if (!options.loudnessMatching) return 1f
        val difference = (outgoing.typicalEnergyDb + outgoingGainDb) - (incoming.typicalEnergyDb + incomingGainDb)
        return 10.0
            .pow(difference / 20.0)
            .toFloat()
            .coerceIn(MIN_LOUDNESS_GAIN, 1f)
            .let { if (it < AUDIBLE_GAIN) it else 1f }
    }

    private fun isTrance(
        map: SmartDjSongMap,
        genre: SmartDjGenre,
    ): Boolean = genre == SmartDjGenre.ELECTRONIC && (map.bpm ?: 0.0) in 128.0..145.0 && map.onsetDensity < 1.8f

    private fun chooseMappedStyle(
        genre: SmartDjGenre,
        rules: SmartDjGenreRules,
        farApart: Boolean,
        keyClash: Boolean,
        incoming: SmartDjSongMap,
        introMs: Long,
        outroMs: Long,
        beatMs: Double,
        recent: List<SmartDjTransitionStyle>,
        roll: Double,
        options: SmartDjPlanOptions,
    ): SmartDjTransitionStyle {
        val base: Map<SmartDjTransitionStyle, Double> =
            when (genre) {
                // Blends carry most sets, as with a club DJ; effects are the accent, not the rule.
                SmartDjGenre.ELECTRONIC -> {
                    if (farApart) {
                        mapOf(
                            SmartDjTransitionStyle.ECHO_OUT to 3.0,
                            SmartDjTransitionStyle.FILTER_SWEEP to 2.0,
                            SmartDjTransitionStyle.VINYL_STOP to 0.4,
                        )
                    } else {
                        mapOf(
                            SmartDjTransitionStyle.BLEND to 6.0,
                            SmartDjTransitionStyle.FILTER_SWEEP to 2.0,
                            SmartDjTransitionStyle.CUT to 0.4,
                        )
                    }
                }

                SmartDjGenre.HIP_HOP -> {
                    mapOf(
                        SmartDjTransitionStyle.BLEND to 2.5,
                        SmartDjTransitionStyle.CUT to 2.5,
                        SmartDjTransitionStyle.ECHO_OUT to 1.2,
                        // A rewind only between two hip-hop songs, where it is part of the style.
                        SmartDjTransitionStyle.REWIND to if (incoming.genre == SmartDjGenre.HIP_HOP) 0.6 else 0.0,
                    )
                }

                SmartDjGenre.POP -> {
                    if (farApart) {
                        mapOf(
                            SmartDjTransitionStyle.ECHO_OUT to 3.0,
                            SmartDjTransitionStyle.BLEND to 1.5,
                            SmartDjTransitionStyle.VINYL_STOP to 0.3,
                        )
                    } else {
                        mapOf(
                            SmartDjTransitionStyle.BLEND to 6.0,
                            SmartDjTransitionStyle.FILTER_SWEEP to 1.2,
                            SmartDjTransitionStyle.ECHO_OUT to 0.8,
                        )
                    }
                }

                SmartDjGenre.UNSTEADY -> {
                    mapOf(SmartDjTransitionStyle.ECHO_OUT to 2.5, SmartDjTransitionStyle.BLEND to 2.5)
                }

                SmartDjGenre.ROCK -> {
                    mapOf(
                        SmartDjTransitionStyle.BLEND to 2.5,
                        SmartDjTransitionStyle.CUT to 2.5,
                        SmartDjTransitionStyle.ECHO_OUT to 1.0,
                    )
                }

                SmartDjGenre.CHILL -> {
                    mapOf(SmartDjTransitionStyle.BLEND to 6.0, SmartDjTransitionStyle.FILTER_SWEEP to 0.6)
                }
            }
        val last = recent.lastOrNull()
        val weights =
            base
                .filterKeys { it != SmartDjTransitionStyle.REWIND || options.rewind }
                .mapValues { (style, weight) ->
                    var w = weight * options.learning.weight(genre, style)
                    // A blend needs room: a short intro and outro favour the other styles.
                    if (style == SmartDjTransitionStyle.BLEND && rules.maxBlendBeats > 0 && introMs < 8 * beatMs &&
                        outroMs < 8 * beatMs
                    ) {
                        w *= 0.4
                    }
                    if (style == SmartDjTransitionStyle.CUT && incoming.dropMs != null) w *= 1.4
                    if (keyClash && style == SmartDjTransitionStyle.BLEND) w *= 0.5
                    if (style == last && style != SmartDjTransitionStyle.BLEND) w *= 0.15
                    w
                }
        val total = weights.values.sum()
        if (total <= 0.0) return rules.preferred
        var target = roll.coerceIn(0.0, 0.999999) * total
        for ((style, weight) in weights) {
            target -= weight
            if (target < 0) return style
        }
        return rules.preferred
    }

    /** The second with the lowest loudness in [from]..[to], for songs without a reliable grid. */
    private fun quietestMoment(
        map: SmartDjSongMap,
        from: Long,
        to: Long,
    ): Long {
        if (map.energyDb.isEmpty() || to <= from) return to.coerceAtLeast(0L)
        val first = (from / 1000).toInt().coerceIn(0, map.energyDb.lastIndex)
        val last = (to / 1000).toInt().coerceIn(first, map.energyDb.lastIndex)
        // Later seconds win ties, so the song is not cut short for a dip that is barely quieter.
        val second = (first..last).minBy { map.energyDb[it] + (last - it) * LATE_PREFERENCE_DB_PER_S }
        return (second * 1000L).coerceAtMost(to)
    }

    /** Vocal overlap of a blend: both songs' vocal scores during the fade, in dB above their medians. */
    private fun vocalClash(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        mixOut: Long,
        cueIn: Long,
        fadeMs: Long,
    ): Float {
        val a = outgoing.vocalBetween(mixOut, mixOut + fadeMs)
        val b = incoming.vocalBetween(cueIn, cueIn + fadeMs)
        return minOf(a, b)
    }

    /**
     * Orders upcoming songs so each step is smooth: [first] stays first, and every next song is the
     * known one with the lowest step cost from the one before. Songs without a profile keep their order
     * after the known ones.
     */
    fun <T> orderForFlow(
        first: SmartDjSongProfile?,
        songs: List<T>,
        profileOf: (T) -> SmartDjSongProfile?,
        useKey: Boolean,
    ): List<T> {
        val known = songs.filter { profileOf(it) != null }.toMutableList()
        val unknown = songs.filter { profileOf(it) == null }
        val ordered = mutableListOf<T>()
        var previous = first
        while (known.isNotEmpty()) {
            val next =
                previous?.let { from -> known.minBy { from.stepCost(checkNotNull(profileOf(it)), useKey) } } ?: known.first()
            known.remove(next)
            ordered += next
            previous = profileOf(next)
        }
        return ordered + unknown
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
        if (abs(phaseErrorMs) < MIN_AUDIBLE_ERROR_MS) return null
        val durationMs = maxOf(MIN_NUDGE_MS, (abs(phaseErrorMs) / MAX_PHASE_NUDGE).roundToLong())
        return (1.0 + phaseErrorMs / durationMs) to durationMs
    }

    /**
     * A speed factor and duration that bring a still muted song back on its cue. Nobody hears it, so it may be
     * five times stronger than [phaseNudge]. Positive [errorMs] means the song is behind.
     */
    fun mutedNudge(
        errorMs: Double,
        availableMs: Long,
    ): Pair<Double, Long>? {
        if (abs(errorMs) < MIN_AUDIBLE_ERROR_MS || availableMs < MIN_MUTED_NUDGE_MS) return null
        val durationMs = (abs(errorMs) / MAX_MUTED_NUDGE).roundToLong().coerceIn(MIN_MUTED_NUDGE_MS, availableMs)
        return (1.0 + errorMs / durationMs).coerceIn(1.0 - MAX_MUTED_NUDGE, 1.0 + MAX_MUTED_NUDGE) to durationMs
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
