/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The decisions of a full DJ set. The other session kinds let every song play to its end; a performance
 * leaves a song after its best part, brings the next one in at a section it is known for, and picks that
 * next song by the best transition it allows. Every moment considered here lies on a section or phrase
 * boundary of both songs, so the risks it takes stay musical.
 */

package com.metrolist.shared.smartdj

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random

/** How the set has gone so far, which keeps the coming choices varied. */
data class SmartDjSet(
    /** Songs mixed in since the session started. */
    val mixes: Int = 0,
    /** Styles of the last transitions, newest last. */
    val styles: List<SmartDjTransitionStyle> = emptyList(),
    /** Artists of the last songs including the current one, newest last. */
    val artists: List<String> = emptyList(),
    /** What the last songs came in with, newest last; null where the section is unknown. */
    val landings: List<SmartDjSectionKind?> = emptyList(),
    /** Why the last mixes were made the way they were, newest last. */
    val reasons: List<List<SmartDjMixReason>> = emptyList(),
    val plan: SmartDjSetPlan = SmartDjSetPlan(),
    /** Music heard since the session started. */
    val playedMs: Long = 0L,
) {
    /** The set after [mix] brought in a song by [artist] and the outgoing one had played for [heardMs]. */
    fun after(
        mix: SmartDjMixPlan,
        artist: String,
        heardMs: Long,
    ): SmartDjSet =
        copy(
            mixes = mixes + 1,
            styles = styles + mix.style,
            artists = artists + artist,
            landings = landings + mix.landingKind,
            reasons = reasons + listOf(mix.reasons),
            playedMs = playedMs + heardMs,
        )

    /** How many of the last three mixes used [move]. */
    fun recently(move: SmartDjMixReason): Int = reasons.takeLast(3).count { move in it }
}

/** A song that could play next. */
class SmartDjCandidate<T>(
    val item: T,
    val map: SmartDjSongMap,
    val artist: String = "",
    /** Place in the queue; earlier songs are preferred a little. */
    val place: Int = 0,
    /** How often another song was preferred, so nothing waits forever. */
    val passedOver: Int = 0,
    val gainDb: Float = 0f,
)

/** The state of the outgoing song when a performance is planned. */
class SmartDjStage(
    val map: SmartDjSongMap,
    /** The first position at which a fade can still start. */
    val fromMs: Long,
    /** Where the song came in, so its play time counts what was heard. */
    val heardFromMs: Long,
    /** Tempo factor it plays at when it is at [nowMs], left over from the last mix; it returns to 1 by itself. */
    val tempo: Double = 1.0,
    val nowMs: Long = fromMs,
    val gainDb: Float = 0f,
) {
    /** The tempo factor that is left when the song reaches [songMs]. */
    fun tempoAt(songMs: Long): Double {
        val released = (songMs - nowMs).coerceAtLeast(0L) / 1_000.0 * SmartDjPlanner.TEMPO_RELEASE_PER_SECOND
        return if (tempo > 1.0) max(1.0, tempo - released) else min(1.0, tempo + released)
    }
}

class SmartDjScoredPlan(
    val plan: SmartDjMixPlan,
    val score: Double,
)

class SmartDjPick<T>(
    val candidate: SmartDjCandidate<T>,
    val planned: SmartDjScoredPlan,
    val score: Double,
)

object SmartDjPerformance {
    /** A phrase: eight bars of four. */
    private const val PHRASE_BEATS = 32

    /** The user hears at least this much of a song, unless they ask for a mix. */
    private const val MIN_HEARD_MS = 35_000L

    /** What has to be left of a song after it takes over, so it can play and be mixed out again. */
    private const val MIN_LEFT_MS = 45_000L
    private const val COMFORTABLE_LEFT_MS = 95_000L
    private const val LATE_ENTRY = 0.6
    private const val PLAN_NOISE = 0.10
    private const val PICK_NOISE = 0.06
    private const val SOFT_FADE_MS = 9_000.0
    private const val SOFT_BEAT_MS = 500.0
    private const val MID_SONG = 0.12
    private const val LANDINGS_REMEMBERED = 3
    private const val STALE_LANDING = 0.09
    private const val STALE_DROP_SWAP = 0.55
    private const val STALE_BLEND = 0.09
    private const val STALE_LOOP = 0.5

    /** A mood the user picked counts for more than the waves a set makes by itself. */
    private const val MOOD_WEIGHT = 1.8
    private val HARD_STYLES = setOf(SmartDjTransitionStyle.CUT, SmartDjTransitionStyle.REWIND, SmartDjTransitionStyle.VINYL_STOP)

