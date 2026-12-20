/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * What Smart DJ remembers between sessions: a compact profile of each analyzed song for queue ordering,
 * and what it learned from the user's own corrections.
 */

package com.metrolist.shared.smartdj

import kotlin.math.abs

/** The parts of a song map that queue ordering needs, small enough to keep for hundreds of songs. */
data class SmartDjSongProfile(
    val bpm: Double?,
    val key: SmartDjKey?,
    val energyDb: Float,
    val genre: SmartDjGenre,
) {
    fun encode(): String =
        "${bpm?.let {
            (it * 10).toLong()
        } ?: ""},${key?.let { it.tonic * 2 + if (it.minor) 1 else 0 } ?: ""},${(energyDb * 10).toInt()},${genre.ordinal}"

    companion object {
        fun from(map: SmartDjSongMap): SmartDjSongProfile =
            SmartDjSongProfile(
                bpm = map.bpm.takeIf { map.hasGrid },
                key = map.key.takeIf { map.keyConfidence >= SmartDjPlanner.MIN_KEY_CONFIDENCE },
                energyDb = map.typicalEnergyDb,
                genre = map.genre,
            )

        fun decode(value: String): SmartDjSongProfile? {
            val parts = value.split(',')
            if (parts.size != 4) return null
            val key = parts[1].toIntOrNull()?.let { SmartDjKey(it / 2, it % 2 == 1) }
            return SmartDjSongProfile(
                bpm = parts[0].toLongOrNull()?.let { it / 10.0 },
                key = key,
                energyDb = (parts[2].toIntOrNull() ?: return null) / 10f,
                genre = SmartDjGenre.entries.getOrNull(parts[3].toIntOrNull() ?: return null) ?: return null,
            )
        }
    }

    /**
     * How rough the step from this song to [next] is. Tempo, key and energy changes count, and so does a
     * change of genre family, so a set flows instead of jumping between moods.
     */
    fun stepCost(
        next: SmartDjSongProfile,
        useKey: Boolean,
    ): Double {
        var cost = 0.0
        val a = bpm
        val b = next.bpm
        if (a != null && b != null) {
            val folded = listOf(b, b * 2, b / 2).minOf { abs(it - a) / a }
            cost += folded * 100.0
        } else {
            cost += 6.0
        }
        val ka = key
        val kb = next.key
        if (useKey && ka != null && kb != null) cost += ka.distanceTo(kb) * 2.5
        cost += abs(energyDb - next.energyDb) * 0.6
        if (genre != next.genre) cost += 4.0
        return cost
    }
}

/**
 * What Smart DJ learned from the user: per genre and style weights that rise when the user picks a
 * style and fall when they skip out of one, how much earlier than planned they like to mix, and
 * whether they prefer shorter or longer fades.
 */
data class SmartDjLearningState(
    val weights: Map<String, Float> = emptyMap(),
    val mixOutBiasMs: Long = 0L,
    val fadeScale: Float = 1f,
) {
    fun weight(
        genre: SmartDjGenre,
        style: SmartDjTransitionStyle,
    ): Float = weights["${genre.ordinal}:${style.ordinal}"] ?: 1f

    fun reward(
        genre: SmartDjGenre,
        style: SmartDjTransitionStyle,
        amount: Float,
    ): SmartDjLearningState {
        val key = "${genre.ordinal}:${style.ordinal}"
        val updated = ((weights[key] ?: 1f) + amount).coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        return copy(weights = weights + (key to updated))
    }

    /** Moves the bias a third of the way towards how much earlier the user started a mix by hand. */
    fun earlierMix(byMs: Long): SmartDjLearningState =
        copy(mixOutBiasMs = (mixOutBiasMs + (byMs.coerceIn(0L, MAX_BIAS_MS) - mixOutBiasMs) / 3).coerceIn(0L, MAX_BIAS_MS))

    fun scaleFades(factor: Float): SmartDjLearningState = copy(fadeScale = (fadeScale * factor).coerceIn(MIN_FADE_SCALE, MAX_FADE_SCALE))

    fun encode(): String =
        weights.entries.joinToString(";") { (key, value) -> "$key=${(value * 100).toInt()}" } +
            "|$mixOutBiasMs|${(fadeScale * 100).toInt()}"

    companion object {
        const val MIN_WEIGHT = 0.2f
        const val MAX_WEIGHT = 3f
        const val MAX_BIAS_MS = 12_000L
        const val MIN_FADE_SCALE = 0.8f
        const val MAX_FADE_SCALE = 1.25f

        fun decode(value: String): SmartDjLearningState {
            if (value.isBlank()) return SmartDjLearningState()
            val parts = value.split('|')
            val weights =
                parts
                    .getOrNull(0)
                    .orEmpty()
                    .split(';')
                    .mapNotNull { entry ->
                        val key = entry.substringBefore('=', "")
                        val weight = entry.substringAfter('=', "").toIntOrNull()
                        if (key.isBlank() || weight == null) null else key to (weight / 100f).coerceIn(MIN_WEIGHT, MAX_WEIGHT)
                    }.toMap()
            return SmartDjLearningState(
                weights = weights,
                mixOutBiasMs = parts.getOrNull(1)?.toLongOrNull()?.coerceIn(0L, MAX_BIAS_MS) ?: 0L,
                fadeScale = (parts.getOrNull(2)?.toIntOrNull()?.div(100f) ?: 1f).coerceIn(MIN_FADE_SCALE, MAX_FADE_SCALE),
            )
        }
    }
}
