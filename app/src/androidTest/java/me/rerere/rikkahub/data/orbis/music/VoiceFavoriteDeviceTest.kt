package me.rerere.rikkahub.data.orbis.music

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.voiceNotePlaybackKey
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Real local media decoder and player; only synthetic files in the isolated test package. */
class VoiceFavoriteDeviceTest {
    @Test fun realWavFavoritesSurviveSourceAndCacheRemovalPlayAndDeleteWithoutTouchingExport() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "org.orbis.agent.bodylab") { "isolated_package_required" }
        val unique = "voice-favorite-device-${UUID.randomUUID()}"
        val uploads = File(context.filesDir, "upload/$unique").also { check(it.mkdirs()) }
        val scratch = File(context.cacheDir, unique).also { check(it.mkdirs()) }
        val exports = File(context.getExternalFilesDir(null), unique).also { check(it.mkdirs()) }
        val runtime = withContext(Dispatchers.IO) { MusicRuntime.get(context) }
        val ids = mutableListOf<String>()
        suspend fun awaitPlayback(test: () -> Boolean) = withTimeout(15000) { while(!test()) delay(50) }
        fun wav(name: String): File {
            val count = 8000 * 16
            val b = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            b.putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray()).putInt(count * 2)
            repeat(count) { b.putShort(0) }
            return File(uploads, name).also { it.writeBytes(b.array()) }
        }
        try {
            val originals = listOf(wav("one.wav"), wav("two.wav"))
            val bytes = originals.first().readBytes()
            val exported = File(exports, "separately-exported.wav").also { it.writeBytes(bytes) }
            val tracks = originals.mapIndexed { index, file ->
                val audio = UIMessagePart.Audio(url = Uri.fromFile(file).toString(),
                    metadata = orbisVoiceNoteMetadata("Synthetic local voice", durationMs = 16000, noteId = "$unique-$index"))
                val sourceKey = audio.voiceNotePlaybackKey("$unique-message-$index", "0:direct")
                val result = runtime.favoriteVoice(audio, sourceKey, "合成语音条 ${index + 1}")
                ids += result.track.id
                assertTrue(result.added); assertEquals(MusicKind.VOICE, result.track.kind)
                assertTrue(result.track.durationMs in 15900L..16100L)
                assertArrayEquals(file.readBytes(), runtime.store.audio(result.track).readBytes())
                assertFalse(runtime.favoriteVoice(audio, sourceKey, "不可覆盖原名").added)
                result.track
            }
            File(scratch, "temporary-audio.wav").writeBytes(bytes)
            assertTrue(uploads.deleteRecursively()); assertTrue(scratch.deleteRecursively())
            val reopened = MusicRepository(runtime.store.root)
            tracks.forEach { assertEquals(it, reopened.track(it.id)); assertArrayEquals(bytes, reopened.audio(it).readBytes()) }
            runtime.command("mode", repeat = "off")
            runtime.command("play", ids)
            awaitPlayback { runtime.playback.value.trackId == ids[0] && runtime.playback.value.playing }
            runtime.command("next")
            awaitPlayback { runtime.playback.value.trackId == ids[1] && runtime.playback.value.playing }
            assertTrue(runtime.deleteTrack(ids[1], tracks[1].revision))
            awaitPlayback { ids[1] !in runtime.playback.value.queue && !runtime.playback.value.playing }
            assertFalse(runtime.store.audio(tracks[1]).exists())
            assertTrue(runtime.store.audio(tracks[0]).isFile)
            assertArrayEquals(bytes, exported.readBytes())
            assertTrue(runtime.deleteTrack(ids[0], tracks[0].revision))
            assertArrayEquals(bytes, exported.readBytes())
        } finally {
            runtime.command("pause")
            ids.forEach { id -> runtime.store.state.value.tracks.firstOrNull { it.id == id }?.let { runtime.deleteTrack(id, it.revision) } }
            uploads.deleteRecursively(); scratch.deleteRecursively(); exports.deleteRecursively()
        }
    }
}