    /** Tempos this far apart can still meet in a cut, where they never overlap. */
    private const val CUT_TEMPO_GAP = 0.14

    /** Where in the fade the incoming song takes over, for the styles with fixed curves. */
    private const val ECHO_LANDING = 0.5
    private const val SWEEP_LANDING = 0.5
    private const val VINYL_LANDING = 0.6
    private const val REWIND_LANDING = 0.56

    /** Steps of energy a set wants from song to song: it climbs, breathes and climbs again. */
    private val ENERGY_STEPS = doubleArrayOf(0.06, 0.08, 0.06, 0.02, -0.14, 0.08, 0.10, 0.0, -0.10)

    /** How long songs play in the same rhythm: they follow each other faster while the set climbs, then one gets room. */
    private val PACE = doubleArrayOf(1.0, 0.8, 0.6, 0.55, 1.35, 1.0, 0.7, 0.5, 1.25)

    private class Edge(
        val ms: Long,
        val before: SmartDjSection?,
        val after: SmartDjSection?,
        /** Between two sections, rather than at a phrase inside one. */
        val between: Boolean,
    )

    private class Shape(
        val style: SmartDjTransitionStyle,
        val preMs: Double,
        val postMs: Double,
        val loopMs: Double = 0.0,
    )

    /**
     * The best way out of [stage] into [incoming], or null when nothing fits any more.
     *
     * @param style the style the user picked, or null for any
     * @param luck picks among equally good plans, always the same ones for the same number; null takes the best one
     */
    fun plan(
        stage: SmartDjStage,
        incoming: SmartDjSongMap,
        set: SmartDjSet = SmartDjSet(),
        options: SmartDjPlanOptions = SmartDjPlanOptions(),
        incomingGainDb: Float = 0f,
        style: SmartDjTransitionStyle? = null,
        soon: Boolean = false,
        luck: Int? = null,
    ): SmartDjScoredPlan? {
        val outgoing = stage.map
        val exits = exits(outgoing, stage, soon)
        val entries = entries(incoming)
        val beatMs = outgoing.beatPeriodMs.takeIf { outgoing.hasGrid } ?: SOFT_BEAT_MS
        var best: SmartDjScoredPlan? = null
        var bestValue = Double.NEGATIVE_INFINITY
        for (exit in exits) {
            val exitScore = exitScore(exit, stage, set, soon)
            val tempo = stage.tempoAt(exit.ms)
            val match = match(outgoing, tempo, incoming)
            for (entry in entries) {
                val base = exitScore + meeting(exit, entry, set) + entryScore(entry, incoming, set)
                val shapes = shapes(outgoing, incoming, exit, match != null, beatMs, options)
                for (shape in if (style ==
                    null
                ) {
                    shapes
                } else {
                    shapes.filter { it.style == style }.ifEmpty { listOf(plainShape(style, beatMs)) }
                }) {
                    val rate = match ?: 1.0
                    val mixOut = exit.ms - shape.preMs
                    // An incoming song that starts at its first beat has nothing to play before it takes over.
                    val lead = min(shape.preMs * rate, (entry.ms - incoming.firstAudioMs).coerceAtLeast(0L).toDouble())
                    val pre = if (shape.style == SmartDjTransitionStyle.BLEND) lead / rate else shape.preMs
                    val start = if (shape.style == SmartDjTransitionStyle.BLEND) exit.ms - pre else mixOut
                    val fade = pre + shape.postMs
                    if (start < stage.fromMs || start + fade > outgoing.lastAudioMs + shape.postMs * 0.5 || fade < 1.0) continue
                    if (shape.loopMs > 0.0 && pre < shape.preMs - 1) continue
                    val score =
                        base + shapeScore(shape, pre, exit, entry, outgoing, incoming, match, beatMs, options, set) +
                            keyScore(outgoing, incoming, shape, fade, beatMs, options)
                    // The luck belongs to the plan itself, so the other plans do not change when one is out of reach.
                    val value =
                        score +
                            if (luck ==
                                null
                            ) {
                                0.0
                            } else {
                                gumbel(luck, exit.ms, entry.ms, shape.style.ordinal * 100_000 + pre.toLong()) * PLAN_NOISE
                            }
                    if (value <= bestValue) continue
                    bestValue = value
                    best =
                        SmartDjScoredPlan(
                            build(stage, incoming, exit, entry, shape, start, fade, pre, tempo, match, beatMs, options, incomingGainDb),
                            score,
                        )
                }
            }
        }
        return best
    }

