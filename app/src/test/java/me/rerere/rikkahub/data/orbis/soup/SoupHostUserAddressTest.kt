package me.rerere.rikkahub.data.orbis.soup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class SoupHostUserAddressTest {
    private val address = HostUserAddress("昕昕人类")
    private suspend fun invoke(tool: Tool, args: JsonObject) =
        Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject

    @Test fun publicProjectionOnlyChangesFixedNotesAndKeepsRolesAndOriginalProse() {
        val session = SoupSession("session", "soup_sample_001", SoupMode.NORMAL, 1,
            questions = listOf(SoupQuestion(SoupPlayer.HUMAN, "人类是原问题的一部分吗？", "是", 2)),
            submissions = listOf(SoupScore(SoupPlayer.TEAMMATE, "伙伴写的人类原话", 50, 50, 50, "主持评语中有‘人类’", 3)),
            attempts = listOf(SoupAttempt("attempt", SoupAction.ASK, SoupPlayer.HUMAN, "待核对的人类原问题",
                "model", "人类命名的模型", "https://example.invalid", 4, SoupAttemptState.UNKNOWN)),
            proposals = listOf(SoupProposal("proposal", SoupAction.SUBMIT, "建议正文保留人类", 5)))
        val originalJson = soupJson.encodeToString(session)
        val canonical = soupPublicSession(session)
        val projected = soupPublicSession(session, address)
        val expected = JsonObject(canonical.mapValues { (key, value) ->
            if (key in setOf("pending", "pending_proposal")) JsonObject(value.jsonObject.mapValues { (field, content) ->
                if (field == "note") JsonPrimitive(address.template(content.jsonPrimitive.content)) else content
            }) else value
        })
        assertEquals(expected, projected)
        assertEquals("HUMAN", projected.getValue("current_player").jsonPrimitive.content)
        assertEquals("HUMAN", projected.getValue("questions").jsonArray.single().jsonObject.getValue("player").jsonPrimitive.content)
        assertEquals("awaiting_human_confirmation", projected.getValue("pending_proposal").jsonObject.getValue("state").jsonPrimitive.content)
        assertTrue(projected.getValue("pending_proposal").jsonObject.getValue("note").jsonPrimitive.content.contains("请等昕昕人类在本机"))
        assertFalse(projected.getValue("submissions").jsonArray.single().jsonObject.containsKey("comment"))
        val revealed = soupPublicSession(session.copy(revealed = true), address)
        assertEquals(session.submissions.single().comment, revealed.getValue("submissions").jsonArray.single().jsonObject.getValue("comment").jsonPrimitive.content)
        assertEquals(originalJson, soupJson.encodeToString(session))
        assertEquals(canonical, soupPublicSession(session, HostUserAddress()))
    }

    @Test fun wrongTurnAndOneStepReceiptsUseAddressWithoutChangingProposalsOrPermissions() = runBlocking {
        val storage = SoupMemoryStorage()
        val repository = SoupRepository(storage, { 1000L })
        val session = repository.start("soup_sample_001", SoupMode.NORMAL)
        var calls = 0
        val tools = createSoupTools(address) { action, args ->
            calls++
            repository.propose(requireNotNull(args.sessionId),
                if (action == "ask") SoupAction.ASK else SoupAction.SUBMIT, requireNotNull(args.text))
            buildJsonObject { put("game", soupPublicSession(repository.snapshot().active!!, address)) }
        }
        val defaults = createSoupTools { _, _ -> error("not called") }
        assertEquals(defaults.map { it.description }, tools.map { it.description })
        assertEquals(defaults.map { it.hostApproval }, tools.map { it.hostApproval })
        assertTrue(tools[1].needsApproval(JsonObject(emptyMap())))
        val rejected = invoke(tools[1], buildJsonObject { put("session_id", session.id); put("text", "人类原词成立吗？") })
        assertFalse(rejected.getValue("ok").jsonPrimitive.boolean)
        assertEquals("当前是昕昕人类提问回合，完成后由伙伴继续。", rejected.getValue("note").jsonPrimitive.content)
        val accepted = invoke(tools[3], buildJsonObject { put("session_id", session.id); put("text", "完整推理包含人类原词") })
        assertTrue(accepted.getValue("ok").jsonPrimitive.boolean)
        assertEquals("完整推理包含人类原词", repository.snapshot().active!!.proposal!!.text)
        val blocked = invoke(tools[2], buildJsonObject { put("session_id", session.id) })
        assertEquals("one_step_per_turn", blocked.getValue("error").jsonPrimitive.content)
        assertEquals("本轮已推进一步，下一次昕昕人类参与后可继续。", blocked.getValue("note").jsonPrimitive.content)
        assertEquals(2, calls)
        assertEquals(SoupPlayer.HUMAN, repository.snapshot().active!!.currentPlayer)
        assertTrue(repository.snapshot().active!!.attempts.isEmpty())
        assertEquals(6, repository.snapshot().active!!.remaining(SoupPlayer.HUMAN))
    }
}
