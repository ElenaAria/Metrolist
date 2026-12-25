package com.metrolist.desktop.state.playback

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.MusicPlayer
import com.metrolist.shared.playback.MusicQueue
import com.metrolist.shared.playback.SMART_DJ_MAX_SONG_MS
import com.metrolist.shared.playback.SmartDjMapFiles
import com.metrolist.shared.playback.ffmpeg.SmartDjDeck
import com.metrolist.shared.playback.ffmpeg.SmartDjDeckCue
import com.metrolist.shared.playback.ffmpeg.SmartDjFileMapper
import com.metrolist.shared.playback.normalizationGainDb
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjBooth
import com.metrolist.shared.smartdj.SmartDjCommand
import com.metrolist.shared.smartdj.SmartDjConductor
import com.metrolist.shared.smartdj.SmartDjDeckRole
import com.metrolist.shared.smartdj.SmartDjLive
import com.metrolist.shared.smartdj.SmartDjMixPlan
import com.metrolist.shared.smartdj.SmartDjPlanCache
import com.metrolist.shared.smartdj.SmartDjPlanner
import com.metrolist.shared.smartdj.SmartDjSongMap
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.smartdj.SmartDjTrack
import com.metrolist.shared.smartdj.SmartDjTransition
import com.metrolist.shared.smartdj.SmartDjTransitionStyle
import com.metrolist.shared.smartdj.smartDjDeckLive
import com.metrolist.shared.smartdj.smartDjFlowOrder
import com.metrolist.shared.smartdj.toTransition
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Runs Smart DJ sessions on the desktop. It has songs analyzed ahead of time, prepares the next one shortly before its
 * mix and lines it up with the playing one. Each song plays on its own output, whose deck fades, filters and stretches
 * it by the position of its own song; once both songs are lined up, everything else meets by itself.
 */
