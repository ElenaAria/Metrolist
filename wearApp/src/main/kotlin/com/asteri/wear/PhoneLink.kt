package com.asteri.wear

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.asteri.wear.protocol.WearArtRequest
import com.asteri.wear.protocol.WearBrowsePage
import com.asteri.wear.protocol.WearBrowseRequest
import com.asteri.wear.protocol.WearCodec
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearNowPlaying
import com.asteri.wear.protocol.WearPaths
import com.asteri.wear.protocol.WearQueue
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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

enum class LinkStatus { SEARCHING, NO_PHONE, CONNECTED }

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

class PhoneLink(
    context: Context,
) : MessageClient.OnMessageReceivedListener {
    private val messages = Wearable.getMessageClient(context)
    private val capabilities = Wearable.getCapabilityClient(context)

    private val _status = MutableStateFlow(LinkStatus.SEARCHING)
    val status: StateFlow<LinkStatus> = _status.asStateFlow()
    private val _nowPlaying = MutableStateFlow<TimedNowPlaying?>(null)
    val nowPlaying: StateFlow<TimedNowPlaying?> = _nowPlaying.asStateFlow()
    private val _queue = MutableStateFlow<WearQueue?>(null)
    val queue: StateFlow<WearQueue?> = _queue.asStateFlow()
    private val _artwork = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val artwork: StateFlow<Map<String, ImageBitmap>> = _artwork.asStateFlow()

    private val requestedArt = ConcurrentHashMap.newKeySet<String>()
    private val browseWaiters = ConcurrentHashMap<Long, CompletableDeferred<WearBrowsePage>>()
    private val nextRequestId = AtomicLong()

    @Volatile
    private var phoneNode: String? = null
    private var scope: CoroutineScope? = null

    /** Keeps the phone subscribed while the calling scope is active, which the activity ties to being visible. */
    suspend fun run(scope: CoroutineScope) {
        this.scope = scope
        messages.addListener(this).await()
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
                    if (_status.value != LinkStatus.CONNECTED) continue
                }
                delay(WearPaths.HEARTBEAT_INTERVAL_MS)
            }
        } finally {
            withContext(NonCancellable) {
                phoneNode?.let { sendTo(it, WearPaths.BYE, ByteArray(0)) }
                messages.removeListener(this@PhoneLink)
            }
            this.scope = null
            _status.value = LinkStatus.SEARCHING
        }
    }

    private suspend fun findPhone(): String? =
        try {
            val nodes = capabilities.getCapability(WearPaths.PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await().nodes
            (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id?.also { phoneNode = it }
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
                _nowPlaying.value = TimedNowPlaying(state, SystemClock.elapsedRealtime())
                _status.value = LinkStatus.CONNECTED
                state.artKey?.let(::requestArt)
                val queue = _queue.value
                if (state.hasMedia && (queue == null || queue.revision != state.queueRevision)) requestQueue()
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
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() ?: return
                _artwork.update { current ->
                    // Keeps the most recent images; a dropped one is requested again when it is shown.
                    val trimmed =
                        if (current.size >= MAX_ARTWORK) {
                            current.entries.drop(current.size - MAX_ARTWORK + 1).associate { it.toPair() }
                        } else {
                            current
                        }
                    if (trimmed !== current) requestedArt.retainAll(trimmed.keys + key)
                    trimmed + (key to bitmap)
                }
            }
        }
    }

    fun command(command: WearCommand) = send(WearPaths.COMMAND, WearCodec.encode(command))

    fun requestQueue() = send(WearPaths.QUEUE_REQUEST, ByteArray(0))

    fun requestArt(artKey: String) {
        if (artKey in _artwork.value || !requestedArt.add(artKey)) return
        send(WearPaths.ART_REQUEST, WearCodec.encode(WearArtRequest(artKey)))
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

    private companion object {
        const val SEARCH_RETRY_MS = 5_000L
        const val HELLO_RETRY_MS = 4_000L
        const val BROWSE_TIMEOUT_MS = 20_000L
        const val MAX_ARTWORK = 60
    }
}
