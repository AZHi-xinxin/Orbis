package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.rikkahub.data.orbis.st.stRuntimeReadiness
import me.rerere.rikkahub.data.orbis.toy.lab.toyLabHostFailureText
import me.rerere.rikkahub.data.orbis.market.requireTopicHumanTurn
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.OrbisInstalledGame
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.OrbisMiniGameTemplates
import me.rerere.rikkahub.data.orbis.integration.ConnectionDraft
import me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules
import org.junit.Assert.*
import org.junit.Test

class ConnectionGameAddressReceiptTest {
    private fun payload(parts: List<UIMessagePart>) = Json.parseToJsonElement(parts.filterIsInstance<UIMessagePart.Text>().single().text).jsonObject

    @Test fun connectionCompletionHintChangesButUserProvidedProposalNameAndSettingsDoNot() = runBlocking {
        val owner = Assistant()
        val draft = ConnectionDraft("mcp_http", "人类自己命名的用户连接", "https://example.invalid/mcp")
        val settings = ConnectionProposalRules.propose(Settings(init = false, assistants = listOf(owner)), owner.id.toString(), draft)
        val tool = createConnectionProposalTool(owner.id.toString(), { settings }, { error("read-only status must not update") }, address = HostUserAddress("昕昕"))
        val result = payload(tool.execute(buildJsonObject { put("action", "status") }))
        assertTrue(result.getValue("ok").jsonPrimitive.boolean)
        assertTrue(result.getValue("completion_help").jsonPrimitive.content.contains("昕昕可点"))
        assertEquals(draft.name, result.getValue("proposals").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
        assertFalse(result.getValue("ui_requested").jsonPrimitive.boolean)
    }

    @Test fun gameLibraryHintChangesWhileAuthoredSourceAndExportableTemplateRemainLiteral() = runBlocking {
        val game = OrbisInstalledGame("g", "人类标题", "用户作品", "<p>人类与用户原文</p>", "a".repeat(64), 1, 1, "owner", "人类作者")
        val tools = createOrbisGameLibraryTools(HostUserAddress("昕昕"), { OrbisMiniGameState(games = listOf(game)) }, { error("read-only library must not install") })
        val args = buildJsonObject { put("game_id", "g"); put("include_html", true); put("include_template", true) }
        val result = payload(tools.single { it.name == "orbis_games_library" }.execute(args))
        assertTrue(result.getValue("progress_bridge").jsonPrimitive.content.contains("昕昕入口"))
        val returned = result.getValue("games").jsonArray.single().jsonObject
        assertEquals(game.title, returned.getValue("title").jsonPrimitive.content)
        assertEquals(game.html, returned.getValue("html").jsonPrimitive.content)
        assertEquals(game.authorName, returned.getValue("author_name").jsonPrimitive.content)
        assertEquals(OrbisMiniGameTemplates.html, result.getValue("starter_template").jsonObject.getValue("html").jsonPrimitive.content)
    }
    @Test fun readinessAndControllerFixedHintsLeaveDataAndLiteralAddressUnchanged() {
        val address = HostUserAddress("人类用户")
        val result = stRuntimeReadiness(true, false, true, false, false, "人类原始phase", address)
        val hint = result.getValue("next_steps").jsonPrimitive.content
        assertTrue(hint.startsWith("只有人类用户选择"))
        assertTrue(hint.contains("请人类用户在"))
        assertFalse(hint.contains("人类用户用户"))
        assertEquals("人类原始phase", result.getValue("phase").jsonPrimitive.content)
        assertFalse(result.getValue("execution_performed").jsonPrimitive.boolean)
        assertEquals("人类用户尚未将此设备交给当前AI。", toyLabHostFailureText("人类尚未将此设备交给当前AI。", address))
        assertEquals("人类设备自写错误", toyLabHostFailureText("人类设备自写错误", address))
    }

    @Test fun topicGamesStillRequireRealHumanTurnAndReturnOriginalMessage() {
        val address = HostUserAddress("昕昕")
        val original = UIMessage.user("人类和用户原话")
        assertSame(original, requireTopicHumanTurn(listOf(original), address))
        val event = original.copy(orbisEvent = OrbisEventMetadata("record", "reminder", "event", 1))
        val rejected = runCatching { requireTopicHumanTurn(listOf(event), address) }.exceptionOrNull()
        assertTrue(rejected is IllegalStateException)
        assertTrue(rejected!!.message!!.contains("自动提醒不能当作昕昕游戏回答"))
        assertEquals("当前没有昕昕游戏轮次", runCatching { requireTopicHumanTurn(emptyList(), address) }.exceptionOrNull()!!.message)
        assertEquals("当前没有人类游戏轮次", runCatching { requireTopicHumanTurn(emptyList()) }.exceptionOrNull()!!.message)
    }

}
