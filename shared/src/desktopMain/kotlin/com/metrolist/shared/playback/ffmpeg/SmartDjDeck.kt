package com.metrolist.shared.playback.ffmpeg

import com.metrolist.shared.smartdj.SmartDjAnalyzer
import com.metrolist.shared.smartdj.SmartDjCurves
import com.metrolist.shared.smartdj.SmartDjDeckControl
import com.metrolist.shared.smartdj.SmartDjDeckEffects
import com.metrolist.shared.smartdj.SmartDjDeckRole
import com.metrolist.shared.smartdj.SmartDjFrames
import com.metrolist.shared.smartdj.SmartDjPlanner
import com.metrolist.shared.smartdj.SmartDjStretch
import com.metrolist.shared.smartdj.SmartDjTrackProfile
import com.metrolist.shared.smartdj.SmartDjTransition
import com.metrolist.shared.smartdj.SmartDjUserEffect
import com.metrolist.shared.smartdj.smartDjSoftClip
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * What a deck does in a transition, in the time of its own song: the fade starts at [startMs] and takes [spanMs]
 * of it. Both decks work out every sample's place in the fade themselves, so once their songs are lined up the
 * volumes, filters and effects meet exactly, however much audio waits in the output.
 */
class SmartDjDeckCue(
    val transition: SmartDjTransition,
    val role: SmartDjDeckRole,
    val startMs: Double,
    val spanMs: Double,
    /** Crossfader position while the user holds it, or null while the fade runs by itself. */
    val held: Float? = null,
) {
    fun progressAt(songMs: Double): Float = held ?: ((songMs - startMs) / spanMs).toFloat()
}

/**
 * One Smart DJ deck of the desktop player. It sits between the equalizer and the output of an [AudioRenderer],
 * analyzes the song it plays, runs the effects and the fade of a transition, and matches the tempo. Without a
 * session or a leftover tempo it passes the audio through untouched.
 */
