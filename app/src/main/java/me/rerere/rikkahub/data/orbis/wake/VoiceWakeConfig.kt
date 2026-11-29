package me.rerere.rikkahub.data.orbis.wake

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.Normalizer
import java.util.UUID

@Serializable
data class VoiceWakeBinding(
    val id: String = UUID.randomUUID().toString(),
    val phrase: String,
    val assistantId: String,
    val conversationId: String,
    val windowName: String,
    /** 3 preserves the original detector defaults. Applied only when listening is started. */
    val sensitivity: Int = 3,
)

@Serializable
data class VoiceWakeConfig(val bindings: List<VoiceWakeBinding> = emptyList(), val autoSummarize: Boolean = true)

internal fun normalizeWakePhrase(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFC)
    .lowercase().replace(Regex("[\\s，。！？,.!?]+"), "")

internal fun validateWakeBindings(bindings: List<VoiceWakeBinding>) {
    require(bindings.size <= 3) { "最多设置三个唤醒词" }
    require(bindings.map { it.id }.distinct().size == bindings.size) { "唤醒词编号重复" }
    require(bindings.map { normalizeWakePhrase(it.phrase) }.distinct().size == bindings.size) { "唤醒词不能重复" }
    bindings.forEach {
        require(normalizeWakePhrase(it.phrase).length in 2..24) { "唤醒词请使用 2–24 个字母或汉字" }
        require(it.phrase.all { ch -> ch.isLetter() || ch.isWhitespace() || ch in "，。！？,.!?" }) { "唤醒词请使用汉字或英文" }
        listOf(it.id, it.assistantId, it.conversationId).forEach { id -> require(UUID.fromString(id).toString() == id) }
        require(it.windowName.length <= 300)
        require(it.sensitivity in 1..5) { "灵敏度请设为 1–5 档" }
    }
    // Intentionally no uniqueness restriction on assistantId/conversationId: aliases may share a window.
}

/** Human settings only. Listening is a live foreground-service state, never a boot/restart instruction. */
class VoiceWakeSettings private constructor(context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = AtomicFile(File(context.filesDir, "orbis-voice-wake/settings.json").also { it.parentFile!!.mkdirs() })
    private val mutable = MutableStateFlow(read())
    val state = mutable.asStateFlow()
    private fun read(): VoiceWakeConfig = if (!file.baseFile.exists()) VoiceWakeConfig() else
        file.openRead().bufferedReader().use { json.decodeFromString<VoiceWakeConfig>(it.readText()) }
            .also { validateWakeBindings(it.bindings) }

    @Synchronized fun save(value: VoiceWakeConfig) {
        validateWakeBindings(value.bindings)
        val stream = file.startWrite()
        try { stream.write(json.encodeToString(value).toByteArray()); file.finishWrite(stream) }
        catch (e: Throwable) { file.failWrite(stream); throw e }
        check(read() == value) { "唤醒设置保存未完成" }
        mutable.value = value
    }

    companion object {
        @Volatile private var instance: VoiceWakeSettings? = null
        fun get(context: Context): VoiceWakeSettings = instance ?: synchronized(this) {
            instance ?: VoiceWakeSettings(context.applicationContext).also { instance = it }
        }
    }
}


/** pinyin4j uses breve for some third tones; the acoustic lexicon uses standard pinyin caron. */
internal fun canonicalWakePinyin(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)
    .replace('ă', 'ǎ').replace('ĕ', 'ě').replace('ĭ', 'ǐ').replace('ŏ', 'ǒ').replace('ŭ', 'ǔ')

/** sherpa keyword-file overrides belong to this one alias, not the whole detector. */
internal fun voiceWakeKeywordLine(phones: String, binding: VoiceWakeBinding): String {
    val (score, threshold) = when (binding.sensitivity) {
        1 -> 1.0f to .50f
        2 -> 1.25f to .35f
        3 -> 1.5f to .25f
        4 -> 2.0f to .18f
        5 -> 2.5f to .12f
        else -> error("灵敏度请设为 1–5 档")
    }
    return "$phones :$score #$threshold @${binding.id}"
}
