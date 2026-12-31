package me.rerere.rikkahub.ui.components.message

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisOfferActionTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.pat.OrbisPatStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisPerfAndEncounterActionTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun offerActionMiniGameEncounterAliasConvertsToEncounterPortalCard() = runTest {
        val assistant = Assistant(id = Uuid.random(), name = "测试搭档")
        val settings = Settings(
            init = false,
            assistantId = assistant.id,
            assistants = listOf(assistant),
        )
        val tool = createOrbisOfferActionTool(
            assistantId = assistant.id.toString(),
            conversationId = Uuid.random().toString(),
            readSettings = { settings },
            readMiniGameLibrary = { OrbisMiniGameState() },
        )
        for (alias in listOf("encounter", "相遇", "tool_encounter", "ENCOUNTER")) {
            val out = tool.execute(buildJsonObject {
                put("kind", "mini_game")
                put("game_id", alias)
                put("title", "进《相遇》原房")
                put("hint", "点一下直接进原房")
            }).single() as UIMessagePart.Text
            val obj = json.parseToJsonElement(out.text).jsonObject
            assertTrue("Alias $alias should succeed: ${out.text}", obj["ok"]!!.jsonPrimitive.boolean)
            assertEquals(OrbisActionCardKind.PORTAL.wireName, obj["kind"]!!.jsonPrimitive.content)
            assertEquals("tool_encounter", obj["destination_id"]!!.jsonPrimitive.content)
            assertEquals("进《相遇》原房", obj["title"]!!.jsonPrimitive.content)

            // Ensure extractOrbisActionCards parses the redirected receipt into a clickable PORTAL card.
            val cards = extractOrbisActionCards(
                listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_$alias",
                        toolName = ORBIS_OFFER_ACTION_TOOL_NAME,
                        input = "{}",
                        output = listOf(out),
                    )
                )
            )
            assertEquals(1, cards.size)
            assertEquals(OrbisActionCardKind.PORTAL, cards.single().kind)
            assertEquals("tool_encounter", cards.single().destinationId)
        }
    }

    @Test
    fun patStoreInMemoryCacheAvoidsRepeatedDiskReadsAndUpdatesOnWrite() {
        var reads = 0
        var backing: String? = null
        val store = OrbisPatStore(
            read = { reads++; backing },
            write = { backing = it },
            cacheInMemory = true,
        )
        store.snapshot()
        store.config("a1")
        store.config("a1")
        assertEquals(1, reads)

        store.setAiSuffix("a1", "的头")
        assertEquals("的头", store.config("a1").aiSuffix)
        assertEquals(1, reads)
    }

    @Test
    fun encounterBackgroundRafThrottleScriptContainsSafeDelayAndImmediateResume() {
        val idleJs = me.rerere.rikkahub.ui.pages.orbis.EncounterBackgroundRafThrottle.buildSetDelayJs(
            me.rerere.rikkahub.ui.pages.orbis.EncounterBackgroundRafThrottle.BACKGROUND_IDLE_DELAY_MS
        )
        assertTrue(idleJs.contains("setDelay(500)"))
        assertTrue(idleJs.contains("__orbisBgRafControl"))

        val resumeJs = me.rerere.rikkahub.ui.pages.orbis.EncounterBackgroundRafThrottle.buildSetDelayJs(0)
        assertTrue(resumeJs.contains("setDelay(0)"))
        assertTrue(resumeJs.contains("clearTimeout"))
    }
}