class SmartDjDeck(
    private val sampleRate: Int,
    private val channels: Int,
    private val isActive: () -> Boolean,
    private val userFilter: () -> Float,
    private val userEcho: () -> Boolean,
    private val userEffect: () -> SmartDjUserEffect? = { null },
    private val userBeatMs: () -> Double = { 500.0 },
) {
    // Used only by the thread that renders this deck.
    private var analyzer: SmartDjAnalyzer? = null
    private var effects: SmartDjDeckEffects? = null
    private val stretch = SmartDjStretch(sampleRate, channels)
    private val stretched = SmartDjFrames()
    private var samples = ShortArray(0)
    private var work = FloatArray(0)
    private var block = FloatArray(0)
    private var blockSamples = ShortArray(0)
    private var baseMs = 0.0
    private var inputFrames = 0L
    private var stretching = false
    private var stretchBase = 0L

    // Silence still to play before the first sample, in song time.
    private var leadMs = 0.0

    // NaN before the first block, which starts at its own gain instead of ramping there.
    private var gain = Float.NaN

    @Volatile private var profileSnapshot: SmartDjTrackProfile? = null

    @Volatile private var tempoNow = 1.0

    @Volatile private var levelNow = 1f
    private val pendingShift = AtomicReference<Double?>(null)
    private val pendingNudge = AtomicReference<Double?>(null)
    private val pendingTempo = AtomicReference<Double?>(null)

    /**
     * The running or coming transition, or null while this deck plays alone. The incoming song's deck clears it once
     * its fade is over; an outgoing song stays silent behind its fade until its player closes.
     */
    @Volatile var cue: SmartDjDeckCue? = null

    /** The latest live analysis, or null while this deck has not heard audio in a Smart DJ session. */
    val profile: SmartDjTrackProfile? get() = profileSnapshot?.takeIf { it.heardMs > 0L }

    /** Tempo factor this deck plays at; after a mix it returns to 1 by itself. */
    val tempo: Double get() = pendingTempo.get() ?: tempoNow

    fun setTempo(factor: Double) {
        pendingTempo.set(factor.coerceIn(MIN_TEMPO, MAX_TEMPO))
    }

    /**
     * Moves the song by [ms] against the output at once; only for a deck nobody hears. Before the first sample a
     * negative [ms] puts silence in front of the song.
     */
    fun shift(ms: Double) {
        pendingShift.updateAndGet { (it ?: 0.0) + ms }
    }

    /** Moves an audible song by [ms], as far as [MAX_NUDGE_MS], in one short crossfade. */
    fun nudge(ms: Double) {
        pendingNudge.updateAndGet { ((it ?: 0.0) + ms).coerceIn(-MAX_NUDGE_MS, MAX_NUDGE_MS) }
    }

    /** Whether the audio has to go through [process]. */
    val engaged: Boolean
        get() =
            cue != null || stretching || tempo != 1.0 || levelNow != 1f || isActive() || pendingShift.get() != null ||
                pendingNudge.get() != null || effects?.isIdle == false

    /** Starts a new stream at [mediaMs], after a seek or for a new song; tempo and level of a mix belong to the old place. */
    fun start(mediaMs: Double) {
        baseMs = mediaMs
        cue = null
        pendingTempo.set(null)
        pendingShift.set(null)
        pendingNudge.set(null)
        tempoNow = 1.0
        levelNow = 1f
        inputFrames = 0L
        leadMs = 0.0
        stretching = false
        stretch.reset()
        effects?.reset()
        gain = Float.NaN
        analyzer?.reset((mediaMs * 1_000).toLong(), keepTrackState = false)
        profileSnapshot = null
    }

    /** Media time of the next input sample. */
    private fun inputMs(frame: Long = inputFrames): Double = baseMs + frame * 1_000.0 / sampleRate

    /**
     * Plays the silence in front of a song that is lined up ahead of its first sample. It comes in short blocks, so
     * a [shift] still reaches the rest of it.
     *
     * @return false once the song itself may play
     */
    fun lead(emit: (ByteArray, Double, Double) -> Unit): Boolean {
        if (inputFrames > 0L) return false
        pendingShift.getAndSet(null)?.let { leadMs -= it }
        if (leadMs <= 0.0) {
            // Moved further ahead than the silence was long: the rest skips into the song.
            if (leadMs < 0.0) shift(-leadMs)
            leadMs = 0.0
            return false
        }
        val tempo = tempo
        val frames = (minOf(leadMs / tempo, LEAD_BLOCK_MS) * sampleRate / 1_000).toInt().coerceAtLeast(1)
        emit(ByteArray(frames * channels * 2), baseMs - leadMs, tempo)
        leadMs -= frames * 1_000.0 / sampleRate * tempo
        return true
    }

    /** Counts a block that goes to the output without this deck. */
    fun pass(data: ByteArray) {
        inputFrames += data.size / 2 / channels
    }

    /** Counts [frames] of silence that were cut out of the song. */
    fun skip(frames: Long) {
        baseMs += frames * 1_000.0 / sampleRate
    }

    /**
     * Processes one block of 16-bit little-endian PCM.
     *
     * @param emit receives audio with the media time of its first sample and the tempo factor it plays at
     */
    fun process(
        data: ByteArray,
        emit: (ByteArray, Double, Double) -> Unit,
    ) {
        val count = data.size / 2
        val frames = count / channels
        if (frames == 0) return
        if (samples.size < count) {
            samples = ShortArray(count)
            work = FloatArray(count)
        }
        for (i in 0 until count) samples[i] = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort()
        val chain = effects ?: SmartDjDeckEffects(sampleRate, channels).also { effects = it }
        if (isActive()) {
            val live =
                analyzer ?: SmartDjAnalyzer(sampleRate, channels).also {
                    it.reset((inputMs() * 1_000).toLong(), keepTrackState = false)
                    analyzer = it
                }
            live.accept(samples, count)
            profileSnapshot = live.profile
        }
        pendingTempo.getAndSet(null)?.let { tempoNow = it }
        val step = sampleRate / STEPS_PER_SECOND
        if (block.size < step * channels) {
            block = FloatArray(step * channels)
            blockSamples = ShortArray(step * channels)
        }
        var done = 0
        while (done < frames) {
            val size = minOf(step, frames - done)
            shape(chain, done, size)
            done += size
        }
        output(frames, emit)
    }

    /** Effects, fade and level for a few milliseconds, so a cut lands on its beat and not on a block boundary. */
    private fun shape(
        chain: SmartDjDeckEffects,
        offset: Int,
        frames: Int,
    ) {
        val count = frames * channels
        val from = offset * channels
        for (i in 0 until count) {
            blockSamples[i] = samples[from + i]
            block[i] = samples[from + i] / 32768f
        }
        val startMs = inputMs()
        inputFrames += frames
        val current = cue
        val progress = current?.progressAt(inputMs()) ?: 0f
        val control = control(current, current?.progressAt((startMs + inputMs()) / 2) ?: 0f)
        // Keeps the newest seconds for a rewind or a vinyl stop.
        if (isActive() || current != null) chain.record(blockSamples, count)
        val shaped = (control.engaged || !chain.isIdle) && chain.process(block, frames, control)
        var target = levelNow
        var finished = false
        if (current != null) {
            val (outgoing, incoming) = SmartDjCurves.gains(current.transition.style, progress, current.transition.swap)
            if (current.role == SmartDjDeckRole.OUTGOING) {
                target *= outgoing
            } else {
                target = current.transition.incomingGain * incoming
                levelNow = current.transition.incomingGain
                finished = progress >= 1f
            }
        }
        if (current == null || (current.role == SmartDjDeckRole.INCOMING && finished)) {
            release(frames)
            if (cue === current) cue = null
        }
        val before = if (gain.isNaN()) target else gain
        val ramp = (target - before) / frames
        for (i in 0 until count) {
            var value = block[i]
            if (shaped) value = smartDjSoftClip(value)
            work[from + i] = value * (before + ramp * (i / channels + 1))
        }
        gain = target
    }

    /** After a mix the song slowly returns to its own tempo and level. */
    private fun release(frames: Int) {
        val seconds = frames.toDouble() / sampleRate
        if (levelNow < 1f) levelNow = minOf(1f, levelNow + (seconds / LEVEL_RELEASE_SECONDS).toFloat())
        val tempo = tempoNow
        if (tempo != 1.0 && pendingTempo.get() == null) {
            val step = seconds * SmartDjPlanner.TEMPO_RELEASE_PER_SECOND
            tempoNow =
                if (abs(tempo - 1.0) <= step) {
                    1.0
                } else if (tempo > 1.0) {
                    tempo - step
                } else {
                    tempo + step
                }
        }
    }

    private fun control(
        current: SmartDjDeckCue?,
        progress: Float,
    ): SmartDjDeckControl {
        // The outgoing song stays untouched until its fade starts, and the incoming one is on its own after it.
        val alone =
            current == null || (current.role == SmartDjDeckRole.OUTGOING && progress < 0f) ||
                (current.role == SmartDjDeckRole.INCOMING && progress >= 1f)
        if (alone) {
            if (!isActive()) return SmartDjDeckControl.Idle
            return SmartDjDeckControl(
                userFilter = userFilter(),
                userEcho = userEcho(),
                userEffect = userEffect(),
                userBeatMs = userBeatMs(),
            )
        }
        val plan = current.transition
        val outgoing = current.role == SmartDjDeckRole.OUTGOING
        return SmartDjDeckControl(
            role = current.role,
            progress = progress.coerceIn(0f, 1f),
            style = plan.style,
            bassSwap = plan.bassSwap,
            echoOut = plan.echoOut && outgoing,
            userFilter = userFilter(),
            userEcho = userEcho(),
            threeBand = plan.threeBand,
            earlyBassSwap = plan.earlyBassSwap,
            loopMs = if (outgoing) plan.loopMs else 0L,
            echoDelayMs = plan.echoDelayMs,
            swap = plan.swap,
            userEffect = userEffect(),
            userBeatMs = userBeatMs(),
        )
    }

    private fun output(
        frames: Int,
        emit: (ByteArray, Double, Double) -> Unit,
    ) {
        val moved = pendingShift.getAndSet(null)
        val nudged = pendingNudge.getAndSet(null)
        if (!stretching) {
            if (tempoNow == 1.0 && moved == null && nudged == null) {
                emit(bytes(work, frames * channels), inputMs(inputFrames - frames), 1.0)
                return
            }
            stretching = true
            stretch.reset()
            stretchBase = inputFrames - frames
        }
        stretch.tempo = tempoNow
        moved?.let { stretch.shift((it * sampleRate / 1_000).toLong()) }
        nudged?.let { stretch.nudge((it * sampleRate / 1_000).toLong()) }
        stretch.feed(work, frames)
        render(ending = false, emit)
        // Back at its own tempo with nothing held back, the song can go straight through again.
        if (tempoNow == 1.0 && cue == null && stretch.isDrained) stretching = false
    }

    private fun render(
        ending: Boolean,
        emit: (ByteArray, Double, Double) -> Unit,
    ) {
        stretched.clear()
        val from = stretch.position
        stretch.render(stretched, ending)
        if (stretched.size >
            0
        ) {
            emit(bytes(stretched.values, stretched.size), inputMs(stretchBase) + from * 1_000.0 / sampleRate, stretch.tempo)
        }
    }

    /** Hands out what the tempo matching still holds at the end of the song. */
    fun drain(emit: (ByteArray, Double, Double) -> Unit) {
        if (stretching) render(ending = true, emit)
        stretching = false
    }

    private fun bytes(
        values: FloatArray,
        count: Int,
    ): ByteArray {
        val result = ByteArray(count * 2)
        for (i in 0 until count) {
            val sample = (values[i] * 32768f).toInt().coerceIn(-32768, 32767)
            result[2 * i] = sample.toByte()
            result[2 * i + 1] = (sample shr 8).toByte()
        }
        return result
    }

    companion object {
        /** A nudge repeats or skips music, and this much is always at hand. */
        const val MAX_NUDGE_MS = 100.0
        private const val MIN_TEMPO = 0.85
        private const val MAX_TEMPO = 1.15
        private const val STEPS_PER_SECOND = 200
        private const val LEAD_BLOCK_MS = 20.0
        private const val LEVEL_RELEASE_SECONDS = 10.0
    }
}
