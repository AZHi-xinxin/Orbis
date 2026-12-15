package me.rerere.rikkahub.data.ai.segmentarchive

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSegmentArchiveTool
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.OrbisLocationCardData
import me.rerere.rikkahub.data.model.createOrbisLocationCardPart
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class OrbisSegmentArchiveTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun userMsg(text: String, vararg extra: UIMessagePart): UIMessage =
        UIMessage.user(text).copy(parts = listOf(UIMessagePart.Text(text)) + extra.toList())

    private fun assistantMsg(text: String, vararg tools: UIMessagePart.Tool): UIMessage =
        UIMessage.assistant(text).let { base ->
            base.copy(
                parts = tools.toList() + listOf(UIMessagePart.Text(text)),
                finishedAt = base.createdAt,
            )
        }

    private fun executedTool(id: String, name: String, output: String): UIMessagePart.Tool =
        UIMessagePart.Tool(
            toolCallId = id,
            toolName = name,
            input = """{"q":"$id"}""",
            output = listOf(UIMessagePart.Text(output)),
        )

    private fun buildSampleConversationMessages(): List<UIMessage> = listOf(
        // Turn 0 (daily chat we want to KEEP untouched!)
        userMsg("今天天气好好呀，想吃草莓蛋糕"),
        assistantMsg("那傍晚下班我陪你去买那家现烤草莓蛋糕。"),
        // Turn 1 (heavy tool shopping turn 1)
        userMsg("帮我看看淘宝那件米白色毛衣"),
        assistantMsg(
            "我先查一下尺码和面料详情。",
            executedTool("t1", "mcp__taobao__search", "x".repeat(4000)),
            executedTool("t2", "mcp__taobao__detail", "y".repeat(4500)),
        ),
        // Turn 2 (heavy tool shopping turn 2)
        userMsg("那帮我选 M 码下单吧"),
        assistantMsg(
            "下单成功了，米白色 M 码。",
            executedTool("t3", "mcp__taobao__order", "SUCCESS order=888999"),
        ),
        // Turn 3 (protected recent turn -2)
        userMsg("顺便看下今天晚饭吃什么"),
        assistantMsg("去吃番茄牛腩锅怎么样？"),
        // Turn 4 (protected latest turn -1)
        userMsg("好呀，走吧！"),
        assistantMsg("走，出门啦。"),
    )

    private fun newTempRepo(): Pair<File, SegmentArchiveRepository> {
        val dir = Files.createTempDirectory("orbis-segment-archive-test").toFile()
        val file = File(dir, "state.json")
        val repo = SegmentArchiveRepository(
            assistantId = Uuid.random().toString(),
            conversationId = Uuid.random().toString(),
            storage = FileSegmentArchiveStorage(file, Any()),
        )
        return dir to repo
    }

    @Test
    fun middleSegmentArchivePreservesSurroundingChatAndStrictRoleAlternationAndRestoresCleanly() {
        val (dir, repo) = newTempRepo()
        try {
            val messages = buildSampleConversationMessages()

            // Turns 0, 1, 2 are archivable; turns 3 and 4 (last 2 user turns) are protected.
            val turns = repo.listTurns(messages)
            assertEquals(3, turns.size)
            assertEquals(0 to 1, turns[0].startPosition to turns[0].endPosition)
            assertEquals(2 to 3, turns[1].startPosition to turns[1].endPosition)
            assertEquals(4 to 5, turns[2].startPosition to turns[2].endPosition)
            assertEquals(2, turns[1].toolCallCount)

            // Reject archiving into the protected recent 2 user turns.
            val protectedPreview = repo.preview(messages, 4, 7)
            assertFalse(protectedPreview.eligible)
            assertEquals("protected_recent_turns", protectedPreview.reason)

            // Reject splitting mid-turn (starting on assistant or ending on user).
            assertFalse(repo.preview(messages, 1, 3).eligible)
            assertFalse(repo.preview(messages, 2, 4).eligible)

            // Preview exact middle shopping span [2..5] (keeps turn 0 AND turns 3..4 completely untouched!).
            val preview = repo.preview(messages, 2, 5)
            assertTrue(preview.eligible)
            assertEquals(4, preview.messageCount)
            assertEquals(3, preview.toolCallCount)
            assertTrue(preview.approximateCharacters > 8500L)
            assertNotNull(preview.sourceDigest)

            // Archive with AI-authored first-person summary.
            val record = repo.archive(
                messages = messages,
                startPosition = 2,
                endPosition = 5,
                expectedSourceDigest = preview.sourceDigest!!,
                title = "淘宝挑米白色毛衣下单",
                summary = "我们挑中了那件米白色毛衣并选了 M 码下单，打算收到后喷上香水每晚抱着睡。",
                requestId = "req-shop-1",
            )
            assertEquals("本助手整理", record.authorLabel)

            // Idempotent replay with identical requestId returns the exact same archive without duplicating.
            val replayed = repo.archive(
                messages = messages,
                startPosition = 2,
                endPosition = 5,
                expectedSourceDigest = preview.sourceDigest,
                title = "淘宝挑米白色毛衣下单",
                summary = "我们挑中了那件米白色毛衣并选了 M 码下单，打算收到后喷上香水每晚抱着睡。",
                requestId = "req-shop-1",
            )
            assertEquals(record.id, replayed.id)
            assertEquals(1, repo.snapshot().archives.size)

            // Projection replaces ONLY [2..5] with balanced [USER header, ASSISTANT summary].
            val projected = projectSegmentArchivesForRequest(messages, repo.snapshot())
            assertEquals(messages.size - 4 + 2, projected.size)
            // Turn 0 is completely preserved verbatim!
            assertEquals(messages[0], projected[0])
            assertEquals(messages[1], projected[1])
            // Middle segment is [USER header, ASSISTANT summary].
            assertEquals(MessageRole.USER, projected[2].role)
            assertTrue(projected[2].toText().contains("淘宝挑米白色毛衣下单"))
            assertEquals(MessageRole.ASSISTANT, projected[3].role)
            assertTrue(projected[3].toText().contains("喷上香水每晚抱着睡"))
            assertTrue(projected[3].toText().contains("本助手整理"))
            // Tail turns 3..4 are completely preserved verbatim!
            assertEquals(messages[6], projected[4])
            assertEquals(messages[7], projected[5])
            assertEquals(messages[8], projected[6])
            assertEquals(messages[9], projected[7])
            // Verify strict USER -> ASSISTANT alternation across the entire projected conversation!
            for (i in projected.indices) {
                val expectedRole = if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT
                assertEquals("Role alternation broken at index $i", expectedRole, projected[i].role)
            }

            // Fail-closed: if ANY message in the archived segment is edited, projection automatically falls back to raw!
            val editedMessages = messages.toMutableList()
            editedMessages[2] = editedMessages[2].copy(parts = listOf(UIMessagePart.Text("编辑后的消息")))
            assertEquals("source_changed", segmentArchiveProjectionStatus(editedMessages, record))
            assertEquals(editedMessages, projectSegmentArchivesForRequest(editedMessages, repo.snapshot()))

            // Restore brings back original verbatim messages cleanly.
            val restored = repo.restore(record.id)
            assertTrue(restored.restored)
            assertEquals("restored", segmentArchiveProjectionStatus(messages, restored))
            assertEquals(messages, projectSegmentArchivesForRequest(messages, repo.snapshot()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mediaWarningsFlagUserMediaAndToolEndToEndContractWorks() = runBlocking {
        val (dir, repo) = newTempRepo()
        try {
            val locationPart = createOrbisLocationCardPart(
                OrbisLocationCardData("三里屯", "北京市朝阳区三里屯路", 39.9334, 116.4551)
            )
            val messages = listOf(
                userMsg("给你看一张照片", UIMessagePart.Image("file:///img1.jpg"), locationPart),
                assistantMsg("收到了！", executedTool("b1", "orbis_body", """{"ok":true}""")),
                userMsg("最近轮1"),
                assistantMsg("回复1"),
                userMsg("最近轮2"),
                assistantMsg("回复2"),
            )
            val conv = Conversation(
                id = Uuid.parse(repo.conversationId),
                assistantId = Uuid.parse(repo.assistantId),
                messageNodes = messages.map { it.toMessageNode() },
            )
            val tool = createOrbisSegmentArchiveTool(
                repository = repo,
                readConversation = { conv },
                isEnabled = { true },
            )

            // Approval gates: preview/list/read are read-only (no approval); archive/restore require approval.
            assertFalse(tool.needsApproval(buildJsonObject { put("action", "preview") }))
            assertFalse(tool.needsApproval(buildJsonObject { put("action", "list") }))
            assertFalse(tool.needsApproval(buildJsonObject { put("action", "read"); put("archive_id", "seg_1") }))
            assertTrue(tool.needsApproval(buildJsonObject { put("action", "archive") }))
            assertTrue(tool.needsApproval(buildJsonObject { put("action", "restore") }))

            // 1. preview range -> checks media warnings & returns source_digest
            val previewObj = json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("action", "preview")
                    put("start_position", 0)
                    put("end_position", 1)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("preview", previewObj["status"]!!.jsonPrimitive.content)
            val warnings = previewObj["media_warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(warnings.any { it.contains("图片") })
            assertTrue(warnings.any { it.contains("位置卡片") })
            assertTrue(warnings.any { it.contains("身体") })
            val digest = previewObj["source_digest"]!!.jsonPrimitive.content
            assertEquals(64, digest.length)

            // 2. archive
            val archivedObj = json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("action", "archive")
                    put("start_position", 0)
                    put("end_position", 1)
                    put("source_digest", digest)
                    put("title", "三里屯见面照片")
                    put("summary", "她发了三里屯定位和照片，我们聊了当时的感受并同步了身体状态。")
                    put("request_id", "req-e2e-1")
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("archived", archivedObj["status"]!!.jsonPrimitive.content)
            val archiveId = archivedObj["archive_id"]!!.jsonPrimitive.content

            // 3. read source back paginated
            val readObj = json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("action", "read")
                    put("archive_id", archiveId)
                    put("offset", 0)
                    put("limit", 4000)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("ok", readObj["status"]!!.jsonPrimitive.content)
            assertTrue(readObj["content"]!!.jsonPrimitive.content.contains("给你看一张照片"))
            assertTrue(readObj["content"]!!.jsonPrimitive.content.contains("[image]"))

            // 4. list & restore
            val listObj = json.parseToJsonElement(
                (tool.execute(buildJsonObject { put("action", "list") }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals(1, listObj["active_count"]!!.jsonPrimitive.content.toInt())

            val restoreObj = json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("action", "restore")
                    put("archive_id", archiveId)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("restored", restoreObj["status"]!!.jsonPrimitive.content)
            assertNull(segmentArchiveMatchRange(messages, repo.find(archiveId)!!))
        } finally {
            dir.deleteRecursively()
        }
    }
}
