package com.metrolist.shared.playback.ffmpeg

import com.metrolist.shared.playback.SMART_DJ_MAX_SONG_MS
import com.metrolist.shared.smartdj.SmartDjSongAnalyzer
import com.metrolist.shared.smartdj.SmartDjSongMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** Maps whole songs with the decoder that also plays them, so the map and the player agree on every position. */
object SmartDjFileMapper {
    suspend fun map(file: File): SmartDjSongMap? {
        val decoder = AudioDecoder(file.path)
        try {
            if (decoder.duration > SMART_DJ_MAX_SONG_MS) return null
            var analyzer: SmartDjSongAnalyzer? = null
            var samples = ShortArray(0)
            while (true) {
                currentCoroutineContext().ensureActive()
                val data = decoder.readPCMFrame() ?: break
                val target =
                    analyzer ?: SmartDjSongAnalyzer(
                        decoder.sampleRate,
                        decoder.audioChannels,
                        startMs = decoder.frameGrabber.timestamp / 1_000.0,
                    ).also { analyzer = it }
                val count = data.size / 2
                if (samples.size < count) samples = ShortArray(count)
                for (i in 0 until count) samples[i] = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort()
                target.accept(samples, count)
            }
            return analyzer?.finish()
        } finally {
            decoder.close()
        }
    }
}
