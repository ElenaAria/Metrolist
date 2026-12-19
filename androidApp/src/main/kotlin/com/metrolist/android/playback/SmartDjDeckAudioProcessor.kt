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
import com.metrolist.shared.smartdj.SmartDjTransitionStyle
import com.metrolist.shared.smartdj.smartDjSoftClip
import java.nio.ByteBuffer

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

    @Volatile var role = SmartDjDeckRole.SOLO

    @Volatile var progress = 0f

    @Volatile var bassSwap = false

    @Volatile var echoOut = false

    @Volatile var style = SmartDjTransitionStyle.BLEND

    @Volatile var threeBand = false

    @Volatile var earlyBassSwap = false

    @Volatile var loopMs = 0L

    @Volatile private var flushPositionUs = 0L

    /** The latest analysis, or null while this deck has not heard audio in a Smart DJ session. */
    val profile: SmartDjTrackProfile? get() = analyzer?.profile?.takeIf { it.heardMs > 0L }

    fun setTransition(
        role: SmartDjDeckRole,
        progress: Float,
        bassSwap: Boolean,
        echoOut: Boolean,
        style: SmartDjTransitionStyle = SmartDjTransitionStyle.BLEND,
        threeBand: Boolean = false,
        earlyBassSwap: Boolean = false,
        loopMs: Long = 0L,
    ) {
        this.threeBand = threeBand
        this.earlyBassSwap = earlyBassSwap
        this.loopMs = loopMs
        this.style = style
        this.bassSwap = bassSwap
        this.echoOut = echoOut
        this.progress = progress.coerceIn(0f, 1f)
        this.role = role
    }

    fun release() {
        role = SmartDjDeckRole.SOLO
        progress = 0f
        loopMs = 0L
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        analyzer =
            SmartDjAnalyzer(
                inputAudioFormat.sampleRate,
                inputAudioFormat.channelCount,
            ).also { it.reset(flushPositionUs, keepTrackState = false) }
        effects = SmartDjDeckEffects(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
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
        val control =
            if (SmartDj.isActive || role != SmartDjDeckRole.SOLO) {
                SmartDjDeckControl(
                    role = role,
                    progress = progress,
                    style = style,
                    bassSwap = bassSwap,
                    echoOut = echoOut,
                    userFilter = SmartDj.userFilter,
                    userEcho = SmartDj.userEcho,
                    threeBand = threeBand,
                    earlyBassSwap = earlyBassSwap,
                    loopMs = loopMs,
                )
            } else {
                SmartDjDeckControl.Idle
            }
        val shaping = chain != null && (control.engaged || !chain.isIdle)
        val analyzing = SmartDj.isActive && analyzer != null
        if (!shaping && !analyzing) {
            pendingInput = inputBuffer
            pendingOutput = inputBuffer.duplicate().order(inputBuffer.order())
            return
        }
        val count = size / 2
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
        flushPositionUs = streamMetadata.positionOffsetUs.coerceAtLeast(0L)
        // A flush is a seek or a new song; the media timeline restarts, so learned beats no longer line up.
        analyzer?.reset(flushPositionUs, keepTrackState = false)
        effects?.reset()
    }

    override fun onReset() {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        analyzer = null
        effects = null
        role = SmartDjDeckRole.SOLO
        progress = 0f
    }
}
