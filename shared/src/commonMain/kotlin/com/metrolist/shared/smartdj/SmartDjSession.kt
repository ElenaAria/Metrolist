/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * What the Smart DJ players of all platforms have in common around a transition.
 */

package com.metrolist.shared.smartdj

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import kotlin.random.Random

/** Plans the transition of two songs once, so the plan does not change while it is watched. */
class SmartDjPlanCache {
    private var cached: Pair<String, SmartDjMixPlan>? = null

    /**
     * The transition from [outgoingId] into [incomingId], or null until both songs are analyzed.
     *
     * @param occurrence tells two plays of the same song apart
     */
    fun plan(
        occurrence: Long,
        outgoingId: String?,
        incomingId: String?,
        outgoingGainDb: Float,
        incomingGainDb: Float,
    ): SmartDjMixPlan? {
        val outgoing = SmartDj.Maps.get(outgoingId) ?: return null
        val incoming = SmartDj.Maps.get(incomingId) ?: return null
        val override = SmartDj.nextStyle.value
        val options = SmartDj.planOptions()
        val key = "$occurrence:$incomingId:${override?.name}:${SmartDj.mixMode.name}:${options.hashCode()}:$outgoingGainDb:$incomingGainDb"
        cached?.takeIf { it.first == key }?.let { return it.second }
        val plan =
            SmartDjPlanner.bestTransition(
                mode = SmartDj.mixMode,
                outgoing = outgoing,
                incoming = incoming,
                override = override,
                recent = SmartDj.recentStyles,
                roll = Random.nextDouble(),
                options = options,
                outgoingGainDb = outgoingGainDb,
                incomingGainDb = incomingGainDb,
            )
        cached = key to plan
        return plan
    }

    fun clear() {
        cached = null
    }
}

/**
 * The transition a player runs for this plan.
 *
 * @param onTime false when the fade starts away from its planned place
 */
fun SmartDjMixPlan.toTransition(
    prerollMs: Long,
    manual: Boolean = false,
    onTime: Boolean = true,
): SmartDjTransition =
    SmartDjTransition(
        fadeMs = fadeMs,
        prerollMs = prerollMs,
        bassSwap = bassSwap,
        echoOut = echoOut,
        genre = genre,
        incomingGain = incomingGain,
        // The loop is a build-up only at its planned place in the song.
        loopMs = if (onTime) loopMs else 0L,
        threeBand = threeBand,
        earlyBassSwap = earlyBassSwap,
        beatmatch = false,
        style = style,
        manual = manual,
        cueInMs = cueInMs,
        echoDelayMs = echoDelayMs,
        plannedTempo = tempo,
        plannedIncomingBpm = matchedIncomingBpm,
        swap = swap,
    )

/** What the live panel shows for a deck that plays [song]. */
fun smartDjDeckLive(
    song: SongItem,
    profile: SmartDjTrackProfile?,
    positionMs: Long,
    durationMs: Long,
    tempoFactor: Float,
): SmartDjDeckLive {
    // The whole-song map gives one stable grid; the live estimate moves while it learns, so it is only a fallback.
    val map = SmartDj.Maps.get(song.id)?.takeIf { it.hasGrid }
    val anchor = profile?.beatAnchorMs
    val period = profile?.beatPeriodMs
    val beat =
        when {
            map != null -> map.beatPosition(positionMs.toDouble())
            anchor == null || period == null || period <= 0.0 -> null
            profile.analyzedMs - positionMs !in -ANALYSIS_BEHIND_MS..ANALYSIS_AHEAD_MS -> null
            else -> (positionMs - anchor) / period
        }
    return SmartDjDeckLive(
        title = song.title,
        artists = song.artists.joinToString { it.name },
        bpm =
            map?.bpm
                ?: profile?.bpm?.takeIf { profile.confidence >= SmartDjPlanner.MIN_CONFIDENCE }
                ?: SmartDj.Tempos.get(song.id),
        beatPhase = beat?.mod(1.0)?.toFloat(),
        positionMs = positionMs.coerceAtLeast(0L),
        durationMs = durationMs.coerceAtLeast(0L),
        energy = profile?.takeIf { it.heardMs > 0L }?.let { ((it.recentEnergyDb - it.typicalEnergyDb + 12f) / 18f).coerceIn(0f, 1f) } ?: 0f,
        tempoFactor = tempoFactor,
    )
}

/**
 * The order in which the songs after the next one follow smoothly in tempo, key, energy and genre, judged by the
 * profiles of songs that were analyzed before. Unknown songs keep their place.
 *
 * @return the new order of all indices of [songIds], or null when it stays as it is
 */
fun smartDjFlowOrder(
    songIds: List<String>,
    currentIndex: Int,
): List<Int>? {
    val from = currentIndex + 2
    val until = minOf(songIds.size, from + FLOW_WINDOW)
    if (currentIndex < 0 || until - from < 2) return null
    val window = (from until until).toList()
    val profileOf = { index: Int -> SmartDj.Profiles.get(songIds[index]) }
    if (window.count { profileOf(it) != null } < 2) return null
    val ordered = SmartDjPlanner.orderForFlow(profileOf(currentIndex + 1), window, profileOf, useKey = Settings.shared.smartDjKeyMatching)
    if (ordered == window) return null
    return (0 until from).toList() + ordered + (until until songIds.size)
}

private const val FLOW_WINDOW = 6
private const val ANALYSIS_BEHIND_MS = 500L
private const val ANALYSIS_AHEAD_MS = 4_000L