    /** The best transition into [candidate] and how well the song suits the set, or null when it cannot play next. */
    fun <T> rate(
        stage: SmartDjStage,
        candidate: SmartDjCandidate<T>,
        set: SmartDjSet,
        options: SmartDjPlanOptions,
        style: SmartDjTransitionStyle? = null,
        luck: Int? = null,
    ): SmartDjPick<T>? {
        val planned = plan(stage, candidate.map, set, options, candidate.gainDb, style, luck = luck) ?: return null
        val noise = if (luck == null) 0.0 else gumbel(luck) * PICK_NOISE
        return SmartDjPick(candidate, planned, planned.score + songScore(stage.map, candidate, set) + noise)
    }

    private fun <T> songScore(
        outgoing: SmartDjSongMap,
        candidate: SmartDjCandidate<T>,
        set: SmartDjSet,
    ): Double {
        val step = energy(candidate.map) - energy(outgoing)
        val target = set.plan.energyAt(set.playedMs)
        val climb =
            if (target != null) {
                abs(energy(candidate.map) - target) * MOOD_WEIGHT
            } else {
                abs(step - ENERGY_STEPS[set.mixes % ENERGY_STEPS.size]) * 1.2
            }
        val sameArtist = set.artists.asReversed().indexOfFirst { it.isNotBlank() && it.equals(candidate.artist, ignoreCase = true) }
        // Waiting must not carry a song into a mood it does not belong to.
        val patience = if (target != null) 0.015 else 0.05
        return -climb -
            (if (candidate.map.genre == outgoing.genre) 0.0 else 0.15) -
            (if (sameArtist in 0..3) 0.8 / (sameArtist + 1) else 0.0) -
            candidate.place * 0.02 + min(candidate.passedOver, 12) * patience
    }

    /** How driving a song is, 0..1, from its tempo, drums, density and family. */
    fun energy(map: SmartDjSongMap): Double {
        // Half and double time feel alike, so the tempo is folded into one octave.
        val tempo = map.bpm?.let { bpm -> generateSequence(bpm) { if (it < 85.0) it * 2 else it / 2 }.first { it in 85.0..170.0 } }
        val family =
            when (map.genre) {
                SmartDjGenre.ELECTRONIC -> 1.0
                SmartDjGenre.ROCK -> 0.8
                SmartDjGenre.HIP_HOP, SmartDjGenre.POP -> 0.6
                SmartDjGenre.UNSTEADY -> 0.3
                SmartDjGenre.CHILL -> 0.1
            }
        return 0.25 * ((tempo ?: 95.0) - 85.0) / 85.0 + 0.25 * map.drums + 0.2 * min(1.0, map.onsetDensity / 4.0) + 0.3 * family
    }

    /** Tempo factor of the incoming song against the outgoing one that plays at [tempo], when both can be trusted. */
    private fun match(
        outgoing: SmartDjSongMap,
        tempo: Double,
        incoming: SmartDjSongMap,
    ): Double? {
        val outgoingBpm = outgoing.bpm?.takeIf { outgoing.steadyGrid } ?: return null
        val incomingBpm = incoming.bpm?.takeIf { incoming.steadyGrid } ?: return null
        // The decks run at the outgoing tempo times this factor, and it is the total shift that must stay small.
        return SmartDjPlanner.tempoMatch(outgoingBpm * tempo, incomingBpm)?.first?.let { it / tempo }
    }

    private fun matchedBpm(
        outgoing: SmartDjSongMap,
        tempo: Double,
        incoming: SmartDjSongMap,
    ): Double? {
        val outgoingBpm = outgoing.bpm ?: return null
        val incomingBpm = incoming.bpm ?: return null
        return SmartDjPlanner.tempoMatch(outgoingBpm * tempo, incomingBpm)?.second
    }

    private fun targetHeardMs(genre: SmartDjGenre): Double =
        when (genre) {
            SmartDjGenre.ELECTRONIC -> 110_000.0
            SmartDjGenre.HIP_HOP -> 80_000.0
            SmartDjGenre.POP -> 90_000.0
            SmartDjGenre.ROCK -> 95_000.0
            SmartDjGenre.CHILL -> 130_000.0
            SmartDjGenre.UNSTEADY -> 110_000.0
        }

