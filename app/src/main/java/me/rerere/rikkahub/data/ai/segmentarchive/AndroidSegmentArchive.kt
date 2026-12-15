package me.rerere.rikkahub.data.ai.segmentarchive

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal object AndroidSegmentArchive {
    private val repos = ConcurrentHashMap<String, SegmentArchiveRepository>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun open(context: Context, assistantId: Uuid, conversationId: Uuid): SegmentArchiveRepository =
        open(context, assistantId.toString(), conversationId.toString())

    fun open(context: Context, assistantId: String, conversationId: String): SegmentArchiveRepository {
        UUID.fromString(assistantId)
        UUID.fromString(conversationId)
        val root = File(context.applicationContext.filesDir, "orbis_segment_archives")
        val target = File(File(root, assistantId), "$conversationId.json")
        val key = target.absolutePath
        return repos.computeIfAbsent(key) {
            SegmentArchiveRepository(
                assistantId = assistantId,
                conversationId = conversationId,
                storage = FileSegmentArchiveStorage(target, locks.computeIfAbsent(key) { Any() }),
            )
        }
    }
}

internal suspend fun segmentArchiveProjection(
    context: Context,
    assistantId: String,
    conversationId: String,
    messages: List<UIMessage>,
): List<UIMessage> = withContext(Dispatchers.IO) {
    try {
        val repo = AndroidSegmentArchive.open(context, assistantId, conversationId)
        val state = repo.snapshot()
        projectSegmentArchivesForRequest(messages, state)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        messages
    }
}
