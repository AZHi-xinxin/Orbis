package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisCompanionSpaceTools
import me.rerere.rikkahub.data.ai.tools.executeCompanionSpaceTool
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSpacePatchTest {
    @get:Rule val temp = TemporaryFolder()
    private fun store(fail: Boolean = false) = OrbisCompanionSpacesStore(File(temp.root, "orbis-companion-spaces/1c66025d-e84f-4c0e-9f08-b2ca044be81a"), beforeCommit = { if (fail) error("simulated failure") })
    private fun story(): SpaceStory {
        val first = store().saveHumanStory("番外", "人类原指令：月亮", "letter")
        return store().writeStoryBody(first.id, "前言🌙\r\n月亮很美。\n末尾  ", 1)
    }
    private fun args(id: String, rev: Int, old: String, new: String) = buildJsonObject {
        put("action", "patch"); put("id", id); put("expected_revision", rev); put("old_text", old); put("new_text", new)
    }
    @Test fun realToolOnlyPatchesBodyAndPreservesHumanPremiseAndPinnedPaper() = runBlocking {
        val first = story(); store().setStoryPinned(first.id, true)
        val tool = createOrbisCompanionSpaceTools { store() }.single { it.name == "orbis_secret_base" }
        val input = args(first.id, 2, "月亮", "星星")
        assertTrue(tool.needsApproval(input)); assertNotNull(tool.hostApproval)
        val result = (tool.execute(input).single() as UIMessagePart.Text).text
        assertTrue(Json.parseToJsonElement(result).jsonObject.getValue("ok").jsonPrimitive.boolean)
        assertFalse(result.contains("人类原指令")); assertFalse(result.contains("前言"))
        val changed = store().snapshot().stories.single()
        assertEquals(first.copy(body = first.body.replace("月亮", "星星"), revision = 3, updatedAt = changed.updatedAt, pinned = true), changed)
    }
    @Test fun cannotSearchHumanPremiseOrForgeFields() {
        val first = story(); val before = store().snapshot()
        assertThrows(Exception::class.java) { store().patchStoryBody(first.id, 2, "人类原指令", "覆盖") }
        for (extra in listOf("prompt", "title", "assistant_id", "text", "replace_all")) {
            assertThrows(Exception::class.java) { executeCompanionSpaceTool(store(), "secret_base", JsonObject(args(first.id, 2, "月亮", "太阳") + (extra to JsonPrimitive("forged")))) }
        }
        assertEquals(before, store().snapshot())
    }
    @Test fun staleRevisionNoMatchAndAmbiguityDoNotChangeStory() {
        val first = story(); val before = store().snapshot()
        for ((rev, old) in listOf(1 to "月亮", 2 to "月 亮", 2 to " ")) {
            assertThrows(Exception::class.java) { store().patchStoryBody(first.id, rev, old, "新") }
            assertEquals(before, store().snapshot())
        }
        store().patchStoryBody(first.id, 2, "月亮", "太阳")
        assertThrows(Exception::class.java) { store().patchStoryBody(first.id, 2, "月亮", "太阳") }
        assertEquals(3, store().snapshot().stories.single().revision)
    }
    @Test fun lengthValidationAndCommitFailurePreserveTheWholeStore() {
        val first = story(); store().publishPost("human", "其他空间不动")
        val long = store().writeStoryBody(first.id, "b" + "a".repeat(CompanionSpaceLimits.STORY_CHARS - 1), 2)
        val before = store().snapshot()
        assertThrows(Exception::class.java) { store().patchStoryBody(first.id, long.revision, "b", "bb") }
        assertThrows(Exception::class.java) { store(true).patchStoryBody(first.id, long.revision, "b", "c") }
        assertEquals(before, store().snapshot())
    }
    @Test fun errorMessageAsksForContextWithoutEchoingPrivateBody() = runBlocking {
        val first = story(); val tool = createOrbisCompanionSpaceTools { store() }.first()
        val result = (tool.execute(args(first.id, 2, " ", "新")).single() as UIMessagePart.Text).text
        assertFalse(Json.parseToJsonElement(result).jsonObject.getValue("ok").jsonPrimitive.boolean)
        assertTrue(result.contains("前后文")); assertFalse(result.contains("人类原指令"))
    }
}
