/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Leads a performance: it has the songs of the queue analyzed ahead of time, decides which of them plays
 * next, and keeps the plan for the coming mix. The player only has to carry the plan out.
 */

package com.metrolist.shared.smartdj

import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/** A song of the queue; [key] tells two occurrences of the same song apart. */
data class SmartDjTrack(
    val key: Any,
    val song: SongItem,
)

/** What a performance needs from the player and its queue. All calls come from the thread that runs the conductor. */
interface SmartDjBooth {
    /** The playing song and up to [limit] songs after it, or an empty list when nothing plays. */
    fun lineUp(limit: Int): List<SmartDjTrack>

    /** Position of the playing song in its own time. */
    val positionMs: Long

    /** Tempo factor the playing song still has from the last mix. */
    val tempo: Double

    /** How many coming songs may be loaded to analyze them. */
    val lookAhead: Int

    /** How many songs may be analyzed at the same time. */
    val workers: Int

    /** True while the order of the queue must stay as it is. */
    val busy: Boolean

    /** Id under which the audio of [song] is mapped. A music video can play the audio track of its song instead of its own. */
    fun audioId(song: SongItem): String = song.id

    /** Puts [track] directly behind the playing song; false when the queue cannot be changed. */
    fun playNext(track: SmartDjTrack): Boolean

    /** Analyzes a whole song and stores its map in [SmartDj.Maps]; null when it cannot be had or nobody would mix it. */
    suspend fun map(track: SmartDjTrack): SmartDjSongMap?
}

