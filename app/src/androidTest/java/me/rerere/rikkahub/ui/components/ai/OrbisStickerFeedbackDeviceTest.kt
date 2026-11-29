package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The actual bounded grid/feedback layout, with synthetic labels only; no account or sticker files. */
@RunWith(AndroidJUnit4::class)
class OrbisStickerFeedbackDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Before fun isolatedOnly() {
        val runner = InstrumentationRegistry.getInstrumentation()
        check(runner is IsolatedGenerationLoopRunner)
        assertEquals(Application::class.java, runner.targetContext.applicationContext.javaClass)
    }

    @Test fun rejectionAndSuccessStayVisibleAfterScrollingToTheLastSticker() {
        val notice = mutableStateOf<String?>(null)
        compose.setContent { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
            Box(Modifier.width(320.dp)) {
                OrbisStickerGrid(stickerPanelFeedback(notice.value, false, false, true, true, null)) {
                    items(100, key = { it }) { index ->
                        Text("表情 $index", Modifier.height(68.dp).testTag("synthetic-sticker-$index"))
                    }
                }
            }
        } } }
        compose.onNodeWithTag("orbis-sticker-grid").performScrollToIndex(99)
        compose.onNodeWithTag("synthetic-sticker-99").assertIsDisplayed()
        val rejection = "当前工具操作尚未结束，请处理完成后重新点选表情。"
        compose.runOnIdle { notice.value = rejection }
        compose.onNodeWithText(rejection).assertIsDisplayed()
        compose.onNodeWithTag("synthetic-sticker-0").assertDoesNotExist()
        val success = "图片已发送，原草稿保持不变。"
        compose.runOnIdle { notice.value = success }
        compose.onNodeWithText(success).assertIsDisplayed()
        compose.onNodeWithTag("synthetic-sticker-0").assertDoesNotExist()
    }

    @Test fun currentBlockerStaysOutsideTheScrollableStickerItems() {
        val reason = "当前回复尚未结束，请完成或停止本轮后再发送表情。"
        compose.setContent { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
            Box(Modifier.width(320.dp)) {
                OrbisStickerGrid(stickerPanelFeedback(null, false, false, true, false, reason)) {
                    items(100, key = { it }) { index -> Text("表情 $index", Modifier.height(68.dp)) }
                }
            }
        } } }
        compose.onNodeWithTag("orbis-sticker-grid").performScrollToIndex(99)
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNodeWithTag("orbis-sticker-feedback").assertIsDisplayed()
    }
}
