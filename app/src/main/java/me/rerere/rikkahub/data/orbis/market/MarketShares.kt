package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.UUID

@Serializable internal data class MarketShare(val account: String, val kind: String, val item: String, val event: String)
@Serializable internal data class TopicShareDraft(val account: String, val assistant: String, val conversation: String,
    val item: String, val paper: String)
@Serializable internal data class MarketShareState(val drafts: List<TopicShareDraft> = emptyList(), val pending: List<MarketShare> = emptyList())

/** An opened paper is only a draft. Count it after the human actually sends its content. */
internal class MarketShareLedger(private val read: () -> String?, private val write: (String) -> Unit) {
    private fun state() = read()?.let { Json.decodeFromString<MarketShareState>(it) } ?: MarketShareState()
    private fun save(value: MarketShareState) = write(Json.encodeToString(value))
    fun draft(value: TopicShareDraft) {
        val old = state()
        save(old.copy(drafts = (old.drafts.filterNot { it.account == value.account && it.conversation == value.conversation } + value).takeLast(100)))
    }
    fun human(account: String, assistant: String, conversation: String, message: String, text: String): Boolean {
        val old = state()
        val draft = old.drafts.lastOrNull { it.account == account && it.assistant == assistant && it.conversation == conversation &&
            it.paper.isNotBlank() && text.contains(it.paper) } ?: return false
        if (old.pending.size >= 256) return false
        val event = UUID.nameUUIDFromBytes("market-topic-share:$account:$message".toByteArray()).toString()
        val share = MarketShare(account, "topic", draft.item, event)
        save(old.copy(drafts = old.drafts - draft, pending = old.pending.filterNot { it.event == event && it.account == account } + share))
        return true
    }
    fun item(account: String, item: String, event: String) {
        val old = state()
        if (old.pending.size >= 256) return
        val share = MarketShare(account, "item", item, event)
        val existing = old.pending.firstOrNull { it.account == account && it.event == event }
        require(existing == null || existing == share)
        if (existing == null) save(old.copy(pending = old.pending + share))
    }
    fun pending(account: String) = state().pending.filter { it.account == account }
    fun complete(share: MarketShare) { val old = state(); save(old.copy(pending = old.pending - share)) }
}

internal class MarketShares(private val context: Context) {
    private val client = MarketClient(context)
    private val file = File(context.noBackupFilesDir, "orbis-market/shares.json")
    private val ledger = MarketShareLedger(
        read = { if (file.exists()) AtomicFile(file).readFully().decodeToString() else null },
        write = { marketAtomic(file, it.toByteArray()) })
    fun draft(assistant: String, conversation: String, item: String, paper: String) = synchronized(lock) {
        client.communityOwner()?.let { ledger.draft(TopicShareDraft(it, assistant, conversation, item, paper)) }
    }
    fun human(assistant: String, conversation: String, message: UIMessage) = synchronized(lock) {
        if (message.role != MessageRole.USER || message.isSynthetic || message.orbisEvent != null || message.orbisVoiceCallId != null) return@synchronized
        client.communityOwner()?.let { ledger.human(it, assistant, conversation, message.id.toString(),
            message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { p -> p.text }) }
    }
    fun item(item: String, event: String) = synchronized(lock) { client.communityOwner()?.let { ledger.item(it, item, event) } }
    suspend fun flush() = sending.withLock {
        val account = client.communityOwner() ?: return@withLock
        val pending = synchronized(lock) { ledger.pending(account) }
        for (share in pending) {
            try {
                client.recordShare(share)
                synchronized(lock) { ledger.complete(share) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { break } // Keep this same event; a retry cannot increase it twice.
        }
    }
    companion object { private val lock = Any(); private val sending = Mutex() }
}
