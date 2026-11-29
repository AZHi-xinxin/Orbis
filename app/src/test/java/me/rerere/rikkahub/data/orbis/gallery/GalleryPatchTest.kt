package me.rerere.rikkahub.data.orbis.gallery

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GalleryPatchTest {
    @get:Rule val temp = TemporaryFolder()
    private fun repo(fail: Boolean = false, owner: String = "owner") = GalleryRepository(File(temp.root, "orbis-gallery/$owner"), beforeCommit = { if (fail) error("simulated failure") })
    private fun args(id: String, rev: Int, old: String, new: String) = buildJsonObject {
        put("id", id); put("expected_revision", rev); put("old_text", old); put("new_text", new)
    }
    @Test fun realToolPatchesLargeHtmlPreservesMetadataHistoryAndDoesNotEchoTheBody() = runBlocking {
        val original = "<!doctype html>\r\n<p>一个错字措。</p>" + "<!-- retained -->".repeat(50000)
        val first = repo().save("原来的标题", "html", original, "human")
        repo().setPinned(first.id, true); repo().favorite(first.id, true)
        val tool = createGalleryTools({ repo() }, true).single { it.name == "orbis_gallery_patch" }
        val input = args(first.id, 1, "措", "错")
        assertTrue(tool.needsApproval(input)); assertNotNull(tool.hostApproval)
        val result = (tool.execute(input).single() as UIMessagePart.Text).text
        assertTrue(Json.parseToJsonElement(result).jsonObject.getValue("ok").jsonPrimitive.boolean)
        assertFalse(result.contains("retained")); assertTrue(result.length < 2048)
        val after = repo().snapshot().items.single()
        assertEquals(first.title, after.title); assertEquals(first.kind, after.kind); assertEquals("human", after.author)
        assertTrue(after.pinned); assertTrue(after.favorite); assertEquals(2, after.current.revision)
        assertEquals("ai", after.current.actor); assertEquals(first.createdAt, after.createdAt)
        assertEquals(original, repo().body(first.id, 1)); assertEquals(original.replace("措", "错"), repo().body(first.id))
        assertTrue(repo().drafts().isEmpty())
        assertFalse(createGalleryTools({ repo() }, false).any { it.name == tool.name })
    }
    @Test fun badMatchStaleReplayAndForeignItemLeaveEverythingUnchanged() {
        val first = repo().save("标题", "text", "一处 月亮 另一处 月亮")
        for ((rev, old) in listOf(1 to "月亮", 1 to "不存在", 0 to "一处", 2 to "一处")) {
            assertThrows(Exception::class.java) { repo().patch(first.id, rev, old, "新", "ai") }
            assertEquals(listOf(first), repo().snapshot().items)
        }
        val foreign = repo(owner = "other").save("其他", "text", "不动")
        assertThrows(Exception::class.java) { repo().patch(foreign.id, 1, "不动", "改", "ai") }
        repo().patch(first.id, 1, "一处 月亮 另一处", "一处 太阳 另一处", "ai")
        assertThrows(Exception::class.java) { repo().patch(first.id, 1, "一处 月亮 另一处", "一处 太阳 另一处", "ai") }
        assertEquals(2, repo().snapshot().items.single().current.revision)
        assertEquals("不动", repo(owner = "other").body(foreign.id))
    }
    @Test fun questionnaireIsValidatedAndExistingAnswersKeepTheirOriginalQuestionSnapshot() {
        val form = GalleryQuestionnaire(questions = listOf(GalleryQuestion("q1", "今天好吗？")))
        val first = repo().save("问卷", "questionnaire", galleryJson.encodeToString(form))
        val ref = repo().submit(first.id, 1, "human", mapOf("q1" to listOf("好")))
        val answer = repo().answers(ref.id)
        assertThrows(Exception::class.java) { repo().patch(first.id, 1, "今天好吗？", "\"", "ai") }
        assertEquals(1, repo().snapshot().items.single().current.revision)
        repo().patch(first.id, 1, "今天好吗？", "今天过得好吗？", "ai")
        assertEquals(answer, repo().answers(ref.id)); assertEquals(2, repo().snapshot().items.single().current.revision)
    }
    @Test fun failedCommitKeepsPublishedVersionAndRetryCanPublishOnce() {
        val first = repo().save("标题", "text", "before")
        assertThrows(Exception::class.java) { repo(fail = true).patch(first.id, 1, "before", "after", "ai") }
        assertEquals(listOf(first), repo().snapshot().items); assertEquals("before", repo().body(first.id))
        repo().patch(first.id, 1, "before", "after", "ai")
        assertEquals("before", repo().body(first.id, 1)); assertEquals("after", repo().body(first.id))
    }
    @Test fun concurrentInstancesCannotOverwriteEachOther() {
        val first = repo().save("标题", "text", "old")
        val start = CountDownLatch(1); val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = listOf("a", "b").map { text -> pool.submit<Boolean> { start.await(); runCatching { repo().patch(first.id, 1, "old", text, "ai") }.isSuccess } }
            start.countDown(); assertEquals(1, jobs.count { it.get(10, TimeUnit.SECONDS) })
            assertEquals(2, repo().snapshot().items.single().current.revision); assertEquals("old", repo().body(first.id, 1))
        } finally { pool.shutdownNow() }
    }
    @Test fun totalSizeEmptyResultDeletedItemAndForgedFieldsAreRejected() {
        val first = repo().save("大作品", "text", "b" + "a".repeat(GalleryLimits.BODY_BYTES - 1))
        assertThrows(Exception::class.java) { repo().patch(first.id, 1, "b", "bb", "ai") }
        assertEquals(1, repo().snapshot().items.single().current.revision)
        val small = repo().save("标题", "text", "x", "ai")
        assertThrows(Exception::class.java) { repo().patch(small.id, 1, "x", "", "ai") }
        for (extra in listOf("actor", "assistant_id", "title", "replace_all")) {
            val input = JsonObject(args(small.id, 1, "x", "y") + (extra to JsonPrimitive("forged")))
            assertThrows(Exception::class.java) { executeGalleryTool(repo(), "patch", input) }
        }
        repo().delete(small.id, 1, "ai")
        assertThrows(Exception::class.java) { repo().patch(small.id, 1, "x", "y", "ai") }
    }
}
