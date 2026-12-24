/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * The effects a user plays live by holding a button: repeats of the last beats, and the horns DJs put on top.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.sin

/** An effect that sounds as long as it is held. */
enum class SmartDjUserEffect {
    /** Repeats the last four beats. */
    LOOP,

    /** Repeats the last quarter of a beat. */
    STUTTER,

    /** A tone that rises and falls. */
    SIREN,

    /** An air horn. */
    HORN,
}

/**
 * Plays [SmartDjUserEffect]s on one deck. A repeat covers whole beats and the song runs on underneath, so the beat
 * stays where it was, both when the repeat begins and when the song comes back.
 */
internal class SmartDjPads(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private var slice = FloatArray(0)
    private var sliceFrames = 0
    private var slicePosition = 0
    private var repeated: SmartDjUserEffect? = null
    private var repeatLevel = 0f

    private var tone: SmartDjUserEffect? = null
    private var toneLevel = 0f
    private var toneFrames = 0L
    private val phases = DoubleArray(HORN_HZ.size)

    /** True while something of an effect is still heard. */
    val isPlaying: Boolean get() = repeatLevel > 0f || toneLevel > 0f

    /**
     * Repeats the song in [work] while a repeat is held.
     *
     * @param history the newest audio of the song, interleaved in a ring that ends with this block
     * @param historyWrite where the next sample of the ring goes
     * @param historyFilled how many samples of the ring are filled
     */
    fun repeat(
        work: FloatArray,
        frames: Int,
        effect: SmartDjUserEffect?,
        beatMs: Double,
        history: ShortArray,
        historyWrite: Int,
        historyFilled: Int,
    ) {
        val wanted = effect.takeIf { it == SmartDjUserEffect.LOOP || it == SmartDjUserEffect.STUTTER }
        if (wanted != null && wanted != repeated) capture(wanted, frames, beatMs, history, historyWrite, historyFilled)
        if (sliceFrames == 0) return
        val step = 1f / (REPEAT_RAMP_SECONDS * sampleRate)
        for (i in 0 until frames) {
            repeatLevel = if (wanted != null) minOf(1f, repeatLevel + step) else maxOf(0f, repeatLevel - step)
            for (c in 0 until channels) {
                val at = i * channels + c
                work[at] += (slice[slicePosition * channels + c] - work[at]) * repeatLevel
            }
            slicePosition++
            if (slicePosition == sliceFrames) slicePosition = 0
        }
        if (repeatLevel == 0f) {
            repeated = null
            sliceFrames = 0
        }
    }

    private fun capture(
        effect: SmartDjUserEffect,
        blockFrames: Int,
        beatMs: Double,
        history: ShortArray,
        historyWrite: Int,
        historyFilled: Int,
    ) {
        repeated = effect
        slicePosition = 0
        val seam = (SEAM_SECONDS * sampleRate).toInt()
        val available = historyFilled / channels - blockFrames - seam
        val beats = if (effect == SmartDjUserEffect.LOOP) LOOP_BEATS else STUTTER_BEATS
        var length = beats * beatMs / 1_000 * sampleRate
        // Half as many beats still keep the beat when the song has not been heard for long enough.
        while (length > available && length > seam * 4) length /= 2
        sliceFrames = length.toInt()
        if (sliceFrames > available || sliceFrames < seam * 2) {
            sliceFrames = 0
            return
        }
        if (slice.size < sliceFrames * channels) slice = FloatArray(sliceFrames * channels)
        val ring = history.size
        val end = historyWrite - blockFrames * channels
        val start = end - sliceFrames * channels

        fun sample(at: Int): Float = history[(at % ring + ring) % ring] / 32768f
        for (i in 0 until sliceFrames * channels) slice[i] = sample(start + i)
        // The end of the slice fades into what came before its start, so going around does not click.
        for (i in 0 until seam) {
            val t = (i + 1f) / (seam + 1)
            for (c in 0 until channels) {
                val at = (sliceFrames - seam + i) * channels + c
                slice[at] = slice[at] * (1 - t) + sample(start + (i - seam) * channels + c) * t
            }
        }
    }

    /** Adds a held horn or siren to [work], which steps back a little for it. */
    fun sound(
        work: FloatArray,
        frames: Int,
        effect: SmartDjUserEffect?,
    ) {
        val wanted = effect.takeIf { it == SmartDjUserEffect.SIREN || it == SmartDjUserEffect.HORN }
        if (wanted != null && (wanted != tone || toneLevel == 0f)) {
            tone = wanted
            toneFrames = 0L
            phases.fill(0.0)
        }
        val playing = tone ?: return
        val attack = 1f / (TONE_ATTACK_SECONDS * sampleRate)
        val release = 1f / (TONE_RELEASE_SECONDS * sampleRate)
        for (i in 0 until frames) {
            toneLevel = if (wanted != null) minOf(1f, toneLevel + attack) else maxOf(0f, toneLevel - release)
            val value = (if (playing == SmartDjUserEffect.HORN) horn() else siren()) * TONE_GAIN * toneLevel
            toneFrames++
            for (c in 0 until channels) {
                val at = i * channels + c
                work[at] = work[at] * (1f - DUCK * toneLevel) + value
            }
        }
        if (toneLevel == 0f) tone = null
    }

    private fun horn(): Float {
        // An air horn needs a moment to reach its pitch.
        val bend = 1.0 - 0.12 * maxOf(0.0, 1.0 - toneFrames / (HORN_BEND_SECONDS * sampleRate))
        var sum = 0f
        for (voice in HORN_HZ.indices) sum += next(voice, HORN_HZ[voice] * bend)
        return sum / HORN_HZ.size
    }

    private fun siren(): Float {
        val sweep = 0.5 - 0.5 * WAVE_COS[(toneFrames * SIREN_SWEEPS_HZ / sampleRate * TABLE).toLong().mod(TABLE.toLong()).toInt()]
        return next(0, SIREN_LOW_HZ + (SIREN_HIGH_HZ - SIREN_LOW_HZ) * sweep) * 0.8f
    }

    private fun next(
        voice: Int,
        hz: Double,
    ): Float {
        val value = WAVE[(phases[voice] * TABLE).toInt().coerceAtMost(TABLE - 1)]
        phases[voice] = (phases[voice] + hz / sampleRate).mod(1.0)
        return value
    }

    fun reset() {
        sliceFrames = 0
        slicePosition = 0
        repeated = null
        repeatLevel = 0f
        tone = null
        toneLevel = 0f
    }

    private companion object {
        const val LOOP_BEATS = 4.0
        const val STUTTER_BEATS = 0.25
        const val REPEAT_RAMP_SECONDS = 0.005f
        const val SEAM_SECONDS = 0.004f
        const val TONE_ATTACK_SECONDS = 0.008f
        const val TONE_RELEASE_SECONDS = 0.09f
        const val TONE_GAIN = 0.32f
        const val DUCK = 0.3f
        const val HORN_BEND_SECONDS = 0.07
        const val SIREN_LOW_HZ = 620.0
        const val SIREN_HIGH_HZ = 1_350.0
        const val SIREN_SWEEPS_HZ = 0.8
        const val TABLE = 2048
        const val HARMONICS = 9
        val HORN_HZ = doubleArrayOf(370.0, 440.0, 554.4)

        /** A sawtooth without the harmonics that would fold back at the top. */
        val WAVE =
            FloatArray(TABLE) { i ->
                var sum = 0.0
                for (h in 1..HARMONICS) sum += sin(2 * PI * h * i / TABLE) / h
                (sum / 1.7).toFloat()
            }
        val WAVE_COS = DoubleArray(TABLE) { i -> sin(2 * PI * i / TABLE + PI / 2) }
    }
}
