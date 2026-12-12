package me.rerere.rikkahub.data.orbis.sentinel

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

internal data class SentinelFileStamp(
    val size: Long,
    val lastModifiedNanos: Long,
    val fileKey: Any,
)

/**
 * Returns a stable metadata stamp only when [baseFile] is the sole committed file (no .bak/.new).
 * Returns null whenever the store is absent, has crash-recovery sidecars, or metadata is unreadable,
 * forcing callers through [readSentinelAtomicText] without ever masking recovery or incomplete writes.
 */
internal fun sentinelAtomicFileFingerprint(baseFile: File): SentinelFileStamp? {
    val backup = File(baseFile.path + ".bak")
    val unfinished = File(baseFile.path + ".new")
    if (backup.exists() || unfinished.exists() || !baseFile.exists()) return null
    return runCatching {
        val attrs = Files.readAttributes(baseFile.toPath(), BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) return null
        val key = attrs.fileKey() ?: return null
        val instant = attrs.lastModifiedTime().toInstant()
        val nanos = instant.epochSecond * 1_000_000_000L + instant.nano
        SentinelFileStamp(attrs.size(), nanos, key)
    }.getOrNull()
}

/**
 * AtomicFile.openRead() owns recovery of the committed .bak file. Checking only baseFile
 * first bypasses that recovery and can mistake an interrupted write for an empty store.
 * A lone .new is uncommitted evidence, not a fresh installation or a usable backup.
 * The caller must hold the same lock used by its AtomicFile writer.
 */
internal fun readSentinelAtomicText(baseFile: File, openRead: () -> InputStream): String? {
    val backup = File(baseFile.path + ".bak")
    if (!baseFile.exists() && !backup.exists()) {
        check(!File(baseFile.path + ".new").exists()) { "sentinel_store_incomplete_write" }
        return null
    }
    // Do not swallow read/recovery errors or replace an unreadable store with empty rules.
    return openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
}
