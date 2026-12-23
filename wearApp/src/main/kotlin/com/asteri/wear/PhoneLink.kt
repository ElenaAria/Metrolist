package com.asteri.wear

import android.content.Context
import android.graphics.BitmapFactory
import android.os.HandlerThread
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.asteri.wear.protocol.WearArtRequest
import com.asteri.wear.protocol.WearBrowsePage
import com.asteri.wear.protocol.WearBrowseRequest
import com.asteri.wear.protocol.WearCodec
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import com.asteri.wear.protocol.WearNowPlaying
import com.asteri.wear.protocol.WearPaths
import com.asteri.wear.protocol.WearQueue
import com.asteri.wear.protocol.WearRepeatMode
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class LinkStatus {
    SEARCHING,
    NO_PHONE,

    /** A phone is connected, but no Asteri with the same signature answers on it. */
    NO_ANSWER,
    CONNECTED,
}

/** A state the phone reported, with the watch's clock reading when it arrived so the position can advance locally. */
data class TimedNowPlaying(
    val state: WearNowPlaying,
    val receivedAt: Long,
) {
    fun positionAt(now: Long): Long {
        val elapsed = if (state.playing && !state.buffering) now - receivedAt else 0L
        val position = state.positionMs + elapsed
        return if (state.durationMs > 0) position.coerceIn(0L, state.durationMs) else position.coerceAtLeast(0L)
    }
}

