/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Lets guests on the same network ask for songs from their browser while a DJ performance runs. The address
 * carries a random token that only lives as long as the party, so nobody gets in without having seen the QR code.
 */

package com.metrolist.shared.smartdj

import com.metrolist.shared.deviceconnect.DeviceCrypto
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.smart_dj_party_page_ask
import com.metrolist.shared.generated.resources.smart_dj_party_page_asked
import com.metrolist.shared.generated.resources.smart_dj_party_page_empty
import com.metrolist.shared.generated.resources.smart_dj_party_page_failed
import com.metrolist.shared.generated.resources.smart_dj_party_page_full
import com.metrolist.shared.generated.resources.smart_dj_party_page_name
import com.metrolist.shared.generated.resources.smart_dj_party_page_now
import com.metrolist.shared.generated.resources.smart_dj_party_page_over
import com.metrolist.shared.generated.resources.smart_dj_party_page_search
import com.metrolist.shared.generated.resources.smart_dj_party_page_title
import com.metrolist.shared.generated.resources.smart_dj_party_page_twice
import com.metrolist.shared.generated.resources.smart_dj_party_page_waiting
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.remoteapi.ApiRequest
import com.metrolist.shared.remoteapi.ApiResponse
import com.metrolist.shared.remoteapi.RemoteApiServer
import com.metrolist.shared.remoteapi.remoteApiLanAddresses
import com.metrolist.shared.remoteapi.remoteApiSupported
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.state.GlobalYouTubeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import kotlin.time.TimeMark
import kotlin.time.TimeSource

sealed interface SmartDjPartyState {
    data object Off : SmartDjPartyState

    data object Starting : SmartDjPartyState

    /** Open under each of [links]; a computer with several networks has more than one. */
    data class Open(
        val links: List<String>,
    ) : SmartDjPartyState

    /** The server could not start, or this device is in no local network. */
    data object Failed : SmartDjPartyState
}

object SmartDjParty {
    val supported: Boolean get() = remoteApiSupported

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow<SmartDjPartyState>(SmartDjPartyState.Off)
    val state: StateFlow<SmartDjPartyState> = mutableState.asStateFlow()
    private var job: Job? = null

    /** Opens the party until [close] is called or the performance ends. */
    fun open() {
        val previous = job
        if (previous?.isActive == true) return
        job =
            scope.launch {
                previous?.join()
                mutableState.value = SmartDjPartyState.Starting
                val server = RemoteApiServer()
                val failed = MutableStateFlow(false)
                var end: SmartDjPartyState = SmartDjPartyState.Off
                try {
                    val token = DeviceCrypto.secureRandomBytes(TOKEN_BYTES).joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
                    val service = SmartDjPartyService(token, partyPage(), ::search)
                    val addresses = remoteApiLanAddresses()
                    if (addresses.isEmpty()) {
                        end = SmartDjPartyState.Failed
                        return@launch
                    }
                    val port = server.start(port = 0, allowNetwork = true, onFailure = { failed.value = true }, handler = service::handle)
                    mutableState.value = SmartDjPartyState.Open(addresses.map { "http://$it:$port/$token" })
                    val watch = launch { if (failed.first { it }) end = SmartDjPartyState.Failed }
                    val performance =
                        launch {
                            SmartDj.state.first { !it.active || it.source != SmartDjSource.PERFORMANCE }
                            watch.cancel()
                        }
                    watch.join()
                    performance.cancel()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    end = SmartDjPartyState.Failed
                } finally {
                    withContext(NonCancellable) { server.stop() }
                    mutableState.value = end
                }
            }
    }

    fun close() {
        job?.cancel()
    }

    private suspend fun search(query: String): List<SongItem> =
        BlockedContent.filterPlayableSongs(
            GlobalYouTubeRepository.instance
                .searchFiltered(query, SearchFilter.SONG)
                .items
                .filterIsInstance<SongItem>(),
        )

    private suspend fun partyPage(): String {
        val texts = buildJsonObject { PAGE_TEXTS.forEach { (key, text) -> put(key, getString(text)) } }
        // Inside a script, "<" could end it.
        return Res.readBytes(PAGE_FILE).decodeToString().replace(PAGE_TEXTS_MARK, texts.toString().replace("<", "\\u003c"))
    }

    private const val TOKEN_BYTES = 10
    private const val PAGE_FILE = "files/smart_dj_party.html"
    private const val PAGE_TEXTS_MARK = "\"%TEXTS%\""
    private val PAGE_TEXTS: Map<String, StringResource> =
        mapOf(
            "title" to Res.string.smart_dj_party_page_title,
            "now" to Res.string.smart_dj_party_page_now,
            "waiting" to Res.string.smart_dj_party_page_waiting,
            "name" to Res.string.smart_dj_party_page_name,
            "search" to Res.string.smart_dj_party_page_search,
            "ask" to Res.string.smart_dj_party_page_ask,
            "asked" to Res.string.smart_dj_party_page_asked,
            "twice" to Res.string.smart_dj_party_page_twice,
            "full" to Res.string.smart_dj_party_page_full,
            "empty" to Res.string.smart_dj_party_page_empty,
            "failed" to Res.string.smart_dj_party_page_failed,
            "over" to Res.string.smart_dj_party_page_over,
        )
}

