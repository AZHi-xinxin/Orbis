package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.filterVerifiedFtsHits
import me.rerere.rikkahub.data.db.fts.toJavaInstant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class ConversationSearchTimeTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test fun `parse time bounds accepts ISO with offset, Z, local date, and Unix seconds`() {
        val rangeIso = parseConversationSearchTimeRange(
            buildJsonObject {
                put("time_from", "2026-12-20T08:00:00+08:00")
                put("time_to", "2026-12-20T23:59:59+08:00")
            },
            zoneId = shanghai,
        )
        assertEquals(Instant.parse("2026-12-20T00:00:00Z"), rangeIso.timeFrom)
        assertEquals(Instant.parse("2026-12-20T15:59:59.999999999Z"), rangeIso.timeTo)

        val rangeUnix = parseConversationSearchTimeRange(
            buildJsonObject {
                put("time_from", 1766160000L)
                put("time_to", "1766246399")
            },
            zoneId = shanghai,
        )
        assertEquals(Instant.ofEpochSecond(1766160000L), rangeUnix.timeFrom)
        assertEquals(Instant.ofEpochSecond(1766246399L, 999_999_999L), rangeUnix.timeTo)

        val rangeDateOnly = parseConversationSearchTimeRange(
            buildJsonObject {
                put("time_from", "2026-12-20")
                put("time_to", "2026-12-20")
            },
            zoneId = shanghai,
        )
        assertEquals(Instant.parse("2026-12-19T16:00:00Z"), rangeDateOnly.timeFrom)
        assertEquals(Instant.parse("2026-12-20T15:59:59.999999999Z"), rangeDateOnly.timeTo)

        val rangeMinute = parseConversationSearchTimeRange(
            buildJsonObject {
                put("time_from", "2026-12-20T14:30+08:00")
                put("time_to", "2026-12-20T14:30+08:00")
            },
            zoneId = shanghai,
        )
        assertEquals(Instant.parse("2026-12-20T06:30:00Z"), rangeMinute.timeFrom)
        assertEquals(Instant.parse("2026-12-20T06:30:59.999999999Z"), rangeMinute.timeTo)

        val omitted = parseConversationSearchTimeRange(buildJsonObject {}, zoneId = shanghai)
        assertNull(omitted.timeFrom)
        assertNull(omitted.timeTo)
    }

    @Test fun `parse time bounds rejects reversed range, milliseconds, booleans, and garbage`() {
        fun assertInvalid(block: () -> Unit) {
            try {
                block()
                fail("expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertInvalid {
            parseConversationSearchTimeRange(
                buildJsonObject {
                    put("time_from", "2026-12-21T00:00:00+08:00")
                    put("time_to", "2026-12-20T23:59:59+08:00")
                },
                zoneId = shanghai,
            )
        }
        assertInvalid {
            parseConversationSearchTimeBound(JsonPrimitive(1766160000000L), "time_from", isEndBound = false, zoneId = shanghai)
        }
        assertInvalid {
            parseConversationSearchTimeBound(JsonPrimitive(true), "time_from", isEndBound = false, zoneId = shanghai)
        }
        assertInvalid {
            parseConversationSearchTimeBound(JsonPrimitive("yesterday"), "time_to", isEndBound = true, zoneId = shanghai)
        }
    }

    @Test fun `verified FTS filter uses per-message createdAt rather than conversation updateAt`() = runTest {
        val convUpdateAt = Instant.parse("2026-12-26T10:00:00Z")
        val msgDay1 = UIMessage.user("第一天的蛋糕计划").copy(createdAt = LocalDateTime(2026, 12, 10, 20, 15, 30, 500_000_000))
        val msgDay2 = UIMessage.assistant("第二天的蛋糕成品").copy(createdAt = LocalDateTime(2026, 12, 20, 21, 5, 10, 0))
        val msgDay3 = UIMessage.user("第三天的蛋糕回忆").copy(createdAt = LocalDateTime(2026, 12, 25, 9, 0, 0, 0))
        val node1Encoded = JsonInstant.encodeToString(listOf(msgDay1))
        val node2Encoded = JsonInstant.encodeToString(listOf(msgDay2, msgDay3))

        val candidates = listOf(
            MessageSearchResult("n1", msgDay1.id.toString(), "c1", "长对话", convUpdateAt, "[蛋糕]计划") to "第一天的蛋糕计划",
            MessageSearchResult("n2", msgDay2.id.toString(), "c1", "长对话", convUpdateAt, "[蛋糕]成品") to "第二天的蛋糕成品",
            MessageSearchResult("n2", msgDay3.id.toString(), "c1", "长对话", convUpdateAt, "[蛋糕]回忆") to "第三天的蛋糕回忆",
        )
        var nodeLoads = 0
        val nodes = mapOf(("c1" to "n1") to node1Encoded, ("c1" to "n2") to node2Encoded)

        val range = parseConversationSearchTimeRange(
            buildJsonObject {
                put("time_from", "2026-12-20T00:00:00+08:00")
                put("time_to", "2026-12-20T23:59:59+08:00")
            },
            zoneId = shanghai,
        )
        val filtered = filterVerifiedFtsHits(
            candidates = candidates,
            loadNodeMessages = { convId, nodeId -> nodeLoads++; nodes[convId to nodeId] },
            timeFrom = range.timeFrom,
            timeTo = range.timeTo,
            maxResults = 15,
            zoneId = shanghai,
        )
        assertEquals(2, nodeLoads) // n2 decoded once for both msgDay2 and msgDay3
        assertEquals(listOf(msgDay2.id.toString()), filtered.map { it.messageId })
        assertEquals(msgDay2.createdAt.toJavaInstant(shanghai), filtered.single().messageCreatedAt)
    }

    @Test fun `conversation_search tool forwards parsed time range and emits per-message timestamp`() = runTest {
        val assistantId = Uuid.random()
        val msgTime = Instant.parse("2026-12-20T13:05:10Z") // 2026-12-20T21:05:10+08:00
        var capturedFrom: Instant? = null
        var capturedTo: Instant? = null
        val tool = createConversationToolsInternal(
            assistantId = assistantId,
            allAssistants = false,
            zoneId = shanghai,
            getRecentConversations = { _, _, _ -> emptyList() },
            searchMessages = { _, _, _, _, from, to, _ ->
                capturedFrom = from
                capturedTo = to
                listOf(
                    MessageSearchResult(
                        nodeId = "n2",
                        messageId = "m-2",
                        conversationId = "c-1",
                        title = "周末计划",
                        updateAt = Instant.parse("2026-12-26T00:00:00Z"),
                        snippet = "买了[蛋糕]",
                        messageCreatedAt = msgTime,
                    )
                )
            },
            readConversation = { null },
        ).single { it.name == "conversation_search" }

        val output = tool.execute(
            buildJsonObject {
                put("query", "蛋糕")
                put("time_from", "2026-12-20T00:00:00+08:00")
                put("time_to", 1797782399L) // 2026-12-20T23:59:59+08:00
            }
        )
        assertEquals(Instant.parse("2026-12-19T16:00:00Z"), capturedFrom)
        assertEquals(Instant.ofEpochSecond(1797782399L, 999_999_999L), capturedTo)

        val arr = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonArray
        assertEquals(1, arr.size)
        val item = arr.single().jsonObject
        assertEquals("c-1", item["conversation_id"]!!.jsonPrimitive.content)
        assertEquals("m-2", item["message_id"]!!.jsonPrimitive.content)
        assertEquals("周末计划", item["title"]!!.jsonPrimitive.content)
        assertEquals("买了[蛋糕]", item["snippet"]!!.jsonPrimitive.content)
        assertTrue(item["date"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals("2026-12-20T21:05:10+08:00", item["message_time"]!!.jsonPrimitive.content)
        assertEquals(msgTime.epochSecond, item["message_timestamp"]!!.jsonPrimitive.long)

        // Omitting time_from / time_to preserves legacy null bounds
        tool.execute(buildJsonObject { put("query", "蛋糕") })
        assertNull(capturedFrom)
        assertNull(capturedTo)

        // Schema exposes optional time_from and time_to without breaking required=["query"]
        val schema = tool.parameters()!!
        val schemaJson = Json.encodeToString(me.rerere.ai.core.InputSchema.serializer(), schema)
        assertTrue(schemaJson.contains("time_from"))
        assertTrue(schemaJson.contains("time_to"))
        assertFalse(schemaJson.contains("\"required\":[\"query\",\"time_from\""))
    }
}