class PhoneLink private constructor(
    context: Context,
) : MessageClient.OnMessageReceivedListener {
    // Messages are decoded on their own thread so JSON and images never stall the UI.
    private val listenerThread = HandlerThread("PhoneLink").apply { start() }
    private val messages =
        Wearable.getMessageClient(
            context,
            Wearable.WearableOptions
                .Builder()
                .setLooper(listenerThread.looper)
                .build(),
        )
    private val capabilities = Wearable.getCapabilityClient(context)
    private val nodes = Wearable.getNodeClient(context)

    private val _status = MutableStateFlow(LinkStatus.SEARCHING)
    val status: StateFlow<LinkStatus> = _status.asStateFlow()
    private val _nowPlaying = MutableStateFlow<TimedNowPlaying?>(null)
    val nowPlaying: StateFlow<TimedNowPlaying?> = _nowPlaying.asStateFlow()
    private val _queue = MutableStateFlow<WearQueue?>(null)
    val queue: StateFlow<WearQueue?> = _queue.asStateFlow()
    private val _artwork = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val artwork: StateFlow<Map<String, ImageBitmap>> = _artwork.asStateFlow()

    private val browseWaiters = ConcurrentHashMap<Long, CompletableDeferred<WearBrowsePage>>()
    private val nextRequestId = AtomicLong()

    @Volatile
    private var phoneNode: String? = null
    private var scope: CoroutineScope? = null

    // Commands update the screen at once; snapshots the phone took before the latest command are held back briefly.
    private val nextSeq = AtomicLong()

    @Volatile
    private var lastSentAt = 0L
    private var heldState: Job? = null

    @Volatile
    private var queueWatchers = 0

    private var pendingVolumeSteps = 0
    private var volumeFlush: Job? = null

    // Artwork is fetched a few images at a time, newest request first, so the visible rows load before old ones.
    private val artLock = Any()
    private val artPending = ArrayDeque<String>()
    private val artInFlight = mutableMapOf<String, Long>()

    /** Keeps the phone subscribed while the calling scope is active, which the activity ties to being visible. */
    suspend fun run(scope: CoroutineScope) {
        this.scope = scope
        messages.addListener(this).await()
        var unanswered = 0
        try {
            while (true) {
                val node = phoneNode ?: findPhone()
                if (node == null) {
                    _status.value = LinkStatus.NO_PHONE
                    delay(SEARCH_RETRY_MS)
                    continue
                }
                if (!sendTo(node, WearPaths.HELLO, ByteArray(0))) {
                    phoneNode = null
                    _status.value = LinkStatus.NO_PHONE
                    delay(SEARCH_RETRY_MS)
                    continue
                }
                if (_status.value != LinkStatus.CONNECTED) {
                    // Wait for the phone to answer, then fall back to the heartbeat interval.
                    delay(HELLO_RETRY_MS)
                    if (_status.value != LinkStatus.CONNECTED) {
                        unanswered++
                        if (unanswered >= MAX_UNANSWERED) {
                            _status.value = LinkStatus.NO_ANSWER
                            phoneNode = null
                        }
                        continue
                    }
                }
                unanswered = 0
                delay(WearPaths.HEARTBEAT_INTERVAL_MS)
            }
        } finally {
            withContext(NonCancellable) {
                phoneNode?.let { sendTo(it, WearPaths.BYE, ByteArray(0)) }
                messages.removeListener(this@PhoneLink)
            }
            this.scope = null
            synchronized(artLock) {
                artPending.clear()
                artInFlight.clear()
            }
            _status.value = LinkStatus.SEARCHING
        }
    }

    private suspend fun findPhone(): String? =
        try {
            // The capability can be missing for a while after the phone app was updated. Any connected phone is asked
            // then; the message only reaches an Asteri with the same signature.
            val found =
                capabilities
                    .getCapability(WearPaths.PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                    .await()
                    .nodes
                    .ifEmpty { nodes.connectedNodes.await() }
            (found.firstOrNull { it.isNearby } ?: found.firstOrNull())?.id?.also { phoneNode = it }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.sourceNodeId != phoneNode) phoneNode = event.sourceNodeId
        when (event.path) {
            WearPaths.STATE -> {
                val state = WearCodec.decode<WearNowPlaying>(event.data) ?: return
                _status.value = LinkStatus.CONNECTED
                heldState?.cancel()
                val stale = state.ackSeq < nextSeq.get() && SystemClock.elapsedRealtime() - lastSentAt < ACK_WAIT_MS
                if (stale) {
                    // A newer snapshot normally follows; if the command was lost, this one still shows up.
                    heldState =
                        scope?.launch {
                            delay(ACK_WAIT_MS)
                            applyState(state)
                        }
                } else {
                    applyState(state)
                }
            }

            WearPaths.QUEUE -> {
                _queue.value = WearCodec.decode<WearQueue>(event.data) ?: return
            }

            WearPaths.BROWSE -> {
                val page = WearCodec.decode<WearBrowsePage>(event.data) ?: return
                browseWaiters.remove(page.requestId)?.complete(page)
            }

            WearPaths.ART -> {
                val (key, bytes) = WearCodec.decodeArt(event.data) ?: return
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.apply { prepareToDraw() }?.asImageBitmap()
                synchronized(artLock) { artInFlight.remove(key) }
                if (bitmap != null) {
                    _artwork.update { current ->
                        // Keeps the most recent images; a dropped one is requested again when it is shown.
                        val trimmed =
                            if (current.size >= MAX_ARTWORK) {
                                current.entries.drop(current.size - MAX_ARTWORK + 1).associate { it.toPair() }
                            } else {
                                current
                            }
                        trimmed + (key to bitmap)
                    }
                }
                pumpArt()
            }
        }
    }

    private fun applyState(state: WearNowPlaying) {
        _nowPlaying.value = TimedNowPlaying(state, SystemClock.elapsedRealtime())
        state.artKey?.let(::requestArt)
        if (queueWatchers > 0 && state.hasMedia && _queue.value?.revision != state.queueRevision) requestQueue()
    }

    fun command(command: WearCommand) {
        val seq = nextSeq.incrementAndGet()
        lastSentAt = SystemClock.elapsedRealtime()
        predict(command)
        send(WearPaths.COMMAND, WearCodec.encode(command.copy(seq = seq)))
    }

    /** Turns of the bezel arrive in quick bursts; they are shown at once and sent to the phone as one command. */
    fun adjustVolume(step: Int) {
        val timed = _nowPlaying.value ?: return
        val state = timed.state
        if (state.maxVolume <= 0) return
        _nowPlaying.value = timed.copy(state = state.copy(volume = (state.volume + step).coerceIn(0, state.maxVolume)))
        pendingVolumeSteps += step
        if (volumeFlush?.isActive == true) return
        volumeFlush =
            scope?.launch {
                delay(VOLUME_BATCH_MS)
                val steps = pendingVolumeSteps
                pendingVolumeSteps = 0
                if (steps == 0) return@launch
                val type = if (steps > 0) WearCommandType.VOLUME_UP else WearCommandType.VOLUME_DOWN
                val seq = nextSeq.incrementAndGet()
                lastSentAt = SystemClock.elapsedRealtime()
                sendTo(phoneNode ?: return@launch, WearPaths.COMMAND, WearCodec.encode(WearCommand(type, seq = seq, steps = abs(steps))))
            }
    }

    // Shows the expected result of a command before the phone confirms it over Bluetooth.
    private fun predict(command: WearCommand) {
        val timed = _nowPlaying.value ?: return
        val now = SystemClock.elapsedRealtime()
        val state = timed.state
        val position = timed.positionAt(now)
        val predicted =
            when (command.type) {
                WearCommandType.PLAY -> {
                    state.copy(playing = true, positionMs = position)
                }

                WearCommandType.PAUSE -> {
                    state.copy(playing = false, positionMs = position)
                }

                WearCommandType.SEEK -> {
                    state.copy(positionMs = command.positionMs)
                }

                WearCommandType.TOGGLE_LIKE -> {
                    state.copy(liked = !state.liked)
                }

                WearCommandType.TOGGLE_SHUFFLE -> {
                    state.copy(shuffle = !state.shuffle)
                }

                WearCommandType.CYCLE_REPEAT -> {
                    val next =
                        when (state.repeat) {
                            WearRepeatMode.OFF -> WearRepeatMode.ALL
                            WearRepeatMode.ALL -> WearRepeatMode.ONE
                            WearRepeatMode.ONE -> WearRepeatMode.OFF
                        }
                    state.copy(repeat = next)
                }

                WearCommandType.NEXT -> {
                    queueSong(state, state.queueIndex + 1) ?: state.copy(positionMs = 0L)
                }

                // Like the phone, Previous restarts the song after its first few seconds.
                WearCommandType.PREVIOUS -> {
                    if (position > RESTART_THRESHOLD_MS) {
                        state.copy(positionMs = 0L)
                    } else {
                        queueSong(state, state.queueIndex - 1) ?: state.copy(positionMs = 0L)
                    }
                }

                WearCommandType.PLAY_QUEUE_INDEX -> {
                    queueSong(state, command.index)?.copy(playing = true) ?: return
                }

                WearCommandType.SMART_DJ_TOGGLE -> {
                    state.copy(smartDj = state.smartDj.copy(active = !state.smartDj.active))
                }

                WearCommandType.SMART_DJ_STYLE -> {
                    state.copy(smartDj = state.smartDj.copy(nextStyle = command.mediaId))
                }

                WearCommandType.SMART_DJ_TOGGLE_BEATMATCH -> {
                    state.copy(smartDj = state.smartDj.copy(beatmatch = !state.smartDj.beatmatch))
                }

                WearCommandType.SMART_DJ_MIX_NOW -> {
                    state.copy(smartDj = state.smartDj.copy(mixing = true, canMixNow = false))
                }

                else -> {
                    return
                }
            }
        _nowPlaying.value = TimedNowPlaying(predicted, now)
    }

    private fun queueSong(
        state: WearNowPlaying,
        index: Int,
    ): WearNowPlaying? {
        // With shuffle on, the next song follows the shuffle order rather than the listed one.
        if (state.shuffle) return null
        val queue = _queue.value ?: return null
        val entry = queue.items.getOrNull(index - queue.offset) ?: return null
        return state.copy(
            mediaId = entry.id,
            title = entry.title,
            artist = entry.subtitle,
            artKey = entry.artKey,
            positionMs = 0L,
            durationMs = 0L,
            liked = false,
            queueIndex = index,
        )
    }

    /** Call while a screen shows the queue; the queue is only transferred while one does. */
    fun watchQueue(watching: Boolean) {
        queueWatchers = (queueWatchers + if (watching) 1 else -1).coerceAtLeast(0)
        if (watching) requestQueue()
    }

    fun requestQueue() = send(WearPaths.QUEUE_REQUEST, ByteArray(0))

    fun requestArt(artKey: String) {
        if (artKey in _artwork.value) return
        synchronized(artLock) {
            if (artKey in artInFlight) return
            artPending.remove(artKey)
            artPending.addLast(artKey)
            while (artPending.size > MAX_PENDING_ART) artPending.removeFirst()
        }
        pumpArt()
    }

    /** Drops a request for a row that scrolled away before its image was sent for. */
    fun cancelArt(artKey: String) {
        synchronized(artLock) { artPending.remove(artKey) }
    }

    private fun pumpArt() {
        val toSend = mutableListOf<String>()
        synchronized(artLock) {
            val now = SystemClock.elapsedRealtime()
            artInFlight.entries.removeAll { now - it.value > ART_TIMEOUT_MS }
            while (artInFlight.size < MAX_ART_IN_FLIGHT && artPending.isNotEmpty()) {
                val key = artPending.removeLast()
                if (key in _artwork.value) continue
                artInFlight[key] = now
                toSend += key
            }
        }
        toSend.forEach { send(WearPaths.ART_REQUEST, WearCodec.encode(WearArtRequest(it))) }
    }

    suspend fun browse(
        parentId: String?,
        page: Int,
    ): WearBrowsePage? {
        val node = phoneNode ?: return null
        val requestId = nextRequestId.incrementAndGet()
        val waiter = CompletableDeferred<WearBrowsePage>()
        browseWaiters[requestId] = waiter
        return try {
            if (!sendTo(node, WearPaths.BROWSE_REQUEST, WearCodec.encode(WearBrowseRequest(requestId, parentId, page)))) return null
            withTimeoutOrNull(BROWSE_TIMEOUT_MS) { waiter.await() }?.takeUnless { it.failed }
        } finally {
            browseWaiters.remove(requestId)
        }
    }

    private fun send(
        path: String,
        data: ByteArray,
    ) {
        val node = phoneNode ?: return
        scope?.launch { sendTo(node, path, data) }
    }

    private suspend fun sendTo(
        node: String,
        path: String,
        data: ByteArray,
    ): Boolean =
        try {
            messages.sendMessage(node, path, data).await()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }

    companion object {
        @Volatile
        private var instance: PhoneLink? = null

        /** One link per process, so its listener thread outlives activity recreation. */
        fun get(context: Context): PhoneLink =
            instance ?: synchronized(this) {
                instance ?: PhoneLink(context.applicationContext).also { instance = it }
            }

        private const val SEARCH_RETRY_MS = 5_000L
        private const val HELLO_RETRY_MS = 4_000L
        private const val MAX_UNANSWERED = 3
        private const val BROWSE_TIMEOUT_MS = 20_000L
        private const val ACK_WAIT_MS = 2_000L
        private const val VOLUME_BATCH_MS = 120L
        private const val RESTART_THRESHOLD_MS = 3_000L
        private const val MAX_ARTWORK = 60
        private const val MAX_PENDING_ART = 12
        private const val MAX_ART_IN_FLIGHT = 2
        private const val ART_TIMEOUT_MS = 6_000L
    }
}
