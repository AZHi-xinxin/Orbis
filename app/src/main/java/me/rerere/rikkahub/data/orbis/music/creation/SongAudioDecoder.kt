package me.rerere.rikkahub.data.orbis.music.creation

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Codec decoding is streamed to scratch PCM. Leading silence is preserved; only mono/stereo are accepted. */
internal suspend fun decodeSongPcm(source: File, output: File) {
    val extractor = MediaExtractor(); var decoder: MediaCodec? = null
    try {
        extractor.setDataSource(source.path)
        val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: error("文件中没有音轨")
        extractor.selectTrack(track); val format = extractor.getTrackFormat(track)
        if(format.containsKey(MediaFormat.KEY_DURATION)) require(format.getLong(MediaFormat.KEY_DURATION) <= 20L * 60 * 1_000_000) { "本机混音目前支持20分钟以内的音轨" }
        output.outputStream().buffered().use { out ->
            var rate = 0; var channels = 0; var encoding = AudioFormat.ENCODING_PCM_16BIT
            var converter: SongPcmResampler? = null
            fun configure(f: MediaFormat) {
                val r = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); val c = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                require(converter == null || (rate == r && channels == c)) { "音轨中途改变采样格式，无法完整合成" }
                rate = r; channels = c
                encoding = if(f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                if(converter == null) converter = SongPcmResampler(rate, channels) { samples ->
                    val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    samples.forEach { buffer.putShort(it) }; out.write(buffer.array())
                }
            }
            fun feed(buffer: ByteBuffer) {
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                val size = when(encoding) { AudioFormat.ENCODING_PCM_16BIT -> 2; AudioFormat.ENCODING_PCM_FLOAT -> 4; AudioFormat.ENCODING_PCM_8BIT -> 1; else -> error("暂不支持这条音轨的采样格式") }
                require(buffer.remaining() % (channels * size) == 0) { "音轨采样不完整" }
                val samples = FloatArray(buffer.remaining() / size) {
                    when(encoding) { AudioFormat.ENCODING_PCM_FLOAT -> buffer.float; AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) / 128f; else -> buffer.short / 32768f }
                }
                converter!!.write(samples)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            if(mime == "audio/raw") {
                configure(format); val buffer = ByteBuffer.allocate(1024 * 1024)
                while(true) {
                    currentCoroutineContext().ensureActive(); buffer.clear()
                    val n = extractor.readSampleData(buffer, 0); if(n < 0) break
                    buffer.position(0); buffer.limit(n); feed(buffer); extractor.advance()
                }
            } else {
                val codec = MediaCodec.createDecoderByType(mime).also { decoder = it }
                codec.configure(format, null, null, 0); codec.start()
                val info = MediaCodec.BufferInfo(); var inputEnded = false; var outputEnded = false
                var lastProgress = System.nanoTime()
                while(!outputEnded) {
                    currentCoroutineContext().ensureActive()
                    require(System.nanoTime() - lastProgress < 30_000_000_000L) { "音频解码长时间无响应，请重新导入音轨" }
                    if(!inputEnded) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if(i >= 0) {
                            val input = codec.getInputBuffer(i)!!; input.clear()
                            val size = extractor.readSampleData(input, 0)
                            if(size < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded = true }
                            else { codec.queueInputBuffer(i, 0, size, extractor.sampleTime, 0); extractor.advance() }
                        }
                    }
                    val i = codec.dequeueOutputBuffer(info, 10_000)
                    if(i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) configure(codec.outputFormat)
                    if(i >= 0) try {
                        if(info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if(converter == null) configure(codec.outputFormat)
                            val buffer = codec.getOutputBuffer(i)!!; buffer.position(info.offset); buffer.limit(info.offset + info.size); feed(buffer)
                            lastProgress = System.nanoTime()
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { codec.releaseOutputBuffer(i, false) }
                }
            }
            checkNotNull(converter) { "音轨没有有效采样" }.finish()
        }
        require(output.length() > 0) { "音轨没有有效采样" }
    } catch(e: Throwable) { output.delete(); throw e }
    finally { decoder?.let { runCatching { it.stop() }; it.release() }; extractor.release() }
}
