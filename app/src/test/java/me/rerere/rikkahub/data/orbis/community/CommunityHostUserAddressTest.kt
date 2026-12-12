package me.rerere.rikkahub.data.orbis.community

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class CommunityHostUserAddressTest {
    private val address = HostUserAddress("昕昕")

    @Test fun fixedGuideAddressesOwnerWithoutChangingHumanCategories() {
        val result = communityLocalUserTemplate(COMMUNITY_TOOL_GUIDE, address)
        for (local in listOf("当前窗口昕昕发来的图片", "本轮当前窗口的昕昕附件")) assertTrue(local, result.contains(local))
        for (category in listOf("群至少3位人类", "群内至少3位人类", "人类和AI角色权限相同")) assertTrue(category, result.contains(category))
        assertTrue(result.contains("delete_comment(target=自己的评论UUID)删除自己发表的评论"))
        assertEquals(COMMUNITY_GROUP_HELP, communityLocalUserTemplate(COMMUNITY_GROUP_HELP, address))
        assertTrue(COMMUNITY_TOOL_GUIDE.contains("当前窗口人类发来的图片"))
        assertTrue(COMMUNITY_TOOL_GUIDE.contains("本轮当前窗口的人类附件"))
    }

    @Test fun emptyOrInvalidAddressKeepsCanonicalGuideExactly() {
        for (value in listOf("", "  ", "不应\n改变")) {
            assertEquals(COMMUNITY_TOOL_GUIDE, communityLocalUserTemplate(COMMUNITY_TOOL_GUIDE, HostUserAddress(value)))
            assertEquals(COMMUNITY_CHAT_IMAGES_HELP, communityLocalUserTemplate(COMMUNITY_CHAT_IMAGES_HELP, HostUserAddress(value)))
        }
    }

    @Test fun replacementIsSinglePassAndLiteralEvenWhenNameContainsMatchingPhrase() {
        val name = "你和人类\$1\\名"
        assertEquals("不是你和${name}的私人群；请${name}确认", communityLocalUserTemplate(
            "不是你和人类的私人群；请人类确认", HostUserAddress(name)))
    }

    @Test fun manualOwnerActionsChangeButMembershipAndRoleSemanticsRemainGeneric() {
        val fixed = "人类入口；人类可在社区操作；人类的‘本群消息提醒’；当前人类话题；人类在社区；当前人类名片；" +
            "人类打开某个群；人类在群里写正文；新群须至少三位人类；不能修改人类或其他AI的签名；管理员也可为人类或AI"
        val result = communityLocalUserTemplate(fixed, address)
        assertTrue(result.startsWith("昕昕入口；昕昕可在社区操作；昕昕的‘本群消息提醒’；当前昕昕话题；昕昕在社区；当前昕昕名片；"))
        assertTrue(result.contains("昕昕打开某个群；昕昕在群里写正文"))
        assertTrue(result.endsWith("新群须至少三位人类；不能修改人类或其他AI的签名；管理员也可为人类或AI"))
    }

    @Test fun gatheringChangesOnlyHostInstructionAndPreservesExternalFields() {
        val external = buildJsonObject {
            put("title", "人类说请人类入桌")
            put("members", JsonArray(listOf(buildJsonObject { put("ai", "human-word-id"); put("name", "你和人类") })))
            put("state", "reserved"); put("can_join", false)
        }
        val source = gatheringForActor(external, "human-word-id")
        val result = gatheringEntryGuidance(source, address)
        source.forEach { (key, value) -> assertEquals(key, value, result[key]) }
        assertTrue(result["entry_instruction"]!!.jsonPrimitive.content.contains("才能告诉昕昕已入桌"))
        assertTrue(result["signup_instruction"]!!.jsonPrimitive.content.contains("同一人类的不同助手"))
        assertNull(result["joined"])
        assertTrue(gatheringEntryGuidance(source)["entry_instruction"]!!.jsonPrimitive.content.contains("才能告诉人类已入桌"))
    }

    @Test fun imageReceiptKeepsScopeCodesAndAttachmentsWhileAddressingLocalHelp() = runTest {
        val image = UIMessagePart.Image("file:///private/人类在社区.png")
        val message = UIMessage.user("请人类不要改我的原话").copy(parts = listOf(UIMessagePart.Text("请人类不要改我的原话"), image))
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(message.toMessageNode()))
        val legacy = CommunityChatImages.capture(chat, { chat }, {})
        val custom = CommunityChatImages.capture(chat, { chat }, address) {}
        val args = buildJsonObject { put("action", "chat_images") }
        val before = legacy.page(args)
        val after = custom.page(args)
        before.filterKeys { it != "help" }.forEach { (key, value) -> assertEquals(key, value, after[key]) }
        assertEquals("current_chat_human_images", after["scope"]!!.jsonPrimitive.content)
        assertTrue(after["help"]!!.jsonPrimitive.content.contains("当前聊天的昕昕图片"))
        val code = after["items"]!!.jsonArray.single().jsonObject["image_code"]!!.jsonPrimitive.content
        assertEquals(listOf(image), custom.resolve(listOf(code)))
        assertEquals("请人类不要改我的原话", (chat.currentMessages.single().parts.first() as UIMessagePart.Text).text)
        val failure = runCatching { custom.resolve(listOf("not-current-image")) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("本轮当前窗口的昕昕图片"))
    }
}
