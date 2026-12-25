/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Smart DJ session state shared by the player and the Smart DJ screen.
 */

package com.metrolist.shared.smartdj

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

data class SmartDjState(
    val active: Boolean = false,
    val source: SmartDjSource = SmartDjSource.RECOMMENDATIONS,
    val seed: SongItem? = null,
    val transitionActive: Boolean = false,
    val lastTempoBpm: Double? = null,
    val lastTempoMatched: Boolean = false,
    /** What the user asked of a performance. */
    val set: SmartDjSetPlan = SmartDjSetPlan(),
    /** The kept set a performance plays again. */
    val replay: SmartDjSavedSet? = null,
)

/** What the live DJ panel shows for one deck. */
data class SmartDjDeckLive(
    val title: String,
    val artists: String,
    val bpm: Double?,
    /** 0 on a beat, rising to 1 just before the next one; null without a beat grid. */
    val beatPhase: Float?,
    val positionMs: Long,
    val durationMs: Long,
    /** Loudness of the last seconds against the song's average, 0..1. */
    val energy: Float,
    val tempoFactor: Float = 1f,
)

/** Live state of the decks and the crossfader, published while a session runs. */
data class SmartDjLive(
    val current: SmartDjDeckLive? = null,
    val next: SmartDjDeckLive? = null,
    val crossfader: Float = 0f,
    val style: SmartDjTransitionStyle? = null,
    val nextMixInMs: Long? = null,
    val canMixNow: Boolean = false,
    val manualCrossfader: Boolean = false,
    /** The transition planned from both song maps, once both songs are analyzed. */
    val plan: SmartDjMixPlan? = null,
    /** True while either song is still being analyzed as a whole. */
    val analyzing: Boolean = false,
    /** In a performance, how many of the coming songs are analyzed and how many take part. */
    val lineUp: Pair<Int, Int>? = null,
    /** True while something other than the songs keeps this device from mixing. */
    val blocked: Boolean = false,
)

sealed interface SmartDjCommand {
    data object MixNow : SmartDjCommand

    /** Moves the crossfader to [position] in 0..1; outside a transition this starts one. */
    data class Crossfader(
        val position: Float,
    ) : SmartDjCommand

    /** Hands the crossfader back to Smart DJ, which finishes the transition at its own pace. */
    data object ReleaseCrossfader : SmartDjCommand
}

/** The last finished transition, which the user can rate on the live panel. */
data class SmartDjLastMix(
    val id: Long,
    val style: SmartDjTransitionStyle,
    val genre: SmartDjGenre?,
    /** True when the user liked it, false when not, null before rating. */
    val liked: Boolean? = null,
)

object SmartDj {
    // A rating says more than a quick skip, so it moves a style's weight twice as far.
    private const val RATING_STEP = 0.3f
    private const val DEFAULT_BEAT_MS = 500.0

    private val mutableLastMix = MutableStateFlow<SmartDjLastMix?>(null)
    val lastMix: StateFlow<SmartDjLastMix?> = mutableLastMix.asStateFlow()
    private var mixCount = 0L

    fun recordMix(
        style: SmartDjTransitionStyle,
        genre: SmartDjGenre?,
    ) {
        mutableLastMix.value = SmartDjLastMix(++mixCount, style, genre)
    }

    /** Likes or dislikes the last transition; a changed rating first undoes the earlier one. */
    fun rateLastMix(liked: Boolean) {
        val mix = mutableLastMix.value ?: return
        if (mix.liked == liked) return
        mix.genre?.let { genre ->
            val step = if (mix.liked == null) RATING_STEP else RATING_STEP * 2
            Learning.update { it.reward(genre, mix.style, if (liked) step else -step) }
        }
        mutableLastMix.value = mix.copy(liked = liked)
    }

    private val mutableLive = MutableStateFlow(SmartDjLive())
    val live: StateFlow<SmartDjLive> = mutableLive.asStateFlow()

    private val mutableCommands = MutableSharedFlow<SmartDjCommand>(extraBufferCapacity = 32)
    val commands: SharedFlow<SmartDjCommand> = mutableCommands.asSharedFlow()

    private val mutableNextStyle = MutableStateFlow<SmartDjTransitionStyle?>(null)

    /** The style the user picked for the next transition, or null to let Smart DJ choose. */
    val nextStyle: StateFlow<SmartDjTransitionStyle?> = mutableNextStyle.asStateFlow()

