package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjAnalyzer
import com.metrolist.shared.smartdj.SmartDjDeckControl
import com.metrolist.shared.smartdj.SmartDjDeckEffects
import com.metrolist.shared.smartdj.SmartDjDeckRole
import com.metrolist.shared.smartdj.SmartDjTrackProfile
import com.metrolist.shared.smartdj.SmartDjTransition
import com.metrolist.shared.smartdj.smartDjSoftClip
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * What a deck does in a transition: [progress] as heard at [positionMs] of the deck's own song, rising by 1 over
 * [spanMs] of it, or held while [spanMs] is null. A deck renders up to 750 ms ahead of what is heard, so it works out
 * the progress of each block from the block's place in the song.
 */
internal class SmartDjDeckTransition(
    val transition: SmartDjTransition,
    val role: SmartDjDeckRole,
    private val progress: Float,
    private val positionMs: Long,
    private val spanMs: Float?,
) {
    fun progressAt(songMs: Double): Float {
        if (spanMs == null || spanMs <= 0f) return progress
        return progress + ((songMs - positionMs).coerceIn(0.0, MAX_RENDER_LEAD_MS) / spanMs).toFloat()
    }

    private companion object {
        const val MAX_RENDER_LEAD_MS = 4_000.0
    }
}

/**
 * One Smart DJ deck in a player's PCM chain. While a Smart DJ session runs it analyzes the media-time
 * PCM it passes through, and during a transition it applies the bass swap and echo-out for its role.
 * It sits before silence skipping and Sonic, so its timeline is the song's own.
 */
@OptIn(UnstableApi::class)
class SmartDjDeckAudioProcessor : BaseAudioProcessor() {
    private var analyzer: SmartDjAnalyzer? = null
    private var effects: SmartDjDeckEffects? = null
    private var samples = ShortArray(0)
    private var work = FloatArray(0)
    private var pendingInput = AudioProcessor.EMPTY_BUFFER
    private var pendingOutput = AudioProcessor.EMPTY_BUFFER

    /** The running transition, or null while this deck plays alone. */
    @Volatile internal var transition: SmartDjDeckTransition? = null

    private var flushPositionUs = 0L
    private var framesSinceFlush = 0L
    private var streamSampleRate = 0

    /** The latest analysis, or null while this deck has not heard audio in a Smart DJ session. */
    val profile: SmartDjTrackProfile? get() = analyzer?.profile?.takeIf { it.heardMs > 0L }

    fun release() {
        transition = null
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        analyzer =
            SmartDjAnalyzer(
                inputAudioFormat.sampleRate,
                inputAudioFormat.channelCount,
            ).also { it.reset(flushPositionUs, keepTrackState = false) }
        effects = SmartDjDeckEffects(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        streamSampleRate = 0
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (pendingOutput.hasRemaining()) return
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
        val size = inputBuffer.remaining()
        if (size == 0) return
        val chain = effects
        val count = size / 2
        val control = deckControl()
        framesSinceFlush += count / inputAudioFormat.channelCount
        val shaping = chain != null && (control.engaged || !chain.isIdle)
        val analyzing = SmartDj.isActive && analyzer != null
        if (!shaping && !analyzing) {
            pendingInput = inputBuffer
            pendingOutput = inputBuffer.duplicate().order(inputBuffer.order())
            return
        }
        if (samples.size < count) samples = ShortArray(count)
        inputBuffer.asShortBuffer().get(samples, 0, count)
        if (analyzing) {
            analyzer?.accept(samples, count)
            // Keeps the newest seconds for a rewind.
            chain?.record(samples, count)
        }
        if (!shaping) {
            pendingInput = inputBuffer
            pendingOutput = inputBuffer.duplicate().order(inputBuffer.order())
            return
        }
        inputBuffer.position(inputBuffer.limit())
        val channels = inputAudioFormat.channelCount
        if (work.size < count) work = FloatArray(count)
        for (i in 0 until count) work[i] = samples[i] / 32768f
        val frames = count / channels
        val touched = chain.process(work, frames, control)
        if (touched) {
            for (i in 0 until count) {
                samples[i] = (smartDjSoftClip(work[i]) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        val output = replaceOutputBuffer(size)
        output.asShortBuffer().put(samples, 0, count)
        output.position(count * 2)
        output.flip()
    }

    private fun positionUs(): Long =
        flushPositionUs + if (streamSampleRate > 0) framesSinceFlush * C.MICROS_PER_SECOND / streamSampleRate else 0L

    private fun deckControl(): SmartDjDeckControl {
        val current = transition
        val progress = current?.progressAt(positionUs() / 1_000.0) ?: 0f
        // The outgoing song stays untouched until its fade starts; the incoming one is prepared while it is muted.
        if (current == null || (current.role == SmartDjDeckRole.OUTGOING && progress < 0f)) {
            if (!SmartDj.isActive) return SmartDjDeckControl.Idle
            return SmartDjDeckControl(
                userFilter = SmartDj.userFilter,
                userEcho = SmartDj.userEcho,
                userEffect = SmartDj.userEffect,
                userBeatMs = SmartDj.userBeatMs,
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
            userFilter = SmartDj.userFilter,
            userEcho = SmartDj.userEcho,
            threeBand = plan.threeBand,
            earlyBassSwap = plan.earlyBassSwap,
            loopMs = if (outgoing) plan.loopMs else 0L,
            echoDelayMs = plan.echoDelayMs,
            swap = plan.swap,
            userEffect = SmartDj.userEffect,
            userBeatMs = SmartDj.userBeatMs,
        )
    }

    override fun getOutput(): ByteBuffer {
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            super.getOutput()
            return pendingOutput
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = super.isEnded() && !pendingOutput.hasRemaining()

    override fun onQueueEndOfStream() {
        if (!pendingOutput.hasRemaining() && pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        val nextPositionUs = streamMetadata.positionOffsetUs.coerceAtLeast(0L)
        // Media3 also flushes the chain for every tempo change, where the song simply goes on. Only a seek or a new
        // song moves the timeline; resetting on a tempo change would drop the running effects and the learned beats.
        if (streamSampleRate > 0 && framesSinceFlush > 0L && abs(nextPositionUs - positionUs()) <= CONTINUOUS_FLUSH_US) return
        flushPositionUs = nextPositionUs
        framesSinceFlush = 0L
        streamSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(0)
        analyzer?.reset(flushPositionUs, keepTrackState = false)
        effects?.reset()
    }

    override fun onReset() {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        analyzer = null
        effects = null
        transition = null
        streamSampleRate = 0
        framesSinceFlush = 0L
    }

    private companion object {
        const val CONTINUOUS_FLUSH_US = 40_000L
    }
}
