package me.rerere.rikkahub.data.orbis

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class OrbisInputDraft(
    val text: String = "",
    val thought: String = "",
    val updatedAtMs: Long = 0L,
)

@Serializable
private data class OrbisDraftSnapshot(
    val version: Int = 1,
    val drafts: Map<String, OrbisInputDraft> = emptyMap(),
)

/**
 * Lightweight local-only persistence for unsent composer drafts across chat, community,
 * local AI groups, and TechHub. Stored in a dedicated atomic JSON file outside DataStore
 * and Android saved-instance Bundles so switching rooms or losing process state never
 * drops half-written text and never triggers TransactionTooLargeException.
 */
class OrbisDraftStore internal constructor(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private var loaded = false
    private val cache = linkedMapOf<String, OrbisInputDraft>()

    /** Pure in-memory lookup when already loaded; returns null without touching disk if cold. */
    fun peekLoaded(key: String): OrbisInputDraft? {
        if (key.isBlank()) return null
        return synchronized(lock) {
            if (!loaded) null else cache[key]
        }
    }

    fun read(key: String): OrbisInputDraft? {
        if (key.isBlank()) return null
        return synchronized(lock) {
            ensureLoadedLocked()
            cache[key]
        }
    }

    fun save(key: String, text: String, thought: String = "") {
        if (key.isBlank()) return
        val boundedText = text.take(MAX_TEXT_CHARS)
        val boundedThought = thought.take(MAX_THOUGHT_CHARS)
        val isEmpty = boundedText.isBlank() && boundedThought.isBlank()
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = cache[key]
            if (isEmpty) {
                if (existing == null) return
                cache.remove(key)
                persistLocked()
                return
            }
            if (existing != null && existing.text == boundedText && existing.thought == boundedThought) {
                return
            }
            cache.remove(key)
            cache[key] = OrbisInputDraft(
                text = boundedText,
                thought = boundedThought,
                updatedAtMs = clock(),
            )
            trimLocked()
            persistLocked()
        }
    }

    fun clear(key: String) {
        if (key.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            if (cache.remove(key) != null) {
                persistLocked()
            }
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        val decoded = runCatching {
            json.decodeFromString<OrbisDraftSnapshot>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        decoded.drafts.entries
            .sortedBy { it.value.updatedAtMs }
            .forEach { (k, v) ->
                if (k.isNotBlank() && (v.text.isNotBlank() || v.thought.isNotBlank())) {
                    cache[k] = OrbisInputDraft(
                        text = v.text.take(MAX_TEXT_CHARS),
                        thought = v.thought.take(MAX_THOUGHT_CHARS),
                        updatedAtMs = v.updatedAtMs,
                    )
                }
            }
        trimLocked()
    }

    private fun trimLocked() {
        while (cache.size > MAX_ENTRIES) {
            val oldestKey = cache.entries.minByOrNull { it.value.updatedAtMs }?.key ?: break
            cache.remove(oldestKey)
        }
    }

    private fun persistLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = json.encodeToString(OrbisDraftSnapshot(version = 1, drafts = cache.toMap()))
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    companion object {
        internal const val FILE_NAME = "orbis_input_drafts_v1.json"
        internal const val MAX_ENTRIES = 120
        internal const val MAX_TEXT_CHARS = 65_536
        internal const val MAX_THOUGHT_CHARS = 16_384

        @Volatile
        private var instance: OrbisDraftStore? = null

        fun get(context: Context): OrbisDraftStore = instance ?: synchronized(this) {
            instance ?: OrbisDraftStore(File(context.applicationContext.filesDir, FILE_NAME)).also {
                instance = it
            }
        }

        fun chatKey(conversationId: String): String = "chat:$conversationId"
        fun communityRoomKey(identityId: String, roomId: String): String = "community_room:$identityId:$roomId"
        fun communityPostKey(identityId: String, postId: String): String = "community_post:$identityId:$postId"
        fun communityPublishKey(identityId: String): String = "community_publish:$identityId"
        fun aiGroupKey(roomId: String): String = "ai_group:$roomId"
        fun techHubKey(room: String): String = "techhub:$room"
    }
}
