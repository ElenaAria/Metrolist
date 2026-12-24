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

    /** Adds [song] to the queue behind the next one, so it does not replace what is being prepared. */
    fun add(song: SongItem)

    /** Analyzes a whole song and stores its map in [SmartDj.Maps]; null when it cannot be had or nobody would mix it. */
    suspend fun map(track: SmartDjTrack): SmartDjSongMap?
}

class SmartDjConductor(
    private val booth: SmartDjBooth,
    private val random: Random = Random.Default,
) {
    private class Choice(
        val playing: SmartDjTrack,
        val next: SmartDjTrack,
        val plan: SmartDjMixPlan,
        /** The maps it was planned from, or null for a mix of a kept set, which needs none. */
        val maps: Pair<SmartDjSongMap, SmartDjSongMap>?,
    )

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

    // When each wish was first seen, in mixes, and which of them have been in the queue.
    private val wishedAt = mutableMapOf<String, Int>()
    private val queuedWishes = mutableSetOf<String>()

    private val log = mutableListOf<SmartDjSetSong>()
    private var arrival: SmartDjMixPlan? = null
    private var replayAt = -1
    private var playedMs = 0L
    private var lastSong = false
    private var forecastFor: List<Any?>? = null
    private var ratedFor: Triple<SmartDjTransitionStyle?, SmartDjPlanOptions, SmartDjSetPlan>? = null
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
        SmartDj.publishSetLog(emptyList())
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
        wishedAt.clear()
        queuedWishes.clear()
        log.clear()
        arrival = null
        replayAt = -1
        playedMs = 0L
        lastSong = false
        forecastFor = null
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
        arrival = plan
        mixes++
        landings.addLast(plan.landingKind)
        reasons.addLast(plan.reasons)
        while (landings.size > MAX_MOVES) landings.removeFirst()
        while (reasons.size > MAX_MOVES) reasons.removeFirst()
    }

    private suspend fun analyzeAhead() {
        while (true) {
            // Maps of earlier sessions cost nothing, so they may come from anywhere in the queue.
            val reach = booth.lineUp(REACH)
            for (track in reach) booth.audioId(track.song).let { if (recalled.add(it)) SmartDj.Maps.recall(it) }
            // Wishes can stand far back in the queue, and they cannot be mixed in before they are analyzed.
            val wished = SmartDj.wishes.value.mapTo(mutableSetOf()) { it.song.id }
            val near = booth.lineUp(booth.lookAhead)
            val ahead = (near.take(2) + reach.drop(2).filter { it.song.id in wished } + near.drop(2)).distinctBy { it.key }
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
        choice.maps?.let { (outgoing, incoming) ->
            outgoing === playing?.let { mapOf(it.song) } && incoming === mapOf(choice.next.song)
        } ?: true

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
        SmartDj.dropWish(track.song.id)
        record(track)
        val replay = SmartDj.state.value.replay
        if (replay != null) {
            val follows =
                replay.songs
                    .getOrNull(replayAt + 1)
                    ?.song
                    ?.id == track.song.id
            replayAt = if (follows) replayAt + 1 else replay.songs.indexOfFirst { it.song.id == track.song.id }
        }
        val length = SmartDj.state.value.set.lengthMs
        lastSong =
            if (replay != null) {
                replayAt == replay.songs.lastIndex
            } else {
                // Songs somebody still waits for may stretch the set a little.
                val end = length?.let { if (SmartDj.wishes.value.isEmpty()) it - LAST_SONG_MS else it + WISHES_STRETCH_MS }
                end != null && playedMs >= end
            }
        artists.addLast(track.artist)
        while (artists.size > MAX_ARTISTS) artists.removeFirst()
    }

    /** Notes the song that begins, and the mix that led out of the one before. */
    private fun record(track: SmartDjTrack) {
        val mix = arrival
        arrival = null
        if (mix != null && log.isNotEmpty()) log[log.lastIndex] = log.last().copy(mix = mix)
        log += SmartDjSetSong(track.song.forSet(), booth.audioId(track.song))
        SmartDj.publishSetLog(log.toList())
    }

    private fun follow(positionMs: Long) {
        val step = positionMs - lastPositionMs
        if (step in 1..JUMP_MS) playedMs += step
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
        if (lastSong && current.key != playing?.key) {
            SmartDj.stop()
            return
        }
        if (current.key != playing?.key) begin(current) else playing = current
        val positionMs = booth.positionMs
        follow(positionMs)
        val upcoming = lineUp.drop(1)
        if (lastSong) {
            // The last song plays to its own end, and what follows is ordinary playback again.
            choice = null
            publish(emptyList())
            if (!booth.busy && positionMs - heardFromMs > SETTLED_MS) SmartDj.stop()
            return
        }
        val analyzed = upcoming.take(booth.lookAhead).count { mapOf(it.song) != null }
        val waiting = upcoming.take(booth.lookAhead).count { canStillMap(it.song) }
        progress = analyzed to analyzed + waiting
        if (!booth.busy && seeToWishes(upcoming)) return
        val next = upcoming.firstOrNull()
        if (next == null) {
            choice = null
            publish(emptyList())
            return
        }
        // A song that somebody moved to the front stays there; the one before it being removed is no such wish.
        if (knownNext != null && next.key != knownNext && upcoming.any { it.key == knownNext }) pinned = next.key
        knownNext = next.key
        if (booth.busy) return

        val style = SmartDj.nextStyle.value
        val options = SmartDj.planOptions()
        val plan = SmartDj.state.value.set
        val replaying = SmartDj.state.value.replay != null
        val kept = if (style == null) keptMix(current, next) else null
        if (kept != null && kept.mixOutMs - positionMs >= MISSED_MS) {
            choice = Choice(current, next, kept, maps = null)
            forecast(upcoming)
            return
        }
        val stage = stage(positionMs + LEAD_MS)
        val held = choice?.takeIf { it.next.key == next.key && fitsAudio(it) }
        val terms = Triple(style, options, plan)
        val fresh = ratedFor == terms && ratedFrom === stage?.map
        // Shortly before its mix a song is being prepared, so the choice is final unless its moment has passed.
        if (held != null && fresh && held.plan.mixOutMs - positionMs in MISSED_MS..FINAL_MS) {
            forecast(upcoming)
            return
        }
        if (!fresh) {
            ratings.clear()
            hopeless.clear()
        }
        ratedFor = terms
        ratedFrom = stage?.map
        if (stage == null) {
            choice = null
            forecast(upcoming)
            return
        }

        val set = set()
        // A song does not follow itself, unless that is what somebody wants.
        val candidates =
            if (pinned == next.key || replaying) listOf(next) else upcoming.filter { it.song.id != current.song.id }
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
                        candidate to
                            SmartDjPerformance.rate(stage, candidate, set, options, style, luck(sessionSeed, current, candidate.item))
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
                .maxByOrNull { it.score + urgency(it.candidate.item) + if (it.candidate.item.key == next.key) HOLD else 0.0 }
        if (best == null) {
            choice = null
            forecast(upcoming)
            return
        }
        val winner = best.candidate.item
        if (winner.key != next.key) {
            // Songs still being analyzed may win yet, and every change makes the player prepare another song.
            val calm = tick - ratedAtTick >= CALM_TICKS || progress.first == progress.second
            val due = best.planned.plan.mixOutMs - positionMs <= FINAL_MS + LEAD_MS
            if (!calm && !due) {
                choice = ratings[next.key]?.let { Choice(current, next, it.planned.plan, stage.map to it.candidate.map) }
                forecast(upcoming)
                return
            }
            if (!booth.playNext(winner)) {
                pinned = next.key
                return
            }
            knownNext = winner.key
        }
        choice = Choice(current, winner, best.planned.plan, stage.map to best.candidate.map)
        forecast(upcoming)
    }

    /** The mix the kept set made between these two songs, as long as both still play the same recordings. */
    private fun keptMix(
        current: SmartDjTrack,
        next: SmartDjTrack,
    ): SmartDjMixPlan? {
        val songs =
            SmartDj.state.value.replay
                ?.songs ?: return null
        val out = songs.getOrNull(replayAt)?.takeIf { it.audioId == booth.audioId(current.song) } ?: return null
        songs.getOrNull(replayAt + 1)?.takeIf { it.song.id == next.song.id && it.audioId == booth.audioId(next.song) } ?: return null
        return out.mix
    }

    /**
     * Brings wished songs into the queue, and forgets those the user has taken out of it again.
     *
     * @return true when another song plays next now
     */
    private fun seeToWishes(upcoming: List<SmartDjTrack>): Boolean {
        val wishes = SmartDj.wishes.value
        wishedAt.keys.retainAll(wishes.mapTo(mutableSetOf()) { it.song.id })
        for (wish in wishes) {
            val id = wish.song.id
            val since = wishedAt.getOrPut(id) { mixes }
            val track = upcoming.firstOrNull { it.song.id == id }
            if (track == null) {
                if (id == playing?.song?.id || !queuedWishes.add(id)) SmartDj.dropWish(id) else booth.add(wish.song)
                continue
            }
            queuedWishes += id
            // A song that cannot be analyzed is mixed by the clock, once it has given the others a chance.
            val unmixable = mapOf(track.song) == null && !canStillMap(track.song)
            if (unmixable && mixes > since && pinned == null && booth.playNext(track)) {
                pinned = track.key
                knownNext = track.key
                return true
            }
        }
        queuedWishes.retainAll(wishedAt.keys)
        return false
    }

    /** What a wish adds to a song's rating. It grows with every mix, so each wish comes true. */
    private fun urgency(track: SmartDjTrack): Double = wishedAt[track.song.id]?.let { WISH + (mixes - it) * WISH_GROWTH } ?: 0.0

    /** Works out what will probably follow the next song, when something it depends on has changed. */
    private suspend fun forecast(upcoming: List<SmartDjTrack>) {
        val first = choice
        if (first == null) {
            forecastFor = null
            publish(emptyList())
            return
        }
        val replay = SmartDj.state.value.replay
        val opening = SmartDjProgramEntry(first.next.song, first.plan.style, first.plan.reasons)
        if (replay != null) {
            publish(
                listOf(opening) +
                    replay.songs.drop(replayAt + 1).zipWithNext().take(FORECAST_SONGS).mapNotNull { (out, into) ->
                        out.mix?.let { SmartDjProgramEntry(into.song, it.style, it.reasons) }
                    },
            )
            return
        }
        val basis =
            listOf(
                first.next.key,
                first.plan.mixOutMs,
                wishedAt.keys.toSet(),
                progress.first,
                ratedFor,
                upcoming.take(FORECAST_POOL).map { it.key },
            )
        if (basis == forecastFor) {
            publish(SmartDj.program.value.entries)
            return
        }
        forecastFor = basis
        val pool =
            upcoming
                .filter { it.key != first.next.key && it.song.id != playing?.song?.id }
                .sortedBy { it.song.id !in wishedAt }
                .mapNotNull { track -> mapOf(track.song)?.let { track to it } }
                .take(FORECAST_POOL)
        val map = mapOf(first.next.song)
        val urgent = pool.associate { (track, _) -> track.key to urgency(track) }
        val start = set().after(first.plan, first.next.artist, (first.plan.mixOutMs - heardFromMs).coerceAtLeast(0L))
        val options = SmartDj.planOptions()
        val seed = sessionSeed
        val guessed =
            if (map == null) {
                emptyList()
            } else {
                withContext(Dispatchers.Default) { rollOut(first.next, map, first.plan.landingMs, pool, start, options, urgent, seed) }
            }
        if (choice === first) publish(listOf(opening) + guessed) else forecastFor = null
    }

    private fun rollOut(
        from: SmartDjTrack,
        fromMap: SmartDjSongMap,
        fromMs: Long,
        pool: List<Pair<SmartDjTrack, SmartDjSongMap>>,
        start: SmartDjSet,
        options: SmartDjPlanOptions,
        urgent: Map<Any, Double>,
        seed: Int,
    ): List<SmartDjProgramEntry> {
        var track = from
        var stage = SmartDjStage(fromMap, fromMs = fromMs, heardFromMs = fromMs)
        var set = start
        val left = pool.toMutableList()
        return buildList {
            repeat(FORECAST_SONGS) {
                val best =
                    left
                        .mapIndexedNotNull { place, (candidate, map) ->
                            val luck = luck(seed, track, candidate)
                            SmartDjPerformance.rate(
                                stage,
                                SmartDjCandidate(candidate, map, candidate.artist, place),
                                set,
                                options,
                                luck = luck,
                            )
                        }.maxByOrNull { it.score + (urgent[it.candidate.item.key] ?: 0.0) } ?: return@buildList
                val plan = best.planned.plan
                track = best.candidate.item
                add(SmartDjProgramEntry(track.song, plan.style, plan.reasons))
                set = set.after(plan, track.artist, plan.mixOutMs - stage.heardFromMs)
                stage = SmartDjStage(best.candidate.map, fromMs = plan.landingMs, heardFromMs = plan.landingMs)
                left.removeAll { it.first.key == track.key }
            }
        }
    }

    private fun publish(entries: List<SmartDjProgramEntry>) {
        SmartDj.publishProgram(SmartDjProgram(entries, playedMs, lastSong))
    }

    /** The same pair of songs always meets the same luck, so a plan does not change while it is watched. */
    private fun luck(
        seed: Int,
        from: SmartDjTrack,
        to: SmartDjTrack,
    ): Int = (seed * 31 + from.song.id.hashCode()) * 31 + to.song.id.hashCode()

    private fun set(): SmartDjSet =
        SmartDjSet(
            mixes = mixes,
            styles = SmartDj.recentStyles,
            artists = artists.toList(),
            landings = landings.toList(),
            reasons = reasons.toList(),
            plan = SmartDj.state.value.set,
            playedMs = playedMs,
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

        /** The last song starts when no more than this is left of the set, since it plays to its end. */
        const val LAST_SONG_MS = 120_000L
        const val WISHES_STRETCH_MS = 600_000L

        /** By then the last mix has faded and its song plays at its own tempo again. */
        const val SETTLED_MS = 65_000L
        const val WISH = 0.9
        const val WISH_GROWTH = 0.4
        const val FORECAST_SONGS = 3
        const val FORECAST_POOL = 14
    }
}
