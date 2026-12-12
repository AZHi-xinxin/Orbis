package me.rerere.rikkahub.ui.components.message

import android.app.Application
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

private const val MENU_SCROLL_TAG = "ActionsSheetScrollTest"

@RunWith(AndroidJUnit4::class)
class ChatMessageActionsSheetScrollDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Before fun requireIsolatedRunner() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        assertEquals(Application::class.java, instrumentation.targetContext.applicationContext.javaClass)
    }

    @Test fun actionsSheetScrollsToBottomItemsAndTriggersQuoteForkRecallDeleteExclusively() {
        val resCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val dm = resCtx.resources.displayMetrics
        val screenWidthPx = dm.widthPixels
        val screenHeightPx = dm.heightPixels
        val actualFontScale = resCtx.resources.configuration.fontScale
        val quoteLabel = "引用回复"
        val forkLabel = resCtx.getString(R.string.create_fork)
        val recallLabel = "撤回"
        val deleteLabel = resCtx.getString(R.string.delete)
        val modelLabel = "Synthetic Model Label"

        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("合成长文本消息，确保所有菜单项都渲染出来")),
            createdAt = LocalDateTime(2026, 12, 12, 11, 15, 0),
        )
        val model = Model(
            modelId = "synthetic-chat-model",
            displayName = modelLabel,
            inputModalities = listOf(Modality.TEXT),
            abilities = emptyList(),
        )

        var showSheet by mutableStateOf(true)
        val quoteCalls = AtomicInteger(0)
        val forkCalls = AtomicInteger(0)
        val recallCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        val editCalls = AtomicInteger(0)
        val shareCalls = AtomicInteger(0)
        val favoriteCalls = AtomicInteger(0)
        val copyCalls = AtomicInteger(0)
        val webViewCalls = AtomicInteger(0)
        val dismissCalls = AtomicInteger(0)

        fun resetCounts() {
            quoteCalls.set(0)
            forkCalls.set(0)
            recallCalls.set(0)
            deleteCalls.set(0)
            editCalls.set(0)
            shareCalls.set(0)
            favoriteCalls.set(0)
            copyCalls.set(0)
            webViewCalls.set(0)
            dismissCalls.set(0)
        }

        compose.setContent {
            MaterialTheme {
                if (showSheet) {
                    ChatMessageActionsSheet(
                        message = message,
                        model = model,
                        onDelete = { deleteCalls.incrementAndGet() },
                        onRecall = { recallCalls.incrementAndGet() },
                        onEdit = { editCalls.incrementAndGet() },
                        onShare = { shareCalls.incrementAndGet() },
                        onFork = { forkCalls.incrementAndGet() },
                        onSelectAndCopy = { copyCalls.incrementAndGet() },
                        isFavorite = false,
                        onToggleFavorite = { favoriteCalls.incrementAndGet() },
                        onQuote = { quoteCalls.incrementAndGet() },
                        onWebViewPreview = { webViewCalls.incrementAndGet() },
                        onDismissRequest = {
                            dismissCalls.incrementAndGet()
                            showSheet = false
                        },
                    )
                }
            }
        }

        fun reopenSheet() {
            resetCounts()
            compose.runOnUiThread { showSheet = true }
            compose.waitForIdle()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithText(quoteLabel).fetchSemanticsNode(); true }.getOrDefault(false)
            }
        }

        fun scrollAndClick(label: String, useTouchSwipeOnly: Boolean = false) {
            val beforeBounds = compose.onNodeWithText(label).fetchSemanticsNode().boundsInWindow
            if (useTouchSwipeOnly) {
                // Verify real finger swipe-up on the ModalBottomSheet dialog brings clipped bottom items into view.
                repeat(8) {
                    val b = compose.onNodeWithText(label).fetchSemanticsNode().boundsInWindow
                    if (b.height > 10f && b.top >= 0f && b.bottom <= screenHeightPx.toFloat() - 2f) {
                        return@repeat
                    }
                    compose.onNode(isDialog()).performTouchInput {
                        swipeUp(
                            startY = bottom * 0.78f,
                            endY = top + (bottom - top) * 0.18f,
                        )
                    }
                    compose.waitForIdle()
                }
            } else {
                compose.onNodeWithText(label).performScrollTo()
                compose.waitForIdle()
            }
            val afterBounds = compose.onNodeWithText(label).fetchSemanticsNode().boundsInWindow
            Log.i(
                MENU_SCROLL_TAG,
                "screen=${screenWidthPx}x${screenHeightPx} fontScale=$actualFontScale swipeOnly=$useTouchSwipeOnly " +
                    "label=$label before=[${beforeBounds.top.toInt()}..${beforeBounds.bottom.toInt()}] " +
                    "after=[${afterBounds.top.toInt()}..${afterBounds.bottom.toInt()}]"
            )
            assertTrue(
                "Expected '$label' to be visibly inside viewport after scroll (screen=${screenWidthPx}x${screenHeightPx}, fontScale=$actualFontScale, after=$afterBounds)",
                afterBounds.height > 10f && afterBounds.top >= 0f && afterBounds.bottom <= screenHeightPx.toFloat() + 1f,
            )
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.onNodeWithText(label).performClick()
            compose.waitForIdle()
            assertFalse("Sheet should dismiss after tapping '$label'", showSheet)
            assertEquals(1, dismissCalls.get())
        }

        // 1. Quote
        reopenSheet()
        scrollAndClick(quoteLabel)
        assertEquals(1, quoteCalls.get())
        assertEquals(0, forkCalls.get())
        assertEquals(0, recallCalls.get())
        assertEquals(0, deleteCalls.get())
        assertEquals(0, editCalls.get() + shareCalls.get() + favoriteCalls.get() + copyCalls.get() + webViewCalls.get())

        // 2. Fork
        reopenSheet()
        scrollAndClick(forkLabel)
        assertEquals(0, quoteCalls.get())
        assertEquals(1, forkCalls.get())
        assertEquals(0, recallCalls.get())
        assertEquals(0, deleteCalls.get())
        assertEquals(0, editCalls.get() + shareCalls.get() + favoriteCalls.get() + copyCalls.get() + webViewCalls.get())

        // 3. Recall (near bottom) — reachable via real finger swipeUp alone!
        reopenSheet()
        scrollAndClick(recallLabel, useTouchSwipeOnly = true)
        assertEquals(0, quoteCalls.get())
        assertEquals(0, forkCalls.get())
        assertEquals(1, recallCalls.get())
        assertEquals(0, deleteCalls.get())
        assertEquals(0, editCalls.get() + shareCalls.get() + favoriteCalls.get() + copyCalls.get() + webViewCalls.get())

        // 4. Delete (bottom-most card) — reachable via real finger swipeUp alone!
        reopenSheet()
        scrollAndClick(deleteLabel, useTouchSwipeOnly = true)
        assertEquals(0, quoteCalls.get())
        assertEquals(0, forkCalls.get())
        assertEquals(0, recallCalls.get())
        assertEquals(1, deleteCalls.get())
        assertEquals(0, editCalls.get() + shareCalls.get() + favoriteCalls.get() + copyCalls.get() + webViewCalls.get())

        // 5. Message info footer (below Delete) — also scrollable into view!
        reopenSheet()
        compose.onNodeWithText(modelLabel).performScrollTo()
        compose.waitForIdle()
        compose.onNodeWithText(modelLabel).assertIsDisplayed()
    }

    @Test fun regenerateConfirmationFlowOnUserMessageRemainsPreserved() {
        val resCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val regenerateDesc = resCtx.getString(R.string.regenerate)
        val confirmText = resCtx.getString(R.string.confirm)
        val cancelText = resCtx.getString(R.string.cancel)
        val confirmBody = resCtx.getString(R.string.regenerate_confirm_message)
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("用户消息确认流校验")),
            createdAt = LocalDateTime(2026, 12, 12, 11, 0, 0),
        )
        val node = message.toMessageNode()
        val regenerateCalls = AtomicInteger(0)
        val openSheetCalls = AtomicInteger(0)

        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings()) {
                MaterialTheme {
                    Column {
                        ChatMessageActionButtons(
                            message = message,
                            node = node,
                            onUpdate = {},
                            onRegenerate = { regenerateCalls.incrementAndGet() },
                            onOpenActionSheet = { openSheetCalls.incrementAndGet() },
                        )
                    }
                }
            }
        }

        // Clicking regenerate on a USER message must still show confirmation dialog first.
        compose.onNodeWithContentDescription(regenerateDesc).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(confirmBody).assertIsDisplayed()
        assertEquals(0, regenerateCalls.get())

        // Cancel must dismiss without firing onRegenerate.
        compose.onNodeWithText(cancelText).performClick()
        compose.waitForIdle()
        assertEquals(0, regenerateCalls.get())

        // Confirm must fire onRegenerate exactly once.
        compose.onNodeWithContentDescription(regenerateDesc).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(confirmText).performClick()
        compose.waitForIdle()
        assertEquals(1, regenerateCalls.get())
        assertEquals(0, openSheetCalls.get())
    }
}