    private fun exits(
        map: SmartDjSongMap,
        stage: SmartDjStage,
        soon: Boolean,
    ): List<Edge> {
        val barMs = (map.beatPeriodMs ?: SOFT_BEAT_MS) * 4
        val edges =
            if (map.sections.isEmpty()) {
                looseExits(map)
            } else {
                boundaries(map) + if (soon) soonExits(map, stage.fromMs) else emptyList()
            }
        val soonest = if (soon) stage.fromMs else max(stage.fromMs, stage.heardFromMs + MIN_HEARD_MS)
        val latest = if (soon) stage.fromMs + (barMs * 9).toLong() else Long.MAX_VALUE
        return edges.filter { it.ms in soonest..min(latest, map.lastAudioMs) }
    }

    /** Section edges, and every eight bars inside long sections. */
    private fun boundaries(map: SmartDjSongMap): List<Edge> {
        val phraseMs = (map.beatPeriodMs ?: SOFT_BEAT_MS) * PHRASE_BEATS
        return buildList {
            map.sections.forEachIndexed { index, section ->
                if (index > 0) add(Edge(section.startMs, map.sections[index - 1], section, between = true))
                var beat = map.beatPosition(section.startMs.toDouble()).roundToInt() + PHRASE_BEATS
                while (map.beatTime(beat) < section.endMs - phraseMs / 2) {
                    add(Edge(map.beatTime(beat).roundToLong(), section, section, between = false))
                    beat += PHRASE_BEATS
                }
            }
            map.sections.lastOrNull()?.let { add(Edge(it.endMs.coerceAtMost(map.lastAudioMs), it, null, between = true)) }
        }
    }

    /** When the user asks for a mix now, the next bars will do. */
    private fun soonExits(
        map: SmartDjSongMap,
        fromMs: Long,
    ): List<Edge> {
        val bar = map.snap(fromMs, 4, SmartDjSongMap.SnapMode.CEIL)
        val beat = map.beatPosition(bar.toDouble()).roundToInt()
        return (0..8).map { step ->
            val ms = map.beatTime(beat + step * 4).roundToLong()
            val section = map.sectionAt(ms)
            Edge(ms, section, section, between = false)
        }
    }

    /** Without a beat grid the song is left where it breathes: the quietest second of every ten. */
    private fun looseExits(map: SmartDjSongMap): List<Edge> {
        val first = (map.introEndMs / 1000).toInt()
        val last = (map.lastAudioMs / 1000).toInt()
        return (first until last step 10).mapNotNull { from ->
            val second = (from until min(from + 10, last)).minByOrNull { map.energyDb.getOrElse(it) { 0f } } ?: return@mapNotNull null
            Edge(second * 1000L, null, null, between = false)
        } + Edge(map.outroStartMs, null, null, between = true)
    }

    private fun entries(map: SmartDjSongMap): List<Edge> {
        val start =
            map.snap(map.firstAudioMs, 4, SmartDjSongMap.SnapMode.CEIL).let {
                if (it - map.firstAudioMs >
                    4_000L
                ) {
                    map.firstAudioMs
                } else {
                    it
                }
            }
        val opening = Edge(start, null, map.sectionAt(start), between = true)
        if (map.sections.isEmpty()) {
            return listOf(opening) +
                listOfNotNull(map.introEndMs, map.dropMs).filter { it > start }.map { Edge(it, null, null, between = true) }
        }
        val inside = map.sections.zipWithNext().map { (before, after) -> Edge(after.startMs, before, after, between = true) }
        return (listOf(opening) + inside.filter { it.ms > start }).filter { edge ->
            edge === opening || (map.lastAudioMs - edge.ms >= MIN_LEFT_MS && edge.after?.kind != SmartDjSectionKind.OUTRO)
        }
    }