    /** Performance filter, -1 (low-pass) .. 1 (high-pass); read by the decks on the audio thread. */
    @Volatile
    var userFilter: Float = 0f
        set(value) {
            field = value.coerceIn(-1f, 1f)
        }

    /** Performance echo, held by the user; read by the decks on the audio thread. */
    @Volatile
    var userEcho: Boolean = false

    /** Performance effect held by the user; read by the decks on the audio thread. */
    @Volatile
    var userEffect: SmartDjUserEffect? = null

    /** Length of a beat of the playing song, which times the held effects. */
    @Volatile
    var userBeatMs: Double = DEFAULT_BEAT_MS
        private set

    private val mutableWishes = MutableStateFlow<List<SmartDjWish>>(emptyList())

    /** Songs the running performance has to play, oldest first. */
    val wishes: StateFlow<List<SmartDjWish>> = mutableWishes.asStateFlow()

    /** Asks the running performance to play [wish]; false when the song is already asked for or no performance runs. */
    fun wish(wish: SmartDjWish): Boolean {
        val running = state.value
        if (!running.active || running.source != SmartDjSource.PERFORMANCE) return false
        var added = false
        mutableWishes.update { wishes ->
            added = wishes.none { it.song.id == wish.song.id }
            if (added) wishes + wish else wishes
        }
        return added
    }

    fun dropWish(songId: String) {
        mutableWishes.update { wishes -> wishes.filterNot { it.song.id == songId } }
    }

    private val mutableProgram = MutableStateFlow(SmartDjProgram())
    val program: StateFlow<SmartDjProgram> = mutableProgram.asStateFlow()

    internal fun publishProgram(program: SmartDjProgram) {
        mutableProgram.value = program
    }

    private val mutableSetLog = MutableStateFlow<List<SmartDjSetSong>>(emptyList())

    /** What the running performance played, or the last one until the next starts. */
    val setLog: StateFlow<List<SmartDjSetSong>> = mutableSetLog.asStateFlow()

    internal fun publishSetLog(songs: List<SmartDjSetSong>) {
        mutableSetLog.value = songs
    }

    /** Changes the mood or length of the running performance. */
    fun changeSet(plan: SmartDjSetPlan) {
        mutableState.update { if (it.active) it.copy(set = plan) else it }
    }

    private val recentStyleLog = ArrayDeque<SmartDjTransitionStyle>()

    val recentStyles: List<SmartDjTransitionStyle> get() = recentStyleLog.toList()

    fun chooseNextStyle(style: SmartDjTransitionStyle?) {
        mutableNextStyle.value = style
    }

    /** Consumes the user's pick for the transition that is starting. */
    fun takeNextStyle(): SmartDjTransitionStyle? = mutableNextStyle.value.also { mutableNextStyle.value = null }

    fun recordStyle(style: SmartDjTransitionStyle) {
        recentStyleLog.addLast(style)
        while (recentStyleLog.size > 6) recentStyleLog.removeFirst()
    }

    fun mixNow() {
        mutableCommands.tryEmit(SmartDjCommand.MixNow)
    }

    fun moveCrossfader(position: Float) {
        mutableCommands.tryEmit(SmartDjCommand.Crossfader(position.coerceIn(0f, 1f)))
    }

    fun releaseCrossfader() {
        mutableCommands.tryEmit(SmartDjCommand.ReleaseCrossfader)
    }

    fun publishLive(live: SmartDjLive) {
        userBeatMs =
            live.current
                ?.bpm
                ?.takeIf { it > 0.0 }
                ?.let { 60_000.0 / it } ?: DEFAULT_BEAT_MS
        mutableLive.value = live
    }

    private val mutableState = MutableStateFlow(SmartDjState())
    val state: StateFlow<SmartDjState> = mutableState.asStateFlow()

    // Mirrors `state.active` as snapshot state, so `snapshotFlow` readers of playback settings react to it.
    private var activeSnapshot by mutableStateOf(false)

    val isActive: Boolean get() = activeSnapshot

    /** The crossfade preference as playback applies it: a Smart DJ session always mixes on separate players. */
    fun effectiveCrossfadeEnabled(): Boolean = Settings.shared.crossfadeEnabled || activeSnapshot

    /** Same-album gapless playback stays off during a Smart DJ session, which mixes every transition. */
    fun effectiveCrossfadeGapless(): Boolean = Settings.shared.crossfadeGapless && !activeSnapshot

