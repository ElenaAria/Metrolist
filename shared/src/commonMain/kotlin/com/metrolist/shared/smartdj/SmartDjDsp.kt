/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Deck effects for Smart DJ transitions: the bass-swap high-pass and a damped echo-out. Both decks of a
 * transition run their own chain on interleaved float PCM; outside a transition the chain is idle and
 * leaves the audio untouched.
 */

package com.metrolist.shared.smartdj

import kotlinx.serialization.Serializable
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

        /** Shelf that applies [gainDb] above [frequencyHz]. */
        fun highShelf(
            sampleRate: Double,
            frequencyHz: Double,
            gainDb: Double,
        ): SmartDjBiquadCoefficients {
            val a = 10.0.pow(gainDb / 40.0)
            val w = 2.0 * PI * frequencyHz.coerceIn(10.0, sampleRate * 0.45) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / 2.0 * sqrt(2.0)
            val t = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1) - (a - 1) * cosW + t
            return SmartDjBiquadCoefficients(
                a * ((a + 1) + (a - 1) * cosW + t) / a0,
                -2 * a * ((a - 1) + (a + 1) * cosW) / a0,
                a * ((a + 1) + (a - 1) * cosW - t) / a0,
                2 * ((a - 1) - (a + 1) * cosW) / a0,
                ((a + 1) - (a - 1) * cosW - t) / a0,
            )
        }

        /** Bell filter: [gainDb] around [frequencyHz], unity far away. */
        fun peaking(
            sampleRate: Double,
            frequencyHz: Double,
            q: Double,
            gainDb: Double,
        ): SmartDjBiquadCoefficients {
            val a = 10.0.pow(gainDb / 40.0)
            val w = 2.0 * PI * frequencyHz.coerceIn(10.0, sampleRate * 0.45) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / (2.0 * q)
            val a0 = 1 + alpha / a
            return SmartDjBiquadCoefficients(
                (1 + alpha * a) / a0,
                -2 * cosW / a0,
                (1 - alpha * a) / a0,
                -2 * cosW / a0,
                (1 - alpha / a) / a0,
            )
        }

        fun lowPass(
            sampleRate: Double,
            frequencyHz: Double,
            q: Double = 1.0 / sqrt(2.0),
        ): SmartDjBiquadCoefficients {
            val w = 2.0 * PI * frequencyHz.coerceIn(10.0, sampleRate * 0.45) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / (2.0 * q)
            val b = (1.0 - cosW) / 2.0
            val a0 = 1.0 + alpha
            return SmartDjBiquadCoefficients(b / a0, (1.0 - cosW) / a0, b / a0, -2.0 * cosW / a0, (1.0 - alpha) / a0)
        }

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
        feedInput: Boolean = true,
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
                line[writeBase + c] = (if (feedInput) x else 0f) + feedback * filtered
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

/** How a transition moves from one song to the next. */
enum class SmartDjTransitionStyle {
    /** Long beat-aligned blend with a bass swap. */
    BLEND,

    /** The outgoing song thins out through a rising high-pass while the incoming one opens from a low-pass. */
    FILTER_SWEEP,

    /** The outgoing song is cut and leaves a decaying echo while the incoming song enters. */
    ECHO_OUT,

    /** The outgoing song slows to a stop like a vinyl record, then the incoming song drops in. */
    VINYL_STOP,

    /** A hard switch to the incoming song on a beat. */
    CUT,

    /** The outgoing song spins backwards like a rewound record, then the incoming song hits on a beat. */
    REWIND,
}

/**
 * The moment of a performance blend in which the songs trade places, as DJs do on the first beat of a phrase: until
 * then the outgoing song keeps its bass and mids and the incoming one only adds its highs, afterwards the other way
 * round. So two basslines or two voices never play together, whether or not the analysis noticed them.
 *
 * @property at progress of the fade at the first beat of the new phrase
 * @property beat length of one beat as a share of the fade
 */
@Serializable
data class SmartDjSwap(
    val at: Float,
    val beat: Float,
)