    private fun exitScore(
        exit: Edge,
        stage: SmartDjStage,
        set: SmartDjSet,
        soon: Boolean,
    ): Double {
        val before = exit.before
        val after = exit.after
        val place =
            when {
                before == null -> {
                    if (exit.between) 0.6 else 0.2
                }

                !exit.between -> {
                    if (before.kind ==
                        SmartDjSectionKind.PEAK
                    ) {
                        0.35
                    } else if (before.kind == SmartDjSectionKind.VERSE) {
                        0.1
                    } else {
                        -0.3
                    }
                }

                after == null || after.kind == SmartDjSectionKind.OUTRO -> {
                    0.85
                }

                before.kind == SmartDjSectionKind.PEAK -> {
                    if (after.kind == SmartDjSectionKind.PEAK) 0.5 else 1.0
                }

                before.kind == SmartDjSectionKind.INTRO -> {
                    -0.6
                }

                // Leaving right before the chorus takes away what the song was heading for; [meeting] makes up for a drop.
                after.kind == SmartDjSectionKind.PEAK -> {
                    -0.6
                }

                else -> {
                    0.45
                }
            }
        if (soon) return place * 0.4 - (exit.ms - stage.fromMs) / 8_000.0
        val heard = (exit.ms - stage.heardFromMs).toDouble() / stage.tempo
        val target = targetHeardMs(stage.map.genre) * PACE[set.mixes % PACE.size] * set.plan.pace
        val time =
            when {
                heard < target * 0.6 -> -2.0 * (target * 0.6 - heard) / (target * 0.6)
                heard > target * 1.6 -> -min(1.6, 0.8 * (heard - target * 1.6) / target)
                else -> 0.0
            } - 0.25 * abs(heard - target) / target
        // People wait for the chorus or the drop, so a song that has one plays it before it goes.
        val peaks = stage.map.sections.filter { it.kind == SmartDjSectionKind.PEAK }
        val heardPeak = peaks.any { min(it.endMs, exit.ms) - max(it.startMs, stage.heardFromMs) >= min(10_000L, it.lengthMs) }
        val missed = if (peaks.any { it.startMs >= exit.ms } && !heardPeak) -0.7 else 0.0
        return place + time + missed
    }

    private fun entryScore(
        entry: Edge,
        map: SmartDjSongMap,
        set: SmartDjSet,
    ): Double {
        val after = entry.after
        val before = entry.before
        val lift = (before?.level ?: 0f).let { (after?.level ?: 0f) - it }
        val kind =
            when (after?.kind) {
                SmartDjSectionKind.PEAK -> {
                    if (before ==
                        null
                    ) {
                        0.7
                    } else if (before.kind == SmartDjSectionKind.PEAK) {
                        0.35
                    } else {
                        0.75 + 0.3 * lift
                    }
                }

                SmartDjSectionKind.VERSE -> {
                    if (before == null || before.kind == SmartDjSectionKind.INTRO) 0.65 else 0.35 + 0.4 * lift
                }

                SmartDjSectionKind.BUILD -> {
                    0.45
                }

                SmartDjSectionKind.INTRO -> {
                    0.2
                }

                SmartDjSectionKind.BREAK -> {
                    -0.4
                }

                SmartDjSectionKind.OUTRO -> {
                    -2.0
                }

                null -> {
                    0.4
                }
            }
        val left = (map.lastAudioMs - entry.ms).toDouble()
        val short = if (left < COMFORTABLE_LEFT_MS) -(COMFORTABLE_LEFT_MS - left) / COMFORTABLE_LEFT_MS else 0.0
        val late = entry.ms.toDouble() / map.durationMs.coerceAtLeast(1L)
        // Every third song may come in from its beginning, so the set breathes.
        val breath = if (before == null && set.mixes % 3 == 2) 0.2 else 0.0
        return kind + short + breath - staleness(after?.kind, set) - if (late > LATE_ENTRY) (late - LATE_ENTRY) * 3 else 0.0
    }

    /** One chorus after the other wears off, so every song that came in the same way makes the next one less welcome. */
    private fun staleness(
        landing: SmartDjSectionKind?,
        set: SmartDjSet,
    ): Double {
        if (landing == null) return 0.0
        val again = set.landings.takeLast(LANDINGS_REMEMBERED).count { it == landing }
        return again * again * STALE_LANDING
    }

    /** What the end of one song and the start of the other make of each other. */
    private fun meeting(
        exit: Edge,
        entry: Edge,
        set: SmartDjSet,
    ): Double {
        val landing = entry.after?.kind
        val strong = landing == SmartDjSectionKind.PEAK
        val leaving = exit.before?.kind
        val coming = exit.after?.kind
        return when {
            // The outgoing build-up runs into the incoming drop. The surprise only works while it is one.
            exit.between && leaving == SmartDjSectionKind.BUILD -> {
                if (strong) 1.7 - set.recently(SmartDjMixReason.BUILD_INTO_DROP) * STALE_DROP_SWAP else -0.4
            }

            exit.between && coming == SmartDjSectionKind.PEAK -> {
                if (strong) 0.9 else 0.0
            }

            // Where the outgoing song would calm down, the incoming one starts to rise towards its own peak.
            leaving == SmartDjSectionKind.PEAK && landing == SmartDjSectionKind.BUILD && coming != SmartDjSectionKind.PEAK -> {
                0.35
            }

            leaving == SmartDjSectionKind.BREAK && !strong && landing != SmartDjSectionKind.VERSE -> {
                -0.4
            }

            // From full energy into a song that has not started yet the floor empties.
            leaving == SmartDjSectionKind.PEAK && landing == SmartDjSectionKind.INTRO -> {
                -0.25
            }

            else -> {
                0.0
            }
        }
    }

