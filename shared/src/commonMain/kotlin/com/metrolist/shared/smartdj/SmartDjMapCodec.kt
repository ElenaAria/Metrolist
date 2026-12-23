/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Song maps as text, so an analyzed song is known again in the next session.
 */

package com.metrolist.shared.smartdj

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

/** Where encoded maps are kept; both calls may block. */
interface SmartDjMapStore {
    fun load(videoId: String): String?

    fun save(
        videoId: String,
        map: String,
    )
}

object SmartDjMapCodec {
    /** Raise it when the analysis changes, so older maps are made again. */
    private const val VERSION = 1

    @Serializable
    private data class Section(
        val start: Long,
        val end: Long,
        val kind: Int,
        val level: Float,
        val energy: Float,
        val drums: Float,
    )

    // Loudness and beats are whole tenths, which keeps a map at a few kilobytes.
    @Serializable
    private data class Song(
        val version: Int,
        val duration: Long,
        val bpm: Double?,
        val confidence: Float,
        val anchor: Double?,
        val firstAudio: Long,
        val introEnd: Long,
        val outroStart: Long,
        val lastAudio: Long,
        val drop: Long?,
        val typicalEnergy: Float,
        val energy: List<Int>,
        val vocal: List<Int>,
        val bass: Float,
        val onsets: Float,
        val stability: Float,
        val chorus: Long?,
        val tonic: Int?,
        val minor: Boolean,
        val keyConfidence: Float,
        val beats: List<Int>?,
        val downbeat: Int?,
        val sections: List<Section>,
    )

    fun encode(map: SmartDjSongMap): String =
        Json.encodeToString(
            Song.serializer(),
            Song(
                version = VERSION,
                duration = map.durationMs,
                bpm = map.bpm,
                confidence = map.confidence,
                anchor = map.beatAnchorMs,
                firstAudio = map.firstAudioMs,
                introEnd = map.introEndMs,
                outroStart = map.outroStartMs,
                lastAudio = map.lastAudioMs,
                drop = map.dropMs,
                typicalEnergy = map.typicalEnergyDb,
                energy = map.energyDb.tenths(),
                vocal = map.vocalDb.tenths(),
                bass = map.bassShare,
                onsets = map.onsetDensity,
                stability = map.tempoStability,
                chorus = map.chorusMs,
                tonic = map.key?.tonic,
                minor = map.key?.minor == true,
                keyConfidence = map.keyConfidence,
                beats = map.beatTimes?.tenths(),
                downbeat = map.downbeat,
                sections = map.sections.map { Section(it.startMs, it.endMs, it.kind.ordinal, it.level, it.energyDb, it.drums) },
            ),
        )

    /** The map in [text], or null when it is damaged or from another version of the analysis. */
    fun decode(text: String): SmartDjSongMap? {
        val song =
            try {
                Json.decodeFromString(Song.serializer(), text)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (song.version != VERSION) return null
        val sections =
            song.sections.map {
                val kind = SmartDjSectionKind.entries.getOrNull(it.kind) ?: return null
                SmartDjSection(it.start, it.end, kind, it.level, it.energy, it.drums)
            }
        return SmartDjSongMap(
            durationMs = song.duration,
            bpm = song.bpm,
            confidence = song.confidence,
            beatAnchorMs = song.anchor,
            firstAudioMs = song.firstAudio,
            introEndMs = song.introEnd,
            outroStartMs = song.outroStart,
            lastAudioMs = song.lastAudio,
            dropMs = song.drop,
            typicalEnergyDb = song.typicalEnergy,
            energyDb = song.energy.fromTenths(),
            vocalDb = song.vocal.fromTenths(),
            bassShare = song.bass,
            onsetDensity = song.onsets,
            tempoStability = song.stability,
            chorusMs = song.chorus,
            key = song.tonic?.let { SmartDjKey(it, song.minor) },
            keyConfidence = song.keyConfidence,
            beatTimes = song.beats?.fromTenths(),
            downbeat = song.downbeat,
            sections = sections,
        )
    }

    private fun FloatArray.tenths(): List<Int> = map { (it * 10).roundToInt() }

    private fun List<Int>.fromTenths(): FloatArray = FloatArray(size) { this[it] / 10f }
}