internal class DesktopSmartDj(
    private val scope: CoroutineScope,
    private val player: MusicPlayer,
    private val queue: MusicQueue,
    private val transitions: () -> DesktopQueueTransitions,
    private val fetch: suspend (SongItem) -> PlaybackResource?,
    private val readSong: suspend (PlaybackResource, Boolean, suspend (File) -> SmartDjSongMap?) -> SmartDjSongMap?,
    private val reorder: (List<Int>) -> Boolean,
    private val insert: (SongItem, Int) -> Unit,
    private val allowed: () -> Boolean,
    private val mapDirectory: File,
) {
    /** One transition as it is run; times are positions in the two songs. */
    private class Mix(
        val transition: SmartDjTransition,
        val plan: SmartDjMixPlan?,
        val mixOutMs: Double,
        val cueInMs: Double,
        val leadMs: Long,
    )

    private val booth =
        object : SmartDjBooth {
            override fun lineUp(limit: Int): List<SmartDjTrack> {
                val state = queue.state.value
                val current = state.currentIndex
                if (current !in state.entries.indices) return emptyList()
                return state.entries
                    .subList(current, minOf(state.entries.size, current + limit + 1))
                    .map { SmartDjTrack(it.key, it.song) }
            }

            override val positionMs: Long get() = player.currentPlaybackPositionMs()

            override val tempo: Double get() = player.smartDjDeck?.tempo ?: 1.0

            override val lookAhead: Int
                get() =
                    when (SmartDj.state.value.source) {
                        SmartDjSource.PERFORMANCE -> PERFORMANCE_LOOK_AHEAD
                        SmartDjSource.CHOICES -> CHOICES_LOOK_AHEAD
                        else -> 1
                    }

            override val workers: Int get() = 2

            override val busy: Boolean get() = transitions().isCrossfading || !allowed()

            override fun playNext(track: SmartDjTrack): Boolean {
                val state = queue.state.value
                val from = state.entries.indexOfFirst { it.key == track.key }
                val to = state.currentIndex + 1
                if (from <= to) return from == to
                return reorder(
                    state.entries.indices
                        .toMutableList()
                        .apply { add(to, removeAt(from)) },
                )
            }

            override fun add(song: SongItem) = insert(song, queue.state.value.currentIndex + 2)

            override suspend fun map(track: SmartDjTrack): SmartDjSongMap? = mapSong(track.song)
        }

    private val conductor = SmartDjConductor(booth)
    private val plans = SmartDjPlanCache()
    private val performing: Boolean get() = SmartDj.state.value.source == SmartDjSource.PERFORMANCE

    // What the user asked for on the live panel. A wish for a mix lapses when the next song cannot be had.
    private var mixRequestedAt: Long? = null
    private val mixRequested: Boolean get() = mixRequestedAt?.let { nowMs() - it < REQUEST_VALID_MS } == true
    private var fader: Float? = null

    private var running: Mix? = null
    private var progress = 0f
    private var lastMix: Triple<Long, Long, SmartDjTransition>? = null

    fun start() {
        SmartDj.Maps.store = SmartDjMapFiles(mapDirectory)
        scope.launch {
            SmartDj.state.map { it.active to it.source }.distinctUntilChanged().collectLatest { (active, source) ->
                mixRequestedAt = null
                fader = null
                plans.clear()
                if (!active) {
                    // A song prepared for a mix goes back to the ordinary transitions; a running mix still ends well.
                    if (!transitions().isCrossfading) transitions().cancel()
                    if (SmartDj.live.value != SmartDjLive()) SmartDj.publishLive(SmartDjLive())
                    return@collectLatest
                }
                transitions().cancel()
                coroutineScope {
                    launch { if (source == SmartDjSource.PERFORMANCE) conductor.run() else conductor.listen() }
                    launch { SmartDj.commands.collect(::handle) }
                    launch {
                        while (true) {
                            prepareNext()
                            publish()
                            delay(LIVE_INTERVAL_MS)
                        }
                    }
                }
            }
        }
        scope.launch {
            // Songs heard outside a session are analyzed too when the user allows it, so smart lists grow from everyday listening.
            combine(player.currentSong, player.currentPlaybackResource, SmartDj.state) { song, resource, state ->
                song?.takeIf { !state.active && resource?.videoId == it.id }
            }.distinctUntilChanged().collectLatest { song ->
                if (song == null || !Settings.shared.smartDjAnalyzeEverySong || SmartDj.Profiles.get(song.id) != null) return@collectLatest
                delay(EVERYDAY_ANALYSIS_AFTER_MS)
                val _ = mapSong(song, mayLoad = false)
            }
        }
        scope.launch {
            // A skip soon after a mix counts against that mix's style.
            player.playbackStateChanges.map { player.currentPlaybackInstanceId }.distinctUntilChanged().collect { instance ->
                val (mixedInstance, mixedAt, transition) = lastMix ?: return@collect
                if (instance == mixedInstance) return@collect
                lastMix = null
                val genre = transition.genre ?: return@collect
                if (SmartDj.isActive && nowMs() - mixedAt < QUICK_SKIP_MS) {
                    SmartDj.Learning.update { it.reward(genre, transition.style, -LEARN_STEP) }
                }
            }
        }
    }

    private fun handle(command: SmartDjCommand) {
        when (command) {
            SmartDjCommand.MixNow -> {
                if (!transitions().isCrossfading) mixRequestedAt = nowMs()
            }

            is SmartDjCommand.Crossfader -> {
                fader = command.position
            }

            SmartDjCommand.ReleaseCrossfader -> {
                fader = null
            }
        }
    }

    private fun canMap(song: SongItem): Boolean =
        !song.isPodcast && !song.isLive && !song.isUnavailable && (song.duration ?: 0) * 1_000L <= SMART_DJ_MAX_SONG_MS

    private suspend fun mapSong(
        song: SongItem,
        mayLoad: Boolean = true,
    ): SmartDjSongMap? {
        if (!canMap(song)) return null
        SmartDj.Maps.recall(song.id)?.let { return it }
        return try {
            val playing = player.currentPlaybackResource.value?.takeIf { it.videoId == song.id }
            val resource = playing ?: withContext(Dispatchers.IO) { fetch(song) } ?: return null
            readSong(resource, mayLoad, SmartDjFileMapper::map)?.also { SmartDj.Maps.put(song.id, it) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            PlaybackEventLog.warn(PlaybackEventKind.PLAYER, "Smart DJ could not analyze a song.", videoId = song.id, error = error)
            null
        }
    }

    private fun plan(next: SongItem): SmartDjMixPlan? =
        if (performing) {
            conductor.plan(next)
        } else {
            plans.plan(player.currentPlaybackInstanceId, player.currentSong.value?.id, next.id, outgoingGainDb = 0f, incomingGainDb = 0f)
        }

    /** Real milliseconds until the playing song reaches [songMs]. */
    private fun untilMs(songMs: Double): Double = (songMs - player.currentPlaybackPositionMs()) / outgoingRate()

    private fun outgoingRate(): Double = player.playbackSpeed.value * (player.smartDjDeck?.tempo ?: 1.0)

    private fun prepareNext() {
        if (transitions().isCrossfading || !allowed() || !player.isPlaying.value) return
        val current = player.currentSong.value ?: return
        val next = queue.peekNext()?.takeIf { canMap(it) && !current.isPodcast && !current.isLive } ?: return
        val durationMs = player.duration.value
        if (durationMs <= 0L) return
        val asked = mixRequested || (fader ?: 0f) > FADER_START
        val due = plan(next)?.let { untilMs(it.mixOutMs.toDouble()) <= PREPARE_MS } == true
        if (asked || due || untilMs(durationMs.toDouble()) <= PREPARE_AT_END_MS) {
            transitions().nearEnd(next, gapless = false) { song, resource, token ->
                awaitMoment(song, token)?.let { run(it, song, resource, token) }
            }
        }
    }

    /** Waits for the moment the mix into [next] has to begin; its lead-in is part of it. */
    private suspend fun awaitMoment(
        next: SongItem,
        token: MusicPlayer.PlaybackPreloadToken,
    ): Mix? {
        while (transitions().canMix(token)) {
            if (player.isPlaying.value) moment(next)?.let { return it }
            delay(LIVE_INTERVAL_MS)
        }
        return null
    }

    private fun moment(next: SongItem): Mix? {
        val positionMs = player.currentPlaybackPositionMs()
        val rate = outgoingRate()
        val reachableMs = positionMs + (LEAD_MS + START_MS) * rate
        val outgoing = SmartDj.Maps.get(player.currentSong.value?.id)
        val plan = plan(next)
        if ((fader ?: 0f) > FADER_START) {
            val cueInMs = plan?.cueInMs ?: SmartDj.Maps.get(next.id)?.firstAudioMs ?: 0L
            val transition =
                SmartDjPlanner.manual(
                    SmartDj.mixMode,
                    SmartDjTransitionStyle.BLEND,
                    remainingMs = player.duration.value - positionMs,
                    outgoing = player.smartDjDeck?.profile,
                    immediate = true,
                ) ?: return null
            val soonMs = positionMs + (QUICK_LEAD_MS + START_MS) * rate
            // Both cues lie on beats, so a start on any beat keeps the songs together.
            val startMs = outgoing?.snap(soonMs.toLong(), 1, SmartDjSongMap.SnapMode.CEIL)?.toDouble() ?: soonMs
            return Mix(transition.copy(plannedTempo = plan?.tempo, cueInMs = cueInMs), plan, startMs, cueInMs.toDouble(), QUICK_LEAD_MS)
        }
        if (mixRequested) {
            mixRequestedAt = null
            if (performing) {
                conductor.planNow(next, reachableMs.toLong())?.let { return it.toMix(it.mixOutMs.toDouble(), manual = true) }
            } else if (plan != null) {
                val earlierMs = plan.mixOutMs - positionMs
                if (earlierMs > LEARN_EARLY_MS) SmartDj.Learning.update { it.earlierMix(earlierMs) }
                val barMs = outgoing?.snap(reachableMs.toLong(), 4, SmartDjSongMap.SnapMode.CEIL)?.toDouble() ?: reachableMs
                return plan.toMix(barMs, manual = true, onTime = false)
            }
            val style = SmartDj.nextStyle.value ?: SmartDjTransitionStyle.ECHO_OUT
            return SmartDjPlanner
                .manual(SmartDj.mixMode, style, player.duration.value - positionMs, player.smartDjDeck?.profile)
                ?.let { unmapped(it, next, reachableMs) }
        }
        if (plan != null) {
            val loadMs = if (plan.cueInMs > LEAD_MS) LOAD_MS else 0L
            if (reachableMs + loadMs * rate < plan.mixOutMs) return null
            if (reachableMs - plan.mixOutMs <= LATE_MS * rate) return plan.toMix(plan.mixOutMs.toDouble())
            // A seek or a late analysis passed the planned moment. A performance plans again; others mix as late as the song allows.
            if (performing) return null
            val latestMs = outgoing?.snap(plan.latestOutMs, 1, SmartDjSongMap.SnapMode.FLOOR) ?: plan.latestOutMs
            if (reachableMs < latestMs) return null
            return plan.toMix(maxOf(latestMs.toDouble(), reachableMs), onTime = false)
        }
        val transition =
            SmartDjPlanner.startNow(
                mode = SmartDj.mixMode,
                remainingMs = (untilMs(player.duration.value.toDouble()) - START_MS).toLong(),
                durationMs = player.duration.value,
                outgoing = player.smartDjDeck?.profile,
                style = SmartDj.nextStyle.value ?: SmartDjTransitionStyle.BLEND,
            ) ?: return null
        return unmapped(transition, next, reachableMs)
    }

    private fun SmartDjMixPlan.toMix(
        startMs: Double,
        manual: Boolean = false,
        onTime: Boolean = true,
    ): Mix = Mix(toTransition(LEAD_MS, manual, onTime), this, startMs, cueInMs.toDouble(), LEAD_MS)

    /** A transition for songs without maps, which starts right away and matches nothing. */
    private fun unmapped(
        transition: SmartDjTransition,
        next: SongItem,
        startMs: Double,
    ): Mix = Mix(transition, null, startMs, (SmartDj.Maps.get(next.id)?.firstAudioMs ?: 0L).toDouble(), LEAD_MS)

    private suspend fun run(
        planned: Mix,
        song: SongItem,
        resource: PlaybackResource,
        token: MusicPlayer.PlaybackPreloadToken,
    ) {
        val mix = withLoudness(planned, song, resource)
        val transition = mix.transition
        transitions().beginMix()
        running = mix
        progress = 0f
        if (SmartDj.nextStyle.value == transition.style) {
            SmartDj.takeNextStyle()
            transition.genre?.let { genre -> SmartDj.Learning.update { it.reward(genre, transition.style, LEARN_STEP) } }
        }
        SmartDj.recordStyle(transition.style)
        var promoted = false
        try {
            val outgoing = player.smartDjDeck ?: return
            // From here on the deck keeps the tempo it has, which may be left over from the last mix.
            val outgoingTempo = outgoing.tempo
            val incomingTempo = transition.plannedTempo?.times(outgoingTempo) ?: 1.0
            val speed = player.playbackSpeed.value.toDouble()
            val outgoingRate = speed * outgoingTempo
            val incomingRate = speed * incomingTempo
            val fadeMs = minOf(transition.fadeMs.toDouble(), player.duration.value - mix.mixOutMs).coerceAtLeast(MIN_FADE_MS)
            var outgoingCue = SmartDjDeckCue(transition, SmartDjDeckRole.OUTGOING, mix.mixOutMs, fadeMs)
            outgoing.cue = outgoingCue

            val leadFromMs = mix.cueInMs - mix.leadMs * incomingRate
            if (!withContext(Dispatchers.IO) { player.cueNext(token, leadFromMs.toLong().coerceAtLeast(0L)) }) return
            val incoming = player.nextSmartDjDeck ?: return
            var incomingCue = SmartDjDeckCue(transition, SmartDjDeckRole.INCOMING, mix.cueInMs, fadeMs * incomingTempo / outgoingTempo)
            incoming.cue = incomingCue
            incoming.setTempo(incomingTempo)
            // A song that enters with its first notes has silence in front of them.
            if (leadFromMs < 0.0) incoming.shift(leadFromMs)
            // The deck keeps the song silent until its fade, so the output can be open.
            player.setNextVolume(OPEN_VOLUME)
            while (untilMs(mix.mixOutMs) > mix.leadMs + START_MS && !transitions().skipRequested) {
                if (!transitions().canMix(token)) return
                delay(FRAME_MS)
            }
            if (!player.startNextPlayback(token)) return
            val corrections = mutableListOf<Double>()
            val linedUp = lineUp(mix, token, outgoingRate, incomingRate, corrections) { incoming.shift(it) }
            PlaybackEventLog.info(
                PlaybackEventKind.PLAYER,
                if (linedUp) "Smart DJ mixes into the next song." else "Smart DJ gave up a mix because the next song did not play in time.",
                videoId = song.id,
                details =
                    mapOf(
                        "style" to transition.style.name,
                        "tempo" to "%.4f".format(Locale.ROOT, incomingTempo),
                        "fadeMs" to fadeMs.toLong().toString(),
                        "correctionsMs" to corrections.joinToString { "%.1f".format(Locale.ROOT, it) },
                    ),
            )
            if (!linedUp) return

            SmartDj.reportTransition(
                active = true,
                bpm =
                    SmartDj.Maps
                        .get(player.currentSong.value?.id)
                        ?.takeIf { it.hasGrid }
                        ?.bpm,
                tempoMatched = transition.plannedTempo != null,
            )
            val landing = landing(transition)
            val fadeStartedAt = nowMs()
            var byHand = false
            var hurried = false
            var paused = false
            while (!transitions().outgoingEnded) {
                if (!transitions().canMix(token)) return
                if (!player.isPlaying.value) {
                    paused = true
                } else if (paused) {
                    paused = false
                    // Two outputs never start again at quite the same moment.
                    val lateMs = lateness(mix, outgoingRate, incomingRate) { transitions().canMix(token) && player.wantsPlayback }
                    if (lateMs != null && abs(lateMs) in NUDGE_MS..SmartDjDeck.MAX_NUDGE_MS) incoming.nudge(lateMs * incomingRate)
                }
                val (outgoingMs, incomingMs) = player.smartDjPositionsMs() ?: return
                val held = fader
                if (held != null) {
                    byHand = true
                    progress = held
                    outgoing.cue = outgoingCue.held(held)
                    incoming.cue = incomingCue.held(held)
                    if (held >= FADER_END) break
                } else {
                    val hurry = transitions().skipRequested && !hurried
                    if (hurry || outgoing.cue?.held != null) {
                        // The fade goes on from where it is, after the audio that is already on its way to the output.
                        hurried = hurried || hurry
                        val spanMs = if (hurry) SKIP_FADE_MS / (1f - progress).coerceAtLeast(0.05f) * outgoingRate else fadeMs
                        val aheadMs = player.queuedOutputMs() + FRAME_MS
                        outgoingCue = outgoingCue.from(progress, outgoingMs + aheadMs * outgoingRate, spanMs)
                        incomingCue =
                            incomingCue.from(progress, incomingMs + aheadMs * incomingRate, spanMs * incomingTempo / outgoingTempo)
                        outgoing.cue = outgoingCue
                        incoming.cue = incomingCue
                    }
                    progress = maxOf(if (byHand || hurried) 0f else progress, outgoingCue.progressAt(outgoingMs)).coerceIn(0f, 1f)
                    if (progress >= (if (byHand) FADER_END else landing)) break
                }
                delay(FRAME_MS)
            }
            val leftMs = ((1f - progress) * outgoingCue.spanMs / outgoingRate).toLong()
            promoted = transitions().promoteMix(song, resource, token, leftMs)
            if (!promoted) return
            if (byHand) learnPace(nowMs() - fadeStartedAt, transition.fadeMs)
            lastMix = Triple(player.currentPlaybackInstanceId, nowMs(), transition)
            SmartDj.recordMix(transition.style, transition.genre)
            mix.plan?.let(conductor::mixed)
            if (!performing && Settings.shared.smartDjSmartOrder) {
                val state = queue.state.value
                smartDjFlowOrder(state.entries.map { it.song.id }, state.currentIndex)?.let { val _ = reorder(it) }
            }
        } finally {
            running = null
            progress = 0f
            SmartDj.reportTransition(active = false)
            // Whoever cancelled this mix has cleaned up already.
            if (!promoted && currentCoroutineContext().isActive && transitions().isCrossfading) transitions().abortMix()
        }
    }

    /** Adapts the entry level to the loudness both songs really play at, which is known once the next one is prepared. */
    private fun withLoudness(
        mix: Mix,
        song: SongItem,
        resource: PlaybackResource,
    ): Mix {
        val outgoing = SmartDj.Maps.get(player.currentSong.value?.id) ?: return mix
        val incoming = SmartDj.Maps.get(song.id) ?: return mix
        val gain =
            SmartDjPlanner.incomingGain(
                outgoing,
                incoming,
                SmartDj.planOptions(),
                outgoingGainDb = player.currentPlaybackResource.value.normalizationGainDb(),
                incomingGainDb = resource.normalizationGainDb(),
            )
        return Mix(mix.transition.copy(incomingGain = gain), mix.plan, mix.mixOutMs, mix.cueInMs, mix.leadMs)
    }

    /**
     * Brings the silent incoming song to its cue at the moment the outgoing one starts to fade. When the output begins to
     * play is not known in advance, so the distance is measured while both run and the incoming song jumps by it.
     *
     * @param corrections receives the distance found by each measurement
     * @return false when the incoming song does not play in time
     */
    private suspend fun lineUp(
        mix: Mix,
        token: MusicPlayer.PlaybackPreloadToken,
        outgoingRate: Double,
        incomingRate: Double,
        corrections: MutableList<Double>,
        shift: (Double) -> Unit,
    ): Boolean {
        repeat(MAX_CORRECTIONS) {
            val lateMs =
                lateness(mix, outgoingRate, incomingRate) { untilFadeMs ->
                    // Once the start of the fade is on its way to the output, it is too late for a jump.
                    transitions().canMix(token) && !transitions().skipRequested && untilFadeMs >= player.queuedOutputMs() + FRAME_MS
                } ?: return transitions().canMix(token) && (corrections.isNotEmpty() || transitions().skipRequested)
            corrections += lateMs
            if (abs(lateMs) < CLOSE_MS) return true
            shift(lateMs * incomingRate)
            // The jump is heard once the audio that is queued already has played.
            delay(player.queuedOutputMs() + SETTLE_MS)
        }
        return true
    }

    /**
     * Measures how many real milliseconds the incoming song is behind its place next to the outgoing one.
     *
     * @param goOn gets the time left until the fade before every reading
     * @return null when [goOn] ended the measurement, or when an output is gone
     */
    private suspend fun lateness(
        mix: Mix,
        outgoingRate: Double,
        incomingRate: Double,
        goOn: (untilFadeMs: Double) -> Boolean,
    ): Double? {
        val cueAt = mutableListOf<Double>()
        val fadeAt = mutableListOf<Double>()
        var previousMs = Double.NaN
        while (cueAt.size < LATENESS_SAMPLES) {
            val nowMs = System.nanoTime() / 1_000_000.0
            val (outgoingMs, incomingMs) = player.smartDjPositionsMs() ?: return null
            val untilFadeMs = (mix.mixOutMs - outgoingMs) / outgoingRate
            if (!goOn(untilFadeMs)) return null
            // An output that has not started yet reports the same position over and over.
            val moving = cueAt.isNotEmpty() || (!previousMs.isNaN() && incomingMs != previousMs)
            previousMs = incomingMs
            if (player.isNextPlaying && moving) {
                fadeAt += nowMs + untilFadeMs
                cueAt += nowMs + (mix.cueInMs - incomingMs) / incomingRate
            }
            // Positions advance in steps of up to 10 ms, so the samples must not keep pace with them.
            delay(Random.nextLong(SAMPLE_MIN_MS, SAMPLE_MAX_MS))
        }

        // Between two steps a position is only ever behind, which makes the earliest estimates the right ones.
        fun List<Double>.early(): Double = sorted()[size / 10]
        return cueAt.early() - fadeAt.early()
    }

    /** How far into the fade the incoming song takes over, which is when it becomes the current song. */
    private fun landing(transition: SmartDjTransition): Float =
        transition.swap?.at ?: when (transition.style) {
            SmartDjTransitionStyle.VINYL_STOP, SmartDjTransitionStyle.REWIND -> 0.58f
            else -> 0.5f
        }

    private fun SmartDjDeckCue.held(position: Float): SmartDjDeckCue = SmartDjDeckCue(transition, role, startMs, spanMs, position)

    /** The same fade with [progress] at [songMs] and a new length. */
    private fun SmartDjDeckCue.from(
        progress: Float,
        songMs: Double,
        spanMs: Double,
    ): SmartDjDeckCue = SmartDjDeckCue(transition, role, songMs - progress * spanMs, spanMs)

    /** Moving the crossfader by hand tells whether the user likes faster or slower fades. */
    private fun learnPace(
        tookMs: Long,
        plannedMs: Long,
    ) {
        when {
            tookMs < plannedMs * 0.6 -> SmartDj.Learning.update { it.scaleFades(0.95f) }
            tookMs > plannedMs * 1.4 -> SmartDj.Learning.update { it.scaleFades(1.05f) }
        }
    }

    private fun publish() {
        val current = player.currentSong.value
        val next = queue.peekNext()
        val mix = running
        val positionMs = player.currentPlaybackPositionMs()
        val plan = if (mix == null) next?.let(::plan) else null
        val nextMixInMs =
            when {
                mix != null -> untilMs(mix.mixOutMs)
                plan != null -> untilMs(plan.mixOutMs.toDouble())
                next == null || player.duration.value <= 0L -> null
                else -> untilMs(player.duration.value.toDouble())
            }
        SmartDj.publishLive(
            SmartDjLive(
                current =
                    current?.let {
                        val deck = player.smartDjDeck
                        smartDjDeckLive(it, deck?.profile, positionMs, player.duration.value, (deck?.tempo ?: 1.0).toFloat())
                    },
                next =
                    next?.let {
                        val deck = if (mix != null) player.nextSmartDjDeck else null
                        smartDjDeckLive(
                            it,
                            deck?.profile,
                            if (mix != null) player.nextPlaybackPositionMs else 0L,
                            if (mix != null) player.nextPlaybackDurationMs else (it.duration ?: 0) * 1_000L,
                            (deck?.tempo ?: 1.0).toFloat(),
                        )
                    },
                crossfader = if (mix != null) progress else 0f,
                style = mix?.transition?.style ?: SmartDj.nextStyle.value,
                nextMixInMs = nextMixInMs?.toLong()?.coerceAtLeast(0L),
                canMixNow = mix == null && !mixRequested && next != null && canMap(next) && allowed() && player.isPlaying.value,
                manualCrossfader = fader != null,
                plan = plan,
                analyzing = listOfNotNull(current, next).any { conductor.isAnalyzing(it.id) },
                lineUp = conductor.progress.takeIf { performing },
                blocked = !allowed(),
            ),
        )
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private companion object {
        const val PERFORMANCE_LOOK_AHEAD = 12

        // Skipped songs are not worth the work.
        const val EVERYDAY_ANALYSIS_AFTER_MS = 20_000L
        const val CHOICES_LOOK_AHEAD = 3
        const val LIVE_INTERVAL_MS = 50L
        const val FRAME_MS = 16L

        // A performance settles its next song about a second before that.
        const val PREPARE_MS = 14_000.0
        const val PREPARE_AT_END_MS = 45_000.0

        // The incoming song runs silently for this long before its fade, while it is lined up.
        const val LEAD_MS = 2_800L
        const val QUICK_LEAD_MS = 900L
        const val START_MS = 500L

        // A song that enters in its middle is loaded from there first, which takes a while on a slow connection.
        const val LOAD_MS = 3_000L
        const val LATE_MS = 500L
        const val MIN_FADE_MS = 300.0
        const val SKIP_FADE_MS = 400f

        const val MAX_CORRECTIONS = 3
        const val LATENESS_SAMPLES = 40
        const val SAMPLE_MIN_MS = 2L
        const val SAMPLE_MAX_MS = 11L
        const val CLOSE_MS = 1.5

        // Smaller distances are heard less than a jump of the song would be.
        const val NUDGE_MS = 6.0
        const val SETTLE_MS = 80L

        const val FADER_START = 0.03f
        const val FADER_END = 0.99f
        const val OPEN_VOLUME = 100f
        const val LEARN_STEP = 0.15f
        const val LEARN_EARLY_MS = 5_000L
        const val QUICK_SKIP_MS = 15_000L
        const val REQUEST_VALID_MS = 20_000L
    }
}
