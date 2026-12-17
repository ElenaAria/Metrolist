/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Remote Device Connect links through a relay. Paired devices that cannot reach each other
 * on the local network meet in a relay mailbox derived from their pair secret. The relay only
 * forwards frames; the usual handshake, pair proofs and encryption run end to end on top.
 */

package com.metrolist.shared.deviceconnect

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal const val DEVICE_CONNECT_RELAY_HOST = "relay"
internal const val DEVICE_CONNECT_RELAY_PAIRED_FRAME = "{\"relay\":\"paired\"}"
private val RELAY_MAILBOX_LABEL = "asteri-device-connect-relay-v1".encodeToByteArray()
private const val RELAY_PING_INTERVAL_MS = 20_000L
private val RELAY_RETRY_INITIAL = 2.seconds
private val RELAY_RETRY_MAX = 2.minutes

/** The device with the smaller ID dials as the Device Connect initiator; the other responds. */
internal enum class DeviceConnectRelaySide(
    val wireName: String,
) {
    INITIATOR("a"),
    RESPONDER("b"),
}

internal data class DeviceConnectRelayTarget(
    val peerDeviceId: String,
    val side: DeviceConnectRelaySide,
    val url: String,
)

internal fun deviceConnectRelaySide(
    localDeviceId: String,
    peerDeviceId: String,
): DeviceConnectRelaySide = if (localDeviceId < peerDeviceId) DeviceConnectRelaySide.INITIATOR else DeviceConnectRelaySide.RESPONDER

/** Both devices derive the same mailbox from their pair secret; the relay cannot reverse it. */
internal fun deviceConnectRelayMailbox(pairSecret: ByteArray): String =
    DeviceCrypto.hmacSha256(pairSecret, RELAY_MAILBOX_LABEL).joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }

/**
 * Accepts the worker address as shown by Cloudflare (`https://…`) or as a WebSocket URL and returns
 * its `wss://` form. Plain `ws://` and `http://` are accepted only when [allowInsecure] is set.
 */
internal fun normalizeDeviceConnectRelayUrl(
    value: String,
    allowInsecure: Boolean,
): String? {
    val trimmed = value.trim().trimEnd('/')
    val separator = trimmed.indexOf("://")
    if (separator <= 0) return null
    val secure =
        when (trimmed.substring(0, separator).lowercase()) {
            "wss", "https" -> true
            "ws", "http" -> false
            else -> return null
        }
    if (!secure && !allowInsecure) return null
    val rest = trimmed.substring(separator + 3)
    val host = rest.substringBefore('/').substringBefore(':')
    if (host.isBlank() || rest.any { it.isWhitespace() || it == '?' || it == '#' || it == '@' || it == '\\' }) return null
    return (if (secure) "wss://" else "ws://") + rest
}

internal fun deviceConnectRelayEndpoint(
    baseUrl: String,
    mailbox: String,
    side: DeviceConnectRelaySide,
): String = "$baseUrl/v1/rendezvous/$mailbox?side=${side.wireName}"

/**
 * Keeps one waiting relay socket per paired device while that device has no live link. When both
 * devices are waiting, the relay pairs the sockets and [onPaired] runs a normal Device Connect
 * session over it until the session closes.
 */
internal class DeviceConnectRelayRendezvous(
    private val scope: CoroutineScope,
    private val createClient: () -> HttpClient,
    private val hasLiveLink: (peerDeviceId: String) -> Flow<Boolean>,
    private val onPaired: suspend (target: DeviceConnectRelayTarget, channel: DeviceChannel) -> Unit,
    private val log: (message: String, error: Throwable?) -> Unit,
) {
    private val mutex = Mutex()
    private val jobs = mutableMapOf<DeviceConnectRelayTarget, Job>()
    private var baseClient: HttpClient? = null
    private var client: HttpClient? = null

    suspend fun sync(targets: Collection<DeviceConnectRelayTarget>) {
        val stopped =
            mutex.withLock {
                val wanted = targets.toSet()
                val removed = jobs.keys.filter { it !in wanted }
                val stoppedJobs = removed.mapNotNull { jobs.remove(it) }
                for (target in wanted) {
                    if (target in jobs) continue
                    jobs[target] = scope.launch { run(target) }
                }
                stoppedJobs
            }
        stopped.forEach { it.cancelAndJoin() }
        if (targets.isEmpty()) closeClient()
    }

    suspend fun stop() = sync(emptyList())

    private suspend fun closeClient() {
        val closing =
            mutex.withLock {
                if (jobs.isNotEmpty()) return
                listOfNotNull(client, baseClient).also {
                    client = null
                    baseClient = null
                }
            }
        closing.forEach { it.close() }
    }

    private suspend fun relayClient(): HttpClient =
        mutex.withLock {
            client ?: run {
                // Pings keep idle waiting sockets alive through NAT and detect dead links after network changes.
                val base = createClient().also { baseClient = it }
                base.config { install(WebSockets) { pingIntervalMillis = RELAY_PING_INTERVAL_MS } }.also { client = it }
            }
        }

    private suspend fun run(target: DeviceConnectRelayTarget) {
        var retryDelay = RELAY_RETRY_INITIAL
        val peer = target.peerDeviceId
        while (currentCoroutineContext().isActive) {
            hasLiveLink(peer).first { live -> !live }
            val session =
                try {
                    relayClient().webSocketSession { url(target.url) }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    log("Relay unavailable for $peer; retrying in $retryDelay: ${error.message}", error)
                    delay(retryDelay)
                    retryDelay = nextRetryDelay(retryDelay)
                    continue
                }
            val paired =
                try {
                    awaitPairing(session, peer)
                } catch (error: CancellationException) {
                    withContext(NonCancellable) { session.closeQuietly() }
                    throw error
                }
            if (!paired) {
                session.closeQuietly()
                delay(retryDelay)
                retryDelay = nextRetryDelay(retryDelay)
                continue
            }
            retryDelay = RELAY_RETRY_INITIAL
            log("Relay paired with $peer as ${target.side.name.lowercase()}.", null)
            onPaired(target, RelayDeviceChannel(session))
        }
    }

    /** Waits for the relay to pair this socket. A local link to the same device ends the wait. */
    private suspend fun awaitPairing(
        session: ClientWebSocketSession,
        peer: String,
    ): Boolean =
        coroutineScope {
            val watcher =
                launch {
                    hasLiveLink(peer).first { live -> live }
                    session.closeQuietly()
                }
            try {
                val frame = session.incoming.receiveCatching().getOrNull()
                (frame as? Frame.Text)?.readText() == DEVICE_CONNECT_RELAY_PAIRED_FRAME
            } finally {
                watcher.cancel()
            }
        }

    private fun nextRetryDelay(current: Duration): Duration = minOf(current * 2, RELAY_RETRY_MAX)
}

private class RelayDeviceChannel(
    private val session: ClientWebSocketSession,
) : DeviceChannel {
    override val remoteHost: String = DEVICE_CONNECT_RELAY_HOST

    override val incoming: Flow<String> =
        flow {
            for (frame in session.incoming) {
                if (frame is Frame.Text) emit(frame.readText())
            }
        }

    override suspend fun send(text: String) {
        session.send(Frame.Text(text))
    }

    override suspend fun close() {
        session.closeQuietly()
    }
}

private suspend fun ClientWebSocketSession.closeQuietly() {
    try {
        close()
    } catch (error: Exception) {
        if (error is CancellationException) throw error
    }
}
