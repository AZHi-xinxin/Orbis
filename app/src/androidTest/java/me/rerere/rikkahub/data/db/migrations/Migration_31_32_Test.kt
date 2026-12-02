package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class Migration_31_32_Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java,
        emptyList(), FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun preservesOldRowsAndSchemaWhileAddingIndependentHashOnlyReceipts() {
        val name = "synthetic-external-assistant-migration-31-32"
        val originalText = "  synthetic original\r\n第二行  "
        val messages = JsonInstant.encodeToString(listOf(
            UIMessage.assistant(originalText), UIMessage.assistant("synthetic selected alternative"),
        ))
        val before = helper.createDatabase(name, 31).use { db ->
            db.execSQL("""INSERT INTO ConversationEntity
                (id,assistant_id,title,nodes,create_at,update_at,suggestions,is_pinned,
                 custom_system_prompt,orbis_prompt,mode_injection_ids,lorebook_ids,compaction_epoch)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any>("synthetic-conversation", "synthetic-owner", "synthetic title", "[]",
                    1000L, 2000L, "[\"synthetic suggestion\"]", 1, "synthetic prompt",
                    "{}", "[]", "[]", 4L))
            db.execSQL("""INSERT INTO message_node
                (id,conversation_id,node_index,messages,select_index) VALUES (?,?,?,?,?)""",
                arrayOf<Any>("synthetic-node", "synthetic-conversation", 0, messages, 1))
            listOf(
                rows(db, "SELECT * FROM ConversationEntity ORDER BY id"),
                rows(db, "SELECT * FROM message_node ORDER BY id"),
                oldSchema(db),
            )
        }

        helper.runMigrationsAndValidate(name, 32, true).use { db ->
            assertEquals(before[0], rows(db, "SELECT * FROM ConversationEntity ORDER BY id"))
            assertEquals(before[1], rows(db, "SELECT * FROM message_node ORDER BY id"))
            assertEquals(before[2], oldSchema(db))
            assertEquals(listOf(listOf("0")), rows(db, "SELECT COUNT(*) FROM external_assistant_receipt"))
            assertTrue(rows(db, "PRAGMA foreign_key_list(external_assistant_receipt)").isEmpty())
            val columns = rows(db, "PRAGMA table_info(external_assistant_receipt)")
            assertEquals(setOf("caller_identity", "conversation_id", "source", "request_id", "text_sha256",
                "message_id", "node_id", "assistant_id", "received_at"), columns.map { it[1] }.toSet())
            assertEquals(listOf("caller_identity", "conversation_id", "source", "request_id"),
                columns.filter { it[5] != "0" }.sortedBy { it[5]!!.toInt() }.map { it[1] })

            val insert = """INSERT INTO external_assistant_receipt
                (caller_identity,conversation_id,source,request_id,text_sha256,message_id,node_id,assistant_id,received_at)
                VALUES ('web-access','synthetic-conversation','external','synthetic-request',?,
                    'synthetic-message','synthetic-node','synthetic-owner',3000)"""
            db.execSQL(insert, arrayOf("a".repeat(64)))
            assertTrue("The same request namespace must be unique",
                runCatching { db.execSQL(insert, arrayOf("a".repeat(64))) }.isFailure)
            assertTrue(rows(db, "PRAGMA foreign_key_check").isEmpty())
            // MigrationTestHelper does not enable the foreign keys Room enables on open.
            db.execSQL("PRAGMA foreign_keys=ON")
            assertEquals(listOf(listOf("1")), rows(db, "PRAGMA foreign_keys"))
            db.execSQL("DELETE FROM ConversationEntity WHERE id='synthetic-conversation'")
            assertEquals(listOf(listOf("1")), rows(db, "SELECT COUNT(*) FROM external_assistant_receipt"))
            assertEquals(listOf(listOf("ok")), rows(db, "PRAGMA integrity_check"))
            assertTrue(rows(db, "PRAGMA foreign_key_check").isEmpty())
        }
    }

    private fun oldSchema(db: SupportSQLiteDatabase) = rows(db, """
        SELECT type,name,tbl_name,sql FROM sqlite_master
        WHERE name NOT LIKE 'sqlite_%' AND name != 'room_master_table'
          AND tbl_name != 'external_assistant_receipt' ORDER BY type,name
    """.trimIndent())

    private fun rows(db: SupportSQLiteDatabase, sql: String): List<List<String?>> = db.query(sql).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add((0 until cursor.columnCount).map {
                if (cursor.isNull(it)) null else cursor.getString(it)
            })
        }
    }
}
