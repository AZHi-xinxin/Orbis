package me.rerere.rikkahub.data.orbis.readreceipt

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

/** Separate from history: adding receipts must not break call/game archive source digests. */
class HumanReadReceiptStore(context: Context, assistant: Uuid, conversation: Uuid) {
    private val file = File(context.filesDir, "orbis-read-receipts/$assistant/$conversation.json")

    @Serializable
    private data class Ledger(val receipts: Map<String, HumanReadReceipt> = emptyMap())

    private fun read(): Ledger = if (!file.exists() && !File(file.path + ".bak").exists()) Ledger()
        else JsonInstant.decodeFromString(AtomicFile(file).readFully().toString(Charsets.UTF_8))

    /** Called on IO. All instances share the lock; stale screens cannot overwrite another batch. */
    fun record(receipts: List<HumanReadReceipt>) = synchronized(lock) {
        if (receipts.isEmpty()) return@synchronized
        val old = read()
        val next = old.receipts.toMutableMap()
        receipts.forEach { receipt ->
            if (next[receipt.messageId]?.sourceDigest != receipt.sourceDigest) next[receipt.messageId] = receipt
        }
        if (next == old.receipts) return@synchronized
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(JsonInstant.encodeToString(Ledger(next)).toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }

    fun snapshot(): Map<String, HumanReadReceipt> = synchronized(lock) { read().receipts }

    companion object { private val lock = Any() }
}

/** Disk failure cannot interrupt a normal conversation or fabricate an acknowledgement. */
suspend fun humanReadReceiptSnapshot(context: Context, assistant: Uuid, conversation: Uuid,
    enabled: Boolean): Map<String, HumanReadReceipt> {
    if (!enabled) return emptyMap()
    return withContext(Dispatchers.IO) {
        try { HumanReadReceiptStore(context, assistant, conversation).snapshot() }
        catch (_: Exception) { emptyMap() }
    }
}
