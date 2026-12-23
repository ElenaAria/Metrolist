package com.asteri.wear.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object WearPaths {
    const val PREFIX = "/asteri"

    /** Watch to phone: subscribe to updates, repeated as a heartbeat while the watch app is visible. */
    const val HELLO = "$PREFIX/hello"

    /** Watch to phone: stop sending updates. */
    const val BYE = "$PREFIX/bye"
    const val COMMAND = "$PREFIX/command"
    const val STATE = "$PREFIX/state"
    const val QUEUE_REQUEST = "$PREFIX/queue/get"
    const val QUEUE = "$PREFIX/queue"
    const val BROWSE_REQUEST = "$PREFIX/browse/get"
    const val BROWSE = "$PREFIX/browse"
    const val ART_REQUEST = "$PREFIX/art/get"
    const val ART = "$PREFIX/art"

    /** Phone to watch: playback started, so a closed remote may open itself. */
    const val WAKE = "$PREFIX/wake"

    /** Declared by the phone app in `android_wear_capabilities`. */
    const val PHONE_CAPABILITY = "asteri_phone"

    /** Declared by the watch app, so the phone can find it when playback starts. */
    const val WATCH_CAPABILITY = "asteri_watch"

    /** The phone stops sending updates when no heartbeat arrives for this long. */
    const val SUBSCRIPTION_TIMEOUT_MS = 75_000L
    const val HEARTBEAT_INTERVAL_MS = 25_000L
}

@Serializable
enum class WearRepeatMode { OFF, ONE, ALL }

@Serializable
data class WearNowPlaying(
    val hasMedia: Boolean = false,
    val mediaId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artKey: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val liked: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: WearRepeatMode = WearRepeatMode.OFF,
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val queueRevision: Long = 0L,
    val volume: Int = 0,
    val maxVolume: Int = 0,
    /** The [WearCommand.seq] of the last command the phone applied before taking this snapshot. */
    val ackSeq: Long = 0L,
    val smartDj: WearSmartDj = WearSmartDj(),
)

/** Smart DJ on the phone; styles are the names of the phone's transition styles. */
@Serializable
data class WearSmartDj(
    val active: Boolean = false,
    val mixing: Boolean = false,
    val beatmatch: Boolean = false,
    /** The style the user picked for the next transition, or null for automatic. */
    val nextStyle: String? = null,
    /** The style Smart DJ plans for the next transition, or the one that is playing. */
    val plannedStyle: String? = null,
    /** Time until the next transition when the snapshot was taken. */
    val nextMixInMs: Long? = null,
    val canMixNow: Boolean = false,
    val bpm: Int? = null,
    val nextBpm: Int? = null,
)

@Serializable
enum class WearCommandType {
    PLAY,
    PAUSE,
    NEXT,
    PREVIOUS,
    SEEK,
    TOGGLE_LIKE,
    TOGGLE_SHUFFLE,
    CYCLE_REPEAT,
    VOLUME_UP,
    VOLUME_DOWN,
    PLAY_QUEUE_INDEX,
    PLAY_ITEM,
    SMART_DJ_TOGGLE,
    SMART_DJ_MIX_NOW,

    /** [WearCommand.mediaId] carries the style name, or null for automatic. */
    SMART_DJ_STYLE,
    SMART_DJ_TOGGLE_BEATMATCH,
}

@Serializable
data class WearCommand(
    val type: WearCommandType,
    val positionMs: Long = 0L,
    val index: Int = -1,
    val mediaId: String? = null,
    /** Increases with every command a watch sends, so it can drop snapshots taken before its latest command. */
    val seq: Long = 0L,
    /** Volume steps for [WearCommandType.VOLUME_UP] and [WearCommandType.VOLUME_DOWN]; bezel turns are batched. */
    val steps: Int = 1,
)

@Serializable
data class WearMediaEntry(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val browsable: Boolean = false,
    val playable: Boolean = false,
    val artKey: String? = null,
)

@Serializable
data class WearQueue(
    val revision: Long = 0L,
    val currentIndex: Int = -1,
    /** Queue index of the first entry in [items]; long queues are sent as a window around the current song. */
    val offset: Int = 0,
    val total: Int = 0,
    val items: List<WearMediaEntry> = emptyList(),
)

@Serializable
data class WearBrowseRequest(
    val requestId: Long,
    /** Null asks for the library root. */
    val parentId: String? = null,
    val page: Int = 0,
)

@Serializable
data class WearBrowsePage(
    val requestId: Long,
    val parentId: String? = null,
    val page: Int = 0,
    val items: List<WearMediaEntry> = emptyList(),
    val hasMore: Boolean = false,
    val failed: Boolean = false,
)

@Serializable
data class WearArtRequest(
    val artKey: String,
)

object WearCodec {
    const val BROWSE_PAGE_SIZE = 40
    const val QUEUE_WINDOW_BEFORE = 10
    const val QUEUE_WINDOW_SIZE = 100

    /** Artwork is square JPEG of at most this many pixels per side. */
    const val ART_SIZE_PX = 200

    val json =
        Json {
            // The phone and the watch are updated separately, so either may be newer than the other.
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = false
        }

    inline fun <reified T> encode(value: T): ByteArray = json.encodeToString(value).encodeToByteArray()

    inline fun <reified T> decode(bytes: ByteArray): T? =
        try {
            json.decodeFromString<T>(bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            null
        }

    /** Artwork messages carry the key's UTF-8 length (2 bytes), the key, then the image bytes. */
    fun encodeArt(
        artKey: String,
        image: ByteArray,
    ): ByteArray {
        val key = artKey.encodeToByteArray()
        require(key.size <= 0xFFFF)
        return byteArrayOf((key.size shr 8).toByte(), key.size.toByte()) + key + image
    }

    fun decodeArt(bytes: ByteArray): Pair<String, ByteArray>? {
        if (bytes.size < 2) return null
        val length = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (bytes.size < 2 + length) return null
        return bytes.copyOfRange(2, 2 + length).decodeToString() to bytes.copyOfRange(2 + length, bytes.size)
    }
}