    var mixMode: SmartDjMixMode
        get() = SmartDjMixMode.entries.getOrElse(Settings.shared.smartDjMixMode) { SmartDjMixMode.SMART }
        set(value) {
            Settings.shared.smartDjMixMode = value.ordinal
        }

    fun start(
        source: SmartDjSource,
        seed: SongItem?,
        set: SmartDjSetPlan = SmartDjSetPlan(),
        replay: SmartDjSavedSet? = null,
    ) {
        mutableWishes.value = emptyList()
        mutableState.value = SmartDjState(active = true, source = source, seed = seed, set = set, replay = replay)
        activeSnapshot = true
    }

    fun stop() {
        mutableState.value = SmartDjState()
        activeSnapshot = false
        userFilter = 0f
        userEcho = false
        userEffect = null
        mutableWishes.value = emptyList()
        mutableProgram.value = SmartDjProgram()
        mutableNextStyle.value = null
        recentStyleLog.clear()
        mutableLive.value = SmartDjLive()
        mutableLastMix.value = null
    }

    fun reportTransition(
        active: Boolean,
        bpm: Double? = null,
        tempoMatched: Boolean = false,
    ) {
        mutableState.update {
            if (!it.active) {
                it
            } else {
                it.copy(
                    transitionActive = active,
                    lastTempoBpm = bpm ?: it.lastTempoBpm,
                    lastTempoMatched = if (active) tempoMatched else it.lastTempoMatched,
                )
            }
        }
    }

    /** Whole-song maps of recent songs, keyed by video ID. */
    object Maps {
        private const val MAX_ENTRIES = 160
        private val lock = SynchronizedObject()
        private val maps = linkedMapOf<String, SmartDjSongMap>()

        /** Keeps maps between sessions, so a song is loaded and analyzed only once. */
        @Volatile
        var store: SmartDjMapStore? = null

        /** The map of [videoId] from memory or from an earlier session. */
        suspend fun recall(videoId: String): SmartDjSongMap? =
            get(videoId) ?: store?.let { store ->
                withContext(Dispatchers.IO) { store.load(videoId)?.let(SmartDjMapCodec::decode) }?.also { map ->
                    synchronized(lock) { remember(videoId, map) }
                }
            }

        private fun remember(
            videoId: String,
            map: SmartDjSongMap,
        ) {
            maps.remove(videoId)
            maps[videoId] = map
            while (maps.size > MAX_ENTRIES) maps.remove(maps.keys.first())
        }

        fun get(videoId: String?): SmartDjSongMap? =
            videoId?.let {
                synchronized(lock) { maps[it] }
            }

        suspend fun put(
            videoId: String,
            map: SmartDjSongMap,
        ) {
            synchronized(lock) { remember(videoId, map) }
            withContext(Dispatchers.IO) {
                store?.save(videoId, SmartDjMapCodec.encode(map))
                map.bpm?.takeIf { map.hasGrid }?.let { Tempos.record(videoId, it) }
                Profiles.record(videoId, SmartDjSongProfile.from(map))
            }
        }
    }

    /** Compact profiles of analyzed songs, kept between sessions for queue ordering. */
    object Profiles {
        private const val MAX_ENTRIES = 800
        private val lock = SynchronizedObject()
        private val profiles = linkedMapOf<String, SmartDjSongProfile>()
        private var loaded = false

        fun get(videoId: String): SmartDjSongProfile? =
            synchronized(lock) {
                load()
                profiles[videoId]
            }

        /** Every analyzed song, oldest first. */
        fun all(): Map<String, SmartDjSongProfile> =
            synchronized(lock) {
                load()
                LinkedHashMap(profiles)
            }

        fun record(
            videoId: String,
            profile: SmartDjSongProfile,
        ) {
            if (videoId.isBlank() || videoId.contains('=') || videoId.contains(';')) return
            synchronized(lock) {
                load()
                profiles.remove(videoId)
                profiles[videoId] = profile
                while (profiles.size > MAX_ENTRIES) profiles.remove(profiles.keys.first())
                Settings.shared.smartDjProfileCache = profiles.entries.joinToString(";") { (id, value) -> "$id=${value.encode()}" }
            }
        }

