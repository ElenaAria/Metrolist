package com.metrolist.shared.playback

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.ffmpeg.HttpRangeInputStream
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.smartdj.SmartDjMapStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.URI
import kotlin.math.log10

/** Songs above this length are sets or podcasts, which nobody mixes and which take long to analyze. */
const val SMART_DJ_MAX_SONG_MS = 20 * 60_000L

/**
 * Runs [read] on a complete audio file of [resource], loading the parts that are missing. What had to be loaded
 * goes into the session's playback cache when the user's cache settings allow it, so the song need not be loaded
 * again to play.
 *
 * @param captures directory of the session's playback cache
 * @param budgetBytes what that cache may take, or 0 to keep nothing
 * @param mayLoad false to take only songs that are stored or that playback has begun to load
 * @return the result of [read], or null when the whole song cannot be had
 */
suspend fun <T : Any> readWholeSong(
    resource: PlaybackResource,
    captures: File,
    budgetBytes: Long,
    audioQuality: AudioQuality?,
    mayLoad: Boolean = true,
    read: suspend (File) -> T?,
): T? =
    withContext(Dispatchers.IO) {
        if (resource.isLive || resource.isMuxedProgressive) return@withContext null
        localAudioFile(resource.url)?.let { return@withContext if (it.isFile) read(it) else null }
        val file = File.createTempFile("smartdj-", ".audio")
        try {
            // Playback may have read a part of this song already; only the rest is fetched then.
            val captured =
                DirectPlaybackCache.complete(resource) ||
                    DirectPlaybackCache.hasComplete(resource) ||
                    (mayLoad && PlaybackPreCache.prefetch(resource, captures, budgetBytes, audioQuality = audioQuality, allowSabr = true))
            if (!captured || !DirectPlaybackCache.copyComplete(resource, file)) {
                if (!mayLoad) return@withContext null
                download(resource, file)
            }
            read(file)
        } finally {
            file.delete()
        }
    }

/** What loudness normalization adds to or takes from the audio of this resource, in dB. */
fun PlaybackResource?.normalizationGainDb(): Float =
    20f *
        log10(
            playbackNormalizationGain(
                loudnessDb = this?.loudnessDb,
                enabled = Settings.shared.audioNormalization,
                level = Settings.shared.loudnessLevel,
                perceptualLoudnessDb = this?.perceptualLoudnessDb,
            ),
        )

private fun localAudioFile(url: String): File? =
    when {
        url.startsWith("file:") -> runCatching { File(URI(url)) }.getOrNull()
        "://" in url -> null
        else -> File(url)
    }

private suspend fun download(
    resource: PlaybackResource,
    destination: File,
) {
    if (resource.isSabr) {
        downloadSabrAudio(resource, destination, maxBytes = MAX_DOWNLOAD_BYTES)
        return
    }
    val size = resource.contentLengthBytes?.takeIf { it in 1L..MAX_DOWNLOAD_BYTES }
    if (size == null || !resource.isDirectFile ||
        !resource.url.startsWith("https://")
    ) {
        throw IOException("The song cannot be loaded as a whole")
    }
    HttpRangeInputStream(url = resource.url, requestHeaders = resource.headers, mediaSize = size).use { input ->
        destination.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var written = 0L
            while (written < size) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                written += count
            }
            if (written < size) throw IOException("The song ended after $written of $size bytes")
        }
    }
}

private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024

/** Song maps as files in [directory]; the oldest ones go when there are many. */
class SmartDjMapFiles(
    private val directory: File,
) : SmartDjMapStore {
    // Video IDs differ in case, file names on Windows and macOS do not.
    private fun file(videoId: String): File = File(directory, videoId.encodeToByteArray().toHexString())

    override fun load(videoId: String): String? = runCatching { file(videoId).takeIf { it.isFile }?.readText() }.getOrNull()

    override fun save(
        videoId: String,
        map: String,
    ) {
        try {
            directory.mkdirs()
            val pending = File.createTempFile("map-", ".tmp", directory)
            pending.writeText(map)
            val target = file(videoId)
            if (!pending.renameTo(target)) {
                pending.copyTo(target, overwrite = true)
                pending.delete()
            }
            val files = directory.listFiles().orEmpty()
            if (files.size >
                MAX_FILES
            ) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES + PRUNE_STEP).forEach { it.delete() }
            }
        } catch (_: IOException) {
            // Without its file the song is analyzed again in the next session.
        }
    }

    private companion object {
        const val MAX_FILES = 1_000
        const val PRUNE_STEP = 100
    }
}
