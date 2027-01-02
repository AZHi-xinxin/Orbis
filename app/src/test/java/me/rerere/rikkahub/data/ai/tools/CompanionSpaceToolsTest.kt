package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.spaces.OrbisCompanionSpacesStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSpaceToolsTest {
    @Test fun hostEnvelopeUsesAddressWhileStoryAndOriginalPromptRemainLiteral() {
        val item = store().saveHumanStory("人类的标题", "原话仍叫人类", "letter")
        store().writeStoryBody(item.id, "正文里的三位人类", item.revision)
        val output = executeCompanionSpaceTool(store(), "secret_base", buildJsonObject {
            put("action", "read"); put("id", item.id)
        }, me.rerere.ai.ui.HostUserAddress("昕昕"))
        val text = (output.single() as UIMessagePart.Text).text
        assertTrue(text.contains("原番外指令（昕昕填写，只读）"))
        assertTrue(text.contains("原话仍叫人类"))
        assertTrue(text.contains("正文里的三位人类"))
        assertEquals("原话仍叫人类", store().snapshot().stories.single().prompt)
    }
    @Test fun listAcceptsOnlyKnownEmptyReadPlaceholders() {
        val raw = """{"action":"list","id":"","image_id":"","reply_to":"","text":"","offset":0,"expected_revision":0,"position":0,"liked":false,"image_ids":[]}"""
        for (module in listOf("secret_base", "shared_space", "photo_wall")) {
            val result = (call(module, raw).single() as UIMessagePart.Text).text
            assertTrue(Json.parseToJsonElement(result).jsonObject.getValue("ok").jsonPrimitive.boolean)
            assertThrows(IllegalArgumentException::class.java) { call(module, """{"action":"list","id":"real-id"}""") }
            assertThrows(IllegalArgumentException::class.java) { call(module, """{"action":"list","liked":true}""") }
        }
    }
    @get:Rule val temp = TemporaryFolder()
    private fun store() = OrbisCompanionSpacesStore(File(temp.root, "orbis-companion-spaces/1c66025d-e84f-4c0e-9f08-b2ca044be81a"))
    private fun call(module: String, raw: String) = executeCompanionSpaceTool(store(), module, Json.parseToJsonElement(raw))

    @Test fun secretToolCannotModifyHumanPromptOrImpersonateHuman() {
        val item = store().saveHumanStory("番外", "人类原文", "letter")
        assertThrows(IllegalArgumentException::class.java) { call("secret_base", """{"action":"write","id":"${item.id}","expected_revision":1,"text":"正文","prompt":"覆盖"}""") }
        assertThrows(IllegalStateException::class.java) { call("secret_base", """{"action":"create","prompt":"伪造人类"}""") }
        call("secret_base", """{"action":"write","id":"${item.id}","expected_revision":1,"text":"正文"}""")
        assertEquals("人类原文", store().snapshot().stories.single().prompt)
        assertEquals("正文", store().snapshot().stories.single().body)
    }
    @Test fun publicPostActorIsAlwaysAiAndCannotDeleteHumanPost() {
        call("shared_space", """{"action":"publish","text":"AI动态"}""")
        assertEquals("ai", store().snapshot().posts.single().actor)
        assertThrows(IllegalArgumentException::class.java) { call("shared_space", """{"action":"publish","text":"x","actor":"human"}""") }
        val human = store().publishPost("human", "人类动态")
        assertThrows(IllegalArgumentException::class.java) { call("shared_space", """{"action":"delete","id":"${human.id}"}""") }
    }
    @Test fun readPhotoReturnsActualBoundedImageNotAnUnusablePrivatePath() {
        val bytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
        val media = store().addMedia(bytes, "image/jpeg"); val photo = store().addPhoto(media.id)
        val parts = call("photo_wall", """{"action":"read","id":"${photo.id}"}""")
        assertTrue((parts.last() as UIMessagePart.Image).url.startsWith("data:image/jpeg;base64,"))
        assertThrows(IllegalArgumentException::class.java) { call("photo_wall", """{"action":"read","path":"/private/file"}""") }
    }
    @Test fun unknownFieldsAndTypedNumbersDoNotSilentlyCoerce() {
        assertThrows(IllegalArgumentException::class.java) { call("photo_wall", """{"action":"list","assistant_id":"other"}""") }
        assertThrows(IllegalStateException::class.java) { call("photo_wall", """{"action":"list","offset":"0"}""") }
        assertThrows(IllegalStateException::class.java) { call("photo_wall", """{"action":"list","offset":1.5}""") }
    }
    @Test fun longStoryAndLongSocialPostArePagedInsteadOfFloodingContext() {
        val story = store().saveHumanStory("长番外", "🌙".repeat(8000), "letter")
        val part = call("secret_base", """{"action":"read","id":"${story.id}"}""").single() as UIMessagePart.Text
        val first = Json.parseToJsonElement(part.text).jsonObject
        assertTrue(first.getValue("content").jsonPrimitive.content.length <= 12000)
        assertNotEquals(JsonNull, first["next_offset"])
        store().publishPost("human", "x".repeat(19000))
        val listing = call("shared_space", """{"action":"list"}""").single() as UIMessagePart.Text
        assertTrue(listing.text.length < 1500)
    }
    @Test fun factoryOnlyExposesThreeExplicitlyScopedTools() {
        assertEquals(setOf("orbis_secret_base", "orbis_shared_space", "orbis_photo_wall"), createOrbisCompanionSpaceTools { store() }.map { it.name }.toSet())
    }

    @Test fun secretBaseListSupportsQueryHasBodySortLimitAndDateRangeWithoutLeakingBody() {
        val s = store()
        val s1 = s.saveHumanStory("吸血鬼夜宴", "在古堡露台见面", "letter")
        Thread.sleep(15)
        val s2 = s.saveHumanStory("雪夜漫步", "一起在雪地里走回家", "letter")
        s.writeStoryBody(s2.id, "鹅毛大雪落满了整条长街，里面藏着秘密暗号。", s2.revision)
        Thread.sleep(15)
        val s3 = s.saveHumanStory("春日野餐", "带草莓和气泡水", "letter")
        s.setStoryPinned(s1.id, true)

        // 1. Default sort keeps pinned first and returns created_at/updated_at metadata without body text.
        val defaultRes = Json.parseToJsonElement((call("secret_base", """{"action":"list"}""").single() as UIMessagePart.Text).text).jsonObject
        assertEquals(JsonPrimitive(3), defaultRes["total"])
        assertEquals(JsonPrimitive(s1.id), defaultRes.getValue("items").jsonArray.first().jsonObject["id"])
        assertNotNull(defaultRes.getValue("items").jsonArray.first().jsonObject["created_at"])
        assertFalse(defaultRes.toString().contains("鹅毛大雪落满了整条长街"))

        // 2. has_body=false + sort=created_desc + limit=1 finds the newest unwritten prompt in 1 call.
        val latestUnwritten = Json.parseToJsonElement(
            (call("secret_base", """{"action":"list","has_body":false,"sort":"created_desc","limit":1}""").single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(2), latestUnwritten["total"])
        assertEquals(JsonPrimitive(3), latestUnwritten["total_all"])
        assertEquals(JsonPrimitive(1), latestUnwritten["next_offset"])
        assertEquals(JsonPrimitive(s3.id), latestUnwritten.getValue("items").jsonArray.single().jsonObject["id"])

        // 3. query matches title, prompt, and body while only returning lightweight metadata + matched_in.
        val bodyHit = Json.parseToJsonElement(
            (call("secret_base", """{"action":"list","query":"秘密暗号","has_body":true}""").single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(1), bodyHit["total"])
        val hitItem = bodyHit.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(s2.id), hitItem["id"])
        assertEquals(listOf("body"), hitItem.getValue("matched_in").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(bodyHit.toString().contains("鹅毛大雪"))

        // 4. Date range filter filters strictly and invalid dates fail cleanly.
        val futureRes = Json.parseToJsonElement(
            (call("secret_base", """{"action":"list","created_after":"2099-01-01"}""").single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(0), futureRes["total"])
        assertThrows(IllegalArgumentException::class.java) {
            call("secret_base", """{"action":"list","created_after":"not-a-date"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            call("secret_base", """{"action":"list","limit":51}""")
        }

        // 5. Unexpected key carries actionable allowed-keys hint through companionSpaceError.
        val err = assertThrows(IllegalArgumentException::class.java) {
            call("secret_base", """{"action":"list","bogus_field":"x"}""")
        }
        val friendly = me.rerere.rikkahub.data.orbis.spaces.companionSpaceError(err)
        assertTrue(friendly.contains("bogus_field"))
        assertTrue(friendly.contains("query"))
    }
}
