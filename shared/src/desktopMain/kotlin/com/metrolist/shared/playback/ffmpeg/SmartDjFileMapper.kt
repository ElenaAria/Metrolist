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
            // The decoder cuts the padding off the first Opus frame but keeps its time, so the second frame tells the start.
            val first = decoder.readPCMFrame() ?: return null
            val second = decoder.readPCMFrame() ?: return null
            val firstMs = first.size / 2 / decoder.audioChannels * 1_000.0 / decoder.sampleRate
            val startMs = decoder.frameGrabber.timestamp / 1_000.0 - firstMs
            val analyzer = SmartDjSongAnalyzer(decoder.sampleRate, decoder.audioChannels, startMs)
            analyzer.accept(first)
            analyzer.accept(second)
            while (true) {
                currentCoroutineContext().ensureActive()
                analyzer.accept(decoder.readPCMFrame() ?: break)
            }
            return analyzer.finish()
        } finally {
            decoder.close()
        }
    }

    private fun SmartDjSongAnalyzer.accept(data: ByteArray) {
        val samples = ShortArray(data.size / 2) { ((data[2 * it].toInt() and 0xff) or (data[2 * it + 1].toInt() shl 8)).toShort() }
        accept(samples, samples.size)
    }
}
