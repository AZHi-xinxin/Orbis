package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.datastore.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatExportIdentityDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    @Test fun shareShowsHumanAndAssistantNamesAndAvatarsButNoThoughtOrTool() {
        val assistant=Assistant(name="合成伙伴",avatar=Avatar.Emoji("🌙"))
        val conversation=Conversation(assistantId=assistant.id,messageNodes=emptyList())
        val user=UIMessage.user("合成人类正文")
        val ai=UIMessage.assistant("合成回答").copy(parts=listOf(UIMessagePart.Reasoning("不应分享的思考"),
            UIMessagePart.Tool("call","not_a_real_tool","{private:1}"),UIMessagePart.Text("合成回答")))
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings(assistants=listOf(assistant),displaySetting=DisplaySetting(userNickname="合成人类",userAvatar=Avatar.Emoji("☀️"))),
                LocalNavController provides Navigator(mutableListOf())) {
                MaterialTheme { Column {
                    ExportedChatMessage(user.forChatExport(),conversation)
                    ExportedChatMessage(ai.forChatExport(),conversation)
                } }
            }
        }
        compose.onNodeWithText("合成人类").assertIsDisplayed()
        compose.onNodeWithText("合成伙伴").assertIsDisplayed()
        compose.onNodeWithText("🌙").assertIsDisplayed()
        compose.onNodeWithText("☀️").assertIsDisplayed()
        compose.onNodeWithText("不应分享的思考",substring=true).assertDoesNotExist()
        compose.onNodeWithText("not_a_real_tool",substring=true).assertDoesNotExist()
    }
}