class SmartDjConductor(
    private val booth: SmartDjBooth,
    private val random: Random = Random.Default,
) {
    private class Choice(
        val playing: SmartDjTrack,
        val outgoing: SmartDjSongMap,
        val next: SmartDjTrack,
        val planned: SmartDjPick<SmartDjTrack>,
    ) {
        val plan: SmartDjMixPlan get() = planned.planned.plan
    }

    private val attempts = mutableMapOf<String, Int>()
    private val mapping = mutableSetOf<String>()
    private val recalled = mutableSetOf<String>()
    private val ratings = mutableMapOf<Any, SmartDjPick<SmartDjTrack>>()

    // Songs no transition leads to any more. Time only takes transitions away, so they stay here until a jump back.
    private val hopeless = mutableMapOf<Any, SmartDjSongMap>()
    private val passedOver = mutableMapOf<Any, Int>()
    private val artists = ArrayDeque<String>()
    private val landings = ArrayDeque<SmartDjSectionKind?>()
    private val reasons = ArrayDeque<List<SmartDjMixReason>>()
    private var mixes = 0
    private var playing: SmartDjTrack? = null
    private var heardFromMs = 0L
    private var lastPositionMs = 0L
    private var entryMs: Long? = null
    private var choice: Choice? = null

    // The next song as this class last saw or arranged it, which tells the user's own changes apart.
    private var knownNext: Any? = null
    private var pinned: Any? = null
    private var ratedFor: Pair<SmartDjTransitionStyle?, SmartDjPlanOptions>? = null
    private var ratedFrom: SmartDjSongMap? = null
    private var ratedAtTick = 0L
    private var tick = 0L
    private var sessionSeed = 0

    /** How many of the coming songs this session looks at are analyzed, and how many there are. */
    var progress: Pair<Int, Int> = 0 to 0
        private set

    /** Works until it is cancelled; one call is one session. */
    suspend fun run() {
        reset()
        try {
            coroutineScope {
                repeat(booth.workers) { launch { analyzeAhead() } }
                while (true) {
                    direct()
                    tick++
                    delay(TICK_MS.milliseconds)
                }
            }
        } finally {
            reset()
        }
    }

    /** Only has the coming songs analyzed, for sessions that play the queue in its order. Works until it is cancelled. */
    suspend fun listen() {
        reset()
        try {
            coroutineScope { repeat(booth.workers) { launch { analyzeAhead() } } }
        } finally {
            reset()
        }
    }

    /** Whether the song with [videoId] is being analyzed right now. */
    fun isAnalyzing(videoId: String): Boolean = videoId in mapping

    private fun reset() {
        attempts.clear()
        mapping.clear()
        recalled.clear()
        ratings.clear()
        hopeless.clear()
        passedOver.clear()
        artists.clear()
        landings.clear()
        reasons.clear()
        mixes = 0
        playing = null
        entryMs = null
        choice = null
        knownNext = null
        pinned = null
        ratedFor = null
        ratedFrom = null
        progress = 0 to 0
        sessionSeed = random.nextInt()
    }

    /** The plan for the mix from the playing song into [next], or null while it is not decided. */
    fun plan(next: SongItem?): SmartDjMixPlan? =
        choice?.takeIf { it.next.song.id == next?.id && it.playing.key == playing?.key && fitsAudio(it) }?.plan

    /** A mix into [next] that starts within the next bars after [fromMs], for a user who wants it now. */
    fun planNow(
        next: SongItem,
        fromMs: Long,
    ): SmartDjMixPlan? {
        val stage = stage(fromMs) ?: return null
        val map = mapOf(next) ?: return null
        return SmartDjPerformance.plan(stage, map, set(), SmartDj.planOptions(), style = SmartDj.nextStyle.value, soon = true)?.plan
    }

    /** Tells the conductor that the next song came in with [plan]. */
    fun mixed(plan: SmartDjMixPlan) {
        entryMs = plan.landingMs
        mixes++
        landings.addLast(plan.landingKind)
        reasons.addLast(plan.reasons)
        while (landings.size > MAX_MOVES) landings.removeFirst()
        while (reasons.size > MAX_MOVES) reasons.removeFirst()
    }

    private suspend fun analyzeAhead() {
        while (true) {
            // Maps of earlier sessions cost nothing, so they may come from anywhere in the queue.
            for (track in booth.lineUp(REACH)) booth.audioId(track.song).let { if (recalled.add(it)) SmartDj.Maps.recall(it) }
            val ahead = booth.lineUp(booth.lookAhead)
            val place =
                ahead.indexOfFirst { it.song.id !in mapping && canStillMap(it.song) }
            if (place < 0) {
                delay(TICK_MS.milliseconds)
                continue
            }
            val track = ahead[place]
            val id = track.song.id
            mapping += id
            try {
                if (booth.map(track) == null) {
                    attempts[id] = (attempts[id] ?: 0) + 1
                    delay(RETRY_MS.milliseconds)
                } else if (place > URGENT_SONGS) {
                    // The nearest songs are needed soon; the others come at a pace that spares the connection and the server.
                    delay(PACE_MS.milliseconds)
                }
            } finally {
                mapping -= id
            }
        }
    }

    private fun mapOf(song: SongItem): SmartDjSongMap? = SmartDj.Maps.get(booth.audioId(song))

    private fun canStillMap(song: SongItem): Boolean = mapOf(song) == null && (attempts[song.id] ?: 0) < MAX_ATTEMPTS

    /** Whether both songs of [choice] still play the audio it was planned for. */
    private fun fitsAudio(choice: Choice): Boolean =
        choice.outgoing === playing?.let { mapOf(it.song) } && choice.planned.candidate.map === mapOf(choice.next.song)

    private fun begin(track: SmartDjTrack) {
        // Every song that lost against this one gets a better chance next time.
        for (key in ratings.keys) if (key != track.key) passedOver[key] = (passedOver[key] ?: 0) + 1
        passedOver -= track.key
        ratings.clear()
        hopeless.clear()
        choice = null
        pinned = null
        knownNext = null
        playing = track
        lastPositionMs = booth.positionMs
        heardFromMs = entryMs ?: lastPositionMs
        entryMs = null
        artists.addLast(track.artist)
        while (artists.size > MAX_ARTISTS) artists.removeFirst()
    }

    private fun follow(positionMs: Long) {
        val step = positionMs - lastPositionMs
        // A jump ahead skips music nobody heard, and after a jump back the user wants to hear the song again.
        if (step > JUMP_MS) {
            heardFromMs += step
        } else if (step < -JUMP_MS) {
            heardFromMs = positionMs
            hopeless.clear()
        }
        lastPositionMs = positionMs
    }

    private suspend fun direct() {
        val lineUp = booth.lineUp(REACH)
        val current = lineUp.firstOrNull() ?: return
        if (current.key != playing?.key) begin(current) else playing = current
        val positionMs = booth.positionMs
        follow(positionMs)
        val upcoming = lineUp.drop(1)
        val analyzed = upcoming.take(booth.lookAhead).count { mapOf(it.song) != null }
        val waiting = upcoming.take(booth.lookAhead).count { canStillMap(it.song) }
        progress = analyzed to analyzed + waiting
        val next = upcoming.firstOrNull()
        if (next == null) {
            choice = null
            return
        }
        // A song that somebody moved to the front stays there; the one before it being removed is no such wish.
        if (knownNext != null && next.key != knownNext && upcoming.any { it.key == knownNext }) pinned = next.key
        knownNext = next.key
        if (booth.busy) return

        val style = SmartDj.nextStyle.value
        val options = SmartDj.planOptions()
        val stage = stage(positionMs + LEAD_MS)
        val held = choice?.takeIf { it.next.key == next.key && fitsAudio(it) }
        val fresh = ratedFor == style to options && ratedFrom === stage?.map
        // Shortly before its mix a song is being prepared, so the choice is final unless its moment has passed.
        if (held != null && fresh && held.plan.mixOutMs - positionMs in MISSED_MS..FINAL_MS) return
        if (!fresh) {
            ratings.clear()
            hopeless.clear()
        }
        ratedFor = style to options
        ratedFrom = stage?.map
        if (stage == null) {
            choice = null
            return
        }

        val set = set()
        // A song does not follow itself, unless that is what somebody wants.
        val candidates = if (pinned == next.key) listOf(next) else upcoming.filter { it.song.id != current.song.id }
        val outdated =
            candidates.mapIndexedNotNull { place, track ->
                val map = mapOf(track.song)
                val rating = ratings[track.key]?.takeIf { it.candidate.map === map && it.planned.plan.mixOutMs >= stage.fromMs }
                if (map == null || rating != null || hopeless[track.key] === map) return@mapIndexedNotNull null
                SmartDjCandidate(track, map, track.artist, place, passedOver[track.key] ?: 0)
            }
        if (outdated.isNotEmpty()) {
            val rated =
                withContext(Dispatchers.Default) {
                    outdated.map { candidate ->
                        // The same pair of songs always meets the same luck, so a plan does not change while it is watched.
                        val luck =
                            (sessionSeed * 31 + current.song.id.hashCode()) * 31 +
                                candidate.item.song.id
                                    .hashCode()
                        candidate to SmartDjPerformance.rate(stage, candidate, set, options, style, luck)
                    }
                }
            // The queue may have moved on during the calculation.
            if (playing?.key != current.key || booth.lineUp(1).firstOrNull()?.key != current.key) return
            for ((candidate, pick) in rated) {
                val key = candidate.item.key
                if (pick == null) {
                    ratings -= key
                    hopeless[key] = candidate.map
                } else {
                    ratings[key] = pick
                }
            }
            ratedAtTick = tick
        }
        val best =
            candidates
                .mapNotNull { track -> ratings[track.key]?.takeIf { it.candidate.map === mapOf(track.song) } }
                .maxByOrNull { it.score + if (it.candidate.item.key == next.key) HOLD else 0.0 }
        if (best == null) {
            choice = null
            return
        }
        val winner = best.candidate.item
        if (winner.key != next.key) {
            // Songs still being analyzed may win yet, and every change makes the player prepare another song.
            val calm = tick - ratedAtTick >= CALM_TICKS || progress.first == progress.second
            val due = best.planned.plan.mixOutMs - positionMs <= FINAL_MS + LEAD_MS
            if (!calm && !due) {
                choice = ratings[next.key]?.let { Choice(current, stage.map, next, it) }
                return
            }
            if (!booth.playNext(winner)) {
                pinned = next.key
                return
            }
            knownNext = winner.key
        }
        choice = Choice(current, stage.map, winner, best)
    }

    private fun set(): SmartDjSet =
        SmartDjSet(
            mixes = mixes,
            styles = SmartDj.recentStyles,
            artists = artists.toList(),
            landings = landings.toList(),
            reasons = reasons.toList(),
        )

    private fun stage(fromMs: Long): SmartDjStage? {
        val map = playing?.let { mapOf(it.song) } ?: return null
        return SmartDjStage(map, fromMs = fromMs, heardFromMs = heardFromMs, tempo = booth.tempo, nowMs = booth.positionMs)
    }

    private val SmartDjTrack.artist: String
        get() =
            song.artists
                .firstOrNull()
                ?.name
                .orEmpty()

    private companion object {
        const val TICK_MS = 500L
        const val RETRY_MS = 2_000L
        const val MAX_ATTEMPTS = 2
        const val URGENT_SONGS = 3
        const val PACE_MS = 4_000L

        /** Songs further back in the queue take part when an earlier session already analyzed them. */
        const val REACH = 60
        const val MAX_ARTISTS = 6
        const val MAX_MOVES = 4
        const val JUMP_MS = 2_500L

        /** Time the player needs from a decision to the first note of the mix. */
        const val LEAD_MS = 12_000L
        const val FINAL_MS = 15_000L

        /** A plan this close whose mix has not begun is not going to happen. */
        const val MISSED_MS = 2_000L
        const val CALM_TICKS = 12L
        const val HOLD = 0.15
    }
}