/** What one deck's effect chain does for the current audio block. */
data class SmartDjDeckControl(
    val role: SmartDjDeckRole = SmartDjDeckRole.SOLO,
    val progress: Float = 0f,
    val style: SmartDjTransitionStyle = SmartDjTransitionStyle.BLEND,
    val bassSwap: Boolean = false,
    val echoOut: Boolean = false,
    /** Performance filter: -1..0 closes a low-pass, 0..1 raises a high-pass, 0 is off. */
    val userFilter: Float = 0f,
    /** Performance echo held by the user. */
    val userEcho: Boolean = false,
    /** Hand the mids and highs over in turn, like a three-band DJ mixer, besides the bass swap. */
    val threeBand: Boolean = false,
    /** Swap the low end early and quickly, so heavy 808s never overlap. */
    val earlyBassSwap: Boolean = false,
    /** Length of the outgoing loop captured at the start of the transition, or 0 for none. */
    val loopMs: Long = 0L,
    /** Spacing of the transition echo, in song time. */
    val echoDelayMs: Int = DEFAULT_ECHO_DELAY_MS,
    /** Where a performance blend hands over bass and mids, or null for the gradual handover. */
    val swap: SmartDjSwap? = null,
    /** Performance effect held by the user. */
    val userEffect: SmartDjUserEffect? = null,
    /** Length of a beat for [userEffect], in song time. */
    val userBeatMs: Double = 500.0,
) {
    val engaged: Boolean
        get() = role != SmartDjDeckRole.SOLO || abs(userFilter) >= USER_FILTER_DEADZONE || userEcho || userEffect != null

    companion object {
        const val USER_FILTER_DEADZONE = 0.02f
        const val DEFAULT_ECHO_DELAY_MS = 375
        val Idle = SmartDjDeckControl()
    }
}

/**
 * Shapes of one transition as functions of progress `p` in 0..1. The bass swap trades the low end in
 * the middle third, with mirrored cutoffs, so the two tracks never stack their bass.
 */
object SmartDjCurves {
    const val BASS_FLOOR_HZ = 20f
    const val OPEN_LOW_PASS_HZ = 20_000f
    const val SWAP_HZ = 200f
    private const val SWAP_START = 0.30f
    private const val SWAP_END = 0.70f
    private const val ECHO_START = 0.55f
    private const val ECHO_END = 0.85f
    private const val HALF_PI = (PI / 2).toFloat()

    fun smoothstep(
        edge0: Float,
        edge1: Float,
        x: Float,
    ): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun logSweep(
        fromHz: Float,
        toHz: Float,
        t: Float,
    ): Float = fromHz * (toHz / fromHz).toDouble().pow(t.toDouble()).toFloat()

    fun outgoingHighPassHz(
        p: Float,
        swapHz: Float = SWAP_HZ,
        early: Boolean = false,
    ): Float = logSweep(BASS_FLOOR_HZ, swapHz, swapProgress(p, early))

    fun incomingHighPassHz(
        p: Float,
        swapHz: Float = SWAP_HZ,
        early: Boolean = false,
    ): Float = logSweep(swapHz, BASS_FLOOR_HZ, swapProgress(p, early))

    private fun swapProgress(
        p: Float,
        early: Boolean,
    ): Float = if (early) smoothstep(EARLY_SWAP_START, EARLY_SWAP_END, p) else smoothstep(SWAP_START, SWAP_END, p)

    /** Three-band handover: highs come first, then mids, and the bass swap follows. Returns (highDb, midDb). */
    fun threeBandDb(
        role: SmartDjDeckRole,
        p: Float,
    ): Pair<Float, Float> =
        when (role) {
            SmartDjDeckRole.INCOMING -> -HIGH_CUT_DB * (1f - smoothstep(0f, 0.35f, p)) to -MID_CUT_DB * (1f - smoothstep(0.15f, 0.55f, p))
            SmartDjDeckRole.OUTGOING -> -HIGH_CUT_DB * smoothstep(0.5f, 0.85f, p) to -MID_CUT_DB * smoothstep(0.45f, 0.8f, p)
            SmartDjDeckRole.SOLO -> 0f to 0f
        }

