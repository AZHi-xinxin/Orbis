package me.rerere.rikkahub.data.orbis.music.creation

import android.net.Uri
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.orbis.music.MusicRepository
import me.rerere.rikkahub.data.orbis.music.MusicRuntime
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID

class SongCreationAudioDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().also {
        check(it is IsolatedGenerationLoopRunner)
    }.targetContext

    private fun wav(dir: File, name: String, rate: Int, value: Short): File {
        val samples = rate * 2
        val b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { b.putShort(if (it < rate / 4) 0 else value) }
        return File(dir, name).apply { writeBytes(b.array()) }
    }

    @Test fun androidDecoderKeepsLeadingSilenceAndResamplesMonoToStereo() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "song-decoder-").toFile()
        try {
            // 40 kHz is also returned by the verified Kits conversion endpoint.
            for (rate in listOf(8000, 40000)) {
                val source = wav(dir, "source-$rate.wav", rate, 12000)
                val bytes = source.readBytes()
                val pcm = File(dir, "output.pcm")
                decodeSongPcm(source, pcm)
                assertArrayEquals(bytes, source.readBytes())
                assertEquals(2L * SONG_MIX_RATE * 4, pcm.length())
                val samples = ByteBuffer.wrap(pcm.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                repeat(8000) { assertEquals(0.toShort(), samples.short) }
                samples.position(SONG_MIX_RATE * 4)
                val left = samples.short; val right = samples.short
                assertEquals(left, right); assertTrue(left in 11990..12000)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun nativeProjectMixPreservesSourcesAndImportsPlayableResultWithLyrics() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "song-native-").toFile()
        val runtime = SongCreationRuntime.get(context)
        val owner = UUID.randomUUID().toString()
        assertFalse(runtime.store.draftEnabled(owner))
        val project = runtime.store.create(owner, "合成测试", "合成歌曲 ${UUID.randomUUID()}", "这是合成测试歌词", "测试")
        try {
            val original = wav(dir, "backing.wav", 8000, 10000)
            val vocals = wav(dir, "voice.wav", 16000, 7000)
            val originalBytes = original.readBytes(); val voiceBytes = vocals.readBytes()
            runtime.import(project.id, SongFileRole.BACKING, Uri.fromFile(original))
            runtime.import(project.id, SongFileRole.CONVERTED, Uri.fromFile(vocals))
            val files = runtime.store.get(project.id).files
            runtime.mix(project.id, files[0].id, files[1].id, .85f, 1f, 0)
            withTimeout(30000) { while (runtime.store.get(project.id).jobs.last().state == "submitting") delay(50) }
            val finished = runtime.store.get(project.id)
            assertEquals("success", finished.jobs.last().state)
            assertEquals(3, finished.files.size)
            val final = finished.files.single { it.role == SongFileRole.FINAL }
            assertTrue(final.durationMs in 1950L..2050L)
            assertArrayEquals(originalBytes, original.readBytes()); assertArrayEquals(voiceBytes, vocals.readBytes())
            assertArrayEquals(originalBytes, runtime.store.audio(files[0]).readBytes())
            assertArrayEquals(voiceBytes, runtime.store.audio(files[1]).readBytes())
            runtime.addToLibrary(project.id, final.id)
            val stored = runtime.store.get(project.id).files.single { it.id == final.id }
            val music = MusicRuntime.get(context).store
            val track = MusicRepository(music.root).track(checkNotNull(stored.trackId))
            assertEquals(project.title, track.title); assertEquals(project.lyrics, track.lyrics)
            assertTrue(track.durationMs in 1950L..2050L)
            assertArrayEquals(runtime.store.audio(final).readBytes(), music.audio(track).readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun invalidAudioDoesNotLeaveFakeDecodedOutput() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "song-invalid-").toFile()
        try {
            val source = File(dir, "bad.mp3").apply { writeText("not an audio file") }
            val output = File(dir, "output.pcm")
            assertTrue(runCatching { decodeSongPcm(source, output) }.isFailure)
            assertFalse(output.exists()); assertEquals("not an audio file", source.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test(timeout = 60000) fun actualAacCodecDecodeProducesPlayableStereoPcm() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "song-aac-").toFile()
        try {
            val source = File(dir, "synthetic.m4a")
            val encoder = MediaCodec.createEncoderByType("audio/mp4a-latm")
            val muxer = MediaMuxer(source.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxStarted = false
            var codecStarted = false
            try {
                val format = MediaFormat.createAudioFormat("audio/mp4a-latm", 16000, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 64000)
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start(); codecStarted = true
                val info = MediaCodec.BufferInfo()
                var track = -1; var frames = 0; var inputDone = false; var outputDone = false
                val deadline = System.nanoTime() + 20_000_000_000L
                while (!outputDone) {
                    check(System.nanoTime() < deadline) { "synthetic_aac_encoder_timeout" }
                    if (!inputDone) {
                        val i = encoder.dequeueInputBuffer(10000)
                        if (i >= 0) {
                            val buffer = encoder.getInputBuffer(i)!!.apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                            val count = minOf(buffer.remaining() / 2, 32000 - frames)
                            repeat(count) { n -> buffer.putShort((10000 * kotlin.math.sin((frames + n) * 2.0 * Math.PI * 440 / 16000)).toInt().toShort()) }
                            val end = count == 0
                            encoder.queueInputBuffer(i, 0, count * 2, frames * 1_000_000L / 16000,
                                if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            frames += count; inputDone = end
                        }
                    }
                    val i = encoder.dequeueOutputBuffer(info, 10000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(encoder.outputFormat); muxer.start(); muxStarted = true
                    } else if (i >= 0) try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(muxStarted)
                            val buffer = encoder.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size) }
                            muxer.writeSampleData(track, buffer, info)
                        }
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { encoder.releaseOutputBuffer(i, false) }
                }
            } finally {
                if (codecStarted) encoder.stop()
                encoder.release()
                if (muxStarted) muxer.stop()
                muxer.release()
            }
            val pcm = File(dir, "decoded.pcm")
            decodeSongPcm(source, pcm)
            assertTrue(pcm.length() in (SONG_MIX_RATE * 4 * 19L / 10)..(SONG_MIX_RATE * 4 * 22L / 10))
            val samples = ByteBuffer.wrap(pcm.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            var peak = 0
            while (samples.remaining() >= 4) {
                val left = samples.short; val right = samples.short
                assertEquals(left, right); peak = maxOf(peak, kotlin.math.abs(left.toInt()))
            }
            assertTrue(peak > 5000)
        } finally { dir.deleteRecursively() }
    }
}
