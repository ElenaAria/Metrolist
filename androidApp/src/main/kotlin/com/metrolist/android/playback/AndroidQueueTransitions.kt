package com.metrolist.android.playback

import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.android.listentogether.AndroidListenTogetherManager
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.canSwitchToAudioTrack
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.playback.PLAYBACK_CROSSFADE_SKIP_MS
import com.metrolist.shared.playback.PLAYBACK_FORWARD_PRE_CACHE_COUNT
import com.metrolist.shared.playback.PLAYBACK_PRE_CACHE_DELAY_MS
import com.metrolist.shared.playback.PlaybackCrossfadeController
import com.metrolist.shared.playback.PlaybackCrossfadeSkip
import com.metrolist.shared.playback.SMART_DJ_MAX_SONG_MS
import com.metrolist.shared.playback.SleepTimerController
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.normalizationGainDb
import com.metrolist.shared.playback.playbackCrossfadeDurationMs
import com.metrolist.shared.playback.playbackCrossfadeGains
import com.metrolist.shared.playback.playbackCrossfadeProgress
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjBooth
import com.metrolist.shared.smartdj.SmartDjCommand
import com.metrolist.shared.smartdj.SmartDjConductor
import com.metrolist.shared.smartdj.SmartDjGenre
import com.metrolist.shared.smartdj.SmartDjLive
import com.metrolist.shared.smartdj.SmartDjMixMode
import com.metrolist.shared.smartdj.SmartDjMixPlan
import com.metrolist.shared.smartdj.SmartDjPlanCache
import com.metrolist.shared.smartdj.SmartDjPlanner
import com.metrolist.shared.smartdj.SmartDjSongMap
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.smartdj.SmartDjTrack
import com.metrolist.shared.smartdj.SmartDjTrackProfile
import com.metrolist.shared.smartdj.SmartDjTransition
import com.metrolist.shared.smartdj.SmartDjTransitionStyle
import com.metrolist.shared.smartdj.smartDjDeckLive
import com.metrolist.shared.smartdj.smartDjFlowOrder
import com.metrolist.shared.smartdj.toTransition
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

