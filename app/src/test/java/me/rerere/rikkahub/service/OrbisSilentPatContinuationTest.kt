package me.rerere.rikkahub.service

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.stripLeakedPatContextLines
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.projectMessagesPreservingMidTurnSilentPats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisSilentPatContinuationTest {

    private fun patNode(
        patId: String,
        actor: String = "ai",
        target: String = "human",
        note: String? = "摸摸头",
    ): MessageNode {
        val pat = OrbisPatMetadata(
            patId = patId,
            actor = actor,
            target = target,
            note = note,
            suffix = "的头",
            createdAtMs = 1_797_300_000_000L,
        )
        return MessageNode.of(
            UIMessage(
                role = if (actor == "human") MessageRole.USER else MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("pat-$patId")),
                orbisPat = pat,
            ),
        )
    }

    @Test
    fun continuationLaneAcceptSilentPatSurvivesMidTurnPublishAndDeduplicates() = runTest {
        val userMsg = UIMessage.user("你好呀")
        val baseline = Conversation.ofId(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messages = listOf(MessageNode.of(userMsg)),
        )
        val persisted = mutableListOf<Conversation>()
        val lane = HumanContinuationLane(
            baseline = baseline,
            scope = backgroundScope,
            persist = { snapshot -> persisted += snapshot; true },
            onFailure = { throw it },
        )

        val pat = patNode("pat-mid-1")
        val replyDraft = UIMessage.assistant("正在回复中…")
        val replyFinal = replyDraft.copy(parts = listOf(UIMessagePart.Text("回复完成！")))

        val job = lane.send(input = null) { snapshot, owner, publish ->
            // Step 1: initial assistant streaming chunk
            var local = projectMessagesPreservingMidTurnSilentPats(
                current = snapshot,
                messages = listOf(userMsg, replyDraft),
                initialMessageIds = setOf(userMsg.id),
            )
            publish(local)

            // Step 2: AI invokes orbis_pat mid-turn via lane.acceptSilentPat
            assertTrue(lane.acceptSilentPat(pat))
            // Duplicate patId is idempotent
            assertTrue(lane.acceptSilentPat(pat))
            assertEquals(1, lane.state.value.messageNodes.count { it.currentMessage.orbisPat?.patId == "pat-mid-1" })

            // Step 3: Next streaming chunk arrives built from stale local `current` (without pat)
            local = projectMessagesPreservingMidTurnSilentPats(
                current = local,
                messages = listOf(userMsg, replyFinal),
                initialMessageIds = setOf(userMsg.id),
            )
            publish(local)
        }
        job.join()
        testScheduler.advanceUntilIdle()

        val finalMessages = lane.state.value.currentMessages
        assertEquals(3, finalMessages.size)
        assertEquals("你好呀", finalMessages[0].toText())
        assertEquals("回复完成！", finalMessages[1].toText())
        assertEquals("pat-mid-1", finalMessages[2].orbisPat?.patId)
        assertTrue(persisted.last().currentMessages.any { it.orbisPat?.patId == "pat-mid-1" })
    }

    @Test
    fun midTurnSilentPatNeverCollidesWithSecondAssistantTurnOrProtectedSuffix() {
        val u0 = UIMessage.user("第一轮")
        val a0 = UIMessage.assistant("旧回复")
        val histPat = patNode("pat-hist", actor = "human", target = "ai", note = "早安")
        val u1 = UIMessage.user("第二轮")
        val a1 = UIMessage.assistant("工具调用轮")
        val midPat = patNode("pat-mid-2")
        val a2 = UIMessage.assistant("工具返回后的第二条助手消息")
        val tailUser = UIMessage.user("受保护后缀")

        // Case 1: multi-message generation at tail (suffixCount = 0)
        val tailConv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messages = listOf(
                MessageNode.of(u0),
                MessageNode.of(a0),
                histPat,
                MessageNode.of(u1),
                MessageNode.of(a1),
                midPat,
            ),
        )
        val initialIds = setOf(u0.id, a0.id, histPat.currentMessage.id, u1.id)
        val projected = projectMessagesPreservingMidTurnSilentPats(
            current = tailConv,
            messages = listOf(u0, a0, histPat.currentMessage, u1, a1, a2),
            initialMessageIds = initialIds,
            suffixCount = 0,
        )
        assertEquals(7, projected.messageNodes.size)
        assertEquals("pat-hist", projected.messageNodes[2].currentMessage.orbisPat?.patId)
        assertEquals(1, projected.messageNodes[5].messages.size)
        assertEquals(a2.id, projected.messageNodes[5].currentMessage.id)
        assertEquals("pat-mid-2", projected.messageNodes[6].currentMessage.orbisPat?.patId)

        // Case 2: earlier-message regeneration with suffixCount = 1 keeps protected suffix at tail
        val regenConv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messages = listOf(
                MessageNode.of(u0),
                MessageNode.of(a0),
                MessageNode.of(tailUser),
                midPat,
            ),
        )
        val a0New = UIMessage.assistant("重新生成的回复")
        val regenProjected = projectMessagesPreservingMidTurnSilentPats(
            current = regenConv,
            messages = listOf(u0, a0New),
            initialMessageIds = setOf(u0.id, a0.id, tailUser.id),
            suffixCount = 1,
        )
        assertEquals(4, regenProjected.messageNodes.size)
        assertEquals(a0New.id, regenProjected.messageNodes[1].currentMessage.id)
        assertEquals("pat-mid-2", regenProjected.messageNodes[2].currentMessage.orbisPat?.patId)
        assertEquals(tailUser.id, regenProjected.messageNodes[3].currentMessage.id)
    }

    @Test
    fun aiPatProjectsOffAssistantRoleAndStripsLeakedStandalonePatLinesOnly() {
        val aiPat = OrbisPatMetadata(
            patId = "p-ai-1",
            actor = "ai",
            target = "human",
            note = "别熬夜",
            suffix = "的头",
            createdAtMs = 1_797_300_000_000L,
        )
        val humanPat = OrbisPatMetadata(
            patId = "p-hu-1",
            actor = "human",
            target = "ai",
            note = "贴贴",
            createdAtMs = 1_797_300_060_000L,
        )
        val pollutedAssistant = UIMessage.assistant(
            "正文第一段。\n[拍一拍 · 16:55] 你拍了拍昕昕的小屁股\n[宿主拍一拍记录 · 16:56] 你拍了拍昕昕（仅宿主记录，非回复正文）\n正文第二段。"
        )
        val discussingPatAssistant = UIMessage.assistant(
            "我刚才看了上下文，会把 [拍一拍 · 16:xx] 拼在尾巴上。"
        )
        val storedAiPat = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("old")),
            orbisPat = aiPat,
        )
        val storedHumanPat = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("old")),
            orbisPat = humanPat,
        )

        val projected = markOrbisEvents(
            messages = listOf(pollutedAssistant, storedAiPat, discussingPatAssistant, storedHumanPat),
            humanNickname = "昕昕",
        )

        // 1. Polluted assistant has standalone leaked pat lines stripped on outgoing copy
        assertEquals("正文第一段。\n正文第二段。", projected[0].toText())
        assertEquals(MessageRole.ASSISTANT, projected[0].role)

        // 2. AI pat is NEVER sent as ASSISTANT; projected as synthetic USER host record
        assertEquals(MessageRole.USER, projected[1].role)
        assertTrue(projected[1].isSynthetic)
        assertTrue(projected[1].toText().contains("宿主拍一拍记录"))
        assertTrue(projected[1].toText().contains("你拍了拍昕昕的头「别熬夜」"))

        // 3. Inline discussion of pat format stays 100% intact
        assertEquals(discussingPatAssistant.toText(), projected[2].toText())

        // 4. Human pat remains non-synthetic USER with human_authored
        assertEquals(MessageRole.USER, projected[3].role)
        assertFalse(projected[3].isSynthetic)
        assertTrue(projected[3].toText().contains("human_authored: true"))

        // 5. Pure-leak assistant text is not emptied out completely
        val onlyLeak = "[拍一拍 · 16:55] 你拍了拍昕昕"
        assertEquals("", stripLeakedPatContextLines(onlyLeak))
        val onlyLeakProjected = markOrbisEvents(listOf(UIMessage.assistant(onlyLeak)))
        assertEquals(onlyLeak, onlyLeakProjected.single().toText())
    }
}