        private fun load() {
            if (loaded) return
            loaded = true
            Settings.shared.smartDjProfileCache.split(';').forEach { entry ->
                val id = entry.substringBefore('=', "")
                val profile = SmartDjSongProfile.decode(entry.substringAfter('=', ""))
                if (id.isNotBlank() && profile != null) profiles[id] = profile
            }
        }
    }

    /** Sets the user kept, newest last. */
    object SavedSets {
        const val MAX_SETS = 30
        private val lock = SynchronizedObject()

        fun all(): List<SmartDjSavedSet> = SmartDjSavedSetCodec.decode(Settings.shared.smartDjSavedSets)

        /** Keeps [songs] under [name]; false when there are already [MAX_SETS]. */
        fun save(
            name: String,
            songs: List<SmartDjSetSong>,
        ): Boolean =
            synchronized(lock) {
                val sets = all()
                if (sets.size >= MAX_SETS || songs.isEmpty()) return@synchronized false
                val id = (sets.maxOfOrNull { it.id } ?: 0L) + 1
                Settings.shared.smartDjSavedSets =
                    SmartDjSavedSetCodec.add(Settings.shared.smartDjSavedSets, SmartDjSavedSet(id, name, songs))
                true
            }

        fun delete(id: Long) {
            synchronized(lock) {
                Settings.shared.smartDjSavedSets = SmartDjSavedSetCodec.remove(Settings.shared.smartDjSavedSets, id)
            }
        }
    }

    /** What Smart DJ learned from the user's corrections; changes only while learning is enabled. */
    object Learning {
        private val lock = SynchronizedObject()
        private var cached: SmartDjLearningState? = null

        val state: SmartDjLearningState
            get() =
                synchronized(lock) {
                    cached ?: SmartDjLearningState.decode(Settings.shared.smartDjLearningState).also { cached = it }
                }

        fun update(change: (SmartDjLearningState) -> SmartDjLearningState) {
            if (!Settings.shared.smartDjLearning) return
            synchronized(lock) {
                val next = change(cached ?: SmartDjLearningState.decode(Settings.shared.smartDjLearningState))
                cached = next
                Settings.shared.smartDjLearningState = next.encode()
            }
        }

        fun reset() {
            synchronized(lock) {
                cached = SmartDjLearningState()
                Settings.shared.smartDjLearningState = ""
            }
        }
    }

    /** The planning options the user's Smart DJ settings select. */
    fun planOptions(): SmartDjPlanOptions =
        SmartDjPlanOptions(
            keyMatching = Settings.shared.smartDjKeyMatching,
            vocalAvoidance = Settings.shared.smartDjVocalAvoidance,
            genreRules = Settings.shared.smartDjGenreRules,
            buildUpLoop = Settings.shared.smartDjBuildUpLoop,
            rewind = Settings.shared.smartDjRewind,
            chorusEntry = Settings.shared.smartDjChorusEntry,
            loudnessMatching = Settings.shared.smartDjLoudnessMatching,
            threeBandEq = Settings.shared.smartDjThreeBandEq,
            learning = if (Settings.shared.smartDjLearning) Learning.state else SmartDjLearningState(),
        )

    /** Tempos learned while songs played, so playlist ordering and choices can use them later. */
    object Tempos {
        private const val MAX_ENTRIES = 600
        private val lock = SynchronizedObject()
        private val tempos = linkedMapOf<String, Double>()
        private var loaded = false

        fun get(songId: String): Double? =
            synchronized(lock) {
                load()
                tempos[songId]
            }

        fun record(
            songId: String,
            bpm: Double,
        ) {
            if (bpm !in SmartDjAnalyzer.MIN_BPM..SmartDjAnalyzer.MAX_BPM || songId.isBlank()) return
            synchronized(lock) {
                load()
                tempos.remove(songId)
                tempos[songId] = bpm
                while (tempos.size > MAX_ENTRIES) tempos.remove(tempos.keys.first())
                Settings.shared.smartDjTempoCache =
                    tempos.entries.joinToString(";") { (id, value) -> "$id=${(value * 10).toLong()}" }
            }
        }

        private fun load() {
            if (loaded) return
            loaded = true
            Settings.shared.smartDjTempoCache
                .split(';')
                .forEach { entry ->
                    val id = entry.substringBefore('=', "")
                    val tenths = entry.substringAfter('=', "").toLongOrNull()
                    if (id.isNotBlank() && tenths != null) tempos[id] = tenths / 10.0
                }
        }
    }
}