    /** Read speed of a rewind, rising from normal to fast backwards. */
    fun rewindRate(p: Float): Float = 1f + 7f * smoothstep(0f, REWIND_END, p)

    /** High-pass of one deck around a [swap]: the outgoing bass leaves within the last beat, the incoming one lands on the first. */
    fun swapHighPassHz(
        role: SmartDjDeckRole,
        swap: SmartDjSwap,
        p: Float,
    ): Float =
        when (role) {
            SmartDjDeckRole.OUTGOING -> {
                logSweep(
                    BASS_FLOOR_HZ,
                    SWAP_CUT_HZ,
                    smoothstep(swap.at - swap.beat, swap.at - swap.beat * 0.25f, p),
                )
            }

            SmartDjDeckRole.INCOMING -> {
                logSweep(SWAP_CUT_HZ, BASS_FLOOR_HZ, smoothstep(swap.at - swap.beat * 0.25f, swap.at, p))
            }

            SmartDjDeckRole.SOLO -> {
                BASS_FLOOR_HZ
            }
        }

    /** Highs and mids of one deck around a [swap], as (highDb, midDb). */
    fun swapBandsDb(
        role: SmartDjDeckRole,
        swap: SmartDjSwap,
        p: Float,
    ): Pair<Float, Float> =
        when (role) {
            SmartDjDeckRole.INCOMING -> {
                -SWAP_HIGH_CUT_DB * (1f - smoothstep(0f, swap.at * 0.8f, p)) to
                    -SWAP_MID_CUT_DB * (1f - smoothstep(swap.at - swap.beat * 0.25f, swap.at, p))
            }

            SmartDjDeckRole.OUTGOING -> {
                -HIGH_CUT_DB * smoothstep(swap.at, 1f, p) to
                    -SWAP_MID_CUT_DB * smoothstep(swap.at - swap.beat * 0.5f, swap.at + swap.beat * 0.25f, p)
            }

            SmartDjDeckRole.SOLO -> {
                0f to 0f
            }
        }

    /** Player volumes (outgoing, incoming) of a blend around a [swap]: neither song dips before the handover. */
    fun swapGains(
        swap: SmartDjSwap,
        p: Float,
    ): Pair<Float, Float> {
        if (!p.isFinite() || p <= 0f) return 1f to if (swap.at <= 0f && p >= 0f) 1f else 0f
        if (p >= 1f) return 0f to 1f
        val outgoing = cos(smoothstep(swap.at, 1f, p) * HALF_PI)
        val incoming = if (swap.at <= 0f) 1f else sin(smoothstep(0f, swap.at * 0.7f, p) * HALF_PI)
        return outgoing.coerceIn(0f, 1f) to incoming.coerceIn(0f, 1f)
    }

    const val REWIND_END = 0.5f
    private const val SWAP_CUT_HZ = 300f
    private const val SWAP_MID_CUT_DB = 15f
    private const val SWAP_HIGH_CUT_DB = 9f
    private const val EARLY_SWAP_START = 0.1f
    private const val EARLY_SWAP_END = 0.3f
    private const val HIGH_CUT_DB = 15f
    private const val MID_CUT_DB = 12f

    fun echoAmount(
        p: Float,
        swap: SmartDjSwap? = null,
    ): Float = if (swap == null) smoothstep(ECHO_START, ECHO_END, p) else smoothstep(swap.at - swap.beat, swap.at, p)

    /**
     * DJ-style volume curves. The incoming track rises to full level by the middle of the fade while the
     * outgoing one holds, then the outgoing track falls away; the bass swap keeps the overlap clean.
     */
    fun gains(p: Float): Pair<Float, Float> = gains(SmartDjTransitionStyle.BLEND, p)