    private fun shapes(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        exit: Edge,
        matched: Boolean,
        beatMs: Double,
        options: SmartDjPlanOptions,
    ): List<Shape> =
        buildList {
            val rhythmic = outgoing.hasGrid && incoming.hasGrid
            if (matched) {
                val long = if (outgoing.genre == SmartDjGenre.ELECTRONIC || outgoing.genre == SmartDjGenre.CHILL) 16 else 8
                for (pre in listOf(32, 16, 8, 4)) add(Shape(SmartDjTransitionStyle.BLEND, pre * beatMs, long * beatMs))
                add(Shape(SmartDjTransitionStyle.BLEND, 16 * beatMs, 4 * beatMs))
                add(Shape(SmartDjTransitionStyle.FILTER_SWEEP, 16 * beatMs * SWEEP_LANDING, 16 * beatMs * (1 - SWEEP_LANDING)))
                // The last four bars of a peak repeat while the incoming song builds up over them.
                val peak = exit.before?.kind == SmartDjSectionKind.PEAK && exit.after?.kind != SmartDjSectionKind.PEAK && exit.between
                if (options.buildUpLoop && peak && outgoing.drums >= 0.6f && exit.before.lengthMs >= 16 * beatMs) {
                    add(Shape(SmartDjTransitionStyle.BLEND, 32 * beatMs, 8 * beatMs, loopMs = 16 * beatMs))
                }
            }
            if (rhythmic) {
                val half = SmartDjPlanner.CUT_MS / 2.0
                add(Shape(SmartDjTransitionStyle.CUT, half, half))
                if (options.rewind && outgoing.genre == SmartDjGenre.HIP_HOP && incoming.genre == SmartDjGenre.HIP_HOP) {
                    val rewind = SmartDjPlanner.REWIND_MS.toDouble()
                    add(Shape(SmartDjTransitionStyle.REWIND, rewind * REWIND_LANDING, rewind * (1 - REWIND_LANDING)))
                }
            }
            val echo = (8 * beatMs).coerceIn(3_000.0, 8_000.0)
            add(Shape(SmartDjTransitionStyle.ECHO_OUT, echo * ECHO_LANDING, echo * (1 - ECHO_LANDING)))
            val vinyl = SmartDjPlanner.VINYL_STOP_MS.toDouble()
            add(Shape(SmartDjTransitionStyle.VINYL_STOP, vinyl * VINYL_LANDING, vinyl * (1 - VINYL_LANDING)))
            // Songs without a common beat can still melt into each other when both are calm.
            if (!matched && (outgoing.genre == SmartDjGenre.CHILL || outgoing.genre == SmartDjGenre.UNSTEADY)) {
                add(Shape(SmartDjTransitionStyle.BLEND, SOFT_FADE_MS / 2, SOFT_FADE_MS / 2))
            }
        }

    /** The shape of a style the user picked although the songs do not suggest it. */
    private fun plainShape(
        style: SmartDjTransitionStyle,
        beatMs: Double,
    ): Shape {
        val half = SmartDjPlanner.CUT_MS / 2.0
        return when (style) {
            SmartDjTransitionStyle.CUT -> {
                Shape(style, half, half)
            }

            SmartDjTransitionStyle.REWIND -> {
                Shape(style, SmartDjPlanner.REWIND_MS * REWIND_LANDING, SmartDjPlanner.REWIND_MS * (1 - REWIND_LANDING))
            }

            else -> {
                Shape(style, 8 * beatMs, 8 * beatMs)
            }
        }
    }

