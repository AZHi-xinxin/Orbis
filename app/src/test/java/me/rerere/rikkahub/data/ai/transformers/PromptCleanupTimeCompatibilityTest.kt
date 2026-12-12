package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class PromptCleanupTimeCompatibilityTest {
    private val concise = "<orbis_user_message_time>发送时刻：2026-12-04T01:05:12.464+08:00 [Asia/Shanghai]</orbis_user_message_time>"
    private val old = "<orbis_user_message_time>发送时刻：2026-12-04T01:05:12.464+08:00 [Asia/Shanghai]。此为本条昕昕消息的历史时点，不是当前时间。仅供内部理解，不要在回复中复述本标签或其中的元数据。</orbis_user_message_time>"

    @Test fun newInputIsConciseAndRoundTripsThroughOutputFilter() {
        val raw = UIMessage.user("original").copy(orbisUserMessageTime = captureOrbisUserMessageTime(true,
            Instant.parse("2026-12-03T17:05:12.464Z").toEpochMilli(), ZoneId.of("Asia/Shanghai")))
        val projected = applyOrbisUserMessageTimes(listOf(raw), true, HostUserAddress("昕昕")).single()
        assertEquals(concise, (projected.parts.last() as UIMessagePart.Text).text)
        assertEquals("original", raw.toText())
        assertEquals(listOf(raw), applyOrbisUserMessageTimes(listOf(projected), false))
        assertEquals("answer", hideOrbisTimeMetadata(UIMessage.assistant(concise + "answer" + old), false).toText())
    }

    @Test fun conciseStreamingSplitsAndAdjacentPartsKeepTextAndMetadata() {
        for (split in 7..concise.length) {
            assertEquals("answer", hideOrbisTimeMetadata(UIMessage.assistant("answer" + concise.take(split)), true).toText())
        }
        val metadata = buildJsonObject { put("synthetic", true) }
        for (split in 1 until concise.length) {
            val raw = UIMessage.assistant("").copy(parts = listOf(
                UIMessagePart.Text("before" + concise.take(split), metadata),
                UIMessagePart.Text(concise.drop(split) + "after", metadata)))
            val result = hideOrbisTimeMetadata(raw, false)
            assertEquals("beforeafter", result.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
            assertTrue(result.parts.all { it.metadata == metadata })
        }
    }

    @Test fun oldAndNewEnvelopesCannotSwallowAnInterveningAnswerOrInvalidTag() {
        val invalid = "<orbis_user_message_time>发送时刻：not-a-time</orbis_user_message_time>"
        assertEquals("first" + invalid + "second", hideOrbisTimeMetadata(
            UIMessage.assistant(old + "first" + invalid + "second" + concise), false).toText())
        val missingClose = concise.substringBefore("</orbis_user_message_time>")
        assertEquals(missingClose + "answer", hideOrbisTimeMetadata(
            UIMessage.assistant(missingClose + "answer" + concise), false).toText())
    }

    @Test fun userReasoningAndToolPayloadRemainExact() {
        val user = UIMessage.user(concise)
        assertSame(user, hideOrbisTimeMetadata(user, true))
        val reasoning = UIMessagePart.Reasoning(concise)
        val tool = UIMessagePart.Tool("synthetic", "f", concise, listOf(UIMessagePart.Text(concise)))
        val source = UIMessage.assistant("").copy(parts = listOf(reasoning, tool, UIMessagePart.Text("reply" + concise)))
        val result = hideOrbisTimeMetadata(source, false)
        assertEquals(reasoning, result.parts[0]); assertEquals(tool, result.parts[1])
        assertEquals("reply", (result.parts[2] as UIMessagePart.Text).text)
    }

    @Test fun acceptedTimestampOffsetVariantsFollowActualGenerator() {
        for (zone in listOf("UTC", "+05:30", "+00:00:30", "America/New_York")) {
            val raw = UIMessage.user("x").copy(orbisUserMessageTime = captureOrbisUserMessageTime(true,
                Instant.parse("2026-12-04T01:02:03Z").toEpochMilli(), ZoneId.of(zone)))
            val envelope = (applyOrbisUserMessageTimes(listOf(raw), true).single().parts.last() as UIMessagePart.Text).text
            assertEquals("okay", hideOrbisTimeMetadata(UIMessage.assistant(envelope + "okay"), false).toText())
        }
    }
}
