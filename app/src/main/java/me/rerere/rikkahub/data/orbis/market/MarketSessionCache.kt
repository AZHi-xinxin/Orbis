package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** UI-safe snapshot of the local market/community account session. Never carries auth tokens. */
internal data class MarketSessionUiState(
    val owner: String?,
    val hasSession: Boolean,
    val recoveryCode: String,
    val savedLogin: String,
) {
    companion object {
        val SIGNED_OUT = MarketSessionUiState(
            owner = null,
            hasSession = false,
            recoveryCode = "",
            savedLogin = "",
        )

        fun fromCredentials(creds: JsonObject?): MarketSessionUiState {
            if (creds == null) return SIGNED_OUT
            val tokenPresent = creds.ms("token").isNotBlank()
            val owner = creds.ms("owner").takeIf { tokenPresent && it.isNotBlank() }
            return MarketSessionUiState(
                owner = owner,
                hasSession = tokenPresent && owner != null,
                recoveryCode = creds.ms("recovery_code"),
                savedLogin = creds.ms("login"),
            )
        }
    }
}

/**
 * In-process decrypted session cache for [MarketClient].
 *
 * - [peek] is strictly lock-free and filesystem-free (uses normalized abstract path + [ConcurrentHashMap]),
 *   so the UI main thread never blocks on disk I/O, canonicalPath syscalls, or concurrent background Keystore decrypts.
 * - Writers ([getOrLoad], [recordWrite], [invalidate], [clearAll]) preserve strict account-switch,
 *   401 token-wipe, logout deletion, and external file-change invalidation.
 */
internal class MarketSessionCache {
    internal data class PeekResult(val value: JsonObject?)

    private data class Entry(
        val exists: Boolean,
        val lastModified: Long,
        val length: Long,
        val value: JsonObject?,
    )

    private val writeLock = Any()
    private val entries = ConcurrentHashMap<String, Entry>()

    /** Pure string/path normalization without hitting the filesystem (no realpath/canonicalPath syscall). */
    private fun keyFor(file: File): String =
        runCatching { file.toPath().toAbsolutePath().normalize().toString() }
            .getOrElse { file.absolutePath }

    /** Pure lock-free, filesystem-free in-memory read. Null means cache miss. */
    fun peek(file: File): PeekResult? = entries[keyFor(file)]?.let { PeekResult(it.value) }

    /**
     * Returns the cached decrypted session when the backing file metadata matches,
     * otherwise decrypts via [loader] and publishes the updated snapshot atomically.
     * Never blocks [peek] while [loader] is running.
     */
    fun getOrLoad(
        file: File,
        forceRefresh: Boolean = false,
        loader: (File) -> JsonObject?,
    ): JsonObject? = synchronized(writeLock) {
        val key = keyFor(file)
        if (!file.exists()) {
            entries[key] = Entry(exists = false, lastModified = 0L, length = 0L, value = null)
            return@synchronized null
        }
        val mtime = file.lastModified()
        val length = file.length()
        if (!forceRefresh) {
            val cached = entries[key]
            if (cached != null && cached.exists && cached.lastModified == mtime && cached.length == length) {
                return@synchronized cached.value
            }
        }
        val loaded = loader(file)
        entries[key] = Entry(
            exists = file.exists(),
            lastModified = if (file.exists()) file.lastModified() else 0L,
            length = if (file.exists()) file.length() else 0L,
            value = loaded,
        )
        loaded
    }

    /** Records an authoritative write or deletion immediately after persisting [file]. */
    fun recordWrite(file: File, value: JsonObject?) = synchronized(writeLock) {
        val key = keyFor(file)
        val exists = file.exists()
        entries[key] = Entry(
            exists = exists,
            lastModified = if (exists) file.lastModified() else 0L,
            length = if (exists) file.length() else 0L,
            value = if (exists) value else null,
        )
    }

    fun invalidate(file: File) = synchronized(writeLock) {
        entries.remove(keyFor(file))
        Unit
    }

    fun clearAll() = synchronized(writeLock) {
        entries.clear()
    }
}