    /** Player volumes (outgoing, incoming) for [style] at progress [p], around [swap] when the blend has one. */
    fun gains(
        style: SmartDjTransitionStyle,
        p: Float,
        swap: SmartDjSwap? = null,
    ): Pair<Float, Float> {
        if (swap != null) return swapGains(swap, p)
        if (!p.isFinite() || p <= 0f) return 1f to 0f
        if (p >= 1f) return 0f to 1f
        val (outgoing, incoming) =
            when (style) {
                SmartDjTransitionStyle.BLEND -> {
                    cos(smoothstep(0.45f, 1f, p) * HALF_PI) to sin(smoothstep(0f, 0.55f, p) * HALF_PI)
                }

                SmartDjTransitionStyle.FILTER_SWEEP -> {
                    cos(smoothstep(0.6f, 1f, p) * HALF_PI) to sin(smoothstep(0f, 0.4f, p) * HALF_PI)
                }

                // The deck gates its own dry signal, so the player stays up for the echo tail.
                SmartDjTransitionStyle.ECHO_OUT -> {
                    cos(smoothstep(0.9f, 1f, p) * HALF_PI) to sin(smoothstep(0.3f, 0.55f, p) * HALF_PI)
                }

                SmartDjTransitionStyle.VINYL_STOP -> {
                    cos(smoothstep(0.1f, 0.6f, p) * HALF_PI) to sin(smoothstep(0.5f, 0.7f, p) * HALF_PI)
                }

                SmartDjTransitionStyle.CUT -> {
                    (1f - smoothstep(0.46f, 0.54f, p)) to smoothstep(0.46f, 0.54f, p)
                }

                // The deck plays the rewind itself; the incoming song hits right after it.
                SmartDjTransitionStyle.REWIND -> {
                    (1f - smoothstep(0.5f, 0.56f, p)) to smoothstep(0.54f, 0.58f, p)
                }
            }
        return outgoing.coerceIn(0f, 1f) to incoming.coerceIn(0f, 1f)
    }

    /** Outgoing tempo factor of a vinyl stop; pitch follows it like a slowing platter. */
    fun vinylTempo(p: Float): Float = 1f - 0.85f * smoothstep(0f, 0.6f, p)

    /** Gain of the outgoing deck's dry signal in an echo-out; the echo keeps ringing after it closes. */
    fun echoOutDryGain(p: Float): Float = 1f - smoothstep(0.25f, 0.42f, p)

    fun echoOutWet(p: Float): Float = 0.6f * smoothstep(0.05f, 0.3f, p)

    /** Performance filter cutoff, or null when [amount] is inside the dead zone. */
    fun userFilterHz(amount: Float): Pair<Boolean, Float>? {
        val magnitude = abs(amount).coerceAtMost(1f)
        if (magnitude < SmartDjDeckControl.USER_FILTER_DEADZONE) return null
        return if (amount < 0f) {
            false to logSweep(OPEN_LOW_PASS_HZ, 250f, magnitude)
        } else {
            true to logSweep(BASS_FLOOR_HZ, 2_500f, magnitude)
        }
    }
}

