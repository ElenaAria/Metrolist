/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Deck effects for Smart DJ transitions: the bass-swap high-pass and a damped echo-out. Both decks of a
 * transition run their own chain on interleaved float PCM; outside a transition the chain is idle and
 * leaves the audio untouched.
 */

package com.metrolist.shared.smartdj

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Normalized biquad coefficients (a0 = 1), RBJ cookbook designs. */
internal data class SmartDjBiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    companion object {
        val Identity = SmartDjBiquadCoefficients(1.0, 0.0, 0.0, 0.0, 0.0)

        fun highPass(
            sampleRate: Double,
            frequencyHz: Double,
            q: Double = 1.0 / sqrt(2.0),
        ): SmartDjBiquadCoefficients {
            val w = 2.0 * PI * frequencyHz.coerceIn(10.0, sampleRate * 0.45) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / (2.0 * q)
            val b = (1.0 + cosW) / 2.0
            val a0 = 1.0 + alpha
            return SmartDjBiquadCoefficients(b / a0, -(1.0 + cosW) / a0, b / a0, -2.0 * cosW / a0, (1.0 - alpha) / a0)
        }
    }
}

/** Transposed direct form II with double state: a 20 Hz high-pass has poles close to z = 1. */
internal class SmartDjBiquad {
    var coefficients = SmartDjBiquadCoefficients.Identity
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(
        buffer: FloatArray,
        offset: Int,
        frames: Int,
        stride: Int,
    ) {
        val c = coefficients
        var index = offset
        repeat(frames) {
            val x = buffer[index].toDouble()
            val y = c.b0 * x + z1
            z1 = c.b1 * x - c.a1 * y + z2
            z2 = c.b2 * x - c.a2 * y
            buffer[index] = y.toFloat()
            index += stride
        }
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }
}

/** Feedback delay with a one-pole low-pass in the loop, so each repeat is darker than the last. */
internal class SmartDjEchoDelay(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val lineFrames = sampleRate * MAX_DELAY_MS / 1000 + 1
    private val line = FloatArray(lineFrames * channels)
    private val damp = FloatArray(channels)
    private var writeFrame = 0

    fun dampingCoefficient(hz: Float): Float = 1f - exp(-2.0 * PI * hz / sampleRate).toFloat()

    fun process(
        buffer: FloatArray,
        frames: Int,
        delayFrames: Int,
        feedback: Float,
        dampCoef: Float,
        wet: Float,
    ) {
        val delay = delayFrames.coerceIn(1, lineFrames - 1)
        var write = writeFrame
        for (i in 0 until frames) {
            var read = write - delay
            if (read < 0) read += lineFrames
            val readBase = read * channels
            val writeBase = write * channels
            val sampleBase = i * channels
            for (c in 0 until channels) {
                val filtered = damp[c] + dampCoef * (line[readBase + c] - damp[c])
                damp[c] = filtered
                val x = buffer[sampleBase + c]
                line[writeBase + c] = x + feedback * filtered
                buffer[sampleBase + c] = x + wet * feedback * filtered
            }
            write++
            if (write == lineFrames) write = 0
        }
        writeFrame = write
    }

    fun clear() {
        line.fill(0f)
        damp.fill(0f)
        writeFrame = 0
    }

    companion object {
        const val MAX_DELAY_MS = 1000
    }
}

enum class SmartDjDeckRole { SOLO, OUTGOING, INCOMING }

/**
 * Shapes of one transition as functions of progress `p` in 0..1. The bass swap trades the low end in
 * the middle third, with mirrored cutoffs, so the two tracks never stack their bass.
 */
object SmartDjCurves {
    const val BASS_FLOOR_HZ = 20f
    const val SWAP_HZ = 200f
    private const val SWAP_START = 0.30f
    private const val SWAP_END = 0.70f
    private const val ECHO_START = 0.55f
    private const val ECHO_END = 0.85f

    fun smoothstep(
        edge0: Float,
        edge1: Float,
        x: Float,
    ): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun logSweep(
        fromHz: Float,
        toHz: Float,
        t: Float,
    ): Float = fromHz * (toHz / fromHz).toDouble().pow(t.toDouble()).toFloat()

    fun outgoingHighPassHz(
        p: Float,
        swapHz: Float = SWAP_HZ,
    ): Float = logSweep(BASS_FLOOR_HZ, swapHz, smoothstep(SWAP_START, SWAP_END, p))

    fun incomingHighPassHz(
        p: Float,
        swapHz: Float = SWAP_HZ,
    ): Float = logSweep(swapHz, BASS_FLOOR_HZ, smoothstep(SWAP_START, SWAP_END, p))

