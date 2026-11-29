package me.rerere.rikkahub.data.orbis.wake

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType
import java.io.File
import java.text.Normalizer

/** Offline phonetic keyword recognition. No audio, phrase or transcript is logged by the native engine. */
internal class VoiceWakeDetector(private val context: Context, bindings: List<VoiceWakeBinding>) : AutoCloseable {
    private val directory = File(context.noBackupFilesDir, "voice-wake-model-v1").also { it.mkdirs() }
    private val integrity = org.json.JSONObject(context.assets.open("voice-wake/model-integrity.json").bufferedReader().use { it.readText() })
    private val names = context.assets.list("voice-wake")!!.toList()
    private fun asset(prefix: String): String {
        val name = names.single { it.startsWith(prefix) }
        val dest = File(directory, name)
        // Copy bundled, pinned model data atomically; never use arbitrary URLs from settings.
        val expected = integrity.getJSONObject(name)
        fun verified(file: File): Boolean = file.isFile && file.length() == expected.getLong("size") &&
            java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) } == expected.getString("sha256")
        if (!verified(dest)) {
            val tmp = File(directory, "$name.tmp")
            context.assets.open("voice-wake/$name").use { source -> tmp.outputStream().use { source.copyTo(it) } }
            check(verified(tmp)) { "本地唤醒模型校验失败" }
            check(tmp.renameTo(dest)) { "本地唤醒模型准备失败" }
        }
        return dest.absolutePath
    }
    private val tokens = File(asset("tokens.txt")).readLines().map { it.substringBefore(' ') }.toSet()
    private val english by lazy { File(asset("en.phone")).readLines().associate {
        val parts = it.trim().split(Regex("\\s+"), limit = 2)
        parts.first().uppercase() to parts.getOrElse(1) { "" }
    } }
    private val format = HanyuPinyinOutputFormat().apply {
        toneType = HanyuPinyinToneType.WITH_TONE_MARK; vCharType = HanyuPinyinVCharType.WITH_U_UNICODE
    }
    private fun phones(phrase: String): List<String> {
        val pieces = Regex("[A-Za-z]+|[\\p{IsHan}]").findAll(phrase).map { it.value }.toList()
        require(pieces.isNotEmpty()) { "没有可识别的唤醒词" }
        var combinations = listOf(emptyList<String>())
        for (piece in pieces) {
            val variants = if (piece.all { it.code < 128 }) {
                listOf(checkNotNull(english[piece.uppercase()]) { "这个英文词暂不支持，请换个词或使用中文" }.split(' '))
            } else {
                val readings = PinyinHelper.toHanyuPinyinStringArray(piece.single(), format)
                    ?: error("唤醒词含暂不支持的汉字")
                readings.distinct().map { pinyin ->
                    val syllable = canonicalWakePinyin(pinyin)
                    val initial = listOf("zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w")
                        .firstOrNull { syllable.startsWith(it) }.orEmpty()
                    listOf(initial, syllable.removePrefix(initial)).filter { it.isNotEmpty() }
                }.filter { candidate -> candidate.all { it in tokens } }
            }
            require(variants.isNotEmpty() && variants.all { it.all(tokens::contains) }) { "这个词的读音暂不支持，请换一个唤醒词" }
            combinations = combinations.flatMap { old -> variants.map { old + it } }.distinct().take(24)
        }
        return combinations.map { it.joinToString(" ") }
    }
    private val keywordFile = File(directory, "active-keywords.txt").also { file ->
        validateWakeBindings(bindings)
        require(bindings.isNotEmpty())
        file.writeText(bindings.flatMap { binding -> phones(binding.phrase).map { voiceWakeKeywordLine(it, binding) } }.joinToString("\n") + "\n")
    }
    private val spotter = KeywordSpotter(config = KeywordSpotterConfig(
        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
        modelConfig = OnlineModelConfig(transducer = OnlineTransducerModelConfig(
            encoder = asset("encoder"), decoder = asset("decoder"), joiner = asset("joiner")),
            tokens = asset("tokens.txt"), numThreads = 2, debug = false, modelType = "zipformer2"),
        keywordsFile = keywordFile.absolutePath, keywordsScore = 1.5f, keywordsThreshold = .25f,
    ))
    private var stream = spotter.createStream()
    fun accept(samples: ShortArray, size: Int): String? {
        stream.acceptWaveform(FloatArray(size) { samples[it] / 32768f }, sampleRate = 16000)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            val keyword = spotter.getResult(stream).keyword
            if (keyword.isNotBlank()) { spotter.reset(stream); return keyword }
        }
        return null
    }
    fun reset() { spotter.reset(stream) }
    override fun close() { stream.release(); spotter.release() }
}

/** Short, bounded pre-roll; reset after processing so playback cannot re-trigger a buffered word. */
internal class WakePcmBuffer(private val maxSamples: Int = 16000 * 8) {
    private val samples = ShortArray(maxSamples)
    private var count = 0
    private var position = 0
    fun append(value: ShortArray, n: Int) {
        for (i in 0 until n) { samples[position] = value[i]; position = (position + 1) % maxSamples; count = minOf(maxSamples, count + 1) }
    }
    fun bytes(): ByteArray = ByteArray(count * 2).also { out ->
        val start = (position - count + maxSamples) % maxSamples
        for (i in 0 until count) {
            val sample = samples[(start + i) % maxSamples].toInt()
            out[i * 2] = sample.toByte(); out[i * 2 + 1] = (sample shr 8).toByte()
        }
    }
    fun clear() { samples.fill(0); count = 0; position = 0 }
}