internal class AndroidQueueTransitions(
    private val player: AndroidPlaybackPlayer,
    private val scope: CoroutineScope,
    private val audioCacheManager: AudioCacheManager,
    private val musicVideoResolver: MusicVideoResolver,
    private val queue: AndroidQueueCoordinator,
    private val fetchPlaybackResource: suspend (SongItem, Boolean, Boolean) -> PlaybackResource?,
    private val onPreloadFailure: suspend (PlaybackResource, SongItem, Boolean, Throwable) -> Unit,
    private val onAdvance: suspend () -> Unit,
    private val episodeResumePosition: suspend (SongItem, Long) -> Long,
) {
    companion object {
        private const val TAG = "MusicService"
        private const val NEXT_RENDER_WAIT_TIMEOUT_MS = 5_000L
        private const val SMART_DJ_MAX_ANALYSIS_LEAD_MS = 4_000.0
        private const val SMART_DJ_TEMPO_STEP = 0.0025
        private const val SMART_DJ_LIVE_MATCH_CONFIDENCE = 0.5f
        private const val SLEEP_ORDER_WINDOW = 50
        private const val SLEEP_TEMPO_WEIGHT = 0.1f
        private const val SLEEP_CHILL_BONUS = 3f
        private const val SMART_DJ_PLANNING_WINDOW_MS = 70_000L
        private const val SMART_DJ_LIVE_INTERVAL_MS = 50L
        private const val SMART_DJ_IDLE_INTERVAL_MS = 500L
        private const val SMART_DJ_CROSSFADER_START = 0.03f
        private const val SMART_DJ_CROSSFADER_END = 0.995f
        private const val SMART_DJ_MAPPED_PREROLL_MS = 2_500L
        private const val SMART_DJ_MANUAL_PREROLL_MS = 1_000L

        // A seeked player needs about this long until it is heard; the muted correction takes care of the rest.
        private const val SMART_DJ_START_ALLOWANCE_MS = 250L

        // A song that enters in its middle is loaded from there first, which takes a while on a slow connection.
        private const val SMART_DJ_LOAD_ALLOWANCE_MS = 4_000L
        private const val SMART_DJ_SETTLE_MS = 250L
        private const val SMART_DJ_LATE_MS = 500L
        private const val SMART_DJ_MIN_FADE_MS = 300L
        private const val SMART_DJ_EOF_FADE_MS = 400L
        private const val SMART_DJ_LOUDNESS_RESTORE_MS = 10_000L
        private const val SMART_DJ_LOUDNESS_STEPS = 40

        // Every song a performance looks at is loaded as a whole, so mobile data gets fewer to choose from.
        private const val SMART_DJ_LOOK_AHEAD = 12
        private const val SMART_DJ_CELLULAR_LOOK_AHEAD = 4
        private const val SMART_DJ_LEARN_STEP = 0.15f
        private const val SMART_DJ_LEARN_EARLY_MS = 5_000L
        private const val SMART_DJ_QUICK_SKIP_MS = 15_000L
        private const val SMART_DJ_PRELOAD_RETRY_MS = 2_000L
        private const val SMART_DJ_PRELOAD_MAX_RETRY_MS = 30_000L
    }

    private data class ForwardPreCacheKey(
        val sessionId: Long,
        val instanceId: Long,
        val upcomingIds: List<String>,
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private data class ForwardPreCacheSettings(
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private var nextTrackPreloadJob: Job? = null
    private var nextTrackPreloadToken: AndroidPlaybackPlayer.PlaybackPreloadToken? = null
    private val nextTrackPreloadResourceState = MutableStateFlow<PlaybackResource?>(null)
    private var nextTrackPreloadResource: PlaybackResource?
        get() = nextTrackPreloadResourceState.value
        set(value) {
            nextTrackPreloadResourceState.value = value
        }
    private var nextTrackPreloadSong: SongItem? = null
    private var nextTrackPreloadSourceSong: SongItem? = null
    private var nextTrackPreloadExpectedInstanceId = 0L
    private var nextTrackPreloadAudioQuality: String? = null
    private var nextTrackPreloadAttempt: NextTrackPreloadAttempt? = null
    private val nextTrackPreloadInvalidation = MutableStateFlow(0L)
    private var crossfadeJob: Job? = null
    var isCrossfading = false
        private set
    private val crossfadeCompletionGuard = CrossfadeCompletionGuard()
    private val crossfadeController = PlaybackCrossfadeController<SongItem>()
    private var crossfadeFramesActive = false
    private var crossfadeSkip: PlaybackCrossfadeSkip? = null
    val crossfadeState: StateFlow<AndroidCrossfadeState?> = crossfadeController.state
    private val queuePreCacheScheduler = QueuePreCacheScheduler(scope)
    private val deferredSabrCacheSongs = linkedMapOf<String, SongItem>()
    private val pendingAutomaticCacheSongs = linkedMapOf<String, SongItem>()
    private val cacheRetryPolicy = CacheRetryPolicy(SystemClock::elapsedRealtime)
    private var cacheQueueSessionId: Long? = null
    private var preCacheJob: Job? = null

    fun observe(sleepTimer: SleepTimerController) {
        player.consumePreloadedNext = { consumePreloadedNext(player.currentPlaybackInstanceId) }
        player.skipDuringCrossfade = ::finishCrossfadeForSkip
        observeSmartDj(sleepTimer)

        scope.launch {
            nextTrackPreloadTriggers(
                playbackPosition = player.currentPosition,
                currentMediaItemIndex = player.currentMediaItemIndex,
                songQueue = player.songQueue,
                repeatMode = queue.repeatMode,
                invalidation = nextTrackPreloadInvalidation,
                currentPlaybackInstanceId = { player.currentPlaybackInstanceId },
                hasMore = { queue.playlistPage?.hasMore == true },
                stopAfterCurrentSong = { sleepTimer.isStopAfterCurrentSong },
                isPreloadedTargetActive = { instanceId, nextVideoId ->
                    val token = nextTrackPreloadToken
                    token != null && token.queueSongId == nextVideoId &&
                        nextTrackPreloadExpectedInstanceId == instanceId &&
                        player.isPreloadedPlaybackActive(token)
                },
            ).collectLatest { trigger ->
                if (trigger.shouldPreload && trigger.nextVideoId != null) {
                    if (!trigger.hasValidPreload) {
                        while (isCrossfading) delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                        if (nextTrackPreloadToken != null) cancelNextTrackPreload(resetAttempt = false)
                        delay(NEXT_TRACK_PRELOAD_SETTLE_DELAY_MS.milliseconds)
                        scheduleNextTrackPreload(trigger)
                    }
                } else if (nextTrackPreloadToken != null || nextTrackPreloadJob?.isActive == true) {
                    cancelNextTrackPreload()
                }
            }
        }

        scope.launch {
            combine(
                player.currentPosition,
                player.duration,
                player.isPlaying,
            ) { position, duration, isPlaying ->
                Triple(position, duration, isPlaying)
            }.collect { (position, duration, isPlaying) ->
                // A Smart DJ session starts its transitions from its own clock; this flow updates only every 5 s in the background.
                if (SmartDj.isActive) return@collect
                val songs = player.songQueue.value
                val next =
                    nextQueuedIndex(
                        songs.size,
                        player.currentMediaItemIndex.value,
                        queue.repeatMode.value,
                        queue.playlistPage?.hasMore == true,
                    )?.let(songs::getOrNull)
                        ?: return@collect
                val current = player.currentSong.value
                val isGapless =
                    SmartDj.effectiveCrossfadeGapless() && songsShareAlbum(current, next)
                val crossfadeDurationMs =
                    playbackCrossfadeDurationMs(
                        enabled = SmartDj.effectiveCrossfadeEnabled(),
                        preserveSameAlbumGapless = SmartDj.effectiveCrossfadeGapless(),
                        sameAlbum = isGapless,
                        configuredDurationMs = (Settings.shared.crossfadeDuration * 1_000f).toLong().coerceAtLeast(1_000L),
                        outgoingDurationMs = duration,
                        incomingDurationMs = next.duration?.times(1_000L) ?: duration,
                    )
                if (
                    shouldStartAndroidCrossfade(
                        playbackPositionMs = position,
                        durationMs = duration,
                        crossfadeDurationMs = crossfadeDurationMs,
                        isPlaying = isPlaying,
                        crossfadeEnabled = SmartDj.effectiveCrossfadeEnabled(),
                        // A new fade waits for the previous outgoing tail so it is not cut off.
                        isCrossfading = isCrossfading || player.fadingOutSongId.value != null,
                        repeatMode = queue.repeatMode.value,
                        isGapless = isGapless,
                        stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                    )
                ) {
                    startAndroidCrossfade()
                }
            }
        }

        scope.launch {
            combine(
                player.currentMediaItemIndex,
                player.songQueue,
                player.currentPlaybackResource,
                player.playbackStateFlow,
                nextTrackPreloadResourceState,
            ) { currentIndex, queue, resource, playbackState, preloaded ->
                val currentSongId = queue.getOrNull(currentIndex)?.id
                listOf(resource?.videoId, currentSongId, playbackState, preloaded?.videoId)
            }.combine(queue.repeatMode) { targets, repeat -> targets to repeat }
                .distinctUntilChanged()
                .collect { scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            var previousFadingOutSongId: String? = null
            player.fadingOutSongId.collect { songId ->
                if (songId == null && previousFadingOutSongId != null) scheduleQueuePreCache(queue.queueSessionId)
                previousFadingOutSongId = songId
            }
        }

        scope.launch {
            combine(player.isPlaying, player.currentSong) { playing, song -> playing to song }
                .distinctUntilChanged()
                .collect { (playing, _) -> if (playing) scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            snapshotFlow {
                Triple(
                    Settings.shared.videoViewerVisible,
                    SmartDj.effectiveCrossfadeEnabled(),
                    SmartDj.effectiveCrossfadeGapless(),
                )
            }.distinctUntilChanged()
                .collect { cancelNextTrackPreload() }
        }

        scope.launch {
            snapshotFlow { Settings.shared.maxSongCacheSize }
                .distinctUntilChanged()
                .collect { cacheSize ->
                    // Captures that fit the new limit stay, so the song that plays still fills and reaches the cache.
                    withContext(Dispatchers.IO) {
                        if (cacheSize == 0) {
                            DirectPlaybackCache.clear()
                        } else {
                            DirectPlaybackCache.retainWithin(playbackCaptureBudgetBytes(cacheSize))
                        }
                    }
                    audioCacheManager.sabrPlaybackCache.clear()
                    if (cacheSize == 0) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                        deferredSabrCacheSongs.clear()
                        pendingAutomaticCacheSongs.clear()
                        cancelSongCache()
                    } else {
                        scheduleQueuePreCache(queue.queueSessionId)
                    }
                }
        }

        // Pre-cache up to two upcoming audio tracks independently of renderer preload, including repeat-all wraps and queue moves.
        scope.launch {
            combine(
                combine(player.currentPosition, player.isPlaying) { pos, playing -> playing && pos >= PLAYBACK_PRE_CACHE_DELAY_MS },
                player.currentMediaItemIndex,
                player.songQueue,
                queue.repeatMode,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { reached, currentIndex, songs, repeatMode, connected ->
                val upcomingIds =
                    if (!reached || !connected) {
                        emptyList()
                    } else {
                        upcomingPreCacheSongs(
                            queue = songs,
                            currentIndex = currentIndex,
                            repeatMode = repeatMode,
                            hasMore = queue.playlistPage?.hasMore == true,
                            maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
                        ).map { it.id }
                    }
                ForwardPreCacheKey(
                    sessionId = queue.queueSessionId,
                    instanceId = player.currentPlaybackInstanceId,
                    upcomingIds = upcomingIds,
                    cacheSize = Settings.shared.maxSongCacheSize,
                    clientMode = Settings.shared.devtoolsPlaybackClient,
                    audioQuality = Settings.shared.audioQuality,
                )
            }.combine(
                snapshotFlow {
                    ForwardPreCacheSettings(
                        cacheSize = Settings.shared.maxSongCacheSize,
                        clientMode = Settings.shared.devtoolsPlaybackClient,
                        audioQuality = Settings.shared.audioQuality,
                    )
                },
            ) { key, settings ->
                key.copy(
                    cacheSize = settings.cacheSize,
                    clientMode = settings.clientMode,
                    audioQuality = settings.audioQuality,
                )
            }.distinctUntilChanged()
                .collect { key ->
                    if (key.upcomingIds.isEmpty()) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                    } else {
                        scheduleForwardPreCache(key.sessionId, key.instanceId, nextTrackPreloadResource, key.audioQuality)
                    }
                }
        }

        // Fetches the rest of the current stream once playback passes 1/3 of the song, so skipped tracks are not cached needlessly.
        scope.launch {
            combine(
                player.currentPlaybackResource,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { resource, connected -> cacheableAudioResource(resource)?.takeIf { connected && it.isDirectFile } }
                .distinctUntilChanged()
                .collectLatest { resource ->
                    if (resource == null) return@collectLatest
                    combine(
                        player.isPlaying,
                        player.currentPosition,
                        player.duration,
                    ) { isPlaying, positionMs, durationMs ->
                        val thresholdMs =
                            if (durationMs > 0L) {
                                durationMs / 3L
                            } else {
                                (Settings.shared.historyDuration * 1_000L).toLong()
                            }
                        isPlaying && positionMs >= thresholdMs
                    }.first { it }
                    withContext(Dispatchers.IO) { DirectPlaybackCache.complete(resource) }
                }
        }
    }

    fun scheduleNextTrackPreload(trigger: NextTrackPreloadTrigger) {
        if (trigger.invalidationGeneration != nextTrackPreloadInvalidation.value) return
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val nextVideoId = trigger.nextVideoId ?: return
        val preloadToken = nextTrackPreloadToken
        if (
            preloadToken?.queueSongId == trigger.nextVideoId &&
            nextTrackPreloadExpectedInstanceId == trigger.currentPlaybackInstanceId &&
            player.isPreloadedPlaybackActive(preloadToken)
        ) {
            return
        }
        val sessionId = queue.queueSessionId
        val currentVideoId = player.currentPlaybackResource.value?.videoId ?: return
        val nextSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == trigger.nextVideoId } ?: return
        if (SoundProof.matches(nextSong)) return
        val sourceSong = SongMetadataState.apply(nextSong)
        val wantNextVideo = wantsVideo(nextSong)
        val attempt = NextTrackPreloadAttempt(trigger.currentPlaybackInstanceId, nextSong.id, wantNextVideo)
        if (nextTrackPreloadAttempt == attempt) return
        cancelNextTrackPreload(resetAttempt = false)
        nextTrackPreloadAttempt = attempt
        val preloadAudioQuality = Settings.shared.audioQuality
        nextTrackPreloadJob =
            scope.launch {
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) return@launch
                val cachedAudio =
                    if (!wantNextVideo && nextSong.canSwitchToAudioTrack) {
                        audioCacheManager.getCachedPlaybackResource(sourceSong)
                    } else {
                        null
                    }
                val selection =
                    resolveAndroidAudioTrackSelection(
                        sourceSong = sourceSong,
                        positionMs = 0L,
                        wantVideo = wantNextVideo,
                        cachedAudio = cachedAudio,
                        allowCounterpartLookup =
                            canSwapToAudioCounterpart(
                                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
                                networkConnected = PlaybackNetworkStateStore.current.connected,
                                remotePlaybackActive = AndroidDeviceConnect.manager.remote.isActive,
                                guestPlaybackLocked = AndroidListenTogetherManager.isGuestPlaybackLocked,
                            ),
                        isCounterpartAllowed = { !BlockedContent.isBlocked(it) && !SoundProof.matches(it) },
                        resolveMusicTrack = musicVideoResolver::resolveMusicTrack,
                    )
                var playbackSong = selection.song
                var playbackPositionMs = selection.positionMs
                var resource = selection.cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
                if (resource == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
                }
                if (resource == null || !isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    return@launch
                }
                if (playbackSong.isPodcast && episodeResumePosition(playbackSong, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) {
                    return@launch
                }
                var token =
                    withContext(Dispatchers.IO) {
                        player.prepareNextTrack(
                            resource = resource,
                            expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                            expectedCurrentVideoId = currentVideoId,
                            startPaused = true,
                            queueSongId = nextSong.id,
                            positionMs = playbackPositionMs,
                            playbackSong = playbackSong,
                            sourceSong = sourceSong,
                            onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo),
                        )
                    }
                if (token == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false) ?: return@launch
                    token =
                        withContext(Dispatchers.IO) {
                            player.prepareNextTrack(
                                resource = resource,
                                expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                                expectedCurrentVideoId = currentVideoId,
                                startPaused = true,
                                queueSongId = nextSong.id,
                                positionMs = playbackPositionMs,
                                playbackSong = playbackSong,
                                sourceSong = sourceSong,
                                onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo),
                            )
                        }
                }
                val preparedToken = token ?: return@launch
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    if (player.isPreloadedPlaybackActive(preparedToken)) player.cancelNext()
                    return@launch
                }
                nextTrackPreloadToken = preparedToken
                nextTrackPreloadResource = resource
                nextTrackPreloadSong = playbackSong
                nextTrackPreloadSourceSong = sourceSong
                nextTrackPreloadExpectedInstanceId = trigger.currentPlaybackInstanceId
                nextTrackPreloadAudioQuality = preloadAudioQuality.takeIf { it == Settings.shared.audioQuality }
            }
    }

    private fun scheduleForwardPreCache(
        sessionId: Long,
        expectedInstanceId: Long,
        preloadedNextResource: PlaybackResource?,
        audioQualitySetting: String = Settings.shared.audioQuality,
    ) {
        preCacheJob?.cancel()
        preCacheJob = null
        if (Settings.shared.maxSongCacheSize == 0 || !PlaybackNetworkStateStore.current.connected) return
        if (Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.AUTOMATIC_ID &&
            Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.SABR_FIRST_ID
        ) {
            return
        }
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val upcoming =
            upcomingPreCacheSongs(
                queue = player.songQueue.value,
                currentIndex = player.currentMediaItemIndex.value,
                repeatMode = queue.repeatMode.value,
                hasMore = queue.playlistPage?.hasMore == true,
                maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
            )
        if (upcoming.isEmpty()) return
        val quality =
            try {
                AudioQuality.valueOf(audioQualitySetting)
            } catch (_: IllegalArgumentException) {
                AudioQuality.AUTO
            }
        val preloadedQueueSongId = nextTrackPreloadToken?.queueSongId
        val preloadedAudioQuality = nextTrackPreloadAudioQuality
        preCacheJob =
            scope.launch(Dispatchers.IO) {
                for ((index, candidate) in upcoming.withIndex()) {
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    if (!PlaybackNetworkStateStore.current.connected || Settings.shared.maxSongCacheSize == 0) return@launch
                    if (BlockedContent.isBlocked(candidate) ||
                        audioCacheManager.isDownloaded(candidate.id, readSpanProbe = true) ||
                        audioCacheManager.isCached(candidate.id, readSpanProbe = true)
                    ) {
                        continue
                    }
                    val resource =
                        if (index == 0 && preloadedNextResource != null &&
                            preloadedAudioQuality == audioQualitySetting &&
                            (preloadedNextResource.videoId == candidate.id || preloadedQueueSongId == candidate.id)
                        ) {
                            preloadedNextResource
                        } else {
                            fetchPlaybackResource(candidate, false, true)
                        } ?: continue
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    audioCacheManager.prefetchPlayback(resource, audioQuality = quality)
                }
            }
    }

    private fun preloadFailureHandler(
        resource: PlaybackResource,
        song: SongItem,
        wantVideo: Boolean,
    ): (Throwable) -> Unit =
        { error ->
            scope.launch(Dispatchers.IO) { onPreloadFailure(resource, song, wantVideo, error) }
        }

    fun cancelNextTrackPreload(resetAttempt: Boolean = true) {
        nextTrackPreloadJob?.cancel()
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        if (resetAttempt) {
            nextTrackPreloadAttempt = null
            nextTrackPreloadInvalidation.value++
        }
        player.cancelNext()
    }

    fun startAndroidCrossfade() {
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val token = nextTrackPreloadToken ?: return
        val resource = nextTrackPreloadResource ?: return
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) return
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return
        }
        isCrossfading = true
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                if (!isPreloadedPlaybackModeCurrent() || !player.startNextPlayback()) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val endPositionMs = player.duration.value
                val renderWaitStartedAt = SystemClock.elapsedRealtime()
                while (
                    isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                    !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                ) {
                    delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token) || !player.isNextPlaybackRendering) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload()
                    isCrossfading = false
                    crossfadeJob = null
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val startPositionMs = player.getRealtimePositionMs()
                var progress = if (crossfadeCompletionGuard.hasConsumedCompletion) 1f else 0f
                // The incoming song becomes current once it is audible; the outgoing player only fades out.
                // Podcast SponsorBlock skips seek the current episode, which would cut the fade short, so a fade from or into
                // an episode keeps the swap at the fade's end.
                if (player.canFadeOutAfterPromotion &&
                    player.currentSong.value?.isPodcast != true &&
                    !nextSong.isPodcast &&
                    expectedInstanceId == player.currentPlaybackInstanceId &&
                    player.swapToPreloadedQueueNext(
                        token,
                        resource,
                        preloadedQueueSongForPromotion(),
                        transitionGain = playbackCrossfadeGains(progress).second,
                        fadeOutEndPositionMs = endPositionMs,
                    )
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                    isCrossfading = false
                    crossfadeJob = null
                    return@launch
                }
                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                crossfadeFramesActive = true
                runCrossfadeFrames(playbackActive) {
                    if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) {
                        cancelAndroidCrossfade()
                        cancelNextTrackPreload()
                        return@launch
                    }
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        crossfadeFramesActive = false
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }
                    progress =
                        maxOf(
                            progress,
                            playbackCrossfadeProgress(
                                startPositionMs,
                                endPositionMs,
                                player.getRealtimePositionMs(),
                                outgoingHasEnded = crossfadeCompletionGuard.hasConsumedCompletion,
                            ),
                        )
                    crossfadeSkip?.let {
                        progress =
                            maxOf(
                                progress,
                                it.progress(player.nextPlaybackPositionMs, playing = true, clockSpeed = player.playbackSpeed.value),
                            )
                    }
                    player.setCrossfadeProgress(progress, endPositionMs - startPositionMs)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }
                crossfadeController.complete()
                crossfadeFramesActive = false
                crossfadeSkip = null
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    private var smartDjTempoReleaseJob: Job? = null

    // Tempo factor of the audible deck: a matched tempo stays on after a mix and returns to 1 slowly.
    private var smartDjDeckTempo = 1.0
    private var smartDjIncomingTempo = 1.0
    private var smartDjPlannedStyle: Pair<String, SmartDjTransitionStyle>? = null
    private var smartDjTransitionStyle: SmartDjTransitionStyle? = null
    private var smartDjCrossfader = 0f

    // Crossfader position the user holds, or null while Smart DJ drives the fade.
    @Volatile private var smartDjManualPosition: Float? = null

    // The incoming song plays muted ahead of its fade; a skip in that time starts the fade at once.
    private var smartDjMuted = false
    private var smartDjSkipMuted = false
    private var smartDjFadeStartMs: Long? = null

    private val smartDjPlans = SmartDjPlanCache()

    // The plan of the running mix, which tells a performance where the song came in.
    private var smartDjRunningPlan: SmartDjMixPlan? = null

    // The audio each queued song was last found to play. Music videos can play the audio track of their song.
    private val smartDjAudioIds = mutableMapOf<String, String>()

    /** When a song that could not be prepared is tried again. */
    private class SmartDjPreloadRetry(
        val songId: String,
        val atMs: Long,
        val waitMs: Long,
    )

    private var smartDjPreloadRetry: SmartDjPreloadRetry? = null

    private val smartDjPerforming: Boolean
        get() = SmartDj.state.value.let { it.active && it.source == SmartDjSource.PERFORMANCE }

    private val smartDjBooth =
        object : SmartDjBooth {
            override fun lineUp(limit: Int): List<SmartDjTrack> {
                val state = player.queueState.value
                val current = state.currentIndex
                if (current !in state.entries.indices) return emptyList()
                return state.entries
                    .subList(current, minOf(state.entries.size, current + limit + 1))
                    .map { SmartDjTrack(it.key, it.song) }
            }

            override val positionMs: Long get() = player.getRealtimePositionMs()

            override val tempo: Double get() = smartDjDeckTempo

            override val lookAhead: Int
                get() = if (PlaybackNetworkStateStore.current.isCellular) SMART_DJ_CELLULAR_LOOK_AHEAD else SMART_DJ_LOOK_AHEAD

            // Decoding a song keeps a core busy for a few seconds, which playback needs more.
            override val workers: Int get() = 1

            override val busy: Boolean
                get() =
                    isCrossfading || AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked

            override fun audioId(song: SongItem): String {
                if (song.id == player.currentPlaybackResource.value?.videoId) return song.id
                val prepared = nextTrackPreloadResource?.takeIf { nextTrackPreloadToken?.queueSongId == song.id }
                if (prepared != null) smartDjAudioIds[song.id] = prepared.videoId
                return smartDjAudioIds[song.id] ?: song.id
            }

            override fun playNext(track: SmartDjTrack): Boolean {
                val state = player.queueState.value
                val from = state.entries.indexOfFirst { it.key == track.key }
                val to = state.currentIndex + 1
                if (from <= to) return from == to
                player.reorderQueue(
                    state.entries.indices
                        .toMutableList()
                        .apply { add(to, removeAt(from)) },
                )
                return true
            }

            override fun add(song: SongItem) {
                val songs = BlockedContent.filterPlayableSongs(listOf(song)).filterNot { SoundProof.matches(it) }
                if (songs.isNotEmpty()) player.insertQueueItems(player.queueState.value.currentIndex + 2, songs)
            }

            // One song that cannot be analyzed must not end the session.
            override suspend fun map(track: SmartDjTrack): SmartDjSongMap? =
                try {
                    mapSmartDjSong(track.song)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Timber.tag(TAG).w(error, "Smart DJ could not analyze %s", track.song.id)
                    null
                }
        }

    private val smartDjConductor = SmartDjConductor(smartDjBooth)

    private fun canMapSmartDj(song: SongItem): Boolean =
        !song.isPodcast && !song.isLive && !song.isUnavailable && !SoundProof.matches(song) &&
            (song.duration ?: 0) * 1_000L <= SMART_DJ_MAX_SONG_MS

    /** Maps the audio that will play for [song], which for a music video can be the audio track of its song. */
    private suspend fun mapSmartDjSong(song: SongItem): SmartDjSongMap? {
        if (!canMapSmartDj(song)) return null
        val ready =
            player.currentPlaybackResource.value?.takeIf { it.videoId == song.id }
                ?: nextTrackPreloadResource?.takeIf { nextTrackPreloadToken?.queueSongId == song.id }
        if (ready != null) return SmartDjSongMapper.map(ready, audioCacheManager)
        val sourceSong = SongMetadataState.apply(song)
        val selection =
            resolveAndroidAudioTrackSelection(
                sourceSong = sourceSong,
                positionMs = 0L,
                wantVideo = wantsVideo(song),
                cachedAudio = if (song.canSwitchToAudioTrack) audioCacheManager.getCachedPlaybackResource(sourceSong) else null,
                allowCounterpartLookup =
                    canSwapToAudioCounterpart(
                        videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
                        networkConnected = PlaybackNetworkStateStore.current.connected,
                        remotePlaybackActive = AndroidDeviceConnect.manager.remote.isActive,
                        guestPlaybackLocked = AndroidListenTogetherManager.isGuestPlaybackLocked,
                    ),
                isCounterpartAllowed = { !BlockedContent.isBlocked(it) && !SoundProof.matches(it) },
                resolveMusicTrack = musicVideoResolver::resolveMusicTrack,
            )
        smartDjAudioIds[song.id] = selection.song.id
        SmartDj.Maps.recall(selection.song.id)?.let { return it }
        val resource = selection.cachedAudio ?: fetchPlaybackResource(selection.song, false, true) ?: return null
        return SmartDjSongMapper.map(resource, audioCacheManager)
    }

    private fun observeSmartDj(sleepTimer: SleepTimerController) {
        SmartDj.Maps.store = audioCacheManager.smartDjMaps
        // Sleep mode moves calm songs to the front of the queue when the sleep timer starts.
        scope.launch {
            sleepTimer.state
                .map { it.isActive }
                .distinctUntilChanged()
                .collect { active -> if (active && Settings.shared.sleepMode) orderUpcomingForSleep() }
        }
        // A skip soon after a Smart DJ mix counts against that mix's style.
        scope.launch {
            player.playbackInstanceId.collect { instance ->
                // Tempo and loudness left over from a mix belong to that song; a skip must not carry them to the next one.
                val leftover = smartDjDeckTempo != 1.0 || smartDjLoudnessJob != null
                if (leftover && !isCrossfading && instance != smartDjLastSwap?.first) resetSmartDjDeck()
                val (swapInstance, swapAt) = smartDjLastSwap ?: return@collect
                if (instance == swapInstance || !SmartDj.isActive) return@collect
                if (SystemClock.elapsedRealtime() - swapAt < SMART_DJ_QUICK_SKIP_MS && !isCrossfading) penalizeSmartDjStyle()
                smartDjLastSwap = null
            }
        }
        // Maps the audible and the prepared next song as a whole while a session runs. Outside a session the
        // audible song is mapped too, when the user allows it, so smart lists grow from everyday listening.
        scope.launch {
            combine(
                player.currentPlaybackResource,
                nextTrackPreloadResourceState,
                snapshotFlow { SmartDj.isActive },
                SmartDj.state.map { it.source }.distinctUntilChanged(),
            ) { current, next, active, source ->
                // A performance has its songs analyzed by its conductor.
                Triple(current, next, active).takeUnless { active && source == SmartDjSource.PERFORMANCE }
            }.distinctUntilChanged()
                .collectLatest { observed ->
                    val (current, next, active) = observed ?: return@collectLatest
                    val songs =
                        when {
                            active -> listOfNotNull(current, next)
                            Settings.shared.smartDjAnalyzeEverySong -> listOfNotNull(current)
                            else -> emptyList()
                        }
                    // A session needs the full map; a smart list only the profile, which outlives the map.
                    songs
                        .filter { !it.isLive && SmartDj.Maps.get(it.videoId) == null }
                        .filter { active || SmartDj.Profiles.get(it.videoId) == null }
                        .forEach { SmartDjSongMapper.map(it, audioCacheManager, mayLoad = active) }
                }
        }
        scope.launch {
            snapshotFlow { SmartDj.isActive }
                .combine(SmartDj.state) { active, state -> active && state.source == SmartDjSource.PERFORMANCE }
                .distinctUntilChanged()
                .collectLatest { performing -> if (performing) smartDjConductor.run() }
        }
        scope.launch {
            SmartDj.commands.collect { command ->
                if (!SmartDj.isActive) return@collect
                when (command) {
                    SmartDjCommand.MixNow -> {
                        if (!isCrossfading) startManualSmartDjTransition(sleepTimer, crossfader = false)
                    }

                    is SmartDjCommand.Crossfader -> {
                        smartDjManualPosition = command.position
                        if (!isCrossfading && command.position > SMART_DJ_CROSSFADER_START) {
                            startManualSmartDjTransition(sleepTimer, crossfader = true)
                        }
                    }

                    SmartDjCommand.ReleaseCrossfader -> {
                        smartDjManualPosition = null
                    }
                }
            }
        }
        scope.launch {
            while (isActive) {
                if (SmartDj.isActive) {
                    maybeStartSmartDjTransition(sleepTimer)
                    retrySmartDjPreload(sleepTimer)
                    SmartDj.publishLive(smartDjLive(sleepTimer))
                    delay(SMART_DJ_LIVE_INTERVAL_MS.milliseconds)
                } else {
                    // The release of a held crossfader is not delivered once the session has stopped.
                    smartDjManualPosition = null
                    smartDjPreloadRetry = null
                    if (SmartDj.live.value != SmartDjLive()) SmartDj.publishLive(SmartDjLive())
                    delay(SMART_DJ_IDLE_INTERVAL_MS.milliseconds)
                }
            }
        }
    }

    /** Whether something keeps this device from mixing at all, whatever the songs are. */
    private fun isSmartDjBlocked(sleepTimer: SleepTimerController): Boolean =
        AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked ||
            queue.repeatMode.value == Player.REPEAT_MODE_ONE || sleepTimer.isStopAfterCurrentSong

    /**
     * Prepares the next song again after that failed or its mix was given up. Ordinary playback tries each song only once
     * and loads it at its turn, but a session can start no mix without it. Songs that keep failing are tried less often.
     */
    private fun retrySmartDjPreload(sleepTimer: SleepTimerController) {
        val next = nextQueuedSong()
        if (next?.id != smartDjPreloadRetry?.songId) smartDjPreloadRetry = null
        val prepared = nextTrackPreloadToken?.let(player::isPreloadedPlaybackActive) == true
        if (next == null || prepared || isCrossfading || !player.isPlaying.value || nextTrackPreloadJob?.isActive == true ||
            isSmartDjBlocked(sleepTimer)
        ) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        val retry = smartDjPreloadRetry
        if (retry == null) {
            smartDjPreloadRetry = SmartDjPreloadRetry(next.id, now + SMART_DJ_PRELOAD_RETRY_MS, SMART_DJ_PRELOAD_RETRY_MS)
            return
        }
        if (now < retry.atMs) return
        val waitMs = (retry.waitMs * 2).coerceAtMost(SMART_DJ_PRELOAD_MAX_RETRY_MS)
        smartDjPreloadRetry = SmartDjPreloadRetry(next.id, now + waitMs, waitMs)
        Timber.tag(TAG).d("Smart DJ prepares %s again", next.id)
        cancelNextTrackPreload()
    }

    private fun smartDjLive(sleepTimer: SleepTimerController): SmartDjLive {
        val currentSong = player.currentSong.value
        val positionMs = player.getRealtimePositionMs()
        val durationMs = player.duration.value
        val current =
            currentSong?.let {
                smartDjDeckLive(it, player.currentSmartDjDeck?.profile, positionMs, durationMs, smartDjDeckTempo.toFloat())
            }
        val nextSong = nextTrackPreloadSong ?: nextQueuedSong()
        val next =
            nextSong?.let {
                if (isCrossfading) {
                    smartDjDeckLive(
                        it,
                        player.nextSmartDjDeck?.profile,
                        player.nextPlaybackPositionMs,
                        player.nextPlaybackDurationMs,
                        smartDjIncomingTempo.toFloat(),
                    )
                } else {
                    smartDjDeckLive(it, null, 0L, (it.duration ?: 0) * 1_000L, 1f)
                }
            }
        val remainingMs = durationMs - positionMs
        val performing = smartDjPerforming
        val mappedPlan =
            if (isCrossfading) {
                null
            } else if (performing) {
                smartDjConductor.plan(nextQueuedSong())
            } else {
                mappedSmartDjPlan()
            }
        val nextMixInMs =
            if (isCrossfading) {
                smartDjFadeStartMs?.let { (it - positionMs).coerceAtLeast(0L) }
            } else if (durationMs <= 0L || nextSong == null) {
                null
            } else if (mappedPlan != null) {
                (mappedPlan.mixOutMs - positionMs).coerceAtLeast(0L)
            } else {
                val style = if (remainingMs <= SMART_DJ_PLANNING_WINDOW_MS) nextSmartDjStyle() else SmartDjTransitionStyle.BLEND
                val lead =
                    SmartDjPlanner.styleFadeMs(style, SmartDj.mixMode, player.currentSmartDjDeck?.profile) +
                        SmartDjPlanner.stylePrerollMs(style, SmartDj.mixMode)
                (remainingMs - lead).coerceAtLeast(0L)
            }
        val analyzing =
            if (performing) {
                listOfNotNull(currentSong, nextQueuedSong()).any { smartDjConductor.isAnalyzing(it.id) }
            } else {
                listOfNotNull(player.currentPlaybackResource.value, nextTrackPreloadResource)
                    .any { !it.isLive && SmartDj.Maps.get(it.videoId) == null }
            }
        return SmartDjLive(
            plan = mappedPlan,
            analyzing = analyzing,
            current = current,
            next = next,
            crossfader = if (isCrossfading) smartDjCrossfader else 0f,
            style = if (isCrossfading) smartDjTransitionStyle else SmartDj.nextStyle.value,
            nextMixInMs = nextMixInMs,
            canMixNow = !isCrossfading && nextTrackPreloadToken != null && player.isPlaying.value,
            manualCrossfader = smartDjManualPosition != null,
            lineUp = smartDjConductor.progress.takeIf { performing },
            blocked = isSmartDjBlocked(sleepTimer),
        )
    }

    private fun nextQueuedSong(): SongItem? {
        val songs = player.songQueue.value
        return nextQueuedIndex(songs.size, player.currentMediaItemIndex.value, queue.repeatMode.value, queue.playlistPage?.hasMore == true)
            ?.let(songs::getOrNull)
    }

    private fun plannedSmartDjStyle(): SmartDjTransitionStyle {
        val nextId = nextTrackPreloadToken?.queueSongId ?: return SmartDjTransitionStyle.BLEND
        val key = "${player.currentPlaybackInstanceId}:$nextId"
        smartDjPlannedStyle?.takeIf { it.first == key }?.let { return it.second }
        val style =
            SmartDjPlanner.chooseStyle(
                mode = SmartDj.mixMode,
                outgoing = player.currentSmartDjDeck?.profile,
                incomingBpm = SmartDj.Tempos.get(nextId),
                recent = SmartDj.recentStyles,
                roll = Random.nextDouble(),
            )
        smartDjPlannedStyle = key to style
        return style
    }

    private fun nextSmartDjStyle(): SmartDjTransitionStyle = SmartDj.nextStyle.value ?: plannedSmartDjStyle()

    /** The transition planned from both song maps, or null until both songs are analyzed. */
    private fun mappedSmartDjPlan(): SmartDjMixPlan? {
        if (smartDjPerforming) return preparedSmartDjSong()?.let(smartDjConductor::plan)?.let(::withSmartDjLoudness)
        val current = player.currentPlaybackResource.value
        return smartDjPlans.plan(
            occurrence = player.currentPlaybackInstanceId,
            outgoingId = current?.videoId,
            incomingId = nextTrackPreloadResource?.videoId,
            outgoingGainDb = current.normalizationGainDb(),
            incomingGainDb = nextTrackPreloadResource.normalizationGainDb(),
        )
    }

    /** The next song of a performance once its audio is prepared, which settles what plays. */
    private fun preparedSmartDjSong(): SongItem? = nextQueuedSong()?.takeIf { it.id == nextTrackPreloadToken?.queueSongId }

    /** Adapts the entry level of a performance's plan to the loudness both songs really play at. */
    private fun withSmartDjLoudness(plan: SmartDjMixPlan): SmartDjMixPlan {
        val outgoing = SmartDj.Maps.get(player.currentPlaybackResource.value?.videoId) ?: return plan
        val incoming = SmartDj.Maps.get(nextTrackPreloadResource?.videoId) ?: return plan
        return plan.copy(
            incomingGain =
                SmartDjPlanner.incomingGain(
                    outgoing,
                    incoming,
                    SmartDj.planOptions(),
                    outgoingGainDb = player.currentPlaybackResource.value.normalizationGainDb(),
                    incomingGainDb = nextTrackPreloadResource.normalizationGainDb(),
                ),
        )
    }

    /** Song time of the audible deck that passes in [ms] of real time. */
    private fun smartDjSongTime(ms: Long): Long = (ms * player.playbackSpeed.value * smartDjDeckTempo).toLong()

    private fun maybeStartSmartDjTransition(sleepTimer: SleepTimerController) {
        val positionMs = player.getRealtimePositionMs()
        val durationMs = player.duration.value
        if (!player.isPlaying.value || isCrossfading || durationMs <= 0L || positionMs <= 500L) return
        if (queue.repeatMode.value == Player.REPEAT_MODE_ONE || sleepTimer.isStopAfterCurrentSong) return
        if (nextTrackPreloadToken == null) return
        // The user holds the crossfader: wait for them instead of starting an automatic mix.
        if (smartDjManualPosition != null) return
        val remainingMs = durationMs - positionMs
        val plan = mappedSmartDjPlan()
        if (plan != null) {
            val reachableMs = positionMs + smartDjSongTime(SMART_DJ_MAPPED_PREROLL_MS + SMART_DJ_START_ALLOWANCE_MS)
            val loadMs = if (plan.cueInMs > SMART_DJ_MAPPED_PREROLL_MS) SMART_DJ_LOAD_ALLOWANCE_MS else 0L
            if (reachableMs + smartDjSongTime(loadMs) < plan.mixOutMs) return
            if (reachableMs - plan.mixOutMs <= SMART_DJ_LATE_MS) {
                startSmartDjTransition(plan.toTransition(SMART_DJ_MAPPED_PREROLL_MS), plan.mixOutMs, plan)
                return
            }
            // A performance plans again when its moment has passed.
            if (smartDjPerforming) return
            // A seek or a late analysis passed the planned moment: mix as late as the song allows, not at once.
            val latestMs =
                player.currentPlaybackResource.value
                    ?.videoId
                    ?.let(SmartDj.Maps::get)
                    ?.snap(plan.latestOutMs, 1, SmartDjSongMap.SnapMode.FLOOR) ?: plan.latestOutMs
            if (reachableMs < latestMs) return
            val fadeStartMs = latestMs.takeIf { reachableMs - it <= SMART_DJ_LATE_MS }
            startSmartDjTransition(plan.toTransition(SMART_DJ_MAPPED_PREROLL_MS, onTime = false), fadeStartMs, plan)
            return
        }
        if (remainingMs > SMART_DJ_PLANNING_WINDOW_MS) return
        val transition =
            SmartDjPlanner.startNow(
                mode = SmartDj.mixMode,
                remainingMs = remainingMs,
                durationMs = durationMs,
                outgoing = player.currentSmartDjDeck?.profile,
                style = nextSmartDjStyle(),
            ) ?: return
        startSmartDjTransition(transition)
    }

    private fun startManualSmartDjTransition(
        sleepTimer: SleepTimerController,
        crossfader: Boolean,
    ) {
        if (!player.isPlaying.value || nextTrackPreloadToken == null || sleepTimer.isStopAfterCurrentSong) return
        val remainingMs = player.duration.value - player.getRealtimePositionMs()
        if (!crossfader && smartDjPerforming) {
            val reachableMs = player.getRealtimePositionMs() + smartDjSongTime(SMART_DJ_MAPPED_PREROLL_MS + SMART_DJ_START_ALLOWANCE_MS)
            preparedSmartDjSong()?.let { smartDjConductor.planNow(it, reachableMs) }?.let(::withSmartDjLoudness)?.let { plan ->
                startSmartDjTransition(plan.toTransition(SMART_DJ_MAPPED_PREROLL_MS, manual = true), plan.mixOutMs, plan)
                return
            }
        } else if (!crossfader) {
            mappedSmartDjPlan()?.let { plan ->
                val earlierBy = plan.mixOutMs - player.getRealtimePositionMs()
                if (earlierBy > SMART_DJ_LEARN_EARLY_MS) SmartDj.Learning.update { it.earlierMix(earlierBy) }
                startSmartDjTransition(plan.toTransition(SMART_DJ_MANUAL_PREROLL_MS, manual = true, onTime = false), plan = plan)
                return
            }
        }
        val style = if (crossfader) SmartDjTransitionStyle.BLEND else nextSmartDjStyle()
        // The crossfader starts mixing at once; there is no time for a muted preroll.
        val mode = if (crossfader) SmartDjMixMode.SMART else SmartDj.mixMode
        val transition =
            SmartDjPlanner.manual(mode, style, remainingMs, player.currentSmartDjDeck?.profile, immediate = crossfader) ?: return
        startSmartDjTransition(transition)
    }

    /**
     * Runs one Smart DJ transition on the preloaded next player: the incoming song starts muted ahead of the
     * fade, is brought onto its cue, matches tempo and beat in beatmatch mode, and then the fade runs in the
     * transition's style. The user can take over the crossfader at any time. Aborts and promotion follow the
     * ordinary crossfade.
     *
     * @param plannedFadeStartMs position of the outgoing song where the fade starts, or null for the next beat
     * @param plan the plan behind [transition], when both songs are mapped
     */
    private fun startSmartDjTransition(
        transition: SmartDjTransition,
        plannedFadeStartMs: Long? = null,
        plan: SmartDjMixPlan? = null,
    ) {
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val token = nextTrackPreloadToken ?: return
        val resource = nextTrackPreloadResource ?: return
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        val outgoingSong = player.currentSong.value ?: return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) return
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return
        }
        val style = transition.style
        if (SmartDj.nextStyle.value == style) {
            SmartDj.takeNextStyle()
            transition.genre?.let { genre -> SmartDj.Learning.update { it.reward(genre, style, SMART_DJ_LEARN_STEP) } }
        }
        smartDjTransitionGenre = transition.genre
        SmartDj.recordStyle(style)
        smartDjPlannedStyle = null
        smartDjPlans.clear()
        smartDjRunningPlan = plan
        smartDjTransitionStyle = style
        smartDjCrossfader = 0f
        smartDjTempoReleaseJob?.cancel()
        smartDjTempoReleaseJob = null
        // The outgoing deck keeps the tempo it plays at, so starting a mix never jumps its speed.
        val outgoingTempo = smartDjDeckTempo
        smartDjIncomingTempo = 1.0
        smartDjMuted = false
        smartDjSkipMuted = false
        isCrossfading = true
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                fun abort(advanceAfterAbort: Boolean) {
                    player.currentSmartDjDeck?.release()
                    player.nextSmartDjDeck?.release()
                    smartDjIncomingTempo = 1.0
                    smartDjMuted = false
                    smartDjFadeStartMs = null
                    // Another song may have taken over meanwhile; the outgoing song's tempo is not its own.
                    val sameSong = expectedInstanceId == player.currentPlaybackInstanceId
                    if (sameSong) player.setSmartDjTempo(outgoingTempo.toFloat(), 1f) else resetSmartDjDeck()
                    crossfadeFramesActive = false
                    crossfadeController.cancel()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    crossfadeJob = null
                    smartDjTransitionStyle = null
                    smartDjCrossfader = 0f
                    SmartDj.reportTransition(active = false)
                    if (sameSong && outgoingTempo != 1.0) releaseSmartDjTempo(outgoingTempo)
                    if (advanceAfterAbort) scope.launch { onAdvance() }
                }

                fun stillValid(): Boolean =
                    !AndroidDeviceConnect.manager.remote.isActive && !AndroidListenTogetherManager.isGuestPlaybackLocked &&
                        isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                        expectedInstanceId == player.currentPlaybackInstanceId

                val outgoingRate = player.playbackSpeed.value * outgoingTempo
                val plannedTempo = (transition.plannedTempo ?: 1.0) * if (transition.plannedTempo != null) outgoingTempo else 1.0
                val incomingRate = player.playbackSpeed.value * plannedTempo
                // Live beatmatching listens to the start of the incoming song during its preroll, so it has no fixed cue.
                val cueMs =
                    transition.cueInMs
                        ?: if (transition.beatmatch) null else SmartDj.Maps.get(resource.videoId)?.firstAudioMs ?: 0L
                // A song that enters near its start cannot roll ahead of the cue; it starts later instead of losing its first beats.
                val mutedLeadMs =
                    if (cueMs == null) transition.prerollMs else minOf(transition.prerollMs, (cueMs / incomingRate).toLong())
                val immediate = transition.prerollMs == 0L
                val durationMs = player.duration.value
                var fadeStartMs =
                    plannedFadeStartMs ?: smartDjFadeStart(
                        player.getRealtimePositionMs() +
                            if (immediate) 0L else ((transition.prerollMs + SMART_DJ_START_ALLOWANCE_MS) * outgoingRate).toLong(),
                        transition,
                        immediate,
                    )

                fun fadeSpan(): Float =
                    minOf(transition.fadeMs, durationMs - fadeStartMs)
                        .coerceAtLeast(SMART_DJ_MIN_FADE_MS)
                        .toFloat()

                fun progressNow(): Float = (player.getRealtimePositionMs() - fadeStartMs) / fadeSpan()

                player.setSmartDjTempo(outgoingTempo.toFloat(), plannedTempo.toFloat())
                smartDjIncomingTempo = plannedTempo
                if (cueMs != null) {
                    val from = (cueMs - mutedLeadMs * incomingRate).toLong().coerceAtLeast(0L)
                    if (from != player.nextPlaybackPositionMs) player.seekNextPlayback(from)
                }
                player.setSmartDjFade(transition, 0f, null, transition.incomingGain)
                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }

                // Before the fade the progress is negative, which lets the decks prepare audio that is heard after it starts.
                suspend fun waitUntil(
                    positionMs: Long,
                    onFrame: () -> Unit = {},
                ): Boolean {
                    var valid = true
                    runCrossfadeFrames(playbackActive) {
                        if (!stillValid()) {
                            valid = false
                            return@runCrossfadeFrames false
                        }
                        player.setSmartDjFade(transition, progressNow().coerceAtMost(0f), fadeSpan(), transition.incomingGain)
                        onFrame()
                        !crossfadeCompletionGuard.hasConsumedCompletion && smartDjManualPosition == null && !smartDjSkipMuted &&
                            player.getRealtimePositionMs() < positionMs
                    }
                    return valid
                }

                smartDjFadeStartMs = fadeStartMs
                val startAtMs = fadeStartMs - ((mutedLeadMs + SMART_DJ_START_ALLOWANCE_MS) * outgoingRate).toLong()
                if (!immediate && !waitUntil(startAtMs)) {
                    abort(crossfadeCompletionGuard.takeConsumedCompletion())
                    return@launch
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.startNextPlayback()) {
                    abort(crossfadeCompletionGuard.takeConsumedCompletion())
                    return@launch
                }
                smartDjMuted = true
                val renderWaitStartedAt = SystemClock.elapsedRealtime()
                while (isActive && stillValid() && !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                ) {
                    // The outgoing song must not fade while the incoming one still buffers.
                    val lead = progressNow()
                    player.setSmartDjFade(transition, minOf(lead, 0f), if (lead < 0f) fadeSpan() else null, transition.incomingGain)
                    delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                }
                if (!stillValid() || !player.isNextPlaybackRendering) {
                    abort(crossfadeCompletionGuard.takeConsumedCompletion())
                    return@launch
                }
                SmartDj.reportTransition(active = true)
                val runningFromMs = player.getRealtimePositionMs()
                if (immediate || runningFromMs > fadeStartMs) {
                    // A song that loaded too slowly still gets to its cue: the fade moves to the beat that is played then.
                    val untilCueMs = if (immediate || cueMs == null) 0.0 else (cueMs - player.nextPlaybackPositionMs) / incomingRate
                    val cuedAtMs = runningFromMs + (untilCueMs.coerceAtLeast(0.0) * outgoingRate).toLong()
                    val outgoingMap = SmartDj.Maps.get(player.currentPlaybackResource.value?.videoId)
                    fadeStartMs = if (cuedAtMs > runningFromMs) outgoingMap?.snap(cuedAtMs) ?: cuedAtMs else cuedAtMs
                    smartDjFadeStartMs = fadeStartMs
                }

                // Nobody hears the incoming song yet, so a late start is corrected before the fade, not during it.
                val renderedAt = SystemClock.elapsedRealtime()
                var corrected = cueMs == null
                var correctionEndsAt: Long? = null
                val valid =
                    waitUntil(fadeStartMs) {
                        val now = SystemClock.elapsedRealtime()
                        if (!corrected && now - renderedAt >= SMART_DJ_SETTLE_MS) {
                            corrected = true
                            val untilFadeMs = (fadeStartMs - player.getRealtimePositionMs()) / outgoingRate
                            val errorMs = (checkNotNull(cueMs) - player.nextPlaybackPositionMs) / incomingRate - untilFadeMs
                            SmartDjPlanner.mutedNudge(errorMs, untilFadeMs.toLong())?.let { (factor, durationMs) ->
                                player.setSmartDjTempo(outgoingTempo.toFloat(), (plannedTempo * factor).toFloat())
                                correctionEndsAt = now + durationMs
                            }
                            Timber.d("Smart DJ cue error %.0f ms, %.0f ms before the fade", errorMs, untilFadeMs)
                        }
                        if (correctionEndsAt?.let { now >= it } == true) {
                            player.setSmartDjTempo(outgoingTempo.toFloat(), plannedTempo.toFloat())
                            correctionEndsAt = null
                        }
                    }
                if (!valid) {
                    abort(crossfadeCompletionGuard.takeConsumedCompletion())
                    return@launch
                }
                if (correctionEndsAt != null) player.setSmartDjTempo(outgoingTempo.toFloat(), plannedTempo.toFloat())
                // A skip or the crossfader ended the preroll early: the fade starts where the song is now.
                if (smartDjSkipMuted || smartDjManualPosition != null) fadeStartMs = player.getRealtimePositionMs()

                val outgoingProfile = player.currentSmartDjDeck?.profile
                val incomingProfile = player.nextSmartDjDeck?.profile
                outgoingProfile?.bpm?.takeIf { outgoingProfile.confidence >= SmartDjPlanner.MIN_CONFIDENCE }?.let {
                    SmartDj.Tempos.record(outgoingSong.id, it)
                }
                val beatmatch =
                    when {
                        transition.plannedTempo != null -> mappedBeatmatch(transition, outgoingSong.id, nextSong.id, outgoingTempo)
                        transition.beatmatch -> planBeatmatch(outgoingProfile, incomingProfile, outgoingTempo)
                        else -> null
                    }
                // Factors are relative to the outgoing song's own tempo, which may still carry the last mix's match.
                val incomingTempo = ((beatmatch?.tempo ?: 1.0) * if (beatmatch != null) outgoingTempo else 1.0).toFloat()
                smartDjIncomingTempo = incomingTempo.toDouble()
                if (beatmatch != null) player.setSmartDjTempo(outgoingTempo.toFloat(), incomingTempo)
                SmartDj.reportTransition(active = true, bpm = outgoingProfile?.bpm, tempoMatched = beatmatch != null)

                var fadeStart = fadeStartMs.toFloat()
                val fadeSpan = fadeSpan()
                val fadeStartedAt = SystemClock.elapsedRealtime()
                var nudgeApplied = false
                var heldByUser = false
                var endedAt: Long? = null
                var endedFrom = 0f
                var progress = 0f
                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = outgoingSong,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                crossfadeFramesActive = true
                smartDjMuted = false
                smartDjFadeStartMs = null
                if (smartDjSkipMuted) crossfadeSkip = PlaybackCrossfadeSkip(0f, player.nextPlaybackPositionMs)
                runCrossfadeFrames(playbackActive) {
                    if (!stillValid()) {
                        abort(crossfadeCompletionGuard.takeConsumedCompletion())
                        return@launch
                    }
                    if (beatmatch?.nudge != null) {
                        val elapsed = SystemClock.elapsedRealtime() - fadeStartedAt
                        val (factor, durationMs) = beatmatch.nudge
                        if (!nudgeApplied && elapsed < durationMs) {
                            player.setSmartDjTempo(outgoingTempo.toFloat(), incomingTempo * factor.toFloat())
                            nudgeApplied = true
                        } else if (nudgeApplied && elapsed >= durationMs) {
                            player.setSmartDjTempo(outgoingTempo.toFloat(), incomingTempo)
                            nudgeApplied = false
                        }
                    }
                    val manual = smartDjManualPosition
                    val position = player.getRealtimePositionMs()
                    // Song time of the whole fade at its current pace, or null while the user holds the crossfader.
                    var paceMs: Float? = if (manual != null) null else fadeSpan
                    progress =
                        when {
                            crossfadeCompletionGuard.hasConsumedCompletion -> {
                                // The outgoing song ended early: the incoming one rises quickly instead of jumping to full volume.
                                val now = SystemClock.elapsedRealtime()
                                val since = endedAt ?: now.also { endedAt = it }.also { endedFrom = progress }
                                val left = (1f - endedFrom).coerceAtLeast(0.01f)
                                paceMs = (SMART_DJ_EOF_FADE_MS / left * outgoingRate).toFloat()
                                maxOf(progress, endedFrom + left * (now - since) / SMART_DJ_EOF_FADE_MS)
                            }

                            manual != null -> {
                                manual
                            }

                            else -> {
                                if (heldByUser) {
                                    // The user let go: continue from where they left the crossfader.
                                    fadeStart = position - progress * fadeSpan
                                }
                                maxOf(progress, ((position - fadeStart) / fadeSpan).coerceIn(0f, 1f))
                            }
                        }
                    heldByUser = manual != null
                    crossfadeSkip?.let {
                        progress =
                            maxOf(
                                progress,
                                it.progress(player.nextPlaybackPositionMs, playing = true, clockSpeed = player.playbackSpeed.value),
                            )
                        paceMs = (PLAYBACK_CROSSFADE_SKIP_MS * outgoingRate).toFloat()
                    }
                    if (progress >= SMART_DJ_CROSSFADER_END) progress = 1f
                    smartDjCrossfader = progress
                    player.setSmartDjFade(transition, progress, paceMs, transition.incomingGain)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }
                if (heldByUser || smartDjManualPosition != null) {
                    // The user drove the crossfader: learn whether they like faster or slower fades.
                    val tookMs = SystemClock.elapsedRealtime() - fadeStartedAt
                    when {
                        tookMs < transition.fadeMs * 0.6 -> SmartDj.Learning.update { it.scaleFades(0.95f) }
                        tookMs > transition.fadeMs * 1.4 -> SmartDj.Learning.update { it.scaleFades(1.05f) }
                    }
                }
                smartDjManualPosition = null
                crossfadeController.complete()
                crossfadeFramesActive = false
                crossfadeSkip = null
                val incomingDeck = player.nextSmartDjDeck
                incomingProfile?.bpm?.takeIf { incomingProfile.confidence >= SmartDjPlanner.MIN_CONFIDENCE }?.let {
                    SmartDj.Tempos.record(nextSong.id, it)
                }
                player.currentSmartDjDeck?.release()
                smartDjLoudnessJob?.cancel()
                player.setSmartDjTempo(1f, incomingTempo)
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                    // The promoted deck lets its filters blend out; the tempo returns to normal slowly.
                    incomingDeck?.release()
                    smartDjDeckTempo = incomingTempo.toDouble()
                    smartDjIncomingTempo = 1.0
                    if (smartDjDeckTempo != 1.0) releaseSmartDjTempo(smartDjDeckTempo)
                    if (transition.incomingGain < 1f) restoreSmartDjLoudness(transition.incomingGain)
                    smartDjLastSwap = player.currentPlaybackInstanceId to SystemClock.elapsedRealtime()
                    SmartDj.recordMix(style, transition.genre)
                    smartDjRunningPlan?.let(smartDjConductor::mixed)
                    if (Settings.shared.smartDjSmartOrder && !smartDjPerforming) orderUpcomingForFlow()
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    incomingDeck?.release()
                    player.setSmartDjTempo(1f, 1f)
                    smartDjDeckTempo = 1.0
                    smartDjIncomingTempo = 1.0
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                isCrossfading = false
                crossfadeJob = null
                smartDjTransitionStyle = null
                smartDjCrossfader = 0f
                SmartDj.reportTransition(active = false)
                if (advanceAfterAbort) onAdvance()
            }
    }

    /**
     * The first position of the audible song from [earliestMs] on where the fade meets a beat: its start, or the
     * middle of a cut, where the switch is. The whole-song map's grid is preferred: the live grid is still
     * settling. Without a reliable grid, or when the fade starts at once, it is [earliestMs].
     */
    private fun smartDjFadeStart(
        earliestMs: Long,
        transition: SmartDjTransition,
        immediate: Boolean,
    ): Long {
        if (immediate) return earliestMs
        val landingMs = if (transition.style == SmartDjTransitionStyle.CUT) transition.fadeMs / 2 else 0L
        val map =
            player.currentPlaybackResource.value
                ?.videoId
                ?.let(SmartDj.Maps::get)
                ?.takeIf { it.steadyGrid }
        if (map != null) return maxOf(earliestMs, map.snap(earliestMs + landingMs, 1, SmartDjSongMap.SnapMode.CEIL) - landingMs)
        val profile = player.currentSmartDjDeck?.profile?.takeIf { it.confidence >= SmartDjPlanner.MIN_CONFIDENCE }
        val anchor = profile?.beatAnchorMs ?: return earliestMs
        val period = profile.beatPeriodMs ?: return earliestMs
        if (profile.analyzedMs - player.getRealtimePositionMs() !in -500L..SMART_DJ_MAX_ANALYSIS_LEAD_MS.toLong()) return earliestMs
        return (anchor + ceil((earliestMs + landingMs - anchor) / period) * period).toLong() - landingMs
    }

    private data class SmartDjBeatmatch(
        val tempo: Double,
        val nudge: Pair<Double, Long>?,
    )

    /** Matches the incoming tempo to the outgoing one and plans a short nudge that lines up the beats. */
    private fun planBeatmatch(
        outgoing: SmartDjTrackProfile?,
        incoming: SmartDjTrackProfile?,
        outgoingTempo: Double,
    ): SmartDjBeatmatch? {
        // A few seconds of live analysis are not enough to retime a song; only clear tempos are matched.
        val outgoingBpm = outgoing?.bpm?.takeIf { outgoing.confidence >= SMART_DJ_LIVE_MATCH_CONFIDENCE } ?: return null
        val incomingBpm = incoming?.bpm?.takeIf { incoming.confidence >= SMART_DJ_LIVE_MATCH_CONFIDENCE } ?: return null
        val (tempo, matchedBpm) = SmartDjPlanner.tempoMatch(outgoingBpm, incomingBpm) ?: return null
        val speed = player.playbackSpeed.value.toDouble() * outgoingTempo
        val outgoingAnchor = outgoing.beatAnchorMs
        val incomingAnchor = incoming.beatAnchorMs
        val outgoingPosition = player.getRealtimePositionMs().toDouble()
        val incomingPosition = player.nextPlaybackPositionMs.toDouble()
        // The analyzer runs ahead of the output by the sink's buffer; a larger gap means its timeline is unreliable.
        val timelinesAgree =
            outgoingAnchor != null && incomingAnchor != null &&
                outgoing.analyzedMs - outgoingPosition in -500.0..SMART_DJ_MAX_ANALYSIS_LEAD_MS &&
                incoming.analyzedMs - incomingPosition in -500.0..SMART_DJ_MAX_ANALYSIS_LEAD_MS
        val nudge =
            if (timelinesAgree) {
                val error =
                    SmartDjPlanner.phaseErrorMs(
                        outgoingAnchorMs = checkNotNull(outgoingAnchor),
                        outgoingPeriodMs = 60_000.0 / outgoingBpm,
                        outgoingPositionMs = outgoingPosition,
                        outgoingSpeed = speed,
                        incomingAnchorMs = checkNotNull(incomingAnchor),
                        incomingPeriodMs = 60_000.0 / matchedBpm,
                        incomingPositionMs = incomingPosition,
                        incomingSpeed = speed * tempo,
                    )
                SmartDjPlanner.phaseNudge(error)
            } else {
                null
            }
        Timber.d("Smart DJ beatmatch out=%.1f in=%.1f tempo=%.4f nudge=%s", outgoingBpm, incomingBpm, tempo, nudge)
        return SmartDjBeatmatch(tempo, nudge)
    }

    /** Lines up the beats of a mapped transition from both songs' beat grids, which need no live analysis. */
    private fun mappedBeatmatch(
        transition: SmartDjTransition,
        outgoingId: String,
        incomingId: String,
        outgoingTempo: Double,
    ): SmartDjBeatmatch? {
        val tempo = transition.plannedTempo ?: return null
        val outgoing = SmartDj.Maps.get(player.currentPlaybackResource.value?.videoId ?: outgoingId) ?: return SmartDjBeatmatch(tempo, null)
        val incoming = SmartDj.Maps.get(nextTrackPreloadResource?.videoId ?: incomingId) ?: return SmartDjBeatmatch(tempo, null)
        val outgoingAnchor = outgoing.beatAnchorMs
        val outgoingPeriod = outgoing.beatPeriodMs
        val incomingAnchor = incoming.beatAnchorMs
        val incomingBpm = transition.plannedIncomingBpm
        if (outgoingAnchor == null || outgoingPeriod == null || incomingAnchor == null || incomingBpm == null) {
            return SmartDjBeatmatch(tempo, null)
        }
        val speed = player.playbackSpeed.value.toDouble() * outgoingTempo
        val error =
            SmartDjPlanner.phaseErrorMs(
                outgoingAnchorMs = outgoingAnchor,
                outgoingPeriodMs = outgoingPeriod,
                outgoingPositionMs = player.getRealtimePositionMs().toDouble(),
                outgoingSpeed = speed,
                incomingAnchorMs = incomingAnchor,
                incomingPeriodMs = 60_000.0 / incomingBpm,
                incomingPositionMs = player.nextPlaybackPositionMs.toDouble(),
                incomingSpeed = speed * tempo,
            )
        val nudge = SmartDjPlanner.phaseNudge(error)
        Timber.d("Smart DJ mapped beatmatch tempo=%.4f phaseError=%.1fms nudge=%s", tempo, error, nudge)
        return SmartDjBeatmatch(tempo, nudge)
    }

    private var smartDjLoudnessJob: Job? = null
    private var smartDjTransitionGenre: SmartDjGenre? = null
    private var smartDjLastSwap: Pair<Long, Long>? = null

    /** Raises a loudness-matched song back to its own level in steps after the transition. */
    private fun restoreSmartDjLoudness(fromGain: Float) {
        smartDjLoudnessJob?.cancel()
        smartDjLoudnessJob =
            scope.launch {
                for (step in 1..SMART_DJ_LOUDNESS_STEPS) {
                    delay((SMART_DJ_LOUDNESS_RESTORE_MS / SMART_DJ_LOUDNESS_STEPS).milliseconds)
                    player.setSmartDjLevel(fromGain + (1f - fromGain) * step / SMART_DJ_LOUDNESS_STEPS)
                }
            }
    }

    /** Drops the tempo and loudness a mix left on the audible deck. */
    private fun resetSmartDjDeck() {
        smartDjTempoReleaseJob?.cancel()
        smartDjTempoReleaseJob = null
        smartDjLoudnessJob?.cancel()
        smartDjLoudnessJob = null
        smartDjDeckTempo = 1.0
        smartDjIncomingTempo = 1.0
        player.setSmartDjTempo(1f, 1f)
        player.setSmartDjLevel(1f)
    }

    /**
     * Reorders the songs after the prepared next one so each step is smooth in tempo, key, energy and
     * genre, using the profiles of songs Smart DJ analyzed before. Unknown songs keep their order.
     */
    private fun orderUpcomingForFlow() {
        val state = player.queueState.value
        smartDjFlowOrder(state.entries.map { it.song.id }, state.currentIndex)?.let(player::reorderQueue)
    }

    /**
     * Orders the songs after the prepared next one from calmest to liveliest by their Smart DJ profiles: quieter,
     * slower and chill songs first. Songs without a profile keep their order after the known ones.
     */
    private fun orderUpcomingForSleep() {
        val state = player.queueState.value
        val current = state.currentIndex
        val from = current + 2
        val until = minOf(state.entries.size, from + SLEEP_ORDER_WINDOW)
        if (current < 0 || until - from < 2) return
        val window = (from until until).toList()
        val calmness = { index: Int ->
            SmartDj.Profiles.get(state.entries[index].song.id)?.let { profile ->
                // Tempo folded into 60..120 BPM, so half- and double-time readings count the same.
                val bpm = profile.bpm?.let { generateSequence(it) { b -> if (b > 120.0) b / 2 else b * 2 }.first { b -> b in 60.0..120.0 } }
                profile.energyDb + (bpm ?: 90.0).toFloat() * SLEEP_TEMPO_WEIGHT -
                    if (profile.genre == SmartDjGenre.CHILL) SLEEP_CHILL_BONUS else 0f
            }
        }
        val known = window.filter { calmness(it) != null }.sortedBy { checkNotNull(calmness(it)) }
        if (known.size < 2) return
        val ordered = known + window.filter { calmness(it) == null }
        if (ordered == window) return
        player.reorderQueue((0 until from).toList() + ordered + (until until state.entries.size).toList())
    }

    /** Skipping out of a mix, or soon after one, tells Smart DJ the style did not land. */
    private fun penalizeSmartDjStyle() {
        val style = smartDjTransitionStyle ?: SmartDj.recentStyles.lastOrNull() ?: return
        val genre = smartDjTransitionGenre ?: return
        SmartDj.Learning.update { it.reward(genre, style, -SMART_DJ_LEARN_STEP) }
    }

    /** Returns a beatmatched song to its own tempo over [SmartDjPlanner.TEMPO_RELEASE_MS]. */
    private fun releaseSmartDjTempo(fromTempo: Double) {
        smartDjTempoReleaseJob?.cancel()
        smartDjTempoReleaseJob =
            scope.launch {
                // Every change makes the player drain and restart its time stretching, so the steps are as large as
                // they can be without being heard as a change of speed.
                val steps = ceil(abs(fromTempo - 1.0) / SMART_DJ_TEMPO_STEP).toInt().coerceAtLeast(1)
                for (step in 1..steps) {
                    delay((SmartDjPlanner.TEMPO_RELEASE_MS / steps).milliseconds)
                    if (isCrossfading) return@launch
                    smartDjDeckTempo = fromTempo + (1.0 - fromTempo) * step / steps
                    player.setSmartDjTempo(smartDjDeckTempo.toFloat(), 1f)
                }
                smartDjDeckTempo = 1.0
                player.setSmartDjTempo(1f, 1f)
            }
    }

    // Skipping during an audible fade finishes it quickly and keeps the incoming track playing instead of restarting it.
    private fun finishCrossfadeForSkip(): Boolean {
        if (smartDjMuted && crossfadeJob?.isActive == true && player.isPlaying.value) {
            // The incoming song already rolls muted next to its cue: fade it in now instead of loading it again.
            smartDjSkipMuted = true
            return true
        }
        val state = crossfadeController.state.value ?: return false
        if (SmartDj.isActive && smartDjTransitionStyle != null && crossfadeSkip == null) penalizeSmartDjStyle()
        if (!crossfadeFramesActive || crossfadeJob?.isActive != true || !player.isPlaying.value || state.progress >= 1f) return false
        // The incoming position only advances while audio plays, so pauses and late frames cannot skew the skip ramp.
        if (crossfadeSkip == null) crossfadeSkip = PlaybackCrossfadeSkip(state.progress, player.nextPlaybackPositionMs)
        return true
    }

    fun cancelAndroidCrossfade() {
        crossfadeJob?.cancel()
        crossfadeJob = null
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeController.cancel()
        crossfadeCompletionGuard.clear()
        player.currentSmartDjDeck?.release()
        player.nextSmartDjDeck?.release()
        resetSmartDjDeck()
        smartDjMuted = false
        smartDjSkipMuted = false
        smartDjFadeStartMs = null
        smartDjManualPosition = null
        smartDjTransitionStyle = null
        smartDjCrossfader = 0f
        // The prepared song was used up by the cancelled fade, for example by a seek, and may be prepared again.
        if (isCrossfading) nextTrackPreloadAttempt = null
        SmartDj.reportTransition(active = false)
        player.cancelNext()
        isCrossfading = false
    }

    fun cancelSongCache() {
        queuePreCacheScheduler.cancel()
    }

    // A song still fading out stays deferred until its tail's playback time has been counted.
    private fun activeSabrCacheIds(): Set<String> =
        activeSabrCacheTargets(
            current = player.currentPlaybackResource.value,
            currentSongId = player.currentSong.value?.id,
            playbackState = player.playbackStateFlow.value,
            preloaded = nextTrackPreloadResource,
            preloadedSongId = nextTrackPreloadToken?.queueSongId,
        ) + listOfNotNull(player.fadingOutSongId.value)

    fun scheduleQueuePreCache(sessionId: Long) {
        if (cacheQueueSessionId != sessionId) {
            cacheQueueSessionId = sessionId
            deferredSabrCacheSongs.clear()
            cacheRetryPolicy.reset()
        }
        if (Settings.shared.maxSongCacheSize == 0) {
            deferredSabrCacheSongs.clear()
            cancelSongCache()
            return
        }
        val currentResource = player.currentPlaybackResource.value
        val currentSong = player.currentSong.value
        pendingAutomaticCacheSongs.clear()
        automaticCacheTracks(currentSong, currentResource, player.isPlaying.value)
            .forEach { pendingAutomaticCacheSongs[it.id] = it }
        val targets = (deferredSabrCacheSongs.values + pendingAutomaticCacheSongs.values).distinctBy { it.id }
        if (targets.isEmpty()) return
        queuePreCacheScheduler.schedule {
            cacheQueueSequentially(
                targets = targets.filter { cacheRetryPolicy.canAttempt(it.id) },
                isCurrent = { sessionId == queue.queueSessionId },
                isCached = { id ->
                    audioCacheManager.isCached(id, readSpanProbe = true).also { cached ->
                        if (cached) {
                            audioCacheManager.sabrPlaybackCache.discard(id)
                            deferredSabrCacheSongs.remove(id)
                            pendingAutomaticCacheSongs.remove(id)
                            cacheRetryPolicy.succeeded(id)
                        }
                    }
                },
                cache = { song ->
                    if (!song.isLocal) {
                        cacheWhenSabrReleased(
                            song = song,
                            deferred = deferredSabrCacheSongs,
                            activeIds = ::activeSabrCacheIds,
                            resolve = {
                                val direct =
                                    player.currentPlaybackResource.value?.takeIf { it.videoId == song.id && !it.isSabr }
                                        ?: nextTrackPreloadResource?.takeIf { it.videoId == song.id && !it.isSabr }
                                val sabr = audioCacheManager.sabrPlaybackCache.candidate(song.id)
                                if (direct != null) {
                                    direct
                                } else if (sabr?.capture != null) {
                                    sabr.resource
                                } else if ((sabr != null || deferredSabrCacheSongs.containsKey(song.id)) &&
                                    sabr?.canDownload(Settings.shared.historyDuration) != true
                                ) {
                                    deferredSabrCacheSongs.remove(song.id)
                                    null
                                } else {
                                    fetchPlaybackResource(song, false, true).also { if (it == null) cacheRetryPolicy.failed(song.id) }
                                }
                            },
                            store = { resource ->
                                audioCacheManager.cacheSong(
                                    song = song,
                                    resource = resource,
                                    playbackInstanceId = player.currentPlaybackInstanceId,
                                    isCurrentSong = song.id == player.currentSong.value?.id,
                                )
                                audioCacheManager.isCached(resource.musicVideoId ?: song.id, readSpanProbe = true).also { cached ->
                                    if (cached) {
                                        pendingAutomaticCacheSongs.remove(song.id)
                                        cacheRetryPolicy.succeeded(song.id)
                                    } else if (resource.isSabr) {
                                        cacheRetryPolicy.failed(song.id)
                                    }
                                }
                            },
                        )
                    }
                },
                onFailure = { song, error ->
                    cacheRetryPolicy.failed(song.id)
                    Timber.tag(TAG).w(error, "Failed to cache song in queue: %s", song.id)
                },
            )
        }
    }

    fun consumeCrossfadeCompletion(completedPlaybackInstanceId: Long?): Boolean =
        crossfadeCompletionGuard.consume(completedPlaybackInstanceId)

    fun startPreloadedNextAtEof(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return false
        }
        if (nextTrackPreloadResource == null || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id != token.queueSongId ||
            !player.isPreloadedPlaybackActive(token)
        ) {
            return false
        }
        player.setNextVolume(100f)
        return player.startNextPlayback().also { if (!it) player.setNextVolume(0f) }
    }

    fun consumePreloadedNext(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        val resource = nextTrackPreloadResource ?: return false
        if (!isPreloadedPlaybackModeCurrent() || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked
        ) {
            cancelNextTrackPreload()
            return false
        }
        val swapped = player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        nextTrackPreloadAttempt = null
        if (swapped) crossfadeController.cancel() else player.cancelNext()
        return swapped
    }

    private fun isPreloadedPlaybackModeCurrent(): Boolean {
        val sourceSong = nextTrackPreloadSourceSong ?: return false
        if (SoundProof.matches(sourceSong) || nextTrackPreloadSong?.let { SoundProof.matches(it) } == true) return false
        val attempt = nextTrackPreloadAttempt ?: return false
        return isQueuePlaybackModeCurrent(
            song = sourceSong,
            requestedWantVideo = attempt.wantVideo,
            currentVideoViewerVisible = Settings.shared.videoViewerVisible,
            videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
        )
    }

    private fun preloadedQueueSongForPromotion(): SongItem? {
        val sourceSong = nextTrackPreloadSourceSong ?: return nextTrackPreloadSong
        val selectedSong = nextTrackPreloadSong ?: return null
        val queueSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == nextTrackPreloadToken?.queueSongId }
                ?.let(SongMetadataState::apply) ?: return selectedSong
        return mergeSelectedQueueSong(selectedSong, sourceSong, queueSong)
    }

    private fun isCurrentPreloadTarget(
        sessionId: Long,
        trigger: NextTrackPreloadTrigger,
        currentVideoId: String,
        nextSong: SongItem,
        wantVideo: Boolean,
    ): Boolean =
        !AndroidDeviceConnect.manager.remote.isActive &&
            !AndroidListenTogetherManager.isGuestPlaybackLocked &&
            sessionId == queue.queueSessionId &&
            trigger.invalidationGeneration == nextTrackPreloadInvalidation.value &&
            player.currentPlaybackInstanceId == trigger.currentPlaybackInstanceId &&
            player.currentPlaybackResource.value?.videoId == currentVideoId &&
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id == nextSong.id &&
            wantsVideo(nextSong) == wantVideo

    private fun wantsVideo(song: SongItem): Boolean =
        shouldRequestQueueVideo(
            isVideoSong = song.isVideoSong,
            isVideoModeActive = Settings.shared.videoViewerVisible,
            isLocal = song.isLocal || song.id.startsWith("local_"),
            isPodcast = song.isPodcast,
            videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
        )

    internal data class NextTrackPreloadAttempt(
        val currentPlaybackInstanceId: Long,
        val nextVideoId: String,
        val wantVideo: Boolean,
    )
}

internal suspend fun cacheQueueSequentially(
    targets: List<SongItem>,
    isCurrent: () -> Boolean,
    isCached: suspend (String) -> Boolean,
    cache: suspend (SongItem) -> Unit,
    onFailure: (SongItem, Exception) -> Unit,
) {
    for (song in targets) {
        if (!isCurrent()) return
        try {
            if (!isCached(song.id)) cache(song)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(song, error)
        }
    }
}
