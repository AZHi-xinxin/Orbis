package me.rerere.rikkahub.data.repository

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.compactionPairs
import me.rerere.rikkahub.data.ai.compaction.CompactionReplacement
import me.rerere.rikkahub.data.ai.compaction.buildCompactionReplacement
import me.rerere.rikkahub.data.ai.compaction.prepareCompaction
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.encodeMessageNodeMessages
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

/** Real Room transactions and compact parser/receipts; all content is synthetic and local. */
@RunWith(AndroidJUnit4::class)
class OrbisPairedCompactionPersistenceDeviceTest {
    private class Fixture(databaseName: String? = null) : AutoCloseable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = (if (databaseName == null) Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            else Room.databaseBuilder(context, AppDatabase::class.java, databaseName))
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE message_fts (text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)")
                }
            }).build()
        val repository = OrbisCompactionRepository(db, MessageFtsManager(db))
        suspend fun insert(conversation: Conversation) {
            db.conversationDao().insert(encodeConversationEntity(conversation))
            nodes(conversation)
        }
        suspend fun header(conversation: Conversation) = db.conversationDao().update(encodeConversationEntity(conversation))
        suspend fun save(conversation: Conversation) {
            header(conversation)
            db.messageNodeDao().deleteByConversation(conversation.id.toString())
            nodes(conversation)
        }
        private suspend fun nodes(conversation: Conversation) = db.messageNodeDao().insertAll(conversation.messageNodes.mapIndexed { i, node ->
            MessageNodeEntity(node.id.toString(), conversation.id.toString(), i, encodeMessageNodeMessages(node.messages), node.selectIndex)
        })
        suspend fun load(id: Uuid): Conversation {
            val nodes = db.messageNodeDao().getNodesOfConversationPaged(id.toString(), 100, 0).map {
                MessageNode(Uuid.parse(it.id), JsonInstant.decodeFromString<List<UIMessage>>(it.messages), it.selectIndex)
            }
            return decodeConversationEntity(db.conversationDao().getConversationById(id.toString())!!, nodes)
        }
        fun fts(): List<List<String?>> = db.openHelper.readableDatabase.query(
            "SELECT text,node_id,message_id,conversation_id,title,update_at FROM message_fts ORDER BY rowid"
        ).use { cursor -> buildList { while (cursor.moveToNext()) add((0 until 6).map { cursor.getString(it) }) } }
        override fun close() = db.close()
    }

    private fun source(paired: Boolean = true, legacy: Boolean = false): Conversation {
        val conversation = Conversation(assistantId = Uuid.random(), title = "synthetic permanent compaction",
            messageNodes = listOf(UIMessage.user("Synthetic source.").toMessageNode(), UIMessage.assistant("Synthetic previous answer.").toMessageNode()),
            orbisPrompt = OrbisConversationPrompt(text = "Synthetic local prompt.", enabled = true, pairedCompactionEnabled = paired))
        return if (legacy) conversation.copy(orbisPrompt = conversation.orbisPrompt.copy(
            reasoningExperiment = legacyState(conversation))) else conversation
    }

    private fun legacyState(conversation: Conversation): OrbisReasoningExperimentState {
        val owner = conversation.assistantId.toString()
        val chat = conversation.id.toString()
        val request = OrbisReasoningExperimentRequest("legacy-pending", 5, 100, chat, owner)
        val audit = OrbisReasoningCompactionAudit(requestId = "legacy-finished", requestOrdinal = 4,
            isTemplate = true, summaryCharCount = 20, reasoningCharCount = 10, parseStatus = "applied",
            eventId = "legacy-event", summaryMessageId = "legacy-summary", createdAtMs = 90,
            conversationId = chat, assistantId = owner, compactionEpoch = 0)
        return OrbisReasoningExperimentState(chat, owner, request, 5, listOf(request),
            listOf(OrbisReasoningExperimentCancellation("legacy-cancelled", 3, 80)),
            listOf(OrbisReasoningExperimentRun(audit, listOf(OrbisReasoningExperimentObservation(
                "legacy-observed", 10, 20, 1, 0, "selected", 95)))))
    }

    private data class Committed(val result: OrbisCompactionCommit, val replacement: CompactionReplacement, val expected: Conversation)

    private fun assertStored(expected: Conversation, actual: Conversation) {
        assertEquals(encodeConversationEntity(expected), encodeConversationEntity(actual))
        assertEquals(expected.messageNodes, actual.messageNodes)
    }

    private fun pairs(label: String) = listOf(
        CompactionPair("Synthetic authored thought $label.", "Complete synthetic summary $label."),
        CompactionPair("", "Second summary paragraph $label."),
    )
    private fun authored(label: String) = pairs(label).joinToString("\n") { "我想：\n${it.thought}\n正文：\n${it.summary}" }

    private fun metadata(replacement: CompactionReplacement) = OrbisCompactionMetadata(
        summaryMessageId = replacement.summary.id, summaryText = replacement.summary.toText(), keepRecent = replacement.keepRecent,
        beforeTokens = replacement.beforeTokens, afterTokens = replacement.afterTokens, beforeBasis = "synthetic", afterBasis = "synthetic",
        eventId = replacement.eventId, createdAtEpochMillis = replacement.createdAtEpochMillis,
        reasoningExperimentAudit = replacement.reasoningExperimentAudit)

    private suspend fun compact(f: Fixture, before: Conversation, label: String, useLastMessage: Boolean = false): Committed {
        val authored = authored(label)
        val args: JsonObject = buildJsonObject {
            if (useLastMessage) put("use_last_message", true)
            else if (before.orbisPrompt.pairedCompactionEnabled) put("segments", buildJsonArray {
                pairs(label).forEach { pair -> add(buildJsonObject { put("thought", pair.thought); put("summary", pair.summary) }) }
            }) else put("summary", authored)
            put("keep_recent", 0)
        }
        val callId = Uuid.random().toString()
        val response = UIMessage.assistant(authored).copy(parts = listOf(
            UIMessagePart.Reasoning("Synthetic native provider reasoning."), UIMessagePart.Text(authored),
            UIMessagePart.Tool(callId, "compact", args.toString(), listOf(UIMessagePart.Text("prepared")))))
        val prepared = prepareCompaction(args, before.currentMessages, response, before.orbisPrompt.pairedCompactionEnabled)
        assertNull(prepared.reasoningExperimentAudit)
        val replacement = buildCompactionReplacement(prepared, before.currentMessages + response, callId)
        assertNull(replacement.reasoningExperimentAudit)
        val finalResponse = replacement.messages.single { it.id == response.id }
        val expected = before.copy(messageNodes = before.messageNodes + finalResponse.toMessageNode())
        val byMessage = expected.messageNodes.associateBy { it.currentMessage.id }
        val replacementNodes = replacement.messages.map { byMessage[it.id] ?: it.toMessageNode() }
        val result = f.repository.commit(expected, replacementNodes, metadata(replacement), persistedBaseline = before)
        return Committed(result, replacement, expected)
    }

    @Test fun consecutiveCompactionsKeepPairedSwitchAndFreshMaterialIncludingEmptyThought() = runBlocking {
        Fixture().use { f ->
            val before = source(); f.insert(before)
            val first = compact(f, before, "first")
            val second = compact(f, f.load(before.id), "second", useLastMessage = true)
            val saved = f.load(before.id)
            assertTrue(saved.orbisPrompt.pairedCompactionEnabled)
            assertEquals(before.orbisPrompt.reasoningExperiment, saved.orbisPrompt.reasoningExperiment)
            assertEquals(2L, saved.compactionEpoch)
            assertNotEquals(first.result.event.id, second.result.event.id)
            assertNotEquals(first.replacement.summary.id, second.replacement.summary.id)
            assertEquals(pairs("second"), saved.currentMessages.first().compactionPairs())
            assertEquals("", saved.currentMessages.first().parts.filterIsInstance<UIMessagePart.Reasoning>()[1].reasoning)
            assertFalse(saved.currentMessages.any { it.id == first.replacement.summary.id })
            assertEquals(2, f.repository.listHistory(before.assistantId).size)
            assertStored(second.result.conversation, saved)
        }
    }

    @Test fun pairedSwitchAndFullMaterialSurviveDatabaseCloseAndReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "synthetic-paired-${Uuid.random()}.db"
        val before = source(legacy = true)
        lateinit var first: Committed
        try {
            Fixture(name).use { f -> f.insert(before); first = compact(f, before, "persisted") }
            Fixture(name).use { f ->
                val reopened = f.load(before.id)
                assertStored(first.result.conversation, reopened)
                assertTrue(reopened.orbisPrompt.pairedCompactionEnabled)
                assertEquals(pairs("persisted"), reopened.currentMessages.first().compactionPairs())
                val second = compact(f, reopened, "reopened")
                assertEquals(pairs("reopened"), f.load(before.id).currentMessages.first().compactionPairs())
                assertEquals(before.orbisPrompt.reasoningExperiment, second.result.conversation.orbisPrompt.reasoningExperiment)
                assertEquals(2L, second.result.conversation.compactionEpoch)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun rollbackRestoresHistoryAndRecompressionCreatesNewPairEventAndEpoch() = runBlocking {
        Fixture().use { f ->
            val before = source(); f.insert(before)
            val first = compact(f, before, "first")
            val extra = UIMessage.user("Synthetic feedback after first compaction.").toMessageNode()
            f.save(first.result.conversation.copy(messageNodes = first.result.conversation.messageNodes + extra))
            val restored = f.repository.rollbackLatest(f.load(before.id), 0, { 1000 }).conversation
            assertEquals(first.expected.messageNodes + extra, restored.messageNodes)
            assertTrue(restored.orbisPrompt.pairedCompactionEnabled)
            assertEquals(2L, restored.compactionEpoch)
            assertFalse(restored.currentMessages.any { it.id == first.replacement.summary.id })
            assertTrue(restored.currentMessages.flatMap { it.getTools() }.all { it.isExecuted })
            assertEquals("rolled_back", f.repository.listHistory(before.assistantId).single().status)
            assertNull(f.repository.latestRollback(before.id, before.assistantId))
            assertTrue(runCatching {
                f.repository.commit(first.expected, first.replacement.messages.map { it.toMessageNode() }, metadata(first.replacement), before)
            }.exceptionOrNull() is OrbisCompactionConflictException)
            assertStored(restored, f.load(before.id))
            val second = compact(f, f.load(before.id), "again")
            assertEquals(3L, second.result.conversation.compactionEpoch)
            assertNotEquals(first.result.event.id, second.result.event.id)
            assertNotEquals(first.replacement.summary.id, second.replacement.summary.id)
            assertEquals(pairs("again"), second.result.conversation.currentMessages.first().compactionPairs())
            assertEquals(setOf("committed", "rolled_back"), f.repository.listHistory(before.assistantId).map { it.status }.toSet())
            assertEquals(second.result.event.id, f.repository.latestRollback(before.id, before.assistantId)!!.id)
        }
    }

    @Test fun commitAndRollbackFailuresRestoreHeaderMessagesFtsAndUndoSlotAtomically() = runBlocking {
        Fixture().use { f ->
            val before = source(legacy = true); f.insert(before)
            val savedBefore = f.load(before.id); val ftsBefore = f.fts()
            fun failWrites() = f.db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_compaction_fts BEFORE INSERT ON message_fts BEGIN SELECT RAISE(ABORT, 'synthetic compaction failure'); END")
            fun allowWrites() = f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_compaction_fts")
            failWrites()
            assertTrue(runCatching { compact(f, savedBefore, "failed") }.isFailure)
            assertStored(savedBefore, f.load(before.id))
            assertEquals(ftsBefore, f.fts())
            assertTrue(f.repository.listHistory(before.assistantId).isEmpty())
            assertNull(f.repository.latestRollback(before.id, before.assistantId))
            allowWrites()
            val first = compact(f, savedBefore, "successful")
            val saved = f.load(before.id); val ftsSaved = f.fts()
            failWrites()
            assertTrue(runCatching { f.repository.rollbackLatest(saved, 0, { 1000 }) }.isFailure)
            assertStored(saved, f.load(before.id)); assertEquals(ftsSaved, f.fts())
            assertEquals(first.result.event.id, f.repository.latestRollback(before.id, before.assistantId)!!.id)
            assertEquals("committed", f.repository.listHistory(before.assistantId).single().status)
            allowWrites()
            val restored = f.repository.rollbackLatest(saved, 0, { 1000 }).conversation
            assertEquals(before.orbisPrompt, restored.orbisPrompt)
            assertTrue(runCatching { f.repository.rollbackLatest(restored, 0, { 1000 }) }.isFailure)
            assertStored(restored, f.load(before.id))
        }
    }

    @Test fun disabledSwitchKeepsOrdinarySummaryTextEvenWithAuthoredMarkersAndLegacyPending() = runBlocking {
        Fixture().use { f ->
            val before = source(paired = false, legacy = true); f.insert(before)
            val first = compact(f, before, "off", useLastMessage = true)
            val saved = f.load(before.id)
            assertFalse(saved.orbisPrompt.pairedCompactionEnabled)
            assertEquals(before.orbisPrompt.reasoningExperiment, saved.orbisPrompt.reasoningExperiment)
            assertNull(saved.currentMessages.first().compactionPairs())
            assertTrue(saved.currentMessages.first().parts.none { it is UIMessagePart.Reasoning })
            assertEquals(authored("off"), saved.currentMessages.first().toText())
            val restored = f.repository.rollbackLatest(saved, 0, { 1000 }).conversation
            assertEquals(before.orbisPrompt, restored.orbisPrompt)
            assertEquals(first.expected.messageNodes, restored.messageNodes)
        }
    }

    @Test fun oldPendingCountersAndObservationsRemainInertAcrossCompressionAndRollback() = runBlocking {
        for (paired in listOf(false, true)) Fixture().use { f ->
            val before = source(paired, legacy = true); f.insert(before)
            val first = compact(f, before, "legacy")
            assertEquals(before.orbisPrompt.reasoningExperiment, first.result.conversation.orbisPrompt.reasoningExperiment)
            val currentState = before.orbisPrompt.reasoningExperiment.copy(requestCount = 8, pending = null)
            val edited = first.result.conversation.copy(orbisPrompt = first.result.conversation.orbisPrompt.copy(
                text = "Synthetic current prompt edit.", reasoningExperiment = currentState))
            f.header(edited)
            val restored = f.repository.rollbackLatest(f.load(before.id), 0, { 1000 }).conversation
            assertEquals(edited.orbisPrompt, restored.orbisPrompt)
            val second = compact(f, restored, "legacy-again")
            assertEquals(edited.orbisPrompt, f.load(before.id).orbisPrompt)
            if (paired) assertEquals(pairs("legacy-again"), second.replacement.summary.compactionPairs())
            else assertNull(second.replacement.summary.compactionPairs())
            assertEquals(currentState.runs, f.load(before.id).orbisPrompt.reasoningExperiment.runs)
        }
    }
}
