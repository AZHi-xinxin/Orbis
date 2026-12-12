package me.rerere.rikkahub.data.orbis.body

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** New per-test synthetic cache; no user history or production singleton is accessed. */
@RunWith(AndroidJUnit4::class)
class BodyDriveHistoryExactReadDeviceTest {
    private fun fixture(block: (File, BodyDriveDecisionHistory, BodyDriveDecisionMemory) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "body-history-exact-" + UUID.randomUUID()).also { check(it.mkdir()) }
        val record = BodyDriveDecisionMemory(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), 100, "CONTINUE", listOf(BodyDriveReminder(UUID.randomUUID().toString(), "synthetic 人类 reminder")))
        try { block(root, BodyDriveDecisionHistory(root), record) } finally { check(root.deleteRecursively()) }
    }

    @Test fun exactReadKeepsAtomicReceiptAndDoesNotNeedOtherRecords() = fixture { root, history, record ->
        history.record(record)
        val directory = File(File(root, record.assistantId), record.conversationId)
        val unrelated = File(directory, "200-${UUID.randomUUID()}.json").also { it.writeText("invalid unrelated receipt") }
        val original = File(directory, "${record.at}-${record.eventId}.json").readBytes()
        assertEquals(record, history.readExact(record.assistantId, record.conversationId, record.eventId, record.at))
        assertArrayEquals(original, File(directory, "${record.at}-${record.eventId}.json").readBytes())
        assertEquals("invalid unrelated receipt", unrelated.readText())
    }

    @Test fun wrongTimestampAndForeignOwnerCannotSelectOrCreateReceipts() = fixture { root, history, record ->
        history.record(record)
        val before = root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toList()
        assertNull(history.readExact(record.assistantId, record.conversationId, record.eventId, record.at + 1))
        assertNull(history.readExact(UUID.randomUUID().toString(), record.conversationId, record.eventId, record.at))
        assertNull(history.readExact(record.assistantId, UUID.randomUUID().toString(), record.eventId, record.at))
        assertEquals(before, root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toList())
        assertThrows(IllegalArgumentException::class.java) { history.readExact(record.assistantId, record.conversationId, "../invalid", record.at) }
        assertThrows(IllegalArgumentException::class.java) { history.readExact(record.assistantId, record.conversationId, record.eventId, 0) }
    }

    @Test fun fileNameAndDecodedReceiptIdentityMustMatch() = fixture { root, history, record ->
        history.record(record)
        val directory = File(File(root, record.assistantId), record.conversationId)
        File(directory, "${record.at + 1}-${record.eventId}.json").writeBytes(File(directory, "${record.at}-${record.eventId}.json").readBytes())
        assertThrows(IllegalArgumentException::class.java) {
            history.readExact(record.assistantId, record.conversationId, record.eventId, record.at + 1)
        }
    }
}
