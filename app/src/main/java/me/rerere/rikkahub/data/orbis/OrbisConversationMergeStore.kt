package me.rerere.rikkahub.data.orbis

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.compactionNodeFingerprint
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

/**
 * Lightweight UI-facing metadata for an active one-shot merge rollback slot.
 * Never carries message prose into Compose state.
 */
@Serializable
data class ConversationMergeRollbackSummary(
    val primaryConversationId: String,
    val secondaryConversationId: String,
    val assistantId: String,
    val primaryTitleAtMerge: String,
    val secondaryTitleAtMerge: String,
    val mergedAtEpochMillis: Long,
    val addedNodeCount: Int,
    val primaryEpochAfterMerge: Long,
    val postMergeNodeIds: List<String>,
    val postMergeFingerprint: String,
    val stoppedSentinelRuleIds: List<String> = emptyList(),
    val stoppedTopicReminder: Boolean = false,
    val backupConversationId: String? = null,
)

@Serializable
data class ConversationMergeRollbackRecord(
    val summary: ConversationMergeRollbackSummary,
    val preMergePrimaryNodes: List<MessageNode>,
    val preMergePrimaryUpdateAtEpochMillis: Long,
)

@Serializable
private data class ConversationMergeRollbackFileState(
    val schemaVersion: Int = 1,
    val records: Map<String, ConversationMergeRollbackRecord> = emptyMap(),
)

/**
 * Persistent single-slot-per-window rollback store for conversation merges.
 *
 * A rollback record stays valid ONLY while the merged primary window still matches
 * the exact post-merge compactionEpoch, node ID list, and node fingerprint (zero new
 * dialogue or edits injected). Any new dialogue automatically invalidates and prunes it.
 */
class OrbisConversationMergeStore internal constructor(
    private val read: () -> String?,
    private val write: (String) -> Unit,
) {
    private val lock = Any()
    private var records: MutableMap<String, ConversationMergeRollbackRecord> = loadLocked()
    private val mutableSummaries = MutableStateFlow(records.mapValues { it.value.summary })
    val summaries: StateFlow<Map<String, ConversationMergeRollbackSummary>> = mutableSummaries.asStateFlow()

    fun put(record: ConversationMergeRollbackRecord) = synchronized(lock) {
        records[record.summary.primaryConversationId] = record
        persistLocked()
    }

    fun get(primaryConversationId: Uuid): ConversationMergeRollbackRecord? = synchronized(lock) {
        records[primaryConversationId.toString()]
    }

    fun remove(primaryConversationId: Uuid): Boolean = synchronized(lock) {
        val removed = records.remove(primaryConversationId.toString()) != null
        if (removed) persistLocked()
        removed
    }

    /**
     * Checks whether the conversation is still at the exact post-merge state (no new dialogue).
     * If a record exists for this conversation but no longer matches, prunes it immediately.
     */
    fun getEligibleOrPrune(conversation: Conversation): ConversationMergeRollbackRecord? = synchronized(lock) {
        val key = conversation.id.toString()
        val record = records[key] ?: return@synchronized null
        if (isEligibleForRollback(conversation, record.summary)) {
            record
        } else {
            records.remove(key)
            persistLocked()
            null
        }
    }

    /**
     * Fast-path hook called when a conversation updates; does zero disk I/O unless
     * this conversation currently holds an active rollback slot that became invalid.
     */
    fun invalidateIfChanged(conversation: Conversation) = synchronized(lock) {
        val key = conversation.id.toString()
        val record = records[key] ?: return@synchronized
        if (!isEligibleForRollback(conversation, record.summary)) {
            records.remove(key)
            persistLocked()
        }
    }

    private fun loadLocked(): MutableMap<String, ConversationMergeRollbackRecord> {
        val text = runCatching { read() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return linkedMapOf()
        val parsed = runCatching {
            JsonInstant.decodeFromString<ConversationMergeRollbackFileState>(text)
        }.getOrNull() ?: return linkedMapOf()
        return LinkedHashMap(parsed.records)
    }

    private fun persistLocked() {
        val payload = JsonInstant.encodeToString(
            ConversationMergeRollbackFileState.serializer(),
            ConversationMergeRollbackFileState(schemaVersion = 1, records = records.toMap()),
        )
        write(payload)
        mutableSummaries.value = records.mapValues { it.value.summary }
    }

    companion object {
        @Volatile
        private var instance: OrbisConversationMergeStore? = null

        fun open(context: Context): OrbisConversationMergeStore {
            instance?.let { return it }
            return synchronized(this) {
                instance?.let { return it }
                val appContext = context.applicationContext
                val atomic = AtomicFile(File(appContext.noBackupFilesDir, "orbis-conversation-merge-rollback-v1.json"))
                OrbisConversationMergeStore(
                    read = {
                        if (atomic.baseFile.exists()) {
                            atomic.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
                        } else null
                    },
                    write = { content ->
                        val out = atomic.startWrite()
                        try {
                            out.write(content.toByteArray(Charsets.UTF_8))
                            out.flush()
                            atomic.finishWrite(out)
                        } catch (t: Throwable) {
                            atomic.failWrite(out)
                            throw t
                        }
                    },
                ).also { instance = it }
            }
        }

        fun isEligibleForRollback(
            conversation: Conversation,
            summary: ConversationMergeRollbackSummary,
        ): Boolean {
            if (conversation.id.toString() != summary.primaryConversationId) return false
            if (conversation.assistantId.toString() != summary.assistantId) return false
            if (conversation.compactionEpoch != summary.primaryEpochAfterMerge) return false
            if (conversation.messageNodes.size != summary.postMergeNodeIds.size) return false
            for (i in conversation.messageNodes.indices) {
                if (conversation.messageNodes[i].id.toString() != summary.postMergeNodeIds[i]) return false
            }
            return compactionNodeFingerprint(conversation.messageNodes) == summary.postMergeFingerprint
        }
    }
}
