package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Display-only translations. No chat/history edits; only completed results enter private cache. */
class ReasoningTranslationStore(
    private val directory: File,
    private val translate: suspend (Settings, String, Locale) -> String,
) {
    // One auxiliary request at a time, and a second caller rechecks the completed cache.
    private val mutex = Mutex()

    suspend fun get(settings: Settings, source: String, language: String): String = mutex.withLock {
        require(source.isNotBlank()) { "没有可翻译的思考文本。" }
        val key = reasoningTranslationKey(settings, source, language)
        withContext(Dispatchers.IO) {
            File(directory, key).takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
        }?.let { return@withLock it }
        val result = translate(settings, source, Locale.forLanguageTag(language))
        if (result.isBlank()) throw EmptyReasoningTranslationException()
        withContext(Dispatchers.IO) {
            directory.mkdirs()
            val temporary = File.createTempFile("translation-", ".tmp", directory)
            try {
                temporary.writeText(result)
                check(temporary.renameTo(File(directory, key))) { "翻译缓存保存失败。" }
            } finally { temporary.delete() }
            var bytes = 0L
            directory.listFiles().orEmpty().sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
                bytes += file.length()
                if (index >= 100 || bytes > 8L * 1024 * 1024) file.delete()
            }
        }
        result
    }
}

internal fun reasoningTranslationKey(settings: Settings, source: String, language: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    // Length-delimited fields avoid collisions between text and configuration boundaries.
    listOf("reasoning-translation/1", source, language, settings.translateModeId.toString(),
        settings.translatePrompt, settings.translateThinkingBudget.toString()).forEach {
        val bytes = it.toByteArray(Charsets.UTF_8)
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
