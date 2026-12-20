package com.metrolist.android.wear

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.util.LruCache
import androidx.core.graphics.scale
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.asteri.wear.protocol.WearArtRequest
import com.asteri.wear.protocol.WearBrowsePage
import com.asteri.wear.protocol.WearBrowseRequest
import com.asteri.wear.protocol.WearCodec
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import com.asteri.wear.protocol.WearMediaEntry
import com.asteri.wear.protocol.WearNowPlaying
import com.asteri.wear.protocol.WearPaths
import com.asteri.wear.protocol.WearQueue
import com.asteri.wear.protocol.WearRepeatMode
import com.asteri.wear.protocol.WearSmartDj
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.metrolist.android.constants.MediaSessionConstants
import com.metrolist.android.playback.AutomotiveMediaIds
import com.metrolist.android.playback.MusicService
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjMixMode
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.smartdj.SmartDjTransitionStyle
import com.metrolist.shared.state.SongLikeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Serves the Asteri watch remote. It browses and controls playback through MusicService's media library session,
 * like the Android Auto templates, so queues, filters and settings behave the same as on the phone.
 */
internal class WatchBridge private constructor(
    private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val messages: MessageClient by lazy { Wearable.getMessageClient(context) }
    private val audio = context.getSystemService(AudioManager::class.java)

    // Node ID to the elapsed-realtime of its last heartbeat.
    private val subscribers = mutableMapOf<String, Long>()
    private val connectLock = Mutex()
    private var browser: MediaBrowser? = null
    private var pushJob: Job? = null
    private var watchJobs: List<Job> = emptyList()

    // Browse results by media ID; the session resolves playback from the item it handed out.
    private val browsedItems = LruCache<String, MediaItem>(MAX_BROWSED_ITEMS)
    private var queueSignature: Int? = null
    private var queueRevision = 0L
    private var lastCommandSeq = 0L

    // Encoded artwork by key; the watch asks again for images it dropped from its own cache.
    private val artCache = LruCache<String, ByteArray>(MAX_CACHED_ART)

    // Few concurrent loads keep artwork from crowding state messages off the Bluetooth link.
    private val artLoads = Semaphore(MAX_ART_LOADS)

    private val playerListener =
        object : Player.Listener {
            override fun onEvents(
                player: Player,
                events: Player.Events,
            ) = schedulePush()
        }

    private var lastWakeAt = 0L

    /** Tells watches whose remote is closed that playback started, so they can open it. */
    fun onPlaybackStarted() {
        scope.launch {
            val now = SystemClock.elapsedRealtime()
            if (subscribers.isNotEmpty() || now - lastWakeAt < WAKE_INTERVAL_MS) return@launch
            lastWakeAt = now
            val nodes =
                try {
                    Wearable
                        .getCapabilityClient(context)
                        .getCapability(WearPaths.WATCH_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                        .await()
                        .nodes
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // Phones without Google Play services have no watch to wake.
                    Timber.tag(TAG).d(error, "No watch capability")
                    return@launch
                }
            nodes.forEach { send(it.id, WearPaths.WAKE, ByteArray(0)) }
        }
    }

    fun onMessage(
        nodeId: String,
        path: String,
        data: ByteArray,
    ) {
        scope.launch {
            try {
                handle(nodeId, path, data)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.tag(TAG).w(error, "Watch message %s failed", path)
            }
        }
    }

    private suspend fun handle(
        nodeId: String,
        path: String,
        data: ByteArray,
    ) {
        when (path) {
            WearPaths.HELLO -> {
                subscribers[nodeId] = SystemClock.elapsedRealtime()
                startWatching()
                val player = connect() ?: return send(nodeId, WearPaths.STATE, WearCodec.encode(WearNowPlaying()))
                send(nodeId, WearPaths.STATE, WearCodec.encode(nowPlaying(player)))
            }

            WearPaths.BYE -> {
                subscribers.remove(nodeId)
                if (subscribers.isEmpty()) stopWatching()
            }

            WearPaths.COMMAND -> {
                val command = WearCodec.decode<WearCommand>(data) ?: return
                subscribers[nodeId] = SystemClock.elapsedRealtime()
                startWatching()
                val player = connect() ?: return
                lastCommandSeq = maxOf(lastCommandSeq, command.seq)
                apply(player, command)
            }

            WearPaths.QUEUE_REQUEST -> {
                val player = connect() ?: return
                send(nodeId, WearPaths.QUEUE, WearCodec.encode(queue(player)))
            }

            WearPaths.BROWSE_REQUEST -> {
                val request = WearCodec.decode<WearBrowseRequest>(data) ?: return
                send(nodeId, WearPaths.BROWSE, WearCodec.encode(browse(request)))
            }

            WearPaths.ART_REQUEST -> {
                val request = WearCodec.decode<WearArtRequest>(data) ?: return
                val image = artCache.get(request.artKey) ?: artLoads.withPermit { artwork(request.artKey) } ?: return
                artCache.put(request.artKey, image)
                send(nodeId, WearPaths.ART, WearCodec.encodeArt(request.artKey, image))
            }
        }
    }

    // MusicService refuses bindings until startup finishes, so a failed or stalled connection is retried on the next message.
    private suspend fun connect(): MediaBrowser? =
        connectLock.withLock {
            browser?.takeIf { it.isConnected }?.let { return it }
            browser?.release()
            browser = null
            val future =
                MediaBrowser
                    .Builder(context, SessionToken(context, ComponentName(context, MusicService::class.java)))
                    .buildAsync()
            val connected =
                try {
                    withTimeoutOrNull(CONNECT_TIMEOUT_MS) { future.await() }
                } catch (error: CancellationException) {
                    MediaBrowser.releaseFuture(future)
                    throw error
                } catch (error: Exception) {
                    Timber.tag(TAG).w(error, "Watch media browser did not connect")
                    null
                }
            if (connected == null) {
                MediaBrowser.releaseFuture(future)
                return null
            }
            connected.addListener(playerListener)
            browser = connected
            connected
        }

    private fun startWatching() {
        if (watchJobs.isNotEmpty()) return
        watchJobs =
            listOf(
                scope.launch { SongLikeState.likedSongIds.drop(1).collect { schedulePush() } },
                // The live panel updates many times a second; the watch only needs changes, and counts down itself.
                scope.launch {
                    combine(SmartDj.state, SmartDj.live, SmartDj.nextStyle) { _, _, _ -> smartDj().copy(nextMixInMs = null) }
                        .distinctUntilChanged()
                        .drop(1)
                        .collect { schedulePush() }
                },
                scope.launch {
                    while (isActive) {
                        delay(EXPIRY_CHECK_MS)
                        val now = SystemClock.elapsedRealtime()
                        subscribers.entries.removeAll { now - it.value > WearPaths.SUBSCRIPTION_TIMEOUT_MS }
                        if (subscribers.isEmpty()) stopWatching()
                    }
                },
            )
    }

    private fun stopWatching() {
        val jobs = watchJobs
        watchJobs = emptyList()
        pushJob?.cancel()
        pushJob = null
        browser?.removeListener(playerListener)
        browser?.release()
        browser = null
        queueSignature = null
        browsedItems.evictAll()
        artCache.evictAll()
        jobs.forEach(Job::cancel)
    }

    // Player events arrive in bursts around a song change; one update per burst keeps the watch link quiet.
    private fun schedulePush() {
        if (subscribers.isEmpty()) return
        pushJob?.cancel()
        pushJob =
            scope.launch {
                delay(PUSH_DEBOUNCE_MS)
                val player = browser?.takeIf { it.isConnected } ?: return@launch
                val signature = queueSignature(player)
                if (signature != queueSignature) {
                    queueSignature = signature
                    queueRevision++
                }
                // The queue is only sent on request: a watch asks for it when the revision changes while its queue is open.
                val state = WearCodec.encode(nowPlaying(player))
                subscribers.keys.toList().forEach { node -> send(node, WearPaths.STATE, state) }
            }
    }

    private fun queueSignature(player: Player): Int {
        var hash = player.currentMediaItemIndex
        for (index in 0 until player.mediaItemCount) {
            hash = 31 * hash + player.getMediaItemAt(index).mediaId.hashCode()
        }
        return hash
    }

    private fun nowPlaying(player: Player): WearNowPlaying {
        val item = player.currentMediaItem
        val metadata = item?.mediaMetadata
        return WearNowPlaying(
            hasMedia = item != null,
            mediaId = item?.mediaId,
            title = metadata?.title?.toString(),
            artist = (metadata?.artist ?: metadata?.albumArtist)?.toString(),
            artKey = metadata?.artworkUri?.toString(),
            playing = player.playWhenReady,
            buffering = player.playbackState == Player.STATE_BUFFERING,
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: 0L,
            liked = item?.let { songId(it.mediaId) in SongLikeState.likedSongIds.value } == true,
            shuffle = player.shuffleModeEnabled,
            repeat =
                when (player.repeatMode) {
                    Player.REPEAT_MODE_ONE -> WearRepeatMode.ONE
                    Player.REPEAT_MODE_ALL -> WearRepeatMode.ALL
                    else -> WearRepeatMode.OFF
                },
            hasPrevious = item != null,
            hasNext = player.hasNextMediaItem(),
            queueIndex = player.currentMediaItemIndex,
            queueSize = player.mediaItemCount,
            queueRevision = queueRevision,
            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC),
            maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            ackSeq = lastCommandSeq,
            smartDj = smartDj(),
        )
    }

    private fun smartDj(): WearSmartDj {
        val state = SmartDj.state.value
        if (!state.active) return WearSmartDj()
        val live = SmartDj.live.value
        return WearSmartDj(
            active = true,
            mixing = state.transitionActive,
            beatmatch = SmartDj.mixMode == SmartDjMixMode.BEATMATCH,
            nextStyle = SmartDj.nextStyle.value?.name,
            plannedStyle = (if (state.transitionActive) live.style else live.plan?.style ?: live.style)?.name,
            nextMixInMs = live.nextMixInMs,
            canMixNow = live.canMixNow,
            bpm = live.current?.bpm?.roundToInt(),
            nextBpm = live.next?.bpm?.roundToInt(),
        )
    }

    private fun songId(mediaId: String): String =
        AutomotiveMediaIds.queueSong(mediaId)?.songId ?: AutomotiveMediaIds.songId(mediaId) ?: mediaId

    private fun queue(player: Player): WearQueue {
        val total = player.mediaItemCount
        val current = player.currentMediaItemIndex
        val offset = (current - WearCodec.QUEUE_WINDOW_BEFORE).coerceIn(0, (total - WearCodec.QUEUE_WINDOW_SIZE).coerceAtLeast(0))
        val end = minOf(total, offset + WearCodec.QUEUE_WINDOW_SIZE)
        return WearQueue(
            revision = queueRevision,
            currentIndex = current,
            offset = offset,
            total = total,
            items = (offset until end).map { player.getMediaItemAt(it).toEntry() },
        )
    }

    private fun apply(
        player: MediaBrowser,
        command: WearCommand,
    ) {
        when (command.type) {
            WearCommandType.PLAY -> {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }

            WearCommandType.PAUSE -> {
                player.pause()
            }

            WearCommandType.NEXT -> {
                player.seekToNext()
            }

            WearCommandType.PREVIOUS -> {
                player.seekToPrevious()
            }

            WearCommandType.SEEK -> {
                player.seekTo(command.positionMs.coerceAtLeast(0L))
            }

            WearCommandType.TOGGLE_LIKE -> {
                custom(player, MediaSessionConstants.CommandToggleLike)
            }

            WearCommandType.TOGGLE_SHUFFLE -> {
                custom(player, MediaSessionConstants.CommandToggleShuffle)
            }

            WearCommandType.CYCLE_REPEAT -> {
                custom(player, MediaSessionConstants.CommandToggleRepeat)
            }

            WearCommandType.VOLUME_UP, WearCommandType.VOLUME_DOWN -> {
                val steps = command.steps.coerceAtLeast(1) * if (command.type == WearCommandType.VOLUME_UP) 1 else -1
                val volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC) + steps
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume.coerceIn(0, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
                // Volume changes raise no player event; other commands are pushed by the player or like listeners.
                schedulePush()
            }

            WearCommandType.PLAY_QUEUE_INDEX -> {
                if (command.index !in 0 until player.mediaItemCount) return
                player.seekToDefaultPosition(command.index)
                player.play()
            }

            WearCommandType.SMART_DJ_TOGGLE -> {
                // Like the player menu: Smart DJ mixes the queue that is playing.
                if (SmartDj.state.value.active) SmartDj.stop() else SmartDj.start(SmartDjSource.PLAYLIST, null)
            }

            WearCommandType.SMART_DJ_MIX_NOW -> {
                SmartDj.mixNow()
            }

            WearCommandType.SMART_DJ_STYLE -> {
                SmartDj.chooseNextStyle(SmartDjTransitionStyle.entries.firstOrNull { it.name == command.mediaId })
            }

            WearCommandType.SMART_DJ_TOGGLE_BEATMATCH -> {
                SmartDj.mixMode = if (SmartDj.mixMode == SmartDjMixMode.BEATMATCH) SmartDjMixMode.SMART else SmartDjMixMode.BEATMATCH
                // The mode is a setting, not a flow, so the change is pushed here.
                schedulePush()
            }

            WearCommandType.PLAY_ITEM -> {
                val mediaId = command.mediaId ?: return
                player.setMediaItem(browsedItems.get(mediaId) ?: MediaItem.Builder().setMediaId(mediaId).build())
                player.prepare()
                player.play()
            }
        }
    }

    private fun custom(
        player: MediaBrowser,
        command: SessionCommand,
    ) {
        player.sendCustomCommand(command, Bundle.EMPTY)
    }

    private suspend fun browse(request: WearBrowseRequest): WearBrowsePage {
        val failed = WearBrowsePage(requestId = request.requestId, parentId = request.parentId, page = request.page, failed = true)
        val player = connect() ?: return failed
        return try {
            val requestedParent = request.parentId
            val params: LibraryParams?
            val parentId: String
            if (requestedParent == null) {
                // Like the car templates, the watch lists every root folder rather than the media browser's four tabs.
                params =
                    LibraryParams
                        .Builder()
                        .setExtras(Bundle().apply { putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, Int.MAX_VALUE) })
                        .build()
                val root = player.getLibraryRoot(params).await()
                parentId = root.value?.mediaId ?: AutomotiveMediaIds.ROOT
            } else {
                params = null
                parentId = requestedParent
            }
            val result = player.getChildren(parentId, request.page, WearCodec.BROWSE_PAGE_SIZE, params).await()
            if (result.resultCode != LibraryResult.RESULT_SUCCESS) return failed
            val items = result.value.orEmpty()
            items.forEach { browsedItems.put(it.mediaId, it) }
            WearBrowsePage(
                requestId = request.requestId,
                parentId = request.parentId,
                page = request.page,
                items = items.map { it.toEntry() },
                hasMore = items.size >= WearCodec.BROWSE_PAGE_SIZE,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Watch browse of %s failed", request.parentId)
            failed
        }
    }

    private fun MediaItem.toEntry(): WearMediaEntry {
        val metadata = mediaMetadata
        return WearMediaEntry(
            id = mediaId,
            title = (metadata.title ?: metadata.displayTitle)?.toString().orEmpty(),
            subtitle = (metadata.subtitle ?: metadata.artist)?.toString(),
            browsable = metadata.isBrowsable == true,
            playable = metadata.isPlayable == true,
            artKey = metadata.artworkUri?.toString(),
        )
    }

    private suspend fun artwork(artKey: String): ByteArray? {
        val request =
            ImageRequest
                .Builder(context)
                .data(artKey)
                .size(WearCodec.ART_SIZE_PX)
                .allowHardware(false)
                .build()
        val bitmap = (context.imageLoader.execute(request) as? SuccessResult)?.image?.toBitmap() ?: return null
        return withContext(Dispatchers.Default) {
            val side = minOf(bitmap.width, bitmap.height)
            val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
            val scaled = if (side > WearCodec.ART_SIZE_PX) square.scale(WearCodec.ART_SIZE_PX, WearCodec.ART_SIZE_PX) else square
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, ART_JPEG_QUALITY, out)
                out.toByteArray()
            }
        }
    }

    private suspend fun send(
        nodeId: String,
        path: String,
        data: ByteArray,
    ) {
        try {
            messages.sendMessage(nodeId, path, data).await()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).d(error, "Watch message %s to %s failed", path, nodeId)
        }
    }

    companion object {
        private const val TAG = "WatchBridge"
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val PUSH_DEBOUNCE_MS = 150L
        private const val EXPIRY_CHECK_MS = 15_000L
        private const val MAX_BROWSED_ITEMS = 400
        private const val ART_JPEG_QUALITY = 80
        private const val MAX_CACHED_ART = 64
        private const val MAX_ART_LOADS = 2
        private const val WAKE_INTERVAL_MS = 20_000L

        @Volatile
        private var instance: WatchBridge? = null

        fun get(context: Context): WatchBridge =
            instance ?: synchronized(this) {
                instance ?: WatchBridge(context.applicationContext).also { instance = it }
            }
    }
}
