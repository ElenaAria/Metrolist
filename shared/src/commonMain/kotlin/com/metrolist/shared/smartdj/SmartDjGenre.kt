/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * A rough genre family guessed from a song map, and the mixing rules Smart DJ applies to it. The guess
 * uses only audio features (tempo, its stability, bass share, onset density, loudness); it is a mixing
 * hint, not a catalogue label.
 */

package com.metrolist.shared.smartdj

enum class SmartDjGenre {
    /** House, techno, EDM, trance: steady four-on-the-floor tempo around 115..150 BPM. */
    ELECTRONIC,

    /** Hip-hop and trap: heavy low end, often 70..100 BPM or half-time 130..170 BPM. */
    HIP_HOP,

    /** Pop and dance pop: steady tempo without the electronic or hip-hop traits. */
    POP,

    /** Unsteady tempo: arabesk, Turkish pop with live takes, acoustic or rubato material. */
    UNSTEADY,

    /** Rock and metal: dense onsets carried by drums and guitars more than by sub bass. */
    ROCK,

    /** R&B, soul, lo-fi and chill: slow, sparse, soft. */
    CHILL,
    ;

    /** Mixing rules for this family. */
    val rules: SmartDjGenreRules
        get() =
            when (this) {
                ELECTRONIC -> {
                    SmartDjGenreRules(
                        minBlendBeats = 16,
                        maxBlendBeats = 64,
                        beatmatch = true,
                        earlyBassSwap = false,
                        preferred = SmartDjTransitionStyle.BLEND,
                    )
                }

                HIP_HOP -> {
                    SmartDjGenreRules(
                        minBlendBeats = 8,
                        maxBlendBeats = 16,
                        beatmatch = true,
                        earlyBassSwap = true,
                        preferred = SmartDjTransitionStyle.CUT,
                    )
                }

                POP -> {
                    SmartDjGenreRules(
                        minBlendBeats = 16,
                        maxBlendBeats = 32,
                        beatmatch = true,
                        earlyBassSwap = false,
                        preferred = SmartDjTransitionStyle.BLEND,
                    )
                }

                UNSTEADY -> {
                    SmartDjGenreRules(
                        minBlendBeats = 0,
                        maxBlendBeats = 0,
                        beatmatch = false,
                        earlyBassSwap = false,
                        preferred = SmartDjTransitionStyle.ECHO_OUT,
                    )
                }

                ROCK -> {
                    SmartDjGenreRules(
                        minBlendBeats = 8,
                        maxBlendBeats = 16,
                        beatmatch = false,
                        earlyBassSwap = false,
                        preferred = SmartDjTransitionStyle.CUT,
                    )
                }

                CHILL -> {
                    SmartDjGenreRules(
                        minBlendBeats = 0,
                        maxBlendBeats = 0,
                        beatmatch = false,
                        earlyBassSwap = false,
                        preferred = SmartDjTransitionStyle.BLEND,
                    )
                }
            }

    companion object {
        const val STEADY_TEMPO = 0.67f
        private const val CLUB_SECTION_MS = 20_000L

        private fun djFriendly(map: SmartDjSongMap): Boolean =
            map.introEndMs - map.firstAudioMs >= CLUB_SECTION_MS || map.lastAudioMs - map.outroStartMs >= CLUB_SECTION_MS

        fun classify(map: SmartDjSongMap): SmartDjGenre {
            val bpm = map.bpm ?: return if (map.typicalEnergyDb < -24f) CHILL else UNSTEADY
            val steady = map.hasGrid && map.tempoStability >= STEADY_TEMPO
            if (!steady) return UNSTEADY
            val heavyBass = map.bassShare >= 0.35f
            // Hip-hop needs a dominant low end; a bass-heavy pop song at the same tempo stays pop.
            val subHeavy = map.bassShare >= 0.45f
            val denseOnsets = map.onsetDensity >= 2.6f
            return when {
                subHeavy && bpm in 130.0..175.0 && map.tempoStability < 0.9f && map.onsetDensity < 2.2f -> HIP_HOP

                subHeavy && bpm in 70.0..100.0 -> HIP_HOP

                // Club tracks are built for DJs: a long beat-only intro or outro sets them apart from dance pop.
                bpm in 115.0..152.0 && map.tempoStability >= 0.8f && map.confidence >= 0.5f && !denseOnsets &&
                    djFriendly(map) -> ELECTRONIC

                denseOnsets && !heavyBass && bpm >= 95.0 -> ROCK

                bpm < 95.0 && map.onsetDensity < 1.6f -> CHILL

                else -> POP
            }
        }
    }
}

/**
 * @property minBlendBeats shortest blend in beats; 0 means time-based long fades instead of beats
 * @property maxBlendBeats longest blend in beats
 * @property beatmatch whether tempo matching suits the family
 * @property earlyBassSwap swap the low end early and quickly, so heavy 808s never overlap
 */
data class SmartDjGenreRules(
    val minBlendBeats: Int,
    val maxBlendBeats: Int,
    val beatmatch: Boolean,
    val earlyBassSwap: Boolean,
    val preferred: SmartDjTransitionStyle,
)