/** Answers the guests of one party. A guest can only ask for songs that a search of this party has found. */
internal class SmartDjPartyService(
    private val token: String,
    private val page: String,
    private val search: suspend (String) -> List<SongItem>,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private class Guest(
        val searches: ArrayDeque<TimeMark> = ArrayDeque(),
    )

    private val lock = Mutex()
    private val found = linkedMapOf<String, SongItem>()
    private val guests = linkedMapOf<String, Guest>()

    suspend fun handle(request: ApiRequest): ApiResponse {
        val device = request.remoteAddress?.takeIf { request.fromLocalNetwork } ?: return ApiResponse(FORBIDDEN)
        val path = request.path.removePrefix("/").trimEnd('/')
        if (path != token && !path.startsWith("$token/")) return ApiResponse(NOT_FOUND)
        return when (request.method to path.removePrefix(token)) {
            "GET" to "" -> ApiResponse(OK, page, PAGE_HEADERS, html = true)
            "GET" to "/state" -> ApiResponse(OK, state().toString(), NO_STORE)
            "POST" to "/search" -> search(device, request)
            "POST" to "/ask" -> ask(device, request)
            else -> ApiResponse(NOT_FOUND)
        }
    }

    private fun state(): JsonObject =
        buildJsonObject {
            SmartDj.live.value.current
                ?.let { put("now", listOf(it.title, it.artists).filter(String::isNotBlank).joinToString(" – ")) }
            putJsonArray("waiting") {
                SmartDj.wishes.value.forEach { wish ->
                    add(
                        buildJsonObject {
                            put("title", wish.song.title)
                            put("artist", wish.song.artists.joinToString { it.name })
                            wish.guest?.let { put("guest", it) }
                        },
                    )
                }
            }
        }

    private suspend fun search(
        device: String,
        request: ApiRequest,
    ): ApiResponse {
        val query = request.fields()?.text("q", MAX_QUERY) ?: return ApiResponse(BAD_REQUEST)
        val allowed =
            lock.withLock {
                val guest = guests.getOrPut(device) { Guest() }
                while (guests.size > MAX_GUESTS) guests.remove(guests.keys.first())
                while (guest.searches.firstOrNull()?.let { it.elapsedNow().inWholeSeconds >= 60 } == true) guest.searches.removeFirst()
                (guest.searches.size < SEARCHES_PER_MINUTE).also { if (it) guest.searches.addLast(clock.markNow()) }
            }
        if (!allowed) return ApiResponse(TOO_MANY)
        val songs =
            try {
                search(query).take(MAX_RESULTS)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return ApiResponse(UNAVAILABLE)
            }
        lock.withLock {
            songs.forEach {
                found.remove(it.id)
                found[it.id] = it
            }
            while (found.size > MAX_FOUND) found.remove(found.keys.first())
        }
        val body =
            buildJsonArray {
                songs.forEach { song ->
                    add(
                        buildJsonObject {
                            put("id", song.id)
                            put("title", song.title)
                            put("artist", song.artists.joinToString { it.name })
                            song.thumbnail?.takeIf { it.startsWith("https://") }?.let { put("image", it) }
                        },
                    )
                }
            }
        return ApiResponse(OK, body.toString(), NO_STORE)
    }

    private suspend fun ask(
        device: String,
        request: ApiRequest,
    ): ApiResponse {
        val fields = request.fields() ?: return ApiResponse(BAD_REQUEST)
        val id = fields.text("id", MAX_QUERY) ?: return ApiResponse(BAD_REQUEST)
        return lock.withLock {
            val song = found[id] ?: return@withLock ApiResponse(NOT_FOUND)
            val wishes = SmartDj.wishes.value
            when {
                wishes.any { it.song.id == id } -> ApiResponse(CONFLICT)
                wishes.size >= MAX_WISHES || wishes.count { it.guestDevice == device } >= WISHES_PER_GUEST -> ApiResponse(TOO_MANY)
                SmartDj.wish(SmartDjWish(song, fields.text("name", MAX_NAME), device)) -> ApiResponse(OK)
                else -> ApiResponse(UNAVAILABLE)
            }
        }
    }

    private suspend fun ApiRequest.fields(): JsonObject? =
        readBody()?.takeIf { it.length <= MAX_BODY }?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

    private fun JsonObject.text(
        key: String,
        limit: Int,
    ): String? =
        (get(key) as? JsonPrimitive)
            ?.contentOrNull
            ?.filterNot { it.isISOControl() }
            ?.trim()
            ?.take(limit)
            ?.ifEmpty { null }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val TOO_MANY = 429
        const val UNAVAILABLE = 503

        const val MAX_BODY = 2_000
        const val MAX_QUERY = 100
        const val MAX_NAME = 24
        const val MAX_RESULTS = 12
        const val MAX_FOUND = 600
        const val MAX_GUESTS = 200
        const val MAX_WISHES = 30
        const val WISHES_PER_GUEST = 3
        const val SEARCHES_PER_MINUTE = 20

        val NO_STORE = mapOf("Cache-Control" to "no-store")
        val PAGE_HEADERS =
            NO_STORE +
                mapOf(
                    "Content-Security-Policy" to
                        "default-src 'none'; img-src https:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
                        "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
                    "Referrer-Policy" to "no-referrer",
                    "X-Content-Type-Options" to "nosniff",
                )
    }
}
