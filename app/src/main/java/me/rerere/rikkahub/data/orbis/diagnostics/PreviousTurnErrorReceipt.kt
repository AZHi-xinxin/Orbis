package me.rerere.rikkahub.data.orbis.diagnostics

import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid

internal const val PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS: Long = 30L * 60L * 1000L

/**
 * Bounded, sanitized receipt describing why the immediately preceding generation turn in one
 * `(assistantId, conversationId)` window terminated with a non-cancellation error.
 *
 * Only closed vocabulary codes and optional numeric HTTP status codes are stored — never raw
 * exception messages, URLs, credentials, headers, or upstream response bodies.
 */
internal data class PreviousTurnErrorReceipt(
    val id: String,
    val assistantId: Uuid,
    val conversationId: Uuid,
    val atMs: Long,
    val code: String,
    val httpStatus: Int? = null,
    val phase: String? = null,
) {
    fun isValidAt(nowMs: Long, ttlMs: Long = PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS): Boolean =
        code in diagnosticCodes &&
            (httpStatus == null || httpStatus in 100..599) &&
            nowMs >= atMs &&
            nowMs - atMs <= ttlMs
}

/**
 * Process-local, bounded per-window store for one-shot previous-turn error receipts (#56).
 * Strictly keyed by `(assistantId, conversationId)` so receipts never cross assistants or windows,
 * never persist into chat history, expire after 30 minutes, and clear only on matching normal completion.
 */
internal class PreviousTurnErrorReceiptStore(
    private val ttlMs: Long = PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS,
    private val maxEntries: Int = 64,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Key(val assistantId: Uuid, val conversationId: Uuid)

    private val entries = LinkedHashMap<Key, PreviousTurnErrorReceipt>()

    @Synchronized
    fun recordFailure(
        assistantId: Uuid,
        conversationId: Uuid,
        error: Throwable,
    ): PreviousTurnErrorReceipt? {
        if (error is CancellationException) return null
        if (error is me.rerere.rikkahub.data.ai.transformers.ScreenShareFrameRevokedException) return null
        val nowMs = clock()
        val event = diagnosticFailure(error, at = nowMs).sanitized()
        return putLocked(
            assistantId = assistantId,
            conversationId = conversationId,
            atMs = nowMs,
            code = event.code,
            httpStatus = event.httpStatus,
            phase = event.phase,
        )
    }

    @Synchronized
    fun recordCode(
        assistantId: Uuid,
        conversationId: Uuid,
        code: String,
        httpStatus: Int? = null,
        phase: String? = null,
    ): PreviousTurnErrorReceipt? {
        val safeCode = code.takeIf { it in diagnosticCodes } ?: "unclassified_failure"
        val safeStatus = httpStatus?.takeIf { it in 100..599 }
        val safePhase = phase?.takeIf { it.matches(Regex("[a-z0-9_]{1,48}")) }
        return putLocked(
            assistantId = assistantId,
            conversationId = conversationId,
            atMs = clock(),
            code = safeCode,
            httpStatus = safeStatus,
            phase = safePhase,
        )
    }

    @Synchronized
    fun peek(assistantId: Uuid, conversationId: Uuid): PreviousTurnErrorReceipt? {
        val nowMs = clock()
        pruneLocked(nowMs)
        val key = Key(assistantId, conversationId)
        val entry = entries[key] ?: return null
        if (!entry.isValidAt(nowMs, ttlMs)) {
            entries.remove(key)
            return null
        }
        return entry
    }

    @Synchronized
    fun clearIfMatching(assistantId: Uuid, conversationId: Uuid, receiptId: String): Boolean {
        val key = Key(assistantId, conversationId)
        val current = entries[key] ?: return false
        if (current.id != receiptId) return false
        entries.remove(key)
        return true
    }

    @Synchronized
    fun clearConversation(conversationId: Uuid) {
        entries.keys.removeAll { it.conversationId == conversationId }
    }

    private fun putLocked(
        assistantId: Uuid,
        conversationId: Uuid,
        atMs: Long,
        code: String,
        httpStatus: Int?,
        phase: String?,
    ): PreviousTurnErrorReceipt {
        pruneLocked(atMs)
        val key = Key(assistantId, conversationId)
        entries.remove(key)
        val receipt = PreviousTurnErrorReceipt(
            id = Uuid.random().toString(),
            assistantId = assistantId,
            conversationId = conversationId,
            atMs = atMs,
            code = code,
            httpStatus = httpStatus,
            phase = phase,
        )
        entries[key] = receipt
        while (entries.size > maxEntries) {
            val oldest = entries.entries.firstOrNull()?.key ?: break
            entries.remove(oldest)
        }
        return receipt
    }

    private fun pruneLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (!item.isValidAt(nowMs, ttlMs)) {
                iterator.remove()
            }
        }
    }
}
