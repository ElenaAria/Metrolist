package com.metrolist.android.playback

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.metrolist.shared.playback.SMART_DJ_MAX_SONG_MS
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjSongAnalyzer
import com.metrolist.shared.smartdj.SmartDjSongMap
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.ByteOrder

/**
 * Maps complete songs for Smart DJ: the whole audio file is decoded with the platform decoder well ahead of
 * playback and analyzed, so transitions can be planned from the song's structure. Songs whose audio cannot be
 * had as a whole keep the live analysis instead.
 */
internal object SmartDjSongMapper {
    private const val TAG = "SmartDjSongMapper"
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private val mutex = Mutex()

    /**
     * Maps [resource] once, storing the result in [SmartDj.Maps]; returns the map or null.
     *
     * @param mayLoad false to map only songs that are stored or that playback has begun to load
     */
    suspend fun map(
        resource: PlaybackResource,
        audio: AudioCacheManager,
        mayLoad: Boolean = true,
    ): SmartDjSongMap? {
        val videoId = resource.videoId
        SmartDj.Maps.recall(videoId)?.let { return it }
        return mutex.withLock {
            SmartDj.Maps.get(videoId)?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                try {
                    val map = audio.readSong(resource, mayLoad, ::decode) ?: return@withContext null
                    Timber.tag(TAG).d(
                        "Mapped %s: bpm=%.1f sections=%d intro=%d outro=%d drop=%s",
                        videoId,
                        map.bpm ?: 0.0,
                        map.sections.size,
                        map.introEndMs,
                        map.outroStartMs,
                        map.dropMs,
                    )
                    SmartDj.Maps.put(videoId, map)
                    map
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Timber.tag(TAG).w(error, "Could not map %s", videoId)
                    null
                }
            }
        }
    }

    private suspend fun decode(extractor: MediaExtractor): SmartDjSongMap? {
        var codec: MediaCodec? = null
        try {
            val track =
                (0 until extractor.trackCount).firstOrNull { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) inputFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            if (durationUs > SMART_DJ_MAX_SONG_MS * 1_000L) return null
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            val decoder = MediaCodec.createDecoderByType(mime).also { codec = it }
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var analyzer: SmartDjSongAnalyzer? = null
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var floatOutput = false
            var samples = ShortArray(0)
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val buffer = checkNotNull(decoder.getInputBuffer(inputIndex))
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = decoder.outputFormat
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        floatOutput =
                            format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }

                    outputIndex >= 0 -> {
                        if (info.size > 0) {
                            val output = checkNotNull(decoder.getOutputBuffer(outputIndex))
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            val target =
                                analyzer ?: SmartDjSongAnalyzer(
                                    sampleRate,
                                    channels,
                                    startMs = info.presentationTimeUs.coerceAtLeast(0L) / 1_000.0,
                                ).also { analyzer = it }
                            val count = if (floatOutput) info.size / 4 else info.size / 2
                            if (samples.size < count) samples = ShortArray(count)
                            val ordered = output.order(ByteOrder.nativeOrder())
                            if (floatOutput) {
                                val floats = ordered.asFloatBuffer()
                                for (i in 0 until count) samples[i] = (floats.get(i) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            } else {
                                ordered.asShortBuffer().get(samples, 0, count)
                            }
                            target.accept(samples, count)
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            return analyzer?.finish()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }
}