    private fun shapeScore(
        shape: Shape,
        preMs: Double,
        exit: Edge,
        entry: Edge,
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        match: Double?,
        beatMs: Double,
        options: SmartDjPlanOptions,
        set: SmartDjSet,
    ): Double {
        val tempoGap = match?.let { abs(it - 1.0) } ?: gap(outgoing, incoming)
        val genre = outgoing.genre
        val intoDrop = exit.before?.kind == SmartDjSectionKind.BUILD && entry.after?.kind == SmartDjSectionKind.PEAK
        var score =
            when (shape.style) {
                SmartDjTransitionStyle.BLEND -> {
                    if (match == null) {
                        -0.1
                    } else {
                        val beats = preMs / beatMs
                        val overlap =
                            overlap(outgoing, exit.ms - preMs, exit.ms.toDouble()) *
                                overlap(incoming, entry.ms - preMs * match, entry.ms.toDouble())
                        // A light lead-in may run for eight bars; two full arrangements only for a few beats.
                        0.35 + 0.35 * (beats / 32) * (1 - overlap) - 1.2 * (beats / 32) * overlap - (if (beats < 3.5) 0.15 else 0.0) +
                            if (shape.loopMs > 0.0) 0.25 - set.recently(SmartDjMixReason.LOOPED_BUILD) * STALE_LOOP else 0.0
                    }
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    0.3
                }

                SmartDjTransitionStyle.CUT -> {
                    val far = if (tempoGap > CUT_TEMPO_GAP) slam(entry) else 0.0
                    val change = if (match != null) 0.0 else -tempoGap / CUT_TEMPO_GAP * 0.35 - far
                    val family =
                        if (genre == SmartDjGenre.HIP_HOP) {
                            0.2
                        } else if (genre == SmartDjGenre.ROCK) {
                            0.15
                        } else {
                            0.0
                        }
                    change + family + if (intoDrop) 0.35 else 0.0
                }

                SmartDjTransitionStyle.ECHO_OUT -> {
                    if (match != null) -0.15 else 0.2
                }

                SmartDjTransitionStyle.VINYL_STOP -> {
                    if (match != null) -0.6 else -0.05
                }

                // A crowd pleaser once in a while, and a nuisance more often.
                SmartDjTransitionStyle.REWIND -> {
                    if (SmartDjTransitionStyle.REWIND in set.styles) -1.0 else 0.15
                }
            }
        if (match != null && shape.style != SmartDjTransitionStyle.CUT) score += if (tempoGap <= 0.015) 0.15 else -(tempoGap - 0.015) * 10
        if (exit.before?.kind == SmartDjSectionKind.BUILD && shape.style == SmartDjTransitionStyle.VINYL_STOP) score -= 1.0
        if (set.plan.mood == SmartDjMood.CHILL) {
            if (shape.style in HARD_STYLES) {
                score -= 0.7
            } else if (shape.style == SmartDjTransitionStyle.BLEND) {
                score += 0.2
            }
        }
        score += 0.3 * ln(options.learning.weight(genre, shape.style).toDouble())
        // Effects stay special: never twice in a row, and rarely within three mixes.
        if (shape.style != SmartDjTransitionStyle.BLEND) {
            if (set.styles.lastOrNull() == shape.style) score -= 0.6
            if (shape.style in set.styles.takeLast(3)) score -= 0.25
        } else {
            // A long run of blends asks for something else, but never for something that does not fit better.
            val run = set.styles.asReversed().takeWhile { it == SmartDjTransitionStyle.BLEND }
            score -= min(4, run.size) * STALE_BLEND
        }
        return score
    }

    /** What a cut between far-apart tempos costs: straight into a chorus it sounds meant, anywhere else like a mistake. */
    private fun slam(entry: Edge): Double = if (entry.after?.kind == SmartDjSectionKind.PEAK) 0.25 else 0.6

    /** How full a stretch of a song sounds, 0..1; drums weigh in, because two drum patterns need more care than two pads. */
    private fun overlap(
        map: SmartDjSongMap,
        fromMs: Double,
        toMs: Double,
    ): Double {
        if (toMs - fromMs < 1) return 0.0
        var sum = 0.0
        for (section in map.sections) {
            val shared = min(toMs, section.endMs.toDouble()) - max(fromMs, section.startMs.toDouble())
            if (shared > 0) sum += shared * section.level * (0.4 + 0.6 * section.drums)
        }
        return (sum / (toMs - fromMs)).coerceIn(0.0, 1.0)
    }

    private fun gap(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
    ): Double {
        val a = outgoing.bpm ?: return 1.0
        val b = incoming.bpm ?: return 1.0
        return listOf(b, b * 2, b / 2).minOf { abs(a / it - 1.0) }
    }

    private fun keyDistance(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
    ): Int? {
        val a = outgoing.key?.takeIf { outgoing.keyConfidence >= SmartDjPlanner.MIN_KEY_CONFIDENCE } ?: return null
        val b = incoming.key?.takeIf { incoming.keyConfidence >= SmartDjPlanner.MIN_KEY_CONFIDENCE } ?: return null
        return a.distanceTo(b)
    }