    fun echoAmount(p: Float): Float = smoothstep(ECHO_START, ECHO_END, p)

    /**
     * DJ-style volume curves. The incoming track rises to full level by the middle of the fade while the
     * outgoing one holds, then the outgoing track falls away; the bass swap keeps the overlap clean.
     */
    fun gains(p: Float): Pair<Float, Float> {
        if (!p.isFinite() || p <= 0f) return 1f to 0f
        if (p >= 1f) return 0f to 1f
        val incoming = sin(smoothstep(0f, 0.55f, p) * (PI.toFloat() / 2f))
        val outgoing = cos(smoothstep(0.45f, 1f, p) * (PI.toFloat() / 2f))
        return outgoing.coerceIn(0f, 1f) to incoming.coerceIn(0f, 1f)
    }
}

/** One deck's effect chain. Engaging and releasing blend over 80 ms so effects never click. */
internal class SmartDjDeckEffects(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val highPass = Array(channels) { SmartDjBiquad() }
    private val echo = SmartDjEchoDelay(sampleRate, channels)
    private var dry = FloatArray(0)
    private var amount = 0f
    private var cutoffHz = SmartDjCurves.BASS_FLOOR_HZ
    private var filterPrimed = false
    private var echoDirty = false
    private val engageStep = 1f / (ENGAGE_SECONDS * sampleRate)

    val isIdle: Boolean get() = amount == 0f

    fun reset() {
        amount = 0f
        clearState()
    }

    /** Returns false when the chunk was left untouched. */
    fun process(
        work: FloatArray,
        frames: Int,
        role: SmartDjDeckRole,
        progress: Float,
        bassSwap: Boolean,
        echoOut: Boolean,
    ): Boolean {
        val releasing = role == SmartDjDeckRole.SOLO
        if (releasing && amount == 0f) return false
        val samples = frames * channels
        if (dry.size < samples) dry = FloatArray(samples)
        work.copyInto(dry, 0, 0, samples)

        if (bassSwap) {
            val wanted =
                when (role) {
                    SmartDjDeckRole.OUTGOING -> SmartDjCurves.outgoingHighPassHz(progress)
                    SmartDjDeckRole.INCOMING -> SmartDjCurves.incomingHighPassHz(progress)
                    SmartDjDeckRole.SOLO -> cutoffHz
                }
            if (!filterPrimed || abs(wanted - cutoffHz) > cutoffHz * RETUNE_THRESHOLD) {
                val coefficients = SmartDjBiquadCoefficients.highPass(sampleRate.toDouble(), wanted.toDouble())
                for (filter in highPass) filter.coefficients = coefficients
                cutoffHz = wanted
                filterPrimed = true
            }
            for (c in 0 until channels) highPass[c].process(work, offset = c, frames = frames, stride = channels)
        }

        if (role == SmartDjDeckRole.OUTGOING && echoOut) {
            echo.process(
                buffer = work,
                frames = frames,
                delayFrames = ECHO_DELAY_MS * sampleRate / 1000,
                feedback = ECHO_FEEDBACK,
                dampCoef = echo.dampingCoefficient(ECHO_DAMPING_HZ),
                wet = ECHO_WET * SmartDjCurves.echoAmount(progress),
            )
            echoDirty = true
        } else if (echoDirty) {
            echo.clear()
            echoDirty = false
        }

        var diverged = false
        for (i in 0 until frames) {
            amount = if (!releasing) minOf(1f, amount + engageStep) else maxOf(0f, amount - engageStep)
            val base = i * channels
            for (c in 0 until channels) {
                val j = base + c
                val d = dry[j]
                var y = d + amount * (work[j] - d)
                if (!y.isFinite()) {
                    y = d
                    diverged = true
                }
                work[j] = y
            }
        }
        if (diverged || (releasing && amount == 0f)) clearState()
        return true
    }

    private fun clearState() {
        for (filter in highPass) filter.reset()
        echo.clear()
        filterPrimed = false
        echoDirty = false
    }

    private companion object {
        const val ENGAGE_SECONDS = 0.080f
        const val RETUNE_THRESHOLD = 0.002f
        const val ECHO_DELAY_MS = 375
        const val ECHO_FEEDBACK = 0.40f
        const val ECHO_DAMPING_HZ = 3500f
        const val ECHO_WET = 0.30f
    }
}

/** Soft ceiling for the effect output: transparent below -1 dBFS, smooth above it. */
internal fun smartDjSoftClip(x: Float): Float {
    val knee = 0.89f
    val magnitude = abs(x)
    if (magnitude <= knee) return x
    val over = magnitude - knee
    val shaped = knee + (1f - knee) * (over / (over + (1f - knee)))
    return if (x < 0f) -shaped else shaped
}
