/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Small tempo changes without a change of pitch, for matching two songs beat by beat. General time
 * stretching moves attacks by up to 20 ms, which is heard as a flam when two drum patterns overlap. Here the
 * audio is copied as it is, and only now and then a few milliseconds are skipped or repeated at a quiet,
 * similar spot, so attacks stay intact and within a few milliseconds of their exact place.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Streams interleaved float audio at [tempo] times its speed. Positions are frames of the input, counted from
 * the last [reset]; before 0 there is silence, so a song can be lined up ahead of its first sample.
 */
class SmartDjStretch(
    sampleRate: Int,
    private val channels: Int,
) {
    // Attacks may sit this far off their exact place.
    private val reach = sampleRate * REACH_MS / 1000
    private val fade = sampleRate * FADE_MS / 1000
    private val search = sampleRate * SEARCH_MS / 1000
    private val window = sampleRate * WINDOW_MS / 1000
    private val step = max(1, sampleRate / 11_025)
    private val history = sampleRate * HISTORY_MS / 1000
    private val lookahead = window + reach * 2 + search + fade * 2

    // One value per millisecond around a splice.
    private val attackStep = max(1, sampleRate / 1_000)
    private val level = FloatArray(WINDOW_MS + (REACH_MS * 2 + SEARCH_MS) * 2 + FADE_MS + 4)
    private val attacks = FloatArray(level.size)
    private var attacksFrom = 0L

    private var buffer = FloatArray((history + lookahead * 4) * channels)
    private var bufferStart = 0L
    private var bufferFrames = 0

    /** Next input frame to copy. */
    private var read = 0L

    /** Where the song should be, in input frames; [read] follows it within [reach]. */
    private var ideal = 0.0
    private val curve = FloatArray(fade) { (0.5 - 0.5 * cos(PI * (it + 0.5) / fade)).toFloat() }

    /** Tempo factor of the output; changes take effect at once and never click. */
    var tempo = 1.0

    /** Where the song is with the next output frame; the audio itself is within a few milliseconds of it. */
    val position: Double get() = ideal

    /** Whether all input has been rendered. */
    val isDrained: Boolean get() = read == bufferStart + bufferFrames

    fun reset() {
        bufferStart = 0L
        bufferFrames = 0
        read = 0L
        ideal = 0.0
    }

    /** Jumps by [frames] of the input at once; only for a deck nobody hears. */
    fun shift(frames: Long) {
        read += frames
        ideal += frames
    }

    /** Moves an audible song by [frames] of the input: the next splice covers the distance. */
    fun nudge(frames: Long) {
        ideal += frames
    }

    /** Adds input; call [render] afterwards. */
    fun feed(
        samples: FloatArray,
        frames: Int,
    ) {
        discard()
        val needed = (bufferFrames + frames) * channels
        if (buffer.size < needed) buffer = buffer.copyOf(max(needed, buffer.size * 2))
        samples.copyInto(buffer, bufferFrames * channels, 0, frames * channels)
        bufferFrames += frames
    }

    private fun discard() {
        val keepFrom = min(read, bufferStart + bufferFrames) - history
        val drop = (keepFrom - bufferStart).coerceIn(0L, bufferFrames.toLong()).toInt()
        if (drop < history) return
        buffer.copyInto(buffer, 0, drop * channels, bufferFrames * channels)
        bufferFrames -= drop
        bufferStart += drop
    }

    /**
     * Renders everything the input allows.
     *
     * @param ending true at the end of the song, where no more input follows
     * @return frames written to [output], which grows as needed
     */
    fun render(
        output: SmartDjFrames,
        ending: Boolean = false,
    ) {
        val end = bufferStart + bufferFrames
        while (true) {
            val drift = ideal - read
            if (tempo == 1.0 && abs(drift) <= reach) {
                val count = (end - read).toInt()
                if (count <= 0) return
                copy(output, count)
                ideal += count
                return
            }
            if (abs(drift) >= reach && read >= 0) {
                // A splice reads as far ahead as it jumps.
                if (end - read < lookahead + max(0.0, drift).toInt()) {
                    if (!ending || read >= end) return
                    copy(output, (end - read).toInt())
                    return
                }
                splice(output, drift)
                continue
            }
            // Copy until the drift reaches its limit.
            val rate = abs(tempo - 1.0)
            val untilLimit = if (rate < 1e-9) Int.MAX_VALUE.toLong() else ((reach - drift * sign(tempo - 1.0)) / rate).toLong() + 1
            val available = end - read
            if (available <= 0) return
            val count = min(min(untilLimit, available), MAX_COPY.toLong()).toInt().coerceAtLeast(1)
            copy(output, count)
            ideal += count * tempo
        }
    }

    private fun sample(
        frame: Long,
        channel: Int,
    ): Float {
        val index = frame - bufferStart
        return if (index < 0 || index >= bufferFrames) 0f else buffer[index.toInt() * channels + channel]
    }

    private fun copy(
        output: SmartDjFrames,
        frames: Int,
    ) {
        val target = output.reserve(frames * channels)
        val from = read - bufferStart
        if (from >= 0) {
            buffer.copyInto(output.values, target, from.toInt() * channels, (from.toInt() + frames) * channels)
        } else {
            for (i in 0 until frames) for (c in 0 until channels) output.values[target + i * channels + c] = sample(read + i, c)
        }
        read += frames
    }

    /**
     * Crossfades to a spot about twice the reach away, so the drift changes sides. Among the next moments and the
     * offsets around it, the best match wins; loud attacks inside the crossfade count against a moment.
     */
    private fun splice(
        output: SmartDjFrames,
        drift: Double,
    ) {
        val aim = drift + sign(drift) * reach
        measureAttacks(read + min(0L, (aim - search).toLong()))
        var bestAt = 0
        var bestJump = aim.toInt()
        var bestScore = Double.NEGATIVE_INFINITY
        for (slot in 0 until SLOTS) {
            val at = slot * window / SLOTS
            var jump = (aim - search).toInt()
            while (jump <= aim + search) {
                // Skipping over less than a fraction of the drift would only bring the next splice closer.
                if (sign(jump.toDouble()) == sign(drift) && abs(jump) >= reach / 2) {
                    // An attack inside the crossfade blurs, one that is skipped is lost and one that is repeated plays twice.
                    val attack = attackBetween(read + at + min(0, jump), read + at + max(0, jump) + fade)
                    val score = similarity(read + at, read + at + jump) - PLACE_WEIGHT * abs(jump - aim) / search - ATTACK_WEIGHT * attack
                    if (score > bestScore) {
                        bestScore = score
                        bestAt = at
                        bestJump = jump
                    }
                }
                jump += step
            }
        }
        if (bestAt > 0) {
            copy(output, bestAt)
            ideal += bestAt * tempo
        }
        val target = output.reserve(fade * channels)
        for (i in 0 until fade) {
            val mix = curve[i]
            for (c in 0 until channels) {
                output.values[target + i * channels + c] = sample(read + i, c) * (1f - mix) + sample(read + bestJump + i, c) * mix
            }
        }
        read += bestJump + fade
        ideal += fade * tempo
    }

    private fun mono(frame: Long): Float {
        var sum = 0f
        for (c in 0 until channels) sum += sample(frame, c)
        return sum
    }

    private fun similarity(
        a: Long,
        b: Long,
    ): Double {
        var ab = 0.0
        var aa = 1e-9
        var bb = 1e-9
        var i = 0
        while (i < fade) {
            val x = mono(a + i)
            val y = mono(b + i)
            ab += x * y
            aa += x * x
            bb += y * y
            i += step
        }
        return ab / sqrt(aa * bb)
    }

    /** Fills [attacks] with how steeply the level rises in every millisecond from [from] on, 1 for the loudest attack around. */
    private fun measureAttacks(from: Long) {
        attacksFrom = from
        for (i in level.indices) {
            var sum = 0f
            var frame = from + i.toLong() * attackStep
            repeat(attackStep / step + 1) {
                sum = max(sum, abs(mono(frame)))
                frame += step
            }
            level[i] = sum
        }
        val loudest = max(level.max(), 1e-6f)
        for (i in attacks.indices) {
            var before = 0f
            for (k in 1..6) before = max(before, level[max(0, i - k)])
            attacks[i] = ((level[i] - before) / loudest).coerceAtLeast(0f)
        }
    }

    private fun attackBetween(
        from: Long,
        to: Long,
    ): Float {
        var most = 0f
        for (i in max(
            0L,
            (from - attacksFrom) / attackStep,
        ).toInt()..min(attacks.lastIndex.toLong(), (to - attacksFrom) / attackStep).toInt()) {
            most = max(most, attacks[i])
        }
        return most
    }

    private companion object {
        const val REACH_MS = 4
        const val FADE_MS = 14
        const val SEARCH_MS = 5
        const val WINDOW_MS = 60
        const val SLOTS = 10
        const val HISTORY_MS = 120
        const val MAX_COPY = 8_192
        const val PLACE_WEIGHT = 0.12
        const val ATTACK_WEIGHT = 1.0
    }
}

/** A growing buffer of interleaved samples that is reused from block to block. */
class SmartDjFrames {
    var values = FloatArray(8_192)
        private set
    var size = 0
        private set

    fun clear() {
        size = 0
    }

    /** Makes room for [count] samples and returns the index of the first one. */
    fun reserve(count: Int): Int {
        val start = size
        if (start + count > values.size) values = values.copyOf(max(start + count, values.size * 2))
        size += count
        return start
    }
}
