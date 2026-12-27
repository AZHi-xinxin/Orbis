package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisCompanionSpaceTools
import me.rerere.rikkahub.data.ai.tools.executeCompanionSpaceTool
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSpaceAppendAndLengthTest {
    @get:Rule val temp = TemporaryFolder()
    private fun store(fail: Boolean = false) = OrbisCompanionSpacesStore(
        File(temp.root, "orbis-companion-spaces/1c66025d-e84f-4c0e-9f08-b2ca044be81a"),
        beforeCommit = { if (fail) error("simulated failure") },
    )

    @Test fun listAndReadReturnMatchingTotalLengthAndAllowDirectTailOffsetJump() {
        val address = HostUserAddress("昕昕")
        val created = store().saveHumanStory("双人合写番外", "原指令：一人一段接龙", "letter")
        val initialBody = "第一段🌙" + "灯火阑珊处。".repeat(3000) + "【最新尾句：晚风吹过走廊】"
        store().writeStoryBody(created.id, initialBody, created.revision)

        val listJson = Json.parseToJsonElement(
            (executeCompanionSpaceTool(store(), "secret_base", buildJsonObject {
                put("action", "list")
            }, address).single() as UIMessagePart.Text).text,
        ).jsonObject
        val item = listJson.getValue("items").jsonArray.single().jsonObject
        val listedTotal = item.getValue("total_length").jsonPrimitive.int
        val listedBody = item.getValue("body_length").jsonPrimitive.int
        assertEquals(initialBody.length, listedBody)
        assertTrue(listedTotal > listedBody)

        // Jump straight to the tail using total_length from list without guessing
        val tailOffset = (listedTotal - 40).coerceAtLeast(0)
        val tailRead = Json.parseToJsonElement(
            (executeCompanionSpaceTool(store(), "secret_base", buildJsonObject {
                put("action", "read")
                put("id", created.id)
                put("offset", tailOffset)
            }, address).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals(listedTotal, tailRead.getValue("total_length").jsonPrimitive.int)
        assertEquals(listedBody, tailRead.getValue("body_length").jsonPrimitive.int)
        assertEquals(JsonNull, tailRead["next_offset"])
        assertTrue(tailRead.getValue("content").jsonPrimitive.content.contains("晚风吹过走廊"))

        // Jumping right onto a low surrogate adjusts cleanly to the surrogate start without corruption
        val fullRead = Json.parseToJsonElement(
            (executeCompanionSpaceTool(store(), "secret_base", buildJsonObject {
                put("action", "read")
                put("id", created.id)
                put("offset", 0)
            }, address).single() as UIMessagePart.Text).text,
        ).jsonObject
        val moonIdx = fullRead.getValue("content").jsonPrimitive.content.indexOf("🌙")
        assertTrue(moonIdx > 0)
        val lowSurrogateRead = Json.parseToJsonElement(
            (executeCompanionSpaceTool(store(), "secret_base", buildJsonObject {
                put("action", "read")
                put("id", created.id)
                put("offset", moonIdx + 1)
            }, address).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertTrue(lowSurrogateRead.getValue("content").jsonPrimitive.content.startsWith("🌙"))
    }

    @Test fun appendActionRequiresApprovalAppendsVerbatimAndChecksRevisionAndLimits() = runBlocking {
        val created = store().saveHumanStory("番外", "人类原指令：不许改动", "journal")
        store().setStoryPinned(created.id, true)
        val written = store().writeStoryBody(created.id, "第一段正文。", created.revision)

        val tool = createOrbisCompanionSpaceTools { store() }.single { it.name == "orbis_secret_base" }
        val input = buildJsonObject {
            put("action", "append")
            put("id", created.id)
            put("expected_revision", written.revision)
            put("text", "\n\n第二段续写✨")
        }
        assertTrue(tool.needsApproval(input))
        assertNotNull(tool.hostApproval)

        val response = Json.parseToJsonElement((tool.execute(input).single() as UIMessagePart.Text).text).jsonObject
        assertTrue(response.getValue("ok").jsonPrimitive.boolean)
        assertEquals("\n\n第二段续写✨".length, response.getValue("appended_length").jsonPrimitive.int)
        assertEquals("第一段正文。\n\n第二段续写✨".length, response.getValue("body_length").jsonPrimitive.int)
        assertFalse(response.toString().contains("人类原指令"))
        assertFalse(response.toString().contains("第二段续写"))

        val after = store().snapshot().stories.single()
        assertEquals("人类原指令：不许改动", after.prompt)
        assertEquals("第一段正文。\n\n第二段续写✨", after.body)
        assertEquals(written.revision + 1, after.revision)
        assertTrue(after.pinned)
        assertEquals("journal", after.paper)

        // Stale revision rejected without mutation
        val staleResp = Json.parseToJsonElement((tool.execute(input).single() as UIMessagePart.Text).text).jsonObject
        assertFalse(staleResp.getValue("ok").jsonPrimitive.boolean)
        assertEquals(after, store().snapshot().stories.single())

        // Empty append rejected without bumping revision
        val emptyResp = Json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "append")
                put("id", created.id)
                put("expected_revision", after.revision)
                put("text", "")
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertFalse(emptyResp.getValue("ok").jsonPrimitive.boolean)
        assertEquals(after.revision, store().snapshot().stories.single().revision)

        // Forged fields rejected
        for (extra in listOf("prompt", "title", "old_text", "new_text", "pinned")) {
            assertThrows(IllegalArgumentException::class.java) {
                executeCompanionSpaceTool(
                    store(),
                    "secret_base",
                    JsonObject(
                        buildJsonObject {
                            put("action", "append")
                            put("id", created.id)
                            put("expected_revision", after.revision)
                            put("text", "续")
                        } + (extra to JsonPrimitive("forged")),
                    ),
                )
            }
        }

        // Exceeding STORY_CHARS or commit failure leaves store untouched
        val nearMax = store().writeStoryBody(created.id, "a".repeat(CompanionSpaceLimits.STORY_CHARS - 2), after.revision)
        val snapBeforeLimit = store().snapshot()
        assertThrows(IllegalArgumentException::class.java) {
            store().appendStoryBody(created.id, nearMax.revision, "123")
        }
        assertThrows(IllegalStateException::class.java) {
            store(fail = true).appendStoryBody(created.id, nearMax.revision, "12")
        }
        assertEquals(snapBeforeLimit, store().snapshot())
    }
}
