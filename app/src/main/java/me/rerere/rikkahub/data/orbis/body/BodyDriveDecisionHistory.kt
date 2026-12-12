package me.rerere.rikkahub.data.orbis.body

import me.rerere.ai.ui.HostUserAddress
import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Separate private receipts survive drive edits/deletion. Never part of chat history or UI. */
class BodyDriveDecisionHistory(private val root: File) {
    private val json = Json { encodeDefaults = true }
    private fun directory(owner: String, conversation: String): File {
        require(listOf(owner, conversation).all { UUID.fromString(it).toString() == it })
        return File(File(root, owner), conversation)
    }
    private fun files(owner: String, conversation: String): List<File> {
        val dir = directory(owner, conversation)
        if (!dir.exists()) return emptyList()
        return checkNotNull(dir.listFiles()).filter { it.isFile && FILE.matches(it.name) }
            .sortedWith(compareByDescending<File> { it.name.substringBefore('-').toLong() }.thenBy { it.name })
    }
    private fun read(file: File, owner: String, conversation: String): BodyDriveDecisionMemory {
        require(file.length() in 1..MAX_BYTES)
        val record = json.decodeFromString<BodyDriveDecisionMemory>(AtomicFile(file).openRead().bufferedReader().use { it.readText() })
        require(record.assistantId == owner && record.conversationId == conversation && file.name == "${record.at}-${record.eventId}.json")
        return record
    }
    @Synchronized fun record(record: BodyDriveDecisionMemory) {
        val dir = directory(record.assistantId, record.conversationId)
        check(dir.isDirectory || dir.mkdirs())
        val file = File(dir, "${record.at}-${record.eventId}.json")
        if (file.exists()) {
            val old = read(file, record.assistantId, record.conversationId)
            require(old.decision == record.decision && old.at == record.at &&
                record.reminders.all { it in old.reminders }) { "body_drive_memory_conflict" }
            return // Preserve the original complete receipt, including live completion time.
        }
        val bytes = json.encodeToString(record).toByteArray()
        require(bytes.size <= MAX_BYTES)
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try { output.write(bytes); atomic.finishWrite(output) }
        catch (error: Throwable) { atomic.failWrite(output); throw error }
        check(read(file, record.assistantId, record.conversationId) == record)
    }
    data class Page(val total: Int, val offset: Int, val records: List<BodyDriveDecisionMemory>)
    @Synchronized fun page(owner: String, conversation: String, offset: Int = 0, limit: Int = 20, id: String? = null): Page {
        require(offset >= 0 && limit in 1..50) { "body_parameters_invalid" }
        val all = files(owner, conversation)
        if (id != null) {
            val key = id.trim().removePrefix("#").lowercase().replace("-", "")
            require(key.length in 8..32 && key.all { it in '0'..'9' || it in 'a'..'f' }) { "body_parameters_invalid" }
            val matched = all.filter { it.name.substringAfter('-').removeSuffix(".json").replace("-", "").startsWith(key) }
            require(matched.size <= 1) { "body_drive_memory_ambiguous" }
            return Page(matched.size, 0, matched.map { read(it, owner, conversation) })
        }
        return Page(all.size, offset, all.drop(offset).take(limit).map { read(it, owner, conversation) })
    }
    /** Request-local projection knows the full immutable key; never enumerate private history. */
    @Synchronized fun readExact(owner: String, conversation: String, eventId: String, occurredAt: Long): BodyDriveDecisionMemory? {
        require(UUID.fromString(eventId).toString() == eventId && occurredAt > 0) { "body_parameters_invalid" }
        val file = File(directory(owner, conversation), "$occurredAt-$eventId.json")
        if (!file.isFile) return null
        return read(file, owner, conversation)
    }
    fun report(owner: String, conversation: String, address: HostUserAddress = HostUserAddress()): String? = bodyDriveMemoryReport(page(owner, conversation, limit = 8).records, address)

    companion object {
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val FILE = Regex("[0-9]{1,19}-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.json")
        fun open(context: Context) = BodyDriveDecisionHistory(File(context.noBackupFilesDir, "orbis-body-drive-history-v1"))
    }
}
