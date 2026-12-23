package com.metrolist.android.playback

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Util
import com.metrolist.shared.playback.playbackCrossfadeGains
import java.nio.ByteBuffer
import java.nio.ByteOrder

// A system effect can take volume control for the entire audio session. Fade each track before Android mixes them.
internal class PcmCrossfade(
    private val output: AudioPlayoutTracker.OutputProgress,
) {
    class Fade(
        val incoming: Boolean,
        val progress: Float,
        val durationMs: Long,
        val speed: Float,
        /** Gain of this track at a progress, or null for the equal-power crossfade. Progress is negative before the fade starts. */
        val curve: ((Float) -> Float)? = null,
    )

    private val channels = Integer.bitCount(output.config.channelMask)
    private var scratch = AudioProcessor.EMPTY_BUFFER
    private var lastGain = 1f
    private var pending: ByteBuffer? = null

    fun write(
        buffer: ByteBuffer,
        waiting: Boolean,
        fade: Fade?,
        encodedAccessUnitCount: Int,
        presentationTimeUs: Long,
    ): Boolean {
        val data =
            pending ?: when {
                waiting -> {
                    // Media3 needs pending audio to become ready. Leave the rest unscaled until we know if this is a fade or a skip.
                    if (output.writtenBytes > 0) return false
                    lastGain = 0f
                    scale(buffer, 1, 0f)
                }

                fade == null -> {
                    lastGain = 1f
                    buffer
                }

                else -> {
                    // Target the end of this block on the playout clock, including PCM already queued in AudioTrack.
                    val frames = buffer.remaining() / (channels * 2)
                    val endUs = Util.sampleCountToDurationUs(output.writtenBytes / (channels * 2) + frames, output.config.sampleRate)
                    val queuedUs = (endUs - output.positionUs.coerceAtLeast(0L)).coerceAtLeast(0L)
                    val speed = if (output.config.usePlaybackParameters) 1f else fade.speed
                    val progress = fade.progress + queuedUs * speed / (fade.durationMs * 1_000f)
                    val gain =
                        fade.curve?.invoke(progress)
                            ?: playbackCrossfadeGains(progress).let { if (fade.incoming) it.second else it.first }
                    if (output.writtenBytes == 0L && fade.incoming) lastGain = 0f
                    scale(buffer, frames, gain)
                }
            }
        // A nonblocking write can consume only part of the block. Retry those exact samples without scaling them twice.
        val start = data.position()
        val handled = output.audioOutput.write(data, encodedAccessUnitCount, presentationTimeUs)
        pending = if (handled) null else data
        if (data !== buffer) buffer.position(buffer.position() + (data.position() - start))
        return handled && !buffer.hasRemaining()
    }

    private fun scale(
        input: ByteBuffer,
        frames: Int,
        gain: Float,
    ): ByteBuffer {
        val size = frames * channels * 2
        if (scratch.capacity() < size) scratch = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        scratch.clear()
        var offset = input.position()
        val step = (gain - lastGain) / frames
        repeat(frames) { frame ->
            val level = lastGain + step * (frame + 1)
            repeat(channels) {
                scratch.putShort((input.getShort(offset) * level).toInt().toShort())
                offset += 2
            }
        }
        lastGain = gain
        scratch.flip()
        return scratch
    }
}
