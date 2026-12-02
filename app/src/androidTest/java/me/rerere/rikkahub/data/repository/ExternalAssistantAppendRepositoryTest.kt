package me.rerere.rikkahub.data.repository

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendException
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ExternalAssistantAppendRepositoryTest {
    /** Real file-backed Room, with the same raw-SQL index fixture used by repository tests.
     * No provider, service, private settings, or real conversation database is opened. */
    private class Fixture : AutoCloseable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val name = "synthetic-assistant-append-${Uuid.random()}"
        private var scope = AppScope()
        var db = openDatabase()
            private set
        var repository = newRepository()
            private set

        private fun openDatabase() = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE message_fts (text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)")
                }
            }).build()

        private fun newRepository() = ConversationRepository(
            db.conversationDao(), db.messageNodeDao(), db.favoriteDao(), db,
            FilesManager(context, FilesRepository(db.managedFileDao()), scope), MessageFtsManager(db),
        )

        fun reopen() {
            scope.cancel()
            db.close()
            scope = AppScope()
            db = openDatabase()
            repository = newRepository()
        }

        suspend fun seed(): Conversation {
            val conversation = Conversation(assistantId = Uuid.random(), title = "synthetic append history",
                messageNodes = listOf(UIMessage.user("synthetic original question").toMessageNode()))
            repository.insertConversation(conversation)
            return load(conversation.id)
        }

        suspend fun load(id: Uuid) = checkNotNull(repository.getConversationById(id))

        fun rows(sql: String): List<List<String?>> = db.openHelper.readableDatabase.query(sql).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add((0 until cursor.columnCount).map {
                    if (cursor.isNull(it)) null else cursor.getString(it)
                })
            }
        }

        fun snapshot() = listOf(
            rows("SELECT * FROM ConversationEntity ORDER BY id"),
            rows("SELECT * FROM message_node ORDER BY id"),
            rows("SELECT * FROM message_fts ORDER BY conversation_id,node_id,message_id"),
            rows("SELECT * FROM external_assistant_receipt ORDER BY caller_identity,conversation_id,source,request_id"),
            rows("SELECT * FROM orbis_history_scope ORDER BY conversation_id"),
            rows("SELECT * FROM orbis_history_slot ORDER BY conversation_id,node_id"),
            rows("SELECT * FROM orbis_history_removed ORDER BY conversation_id,message_id,chunk_index"),
        )

        override fun close() {
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }

    private fun request(conversation: Conversation, text: String = "  synthetic external reply\r\n第二行  ") =
        ExternalAssistantAppendRequest("web-access", conversation.id, "synthetic-source", "request-1", text)

    @Test
    fun committedReceiptSurvivesReopenAndRetryKeepsExactTextAndHistory() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            val commit = f.repository.appendExternalAssistant(original, request)
            assertFalse(commit.result.duplicate)
            assertTrue(commit.result.messagePresent)
            assertTrue(commit.result.messageSelected)
            val saved = checkNotNull(commit.conversation)
            assertEquals(original.messageNodes, saved.messageNodes.dropLast(1))
            val message = saved.currentMessages.last()
            assertEquals(MessageRole.ASSISTANT, message.role)
            assertEquals(request.text, message.toText())
            assertEquals(commit.result.messageId, message.id.toString())
            assertEquals(request.source, message.orbisExternalAssistant?.source)
            assertEquals(request.requestId, message.orbisExternalAssistant?.requestId)
            assertEquals(listOf(listOf(request.text)), f.rows(
                "SELECT text FROM message_fts WHERE message_id='${commit.result.messageId}'"))
            val before = f.snapshot()

            f.reopen()
            assertEquals(commit.result.copy(duplicate = true), f.repository.externalAssistantReceipt(request))
            // A stale pre-append snapshot cannot replace the committed history during a retry.
            val duplicate = f.repository.appendExternalAssistant(original, request)
            assertEquals(commit.result.copy(duplicate = true), duplicate.result)
            assertNull(duplicate.conversation)
            assertEquals(before, f.snapshot())
        }
    }

    @Test
    fun receiptInsertFailureRollsBackConversationNodesAndSearchIndexTogether() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            val before = f.snapshot()
            f.db.openHelper.writableDatabase.execSQL("""
                CREATE TRIGGER synthetic_receipt_refusal BEFORE INSERT ON external_assistant_receipt
                BEGIN SELECT RAISE(ABORT, 'synthetic receipt refusal'); END
            """.trimIndent())
            val failure = runCatching { f.repository.appendExternalAssistant(original, request) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue("Failure must come from the receipt insertion, after the history/index writes",
                generateSequence(failure) { it.cause }.any { it.message?.contains("synthetic receipt refusal") == true })
            assertEquals(before, f.snapshot())
            assertNull(f.repository.externalAssistantReceipt(request))
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER synthetic_receipt_refusal")
            f.reopen()
            assertEquals(before, f.snapshot())
            assertFalse(f.repository.appendExternalAssistant(f.load(original.id), request).result.duplicate)
            assertEquals(2, f.load(original.id).currentMessages.size)
        }
    }

    @Test
    fun differentTextConflictsButSourceCallerAndConversationAreIndependentNamespaces() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            f.repository.appendExternalAssistant(original, request)
            val before = f.snapshot()
            val error = runCatching { f.repository.externalAssistantReceipt(request.copy(text = request.text + "!")) }.exceptionOrNull()
            assertTrue(error is ExternalAssistantAppendException)
            assertEquals("external_assistant_request_id_conflict", (error as ExternalAssistantAppendException).code)
            // Newline and whitespace changes are content conflicts too; retrying cannot normalize them away.
            listOf(request.text.replace("\r\n", "\n"), request.text.trim()).forEach { different ->
                val commitError = runCatching {
                    f.repository.appendExternalAssistant(original, request.copy(text = different))
                }.exceptionOrNull()
                assertTrue(commitError is ExternalAssistantAppendException)
                assertEquals("external_assistant_request_id_conflict", (commitError as ExternalAssistantAppendException).code)
            }
            assertEquals(before, f.snapshot())

            listOf(request.copy(source = "another-source"), request.copy(callerIdentity = "another-authenticated-caller"))
                .forEach { independent ->
                    assertNull(f.repository.externalAssistantReceipt(independent))
                    assertFalse(f.repository.appendExternalAssistant(f.load(original.id), independent).result.duplicate)
                }
            val other = f.seed()
            assertFalse(f.repository.appendExternalAssistant(other, request.copy(conversationId = other.id)).result.duplicate)
            assertEquals(4, f.rows("SELECT * FROM external_assistant_receipt").size)
            assertEquals(4, f.load(original.id).currentMessages.size)
            assertEquals(2, f.load(other.id).currentMessages.size)
        }
    }

    @Test
    fun selectingAnEditedBranchKeepsOriginalReceiptWithoutReplacingTheEdit() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            val committed = f.repository.appendExternalAssistant(original, request)
            val saved = checkNotNull(committed.conversation)
            val edited = UIMessage.assistant("synthetic human-edited alternative")
            val node = saved.messageNodes.last()
            f.repository.updateConversation(saved.copy(messageNodes = saved.messageNodes.dropLast(1) +
                node.copy(messages = node.messages + edited, selectIndex = 1)))
            val before = f.snapshot()
            f.reopen()
            val duplicate = f.repository.appendExternalAssistant(original, request)
            assertEquals(committed.result.copy(duplicate = true, messageSelected = false), duplicate.result)
            assertNull(duplicate.conversation)
            assertEquals(edited, f.load(original.id).currentMessages.last())
            assertEquals(before, f.snapshot())
        }
    }

    @Test
    fun removingTheOriginalMessageDoesNotRearmItsReceiptAfterReopen() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            val committed = f.repository.appendExternalAssistant(original, request)
            val saved = checkNotNull(committed.conversation)
            f.repository.updateConversation(saved.copy(messageNodes = saved.messageNodes.dropLast(1)))
            val before = f.snapshot()
            f.reopen()
            val duplicate = f.repository.appendExternalAssistant(original, request)
            assertEquals(committed.result.copy(duplicate = true, messagePresent = false, messageSelected = false), duplicate.result)
            assertNull(duplicate.conversation)
            assertEquals(before, f.snapshot())
            assertEquals(original.messageNodes, f.load(original.id).messageNodes)
        }
    }

    @Test
    fun deletingConversationRetainsReceiptAndRetryDoesNotRecreateIt() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            val committed = f.repository.appendExternalAssistant(original, request)
            f.repository.deleteConversation(checkNotNull(committed.conversation))
            val before = f.snapshot()
            f.reopen()
            val duplicate = f.repository.appendExternalAssistant(original, request)
            assertEquals(committed.result.copy(duplicate = true, messagePresent = false, messageSelected = false), duplicate.result)
            assertNull(duplicate.conversation)
            assertNull(f.repository.getConversationById(original.id))
            assertEquals(before, f.snapshot())
            assertEquals(1, f.rows("SELECT * FROM external_assistant_receipt").size)
            assertTrue(f.rows("SELECT * FROM message_node").isEmpty())
            assertTrue(f.rows("SELECT * FROM message_fts").isEmpty())
        }
    }

    @Test
    fun staleHistoryAndChangedOwnerRejectNewRequestsWithoutAnyPartialWrite() = runBlocking {
        Fixture().use { f ->
            val original = f.seed()
            val request = request(original)
            f.repository.updateConversation(original.copy(messageNodes = original.messageNodes +
                UIMessage.user("synthetic newer human message").toMessageNode()))
            val historyBefore = f.snapshot()
            val historyError = runCatching { f.repository.appendExternalAssistant(original, request) }.exceptionOrNull()
            assertTrue(historyError is ExternalAssistantAppendException)
            assertEquals("external_assistant_history_conflict", (historyError as ExternalAssistantAppendException).code)
            assertEquals(historyBefore, f.snapshot())
            val current = f.load(original.id)
            f.repository.updateConversation(current.copy(assistantId = Uuid.random()))
            val ownerBefore = f.snapshot()
            val ownerError = runCatching { f.repository.appendExternalAssistant(current, request) }.exceptionOrNull()
            assertTrue(ownerError is ExternalAssistantAppendException)
            assertEquals("external_assistant_conversation_owner_changed", (ownerError as ExternalAssistantAppendException).code)
            assertEquals(ownerBefore, f.snapshot())
            assertNull(f.repository.externalAssistantReceipt(request))
        }
    }
}
