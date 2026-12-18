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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SmartDjState(
    val active: Boolean = false,
    val source: SmartDjSource = SmartDjSource.RECOMMENDATIONS,
    val seed: SongItem? = null,
    val transitionActive: Boolean = false,
    val lastTempoBpm: Double? = null,
    val lastTempoMatched: Boolean = false,
)

object SmartDj {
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
    ) {
        mutableState.value = SmartDjState(active = true, source = source, seed = seed)
        activeSnapshot = true
    }

    fun stop() {
        mutableState.value = SmartDjState()
        activeSnapshot = false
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
