package me.rerere.rikkahub.data.orbis.spaces

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

internal data class SpaceImportedVideo(
    val posterJpegBytes: ByteArray,
    val videoBytes: ByteArray,
    val mime: String,
    val durationMs: Long,
)

internal fun formatSpaceVideoDuration(durationMs: Long?): String {
    val safeSec = ((durationMs ?: 0L).coerceAtLeast(0L) / 1000L)
    val min = safeSec / 60L
    val sec = safeSec % 60L
    return "%d:%02d".format(min, sec)
}

/** Picker-only short video import: enforces size/duration/container caps and extracts a JPEG cover frame. */
internal suspend fun importCompanionSpaceVideo(context: Context, uri: Uri): SpaceImportedVideo = withContext(Dispatchers.IO) {
    require(uri.scheme in setOf("content", "file")) { "space_video_invalid" }
    val tempFile = File.createTempFile("orbis-space-video-", ".tmp", context.cacheDir)
    try {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                require(out.size() + n <= CompanionSpaceLimits.VIDEO_BYTES) { "space_video_too_large" }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: error("space_video_invalid")
        require(bytes.isNotEmpty()) { "space_video_invalid" }
        val mime = spaceVideoMime(bytes) ?: error("space_video_invalid")
        FileOutputStream(tempFile).use { it.write(bytes) }
        extractVideoMetadataAndPoster(tempFile, bytes, mime)
    } finally {
        tempFile.delete()
    }
}

/** Host-resolved local chat video file import: validates size, container, duration, and cover frame. */
internal fun importCompanionSpaceVideoFile(file: File): SpaceImportedVideo {
    require(file.isFile && file.length() in 1..CompanionSpaceLimits.VIDEO_BYTES.toLong()) { "space_video_too_large" }
    val bytes = file.inputStream().use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            require(out.size() + n <= CompanionSpaceLimits.VIDEO_BYTES) { "space_video_too_large" }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
    val mime = spaceVideoMime(bytes) ?: error("space_video_invalid")
    return extractVideoMetadataAndPoster(file, bytes, mime)
}

private fun extractVideoMetadataAndPoster(file: File, bytes: ByteArray, mime: String): SpaceImportedVideo {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        require(durationMs > 0L) { "space_video_invalid" }
        require(durationMs <= CompanionSpaceLimits.VIDEO_MAX_DURATION_MS) { "space_video_too_long" }
        val probeUs = minOf(500_000L, (durationMs / 2L) * 1000L)
        val rawFrame = retriever.getFrameAtTime(probeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.frameAtTime
            ?: error("space_video_invalid")
        var scaled: Bitmap = rawFrame
        try {
            val longest = max(rawFrame.width, rawFrame.height)
            if (longest > 1280) {
                val factor = 1280f / longest.toFloat()
                val w = (rawFrame.width * factor).roundToInt().coerceAtLeast(1)
                val h = (rawFrame.height * factor).roundToInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(rawFrame, w, h, true)
            }
            val jpegOut = ByteArrayOutputStream()
            require(scaled.compress(Bitmap.CompressFormat.JPEG, 85, jpegOut)) { "space_video_invalid" }
            val poster = jpegOut.toByteArray()
            require(poster.size in 1..CompanionSpaceLimits.MEDIA_BYTES) { "space_video_invalid" }
            return SpaceImportedVideo(
                posterJpegBytes = poster,
                videoBytes = bytes,
                mime = mime,
                durationMs = durationMs,
            )
        } finally {
            if (scaled !== rawFrame) scaled.recycle()
            rawFrame.recycle()
        }
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: IllegalStateException) {
        throw e
    } catch (_: Exception) {
        error("space_video_invalid")
    } finally {
        runCatching { retriever.release() }
    }
}