/** One deck's effect chain. Engaging and releasing blend over 80 ms so effects never click. */
class SmartDjDeckEffects(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val transitionFilter = SmartDjTunableFilter(sampleRate, channels)
    private val incomingLowPass = SmartDjTunableFilter(sampleRate, channels)
    private val userFilter = SmartDjTunableFilter(sampleRate, channels)
    private val echo = SmartDjEchoDelay(sampleRate, channels)
    private val userEcho = SmartDjEchoDelay(sampleRate, channels)
    private var dry = FloatArray(0)
    private var amount = 0f
    private var echoDirty = false
    private var userEchoDirty = false
    private var userEchoTailFrames = 0
    private var lastTransitionHighPassHz = SmartDjCurves.BASS_FLOOR_HZ
    private val engageStep = 1f / (ENGAGE_SECONDS * sampleRate)
    private val highShelf = SmartDjTunableEq(sampleRate, channels)
    private val midPeak = SmartDjTunableEq(sampleRate, channels)

    // The last seconds of input, interleaved, for the rewind.
    private val history = ShortArray(HISTORY_SECONDS * sampleRate * channels)
    private var historyWrite = 0
    private var historyFilled = 0
    private var rewindRead = -1.0

    // How far a vinyl stop reads behind the newest input, and its last read speed.
    private var vinylLag = 0.0
    private var vinylRate = 1.0
    private var echoGate = 1f

    // Outgoing loop: captured at the start of the transition, then repeated.
    private var loop = FloatArray(0)
    private var loopFrames = 0
    private var loopFilled = 0
    private var loopRead = 0
    private val pads = SmartDjPads(sampleRate, channels)

    /** Keeps the newest input for a rewind; call for every block while a session runs. */
    fun record(
        samples: ShortArray,
        count: Int,
    ) {
        // A rewind reads back from the moment it started, so that moment must not move on.
        if (rewindRead >= 0.0) return
        for (i in 0 until count) {
            history[historyWrite] = samples[i]
            historyWrite++
            if (historyWrite == history.size) historyWrite = 0
        }
        historyFilled = minOf(history.size, historyFilled + count)
    }

    val isIdle: Boolean get() = amount == 0f

    fun reset() {
        amount = 0f
        historyWrite = 0
        historyFilled = 0
        rewindRead = -1.0
        pads.reset()
        clearLoop()
        clearState()
    }

    private fun clearLoop() {
        loopFrames = 0
        loopFilled = 0
        loopRead = 0
    }

    /** Returns false when the chunk was left untouched. */
    fun process(
        work: FloatArray,
        frames: Int,
        role: SmartDjDeckRole,
        progress: Float,
        bassSwap: Boolean,
        echoOut: Boolean,
    ): Boolean = process(work, frames, SmartDjDeckControl(role, progress, SmartDjTransitionStyle.BLEND, bassSwap, echoOut))

    /** Returns false when the chunk was left untouched. */
    fun process(
        work: FloatArray,
        frames: Int,
        control: SmartDjDeckControl,
    ): Boolean {
        val releasing = !control.engaged && !userEchoDirty && !pads.isPlaying
        if (releasing && amount == 0f) return false
        // A pad has its own quick fade; the slow one of the other effects would swallow its first beat.
        if (amount == 0f && control.userEffect != null && control.role == SmartDjDeckRole.SOLO) amount = 1f
        val samples = frames * channels
        if (dry.size < samples) dry = FloatArray(samples)
        work.copyInto(dry, 0, 0, samples)
        val p = control.progress
        val role = control.role
        val outgoingRewind = control.style == SmartDjTransitionStyle.REWIND && role == SmartDjDeckRole.OUTGOING
        if (outgoingRewind) {
            playRewind(work, frames, p)
        } else {
            rewindRead = -1.0
        }
        if (control.style == SmartDjTransitionStyle.VINYL_STOP && role == SmartDjDeckRole.OUTGOING) {
            playVinylStop(work, frames, p)
        } else {
            vinylLag = 0.0
            vinylRate = 1.0
        }
        if (role == SmartDjDeckRole.OUTGOING && control.loopMs > 0L && !outgoingRewind) {
            playLoop(work, frames, control.loopMs)
        } else if (loopFrames != 0) {
            clearLoop()
        }
        pads.repeat(work, frames, control.userEffect, control.userBeatMs, history, historyWrite, historyFilled)

        // Transition filters.
        val highPassHz: Float? =
            when {
                role == SmartDjDeckRole.SOLO -> {
                    lastTransitionHighPassHz.takeIf { it > SmartDjCurves.BASS_FLOOR_HZ * 1.05f }
                }

                control.style == SmartDjTransitionStyle.FILTER_SWEEP && role == SmartDjDeckRole.OUTGOING -> {
                    SmartDjCurves.logSweep(SmartDjCurves.BASS_FLOOR_HZ, 1_500f, SmartDjCurves.smoothstep(0f, 0.85f, p))
                }

                control.swap != null -> {
                    SmartDjCurves.swapHighPassHz(role, control.swap, p)
                }

                control.bassSwap && role == SmartDjDeckRole.OUTGOING -> {
                    SmartDjCurves.outgoingHighPassHz(p, early = control.earlyBassSwap)
                }

                control.bassSwap && role == SmartDjDeckRole.INCOMING -> {
                    SmartDjCurves.incomingHighPassHz(p, early = control.earlyBassSwap)
                }

                else -> {
                    null
                }
            }
        if (highPassHz != null) {
            if (role != SmartDjDeckRole.SOLO) lastTransitionHighPassHz = highPassHz
            transitionFilter.apply(work, frames, highPass = true, highPassHz)
        } else if (role != SmartDjDeckRole.SOLO) {
            lastTransitionHighPassHz = SmartDjCurves.BASS_FLOOR_HZ
        }
        if (control.style == SmartDjTransitionStyle.FILTER_SWEEP && role == SmartDjDeckRole.INCOMING) {
            val lowPassHz = SmartDjCurves.logSweep(300f, SmartDjCurves.OPEN_LOW_PASS_HZ, SmartDjCurves.smoothstep(0.1f, 0.9f, p))
            incomingLowPass.apply(work, frames, highPass = false, lowPassHz)
        }

        if ((control.threeBand || control.swap != null) && role != SmartDjDeckRole.SOLO) {
            val (highDb, midDb) = control.swap?.let { SmartDjCurves.swapBandsDb(role, it, p) } ?: SmartDjCurves.threeBandDb(role, p)
            highShelf.apply(work, frames, SmartDjTunableEq.Kind.HIGH_SHELF, 3_000f, highDb)
            midPeak.apply(work, frames, SmartDjTunableEq.Kind.MID_PEAK, 1_000f, midDb)
        } else {
            highShelf.reset()
            midPeak.reset()
        }

        // Transition echo.
        val echoOutStyle = control.style == SmartDjTransitionStyle.ECHO_OUT && role == SmartDjDeckRole.OUTGOING
        if (echoOutStyle) {
            val gate = SmartDjCurves.echoOutDryGain(p)
            // The gate moves within the block, so closing it does not step.
            if (gate < 1f || echoGate < 1f) {
                val step = (gate - echoGate) / frames
                for (i in 0 until samples) work[i] *= echoGate + step * (i / channels + 1)
            }
            echoGate = gate
            echo.process(
                work,
                frames,
                control.echoDelayMs * sampleRate / 1000,
                ECHO_OUT_FEEDBACK,
                echo.dampingCoefficient(ECHO_DAMPING_HZ),
                SmartDjCurves.echoOutWet(p),
            )
            echoDirty = true
        } else if (role == SmartDjDeckRole.OUTGOING && control.echoOut) {
            echo.process(
                buffer = work,
                frames = frames,
                delayFrames = control.echoDelayMs * sampleRate / 1000,
                feedback = ECHO_FEEDBACK,
                dampCoef = echo.dampingCoefficient(ECHO_DAMPING_HZ),
                wet = ECHO_WET * SmartDjCurves.echoAmount(p, control.swap),
            )
            echoDirty = true
        } else if (echoDirty) {
            echo.clear()
            echoDirty = false
        }

        // Performance effects the user plays on top.
        SmartDjCurves.userFilterHz(control.userFilter)?.let { (highPass, hz) -> userFilter.apply(work, frames, highPass, hz) }
            ?: userFilter.reset()
        if (control.userEcho) {
            userEcho.process(
                work,
                frames,
                ECHO_DELAY_MS * sampleRate / 1000,
                USER_ECHO_FEEDBACK,
                userEcho.dampingCoefficient(ECHO_DAMPING_HZ),
                USER_ECHO_WET,
            )
            userEchoDirty = true
            userEchoTailFrames = USER_ECHO_TAIL_SECONDS * sampleRate
        } else if (userEchoDirty) {
            // After release the repeats ring out: the line stops taking new audio and decays on its own.
            userEcho.process(
                work,
                frames,
                ECHO_DELAY_MS * sampleRate / 1000,
                USER_ECHO_FEEDBACK,
                userEcho.dampingCoefficient(ECHO_DAMPING_HZ),
                USER_ECHO_WET,
                feedInput = false,
            )
            userEchoTailFrames -= frames
            if (userEchoTailFrames <= 0) {
                userEcho.clear()
                userEchoDirty = false
            }
        }
        pads.sound(work, frames, control.userEffect)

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

    /** Replaces the block with the history read backwards, faster and faster, then silence. */
    private fun playRewind(
        work: FloatArray,
        frames: Int,
        p: Float,
    ) {
        val historyFrames = historyFilled / channels
        val totalFrames = history.size / channels
        if (rewindRead < 0.0) rewindRead = 0.0
        val newestFrame = (historyWrite / channels - 1 + totalFrames) % totalFrames
        val rate = SmartDjCurves.rewindRate(p)
        for (i in 0 until frames) {
            // rewindRead counts frames back from the newest one.
            val back = rewindRead.toInt()
            val audible = p < SmartDjCurves.REWIND_END + 0.06f && back < historyFrames
            val frame = (newestFrame - back + totalFrames) % totalFrames
            for (c in 0 until channels) {
                work[i * channels + c] = if (audible) history[frame * channels + c] / 32768f else 0f
            }
            rewindRead += rate
        }
    }

    /** Replaces the block with the song slowing to a stop, its pitch falling with it like a record under a braked platter. */
    private fun playVinylStop(
        work: FloatArray,
        frames: Int,
        p: Float,
    ) {
        val historyFrames = historyFilled / channels
        val totalFrames = history.size / channels
        val newestFrame = (historyWrite / channels - 1 + totalFrames) % totalFrames
        val rate = SmartDjCurves.vinylTempo(p).toDouble()
        val rateStep = (rate - vinylRate) / frames
        for (i in 0 until frames) {
            vinylRate += rateStep
            vinylLag += 1.0 - vinylRate
            val back = frames - 1 - i + vinylLag
            val whole = back.toInt()
            val fraction = (back - whole).toFloat()
            val audible = whole + 1 < historyFrames
            val newer = (newestFrame - whole + totalFrames) % totalFrames
            val older = (newer - 1 + totalFrames) % totalFrames
            for (c in 0 until channels) {
                work[i * channels + c] =
                    if (audible) {
                        (history[newer * channels + c] * (1f - fraction) + history[older * channels + c] * fraction) / 32768f
                    } else {
                        0f
                    }
            }
        }
        vinylRate = rate
    }

    /**
     * Records [loopMs] of the outgoing song, then repeats it. The audio that follows the loop fades into the
     * loop's start, so every repeat takes exactly [loopMs] and the seam does not click.
     */
    private fun playLoop(
        work: FloatArray,
        frames: Int,
        loopMs: Long,
    ) {
        if (loopFrames == 0) {
            clearLoop()
            loopFrames = (loopMs * sampleRate / 1000).toInt().coerceIn(sampleRate / 4, MAX_LOOP_SECONDS * sampleRate)
            if (loop.size < loopFrames * channels) loop = FloatArray(loopFrames * channels)
        }
        val seam = minOf(SEAM_FRAMES, loopFrames / 4)
        for (i in 0 until frames) {
            if (loopFilled < loopFrames) {
                for (c in 0 until channels) loop[loopFilled * channels + c] = work[i * channels + c]
                loopFilled++
                continue
            }
            if (loopFilled < loopFrames + seam) {
                val t = (loopFilled - loopFrames + 1f) / (seam + 1)
                for (c in 0 until channels) {
                    val at = loopRead * channels + c
                    loop[at] = work[i * channels + c] * (1f - t) + loop[at] * t
                }
                loopFilled++
            }
            for (c in 0 until channels) work[i * channels + c] = loop[loopRead * channels + c]
            loopRead++
            if (loopRead == loopFrames) loopRead = 0
        }
    }

    private fun clearState() {
        highShelf.reset()
        midPeak.reset()
        transitionFilter.reset()
        incomingLowPass.reset()
        userFilter.reset()
        echo.clear()
        userEcho.clear()
        echoDirty = false
        userEchoDirty = false
        echoGate = 1f
        vinylLag = 0.0
        vinylRate = 1.0
        lastTransitionHighPassHz = SmartDjCurves.BASS_FLOOR_HZ
    }

    private companion object {
        const val ENGAGE_SECONDS = 0.080f
        const val ECHO_DELAY_MS = SmartDjDeckControl.DEFAULT_ECHO_DELAY_MS
        const val ECHO_FEEDBACK = 0.40f
        const val ECHO_OUT_FEEDBACK = 0.55f
        const val ECHO_DAMPING_HZ = 3500f
        const val ECHO_WET = 0.30f
        const val USER_ECHO_FEEDBACK = 0.45f
        const val USER_ECHO_WET = 0.35f
        const val USER_ECHO_TAIL_SECONDS = 3
        const val HISTORY_SECONDS = 4
        const val MAX_LOOP_SECONDS = 16
        const val SEAM_FRAMES = 192
    }
}

/** A per-channel shelf or bell whose gain can move every block; retunes on changes over 0.1 dB. */
internal class SmartDjTunableEq(
    private val sampleRate: Int,
    private val channels: Int,
) {
    enum class Kind { HIGH_SHELF, MID_PEAK }

    private val filters = Array(channels) { SmartDjBiquad() }
    private var gainDb = Float.NaN

    fun apply(
        work: FloatArray,
        frames: Int,
        kind: Kind,
        hz: Float,
        gainDb: Float,
    ) {
        if (abs(gainDb) < 0.05f && (this.gainDb.isNaN() || abs(this.gainDb) < 0.05f)) {
            this.gainDb = gainDb
            return
        }
        if (this.gainDb.isNaN() || abs(gainDb - this.gainDb) > 0.1f) {
            val coefficients =
                when (kind) {
                    Kind.HIGH_SHELF -> SmartDjBiquadCoefficients.highShelf(sampleRate.toDouble(), hz.toDouble(), gainDb.toDouble())
                    Kind.MID_PEAK -> SmartDjBiquadCoefficients.peaking(sampleRate.toDouble(), hz.toDouble(), 0.7, gainDb.toDouble())
                }
            for (filter in filters) filter.coefficients = coefficients
            this.gainDb = gainDb
        }
        for (c in 0 until channels) filters[c].process(work, offset = c, frames = frames, stride = channels)
    }

    fun reset() {
        for (filter in filters) filter.reset()
        gainDb = Float.NaN
    }
}

/** A per-channel biquad that retunes only when its cutoff or type really changes. */
internal class SmartDjTunableFilter(
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val filters = Array(channels) { SmartDjBiquad() }
    private var primed = false
    private var highPass = true
    private var cutoffHz = 0f

    fun apply(
        work: FloatArray,
        frames: Int,
        highPass: Boolean,
        hz: Float,
    ) {
        if (!primed || highPass != this.highPass || abs(hz - cutoffHz) > cutoffHz * RETUNE_THRESHOLD) {
            if (primed && highPass != this.highPass) for (filter in filters) filter.reset()
            val coefficients =
                if (highPass) {
                    SmartDjBiquadCoefficients.highPass(sampleRate.toDouble(), hz.toDouble())
                } else {
                    SmartDjBiquadCoefficients.lowPass(sampleRate.toDouble(), hz.toDouble())
                }
            for (filter in filters) filter.coefficients = coefficients
            this.highPass = highPass
            cutoffHz = hz
            primed = true
        }
        for (c in 0 until channels) filters[c].process(work, offset = c, frames = frames, stride = channels)
    }

    fun reset() {
        for (filter in filters) filter.reset()
        primed = false
    }

    private companion object {
        const val RETUNE_THRESHOLD = 0.002f
    }
}

/** Soft ceiling for the effect output: transparent below -1 dBFS, smooth above it. */
fun smartDjSoftClip(x: Float): Float {
    val knee = 0.89f
    val magnitude = abs(x)
    if (magnitude <= knee) return x
    val over = magnitude - knee
    val shaped = knee + (1f - knee) * (over / (over + (1f - knee)))
    return if (x < 0f) -shaped else shaped
}
