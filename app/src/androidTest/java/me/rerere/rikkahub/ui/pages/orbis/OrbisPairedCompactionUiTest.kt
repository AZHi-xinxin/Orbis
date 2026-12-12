package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.model.OrbisCompactionEvent
import me.rerere.rikkahub.data.model.deriveOrbisContextBudget
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.uuid.Uuid

/** Real sheet with synthetic state and callbacks, without a model, store or conversation. */
@RunWith(AndroidJUnit4::class)
class OrbisPairedCompactionUiTest {
    @get:Rule val compose = createShellComposeRule()
    private val event = OrbisCompactionEvent(
        id = Uuid.parse("00000000-0000-0000-0000-000000000071"),
        conversationId = Uuid.parse("00000000-0000-0000-0000-000000000072"),
        assistantId = Uuid.parse("00000000-0000-0000-0000-000000000073"),
        windowTitle = "合成验收窗口", createdAtEpochMillis = 1790157000000,
        beforeTokens = 350000, afterTokens = 7000, beforeBasis = "合成估算", afterBasis = "合成估算",
        summaryHash = "ab".repeat(32), summaryMessageId = Uuid.parse("00000000-0000-0000-0000-000000000074"),
        keptRecent = 2, rollbackAvailable = true,
    )
    private fun budget() = deriveOrbisContextBudget(
        currentMessages = emptyList(), currentModelId = null, referenceLimit = 1_000_000,
        isGenerating = false, reminderThresholdTokens = 0,
    )

    @Test fun singleSwitchPersistsAcrossSheetReopenAndKeepsHistoryRollbackAndArchives() {
        var state by mutableStateOf(OrbisCompactionUiState(pairedCompactionEnabled = false,
            history = listOf(event), latestRollback = event, projectedRollbackTokens = 350000))
        val changes = mutableListOf<Boolean>()
        var opened = 0
        var rollback = 0
        var archives = 0
        var manual = 0
        compose.setContent { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
            OrbisContextBudgetButton(budget(), "合成模型", compactionState = state,
                onOpen = { opened++ }, onSetPairedCompactionEnabled = {
                    changes += it; state = state.copy(pairedCompactionEnabled = it)
                }, onRollbackLatest = { rollback++ }, onManualContext = { manual++ },
                onOriginalArchives = { archives++ })
        } } }
        compose.onNodeWithTag("orbis-context-budget-button").performClick()
        compose.onNodeWithTag("orbis-paired-compaction-switch").performScrollTo().assertIsOff()
        compose.runOnIdle { assertEquals(1, opened); assertTrue(changes.isEmpty()); assertEquals(0, rollback) }
        for (tag in listOf("title", "request", "cancel", "pending", "idle")) {
            compose.onNodeWithTag("orbis-reasoning-experiment-$tag").assertDoesNotExist()
        }
        compose.onNodeWithText("优化思考链（实验）").assertDoesNotExist()
        compose.onNodeWithText("后续回复观察", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("orbis-paired-compaction-switch").performClick().assertIsOn()
        compose.onNodeWithContentDescription("关闭上下文与压缩").performClick()
        compose.onNodeWithTag("orbis-context-budget-button").performClick()
        compose.onNodeWithTag("orbis-paired-compaction-switch").performScrollTo().assertIsOn()
        compose.runOnIdle { assertEquals(listOf(true), changes); assertEquals(2, opened) }
        val screenshot = compose.onNodeWithTag("orbis-context-budget-sheet").captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "dev360-single-compaction-toggle.png")
            .outputStream().use { assertTrue(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        compose.onNodeWithText("分支、原文保留开关与管理").performScrollTo().performClick()
        compose.onNodeWithTag("orbis-context-budget-button").performClick()
        compose.onNodeWithTag("orbis-paired-compaction-switch").performScrollTo().assertIsOn()
        compose.onNodeWithTag("orbis-compaction-rollback-latest").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("orbis-compaction-event-${event.id}").performScrollTo().assertExists()
        compose.onNodeWithTag("orbis-paired-compaction-switch").performScrollTo().performClick().assertIsOff()
        compose.runOnIdle {
            assertEquals(listOf(true, false), changes)
            assertEquals(1, archives); assertEquals(1, rollback); assertEquals(0, manual)
            assertEquals(listOf(event), state.history)
        }
    }

    @Test fun unknownBusyAndFailedReadStatesKeepTheSwitchDisabledAndSaveFailureKeepsCurrentValue() {
        var state by mutableStateOf(OrbisCompactionUiState())
        val changes = mutableListOf<Boolean>()
        compose.setContent { MaterialTheme { OrbisVisualTheme(darkTheme = false) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OrbisPairedCompactionCard(state) { changes += it }
            }
        } } }
        val toggle = compose.onNodeWithTag("orbis-paired-compaction-switch")
        toggle.assertIsOff().assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(pairedCompactionEnabled = false, busy = true) }
        toggle.assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(busy = false, pairedCompactionLoading = true) }
        toggle.assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(pairedCompactionLoading = false,
            pairedCompactionEnabled = null, pairedCompactionError = "合成读取失败") }
        toggle.assertIsNotEnabled()
        compose.onNodeWithTag("orbis-paired-compaction-error").assertTextEquals("合成读取失败")
        compose.runOnIdle { state = state.copy(pairedCompactionEnabled = true, pairedCompactionError = null,
            pairedCompactionActionError = "合成保存失败") }
        toggle.assertIsOn().assertIsEnabled()
        compose.onNodeWithTag("orbis-paired-compaction-action-error").assertTextEquals("合成保存失败")
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        toggle.performClick()
        compose.runOnIdle { assertEquals(listOf(false), changes); assertEquals(true, state.pairedCompactionEnabled) }
    }
}
