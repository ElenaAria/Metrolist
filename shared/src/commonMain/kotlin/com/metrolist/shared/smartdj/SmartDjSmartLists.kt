/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Smart lists: playlists built from the songs Smart DJ analyzed, by tempo, energy, genre family and key.
 */

package com.metrolist.shared.smartdj

/** Loudness of a song relative to the other analyzed songs. */
enum class SmartDjEnergy { CALM, MEDIUM, HIGH }

/**
 * @property minBpm lowest tempo, or null for no limit; half and double time count, so 160 BPM also takes 80
 * @property genres genre families to take, or empty for all
 * @property compatibleWith a key the songs must sit next to on the Camelot wheel, or null
 */
data class SmartDjListRule(
    val minBpm: Double? = null,
    val maxBpm: Double? = null,
    val genres: Set<SmartDjGenre> = emptySet(),
    val energy: SmartDjEnergy? = null,
    val compatibleWith: SmartDjKey? = null,
)

/** Ready-made smart lists. */
enum class SmartDjListPreset(
    val rule: SmartDjListRule,
) {
    RUN(SmartDjListRule(minBpm = 150.0, maxBpm = 180.0, energy = SmartDjEnergy.HIGH)),
    WORKOUT(SmartDjListRule(minBpm = 120.0, maxBpm = 150.0, energy = SmartDjEnergy.HIGH)),
    PARTY(SmartDjListRule(minBpm = 115.0, maxBpm = 132.0, genres = setOf(SmartDjGenre.ELECTRONIC, SmartDjGenre.POP, SmartDjGenre.HIP_HOP))),
    FOCUS(SmartDjListRule(minBpm = 60.0, maxBpm = 110.0, energy = SmartDjEnergy.CALM)),
    CHILL(SmartDjListRule(genres = setOf(SmartDjGenre.CHILL, SmartDjGenre.UNSTEADY), energy = SmartDjEnergy.CALM)),
}

object SmartDjSmartLists {
    const val MAX_SONGS = 100

    /** Below this many analyzed songs the energy thirds say little, so energy is not filtered. */
    private const val MIN_SONGS_FOR_ENERGY = 9

    /**
     * Song IDs matching [rule], ordered so each step is smooth, at most [limit] of them.
     *
     * @param profiles analyzed songs by ID, in the order they were analyzed
     */
    fun build(
        profiles: Map<String, SmartDjSongProfile>,
        rule: SmartDjListRule,
        limit: Int = MAX_SONGS,
    ): List<String> {
        val thresholds = energyThresholds(profiles.values)
        val matching = profiles.filter { (_, profile) -> matches(profile, rule, thresholds) }.keys.toList()
        // The most recently analyzed songs first, then ordered for a smooth flow.
        val picked = matching.takeLast(limit)
        return SmartDjPlanner.orderForFlow(null, picked, profiles::get, useKey = true)
    }

    fun matches(
        profile: SmartDjSongProfile,
        rule: SmartDjListRule,
        thresholds: Pair<Float, Float>?,
    ): Boolean {
        if (rule.minBpm != null || rule.maxBpm != null) {
            val bpm = profile.bpm ?: return false
            val low = rule.minBpm ?: 0.0
            val high = rule.maxBpm ?: Double.MAX_VALUE
            if (listOf(bpm, bpm * 2, bpm / 2).none { it in low..high }) return false
        }
        if (rule.genres.isNotEmpty() && profile.genre !in rule.genres) return false
        val energy = rule.energy
        if (energy != null && thresholds != null && energyOf(profile, thresholds) != energy) return false
        val key = rule.compatibleWith
        if (key != null) {
            val own = profile.key ?: return false
            if (!own.isCompatibleWith(key)) return false
        }
        return true
    }

    /** Loudness splitting the analyzed songs into thirds, or null when there are too few to tell. */
    fun energyThresholds(profiles: Collection<SmartDjSongProfile>): Pair<Float, Float>? {
        if (profiles.size < MIN_SONGS_FOR_ENERGY) return null
        val sorted = profiles.map { it.energyDb }.sorted()
        return sorted[sorted.size / 3] to sorted[sorted.size * 2 / 3]
    }

    private fun energyOf(
        profile: SmartDjSongProfile,
        thresholds: Pair<Float, Float>,
    ): SmartDjEnergy =
        when {
            profile.energyDb < thresholds.first -> SmartDjEnergy.CALM
            profile.energyDb >= thresholds.second -> SmartDjEnergy.HIGH
            else -> SmartDjEnergy.MEDIUM
        }
}
