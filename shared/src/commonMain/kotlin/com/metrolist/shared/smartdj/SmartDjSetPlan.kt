/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * What the user asks of a DJ performance beyond single mixes: its mood and length, songs that must play, and
 * sets that were liked enough to be kept.
 */

package com.metrolist.shared.smartdj

import com.metrolist.shared.model.SongItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** How the energy of a set develops. */
enum class SmartDjMood {
    /** Climbs, breathes and climbs again; with a length it warms up, peaks and lets go at the end. */
    JOURNEY,

    /** High energy from the start, with songs that follow each other faster. */
    PARTY,

    /** Calm songs with room, and no hard effects. */
    CHILL,

    /** Starts calm and ends at the peak. */
    RISE,

    /** Starts high and ends calm. */
    WIND_DOWN,
}

/**
 * The set the user ordered.
 *
 * @property minutes length of the set, or null to go on until it is stopped
 */
data class SmartDjSetPlan(
    val mood: SmartDjMood = SmartDjMood.JOURNEY,
    val minutes: Int? = null,
) {
    val lengthMs: Long? get() = minutes?.let { it * 60_000L }

    /** Factor on how long songs play. */
    val pace: Double
        get() =
            when (mood) {
                SmartDjMood.PARTY -> 0.85
                SmartDjMood.CHILL -> 1.3
                SmartDjMood.JOURNEY, SmartDjMood.RISE, SmartDjMood.WIND_DOWN -> 1.0
            }

    /** The energy the set wants after [playedMs], as [SmartDjPerformance.energy] measures it, or null to follow its waves. */
    fun energyAt(playedMs: Long): Double? {
        val done = (playedMs.toDouble() / (lengthMs ?: OPEN_LENGTH_MS)).coerceIn(0.0, 1.0)
        return when (mood) {
            SmartDjMood.JOURNEY -> if (minutes == null) null else curve(done, 0.0 to 0.45, 0.7 to 0.85, 1.0 to 0.5)
            SmartDjMood.PARTY -> curve(done, 0.0 to 0.7, 0.15 to 0.9, 1.0 to 0.9)
            SmartDjMood.CHILL -> 0.2
            SmartDjMood.RISE -> curve(done, 0.0 to 0.25, 1.0 to 0.95)
            SmartDjMood.WIND_DOWN -> curve(done, 0.0 to 0.85, 1.0 to 0.2)
        }
    }

    private fun curve(
        at: Double,
        vararg points: Pair<Double, Double>,
    ): Double {
        val after = points.firstOrNull { it.first >= at } ?: return points.last().second
        val before = points.last { it.first <= at }
        if (after.first == before.first) return after.second
        return before.second + (after.second - before.second) * (at - before.first) / (after.first - before.first)
    }

    companion object {
        val LENGTHS: List<Int?> = listOf(null, 30, 60, 90, 120)

        /** A set without an end rises or falls over this time and then stays there. */
        private const val OPEN_LENGTH_MS = 45 * 60_000L
    }
}

/** A song that has to play in this set, asked for by the user or by a [guest] of the party. */
data class SmartDjWish(
    val song: SongItem,
    val guest: String? = null,
    /** Tells the wishes of different devices apart. */
    val guestDevice: String? = null,
)

/** A song the performance means to play, and how it comes in. */
data class SmartDjProgramEntry(
    val song: SongItem,
    val style: SmartDjTransitionStyle,
    val reasons: List<SmartDjMixReason>,
)

/** Where a performance stands and what it means to do next. Only the first entry is settled; the others can still change. */
data class SmartDjProgram(
    val entries: List<SmartDjProgramEntry> = emptyList(),
    val playedMs: Long = 0L,
    /** The set ends with the song that is playing. */
    val lastSong: Boolean = false,
)

/** A song of a kept set with the mix that led out of it, or null when it was skipped or the last one. */
@Serializable
data class SmartDjSetSong(
    val song: SongItem,
    /** The audio the mix was planned for; its moments fit no other recording. */
    val audioId: String,
    val mix: SmartDjMixPlan? = null,
)

@Serializable
data class SmartDjSavedSet(
    val id: Long,
    val name: String,
    val songs: List<SmartDjSetSong>,
)

/** Keeps every stored set as it was written, so one this version cannot read is not lost when another is saved. */
object SmartDjSavedSetCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(stored: String): List<SmartDjSavedSet> =
        elements(stored).mapNotNull { runCatching { json.decodeFromJsonElement<SmartDjSavedSet>(it) }.getOrNull() }

    fun add(
        stored: String,
        set: SmartDjSavedSet,
    ): String = JsonArray(elements(stored) + json.encodeToJsonElement(set)).toString()

    fun remove(
        stored: String,
        id: Long,
    ): String =
        JsonArray(
            elements(stored).filterNot { element ->
                runCatching { json.decodeFromJsonElement<SmartDjSavedSet>(element).id }.getOrNull() == id
            },
        ).toString()

    private fun elements(stored: String): List<JsonElement> =
        runCatching { json.parseToJsonElement(stored) as? JsonArray }.getOrNull().orEmpty()
}

/** The song as a kept set needs it, without what belongs to a playlist, an account or the moment. */
internal fun SongItem.forSet(): SongItem =
    SongItem(
        id = id,
        title = title,
        thumbnail = thumbnail,
        artists = artists,
        album = album,
        duration = duration,
        isExplicit = isExplicit,
        musicVideoType = musicVideoType,
        isUploaded = isUploaded,
        isLocal = isLocal,
    )