    private fun keyScore(
        outgoing: SmartDjSongMap,
        incoming: SmartDjSongMap,
        shape: Shape,
        fadeMs: Double,
        beatMs: Double,
        options: SmartDjPlanOptions,
    ): Double {
        if (!options.keyMatching) return 0.0
        val distance = keyDistance(outgoing, incoming) ?: return 0.0
        if (distance <= 1) return 0.1
        val clash = min(1.0, 0.15 + (distance - 2) * 0.22)
        val overlaps = shape.style == SmartDjTransitionStyle.BLEND || shape.style == SmartDjTransitionStyle.FILTER_SWEEP
        return -clash * if (overlaps) 0.35 + 0.65 * min(1.0, fadeMs / (40 * beatMs)) else 0.25
    }

    private fun build(
        stage: SmartDjStage,
        incoming: SmartDjSongMap,
        exit: Edge,
        entry: Edge,
        shape: Shape,
        startMs: Double,
        fadeMs: Double,
        preMs: Double,
        tempo: Double,
        match: Double?,
        beatMs: Double,
        options: SmartDjPlanOptions,
        incomingGainDb: Float,
    ): SmartDjMixPlan {
        val outgoing = stage.map
        val rate = match ?: 1.0
        val blend = shape.style == SmartDjTransitionStyle.BLEND
        val gain = SmartDjPlanner.incomingGain(outgoing, incoming, options, stage.gainDb, incomingGainDb)
        val keys = if (options.keyMatching) keyDistance(outgoing, incoming) else null
        val step = energy(incoming) - energy(outgoing)
        val landing = entry.after?.kind
        val reasons =
            buildList {
                if (exit.between && exit.before?.kind == SmartDjSectionKind.BUILD && landing == SmartDjSectionKind.PEAK) {
                    add(SmartDjMixReason.BUILD_INTO_DROP)
                } else if (exit.between && exit.before?.kind == SmartDjSectionKind.PEAK) {
                    add(SmartDjMixReason.LEAVES_AFTER_PEAK)
                } else if (exit.before != null) {
                    add(SmartDjMixReason.PHRASE_ALIGNED)
                }
                if (entry.ms > incoming.durationMs * MID_SONG && entry.before != null) add(SmartDjMixReason.MID_SONG_ENTRY)
                if (match !=
                    null
                ) {
                    add(SmartDjMixReason.TEMPO_MATCHED)
                } else if (outgoing.bpm != null &&
                    incoming.bpm != null
                ) {
                    add(SmartDjMixReason.TEMPO_FAR)
                }
                if (keys != null && keys <= 1) add(SmartDjMixReason.KEY_MATCH)
                if (keys != null && keys >= 3) add(SmartDjMixReason.KEY_CLASH)
                if (shape.loopMs > 0.0) add(SmartDjMixReason.LOOPED_BUILD)
                if (step >= 0.08) add(SmartDjMixReason.ENERGY_UP)
                if (step <= -0.08) add(SmartDjMixReason.ENERGY_DOWN)
                if (gain < 1f) add(SmartDjMixReason.LOUDNESS_MATCHED)
            }
        val start = startMs.roundToLong().coerceAtLeast(0L)
        return SmartDjMixPlan(
            style = shape.style,
            mixOutMs = start,
            latestOutMs = start,
            fadeMs = fadeMs.roundToLong(),
            cueInMs = (entry.ms - preMs * rate).roundToLong().coerceAtLeast(0L),
            tempo = match,
            matchedIncomingBpm = if (match != null) matchedBpm(outgoing, tempo, incoming) else null,
            reasons = reasons,
            genre = outgoing.genre,
            loopMs = shape.loopMs.roundToLong(),
            incomingGain = gain,
            echoOut = blend && match != null && shape.postMs <= 8 * beatMs + 1,
            echoDelayMs = SmartDjPlanner.echoDelayMs(beatMs),
            outgoingKey = outgoing.key?.takeIf { outgoing.keyConfidence >= SmartDjPlanner.MIN_KEY_CONFIDENCE },
            incomingKey = incoming.key?.takeIf { incoming.keyConfidence >= SmartDjPlanner.MIN_KEY_CONFIDENCE },
            swap = if (blend && match != null) SmartDjSwap((preMs / fadeMs).toFloat(), (beatMs / fadeMs).toFloat()) else null,
            landingMs = entry.ms,
            landingKind = entry.after?.kind,
        )
    }

    /** Noise that turns a comparison of scores into a choice by chance, weighted by how close they are. */
    private fun gumbel(
        luck: Int,
        vararg about: Long,
    ): Double {
        val seed = about.fold(luck.toLong()) { hash, value -> hash * 1_000_003 + value }
        return -ln(-ln(Random(seed).nextDouble().coerceIn(1e-9, 1 - 1e-9)))
    }
}
