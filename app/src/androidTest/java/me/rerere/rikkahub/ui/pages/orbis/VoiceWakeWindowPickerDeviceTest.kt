package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationPageResult
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.uuid.Uuid

/** Synthetic metadata only: actual selection/scroll gestures, no user DB or model requests. */
class VoiceWakeWindowPickerDeviceTest {
    @Test fun sensitivityOnlyChangesChosenAliasAndCannotBeEditedWhileListening() {
        val first = me.rerere.rikkahub.data.orbis.wake.VoiceWakeBinding(phrase = "阿止", assistantId = azhi.id.toString(),
            conversationId = Uuid.random().toString(), windowName = "测试窗口")
        val second = first.copy(id = Uuid.random().toString(), phrase = "老公")
        val bindings = mutableStateOf(listOf(first, second))
        val listening = mutableStateOf(false)
        compose.setContent { MaterialTheme { androidx.compose.foundation.layout.Column {
            bindings.value.forEach { binding ->
                VoiceWakeSensitivityControl(binding, !listening.value) { level ->
                    bindings.value = bindings.value.map { if(it.id == binding.id) it.copy(sensitivity = level) else it }
                }
            }
        } } }
        compose.onNodeWithTag("wake-sensitivity-${first.id}").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(4f) }
        compose.runOnIdle {
            assertEquals(4, bindings.value[0].sensitivity); assertEquals(second, bindings.value[1])
        }
        compose.onNodeWithText("这个词的灵敏度：偏高").assertIsDisplayed()
        compose.onNodeWithText("这个词的灵敏度：标准").assertIsDisplayed()
        compose.runOnIdle { listening.value = true }
        compose.onNodeWithTag("wake-sensitivity-${first.id}").assertIsNotEnabled()
        compose.onNodeWithTag("wake-sensitivity-${second.id}").assertIsNotEnabled()
    }
    @get:Rule val compose = createShellComposeRule()
    private val blank = Assistant(name = "")
    private val azhi = Assistant(name = "测试阿止")
    private fun window(owner: Assistant, title: String) = Conversation(assistantId = owner.id, title = title, messageNodes = emptyList())

    @Test fun currentAssistantLoadsInsteadOfBlankFirstEntryAndPaginationKeepsHeaderVisible() {
        val first = List(20) { window(azhi, "合成窗口 $it") }
        val last = window(azhi, "目标原窗口")
        var selected: Pair<String, Conversation>? = null
        compose.setContent { MaterialTheme {
            VoiceWakeWindowPicker(listOf(blank, azhi), azhi.id,
                loadPage = { id, offset ->
                    check(id == azhi.id)
                    if (offset == 0) ConversationPageResult(first, 20) else ConversationPageResult(listOf(last), null)
                }, onDismiss = {}, onSelect = { owner, conversation -> selected = owner.first to conversation })
        } }
        compose.onNodeWithText("助手：测试阿止").assertIsDisplayed()
        compose.onNodeWithTag("wake-window-list").performScrollToNode(hasText("更多窗口"))
        compose.onNodeWithTag("wake-assistant-selector").assertIsDisplayed()
        compose.onNodeWithText("更多窗口").performClick()
        compose.onNodeWithTag("wake-window-list").performScrollToNode(hasText("目标原窗口"))
        compose.onNodeWithText("目标原窗口").performClick()
        compose.runOnIdle { assertEquals(azhi.id.toString(), selected?.first); assertEquals(last.id, selected?.second?.id) }
    }

    @Test fun unnamedAssistantIsVisibleAndSwitchingCannotBindPreviousOwnersWindow() {
        val a = window(azhi, "阿止窗口")
        val b = window(blank, "未命名助手的窗口")
        var selected: Pair<String, Conversation>? = null
        compose.setContent { MaterialTheme {
            VoiceWakeWindowPicker(listOf(blank, azhi), azhi.id,
                loadPage = { id, _ -> ConversationPageResult(listOf(if (id == azhi.id) a else b), null) },
                onDismiss = {}, onSelect = { owner, conversation -> selected = owner.first to conversation })
        } }
        compose.onNodeWithText("阿止窗口").assertIsDisplayed()
        compose.onNodeWithTag("wake-assistant-selector").performClick()
        compose.onNodeWithText("未命名助手", useUnmergedTree = true).performClick()
        compose.onNodeWithText("助手：未命名助手").assertIsDisplayed()
        compose.onNodeWithText("阿止窗口").assertDoesNotExist()
        compose.onNodeWithText("未命名助手的窗口").performClick()
        compose.runOnIdle { assertEquals(blank.id.toString(), selected?.first); assertEquals(b.id, selected?.second?.id) }
    }

    @Test fun settingsArrivingAfterFirstCompositionSelectTheirCurrentAssistant() {
        val assistants = mutableStateOf(listOf(blank))
        val preferred = mutableStateOf<Uuid?>(blank.id)
        compose.setContent { MaterialTheme {
            VoiceWakeWindowPicker(assistants.value, preferred.value,
                loadPage = { id, _ -> ConversationPageResult(listOf(window(if (id == azhi.id) azhi else blank,
                    if (id == azhi.id) "正确原窗" else "初始默认窗")), null) }, onDismiss = {}, onSelect = { _, _ -> })
        } }
        compose.onNodeWithText("初始默认窗").assertIsDisplayed()
        compose.runOnIdle { assistants.value = listOf(blank, azhi); preferred.value = azhi.id }
        compose.onNodeWithText("助手：测试阿止").assertIsDisplayed()
        compose.onNodeWithText("正确原窗").assertIsDisplayed()
        compose.onNodeWithText("初始默认窗").assertDoesNotExist()
    }
}
