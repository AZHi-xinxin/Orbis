package me.rerere.rikkahub.ui.components.message

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.ReasoningTranslationStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.context.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class ReasoningTranslationDeviceTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val model = Model(modelId = "synthetic-translator")
    private var settings by mutableStateOf(Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
        translateModeId = model.id))
    private var open by mutableStateOf(true)
    private var complete by mutableStateOf(true)
    private var fail = false
    private var failure: Exception? = null
    private var holdTranslation = false
    private val cancellations = AtomicInteger()
    private val calls = AtomicInteger()
    private lateinit var directory: File
    private val fixture = object : ExternalResource() {
        override fun before() {
            check(inst is IsolatedGenerationLoopRunner && inst.targetContext.packageName.endsWith(".bodylab"))
            directory = File(inst.targetContext.cacheDir, "thought-ui-${Uuid.random()}")
            val prefs = SettingsStore(inst.targetContext, AppScope().also { it.cancel() })
            val cache = ReasoningTranslationStore(directory) { _, _, locale ->
                calls.incrementAndGet()
                if (fail) error("synthetic connection error")
                failure?.let { throw it }
                if (holdTranslation) try { kotlinx.coroutines.awaitCancellation() }
                    finally { cancellations.incrementAndGet() }
                if (locale.language == "zh") "检查约束，保留原文。" else "Translated constraints."
            }
            startKoin { modules(module { single { prefs }; single { cache } }) }
        }
        override fun after() { stopKoin(); directory.deleteRecursively() }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fixture).around(compose)

    private fun show() {
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf())) {
                Surface { Column(Modifier.fillMaxSize().padding(20.dp)) {
                    val translation = rememberReasoningTranslationState("Analyze the constraints.", complete, open)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("思考了 4.2 秒", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        ReasoningTranslationAction(translation) { open = true }
                    }
                    if (open) ReasoningTranslationContent(translation) { Text(it) }
                    Text("正文保持不变。")
                } }
            }
        } }
    }
    private fun awaitText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun manualTranslationKeepsOriginalAndBody() {
        show()
        compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").performClick()
        awaitText("检查约束，保留原文。")
        compose.onNodeWithText("正文保持不变。").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看原文").performClick()
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看译文").performClick()
        compose.onNodeWithText("检查约束，保留原文。").assertIsDisplayed()
        assertEquals(1, calls.get())
        val bitmap = inst.uiAutomation.takeScreenshot()
        File(inst.targetContext.getExternalFilesDir(null), "reasoning-translation-ui.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }; bitmap.recycle()
    }

    @Test fun realMessageHeaderTranslatesWithoutTogglingTheCardClosed() {
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf())) {
                me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme(darkTheme = false) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                        MessagePartsBlock(assistant = null, role = me.rerere.ai.core.MessageRole.ASSISTANT,
                            model = null, parts = listOf(me.rerere.ai.ui.UIMessagePart.Reasoning(
                                reasoning = "Analyze the constraints.",
                                createdAt = kotlin.time.Instant.parse("2026-11-25T00:00:00Z"),
                                finishedAt = kotlin.time.Instant.parse("2026-11-25T00:00:04Z")),
                                me.rerere.ai.ui.UIMessagePart.Text("正文保持不变。")),
                            annotations = emptyList(), loading = false, segmentedReply = true,
                            messageKey = "synthetic-translation-header")
                    }
                }
            }
        } }
        compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").performClick()
        awaitText("检查约束，保留原文。")
        compose.onNodeWithText("检查约束，保留原文。").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看原文").performClick()
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithText("正文保持不变。").assertIsDisplayed()
        compose.onNodeWithText("翻译设置").assertDoesNotExist()
        assertEquals(1, calls.get())
        val bitmap = inst.uiAutomation.takeScreenshot()
        File(inst.targetContext.getExternalFilesDir(null), "reasoning-translation-header.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }; bitmap.recycle()
    }

    @Test fun automaticWaitsForCompletionAndReopeningUsesCache() {
        complete = false
        settings = settings.copy(displaySetting = settings.displaySetting.copy(autoTranslateReasoning = true))
        show(); compose.waitForIdle(); assertEquals(0, calls.get())
        compose.runOnIdle { complete = true }
        awaitText("检查约束，保留原文。")
        compose.runOnIdle { open = false }; compose.waitForIdle()
        compose.runOnIdle { open = true }; awaitText("检查约束，保留原文。")
        assertEquals(1, calls.get())
        compose.runOnIdle { settings = settings.copy(displaySetting = settings.displaySetting.copy(reasoningTranslationLanguage = "en")) }
        awaitText("Translated constraints."); assertEquals(2, calls.get())
    }

    @Test fun failedTranslationKeepsOriginalAndExplicitRetryWorks() {
        fail = true
        show(); compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("重试翻译").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        fail = false
        compose.onNodeWithContentDescription("重试翻译").performClick()
        awaitText("检查约束，保留原文。")
        assertEquals(2, calls.get())
    }

    @Test fun languageAndAutomaticChoiceAreSavedTogether() {
        var saved: Triple<Boolean, Boolean, String>? = null
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf())) {
                ReasoningTranslationSettingsDialog(settings, {}, { enabled, auto, language -> saved = Triple(enabled, auto, language) }, {})
            }
        } }
        compose.onNodeWithText("目标语言：${reasoningLanguageName("zh-CN")}").performClick()
        compose.onNodeWithText(reasoningLanguageName("en"), useUnmergedTree = true).performClick()
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals(Triple(true, true, "en"), saved) }
    }

    @Test fun rejectedParameterShowsStatusAndKeepsOriginalForRetry() {
        failure = me.rerere.ai.util.HttpException("secret-source secret-key", httpStatus = 400,
            rejectedParameter = "reasoning_effort")
        show()
        compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("重试翻译").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("HTTP 400", substring = true).assertIsDisplayed()
        compose.onNodeWithText("参数：reasoning_effort", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithText("secret-key", substring = true).assertDoesNotExist()
        failure = null
        compose.onNodeWithContentDescription("重试翻译").performClick()
        awaitText("检查约束，保留原文。")
        assertEquals(2, calls.get())
    }
    @Test fun disabledTranslationHidesIconAndNeverStartsAutomaticRequest() {
        settings = settings.copy(displaySetting = settings.displaySetting.copy(
            reasoningTranslationEnabled = false, autoTranslateReasoning = true))
        show()
        compose.waitForIdle()
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").assertDoesNotExist()
        compose.onNodeWithText("翻译设置").assertDoesNotExist()
        assertEquals(0, calls.get())
        compose.runOnIdle { settings = settings.copy(displaySetting = settings.displaySetting.copy(reasoningTranslationEnabled = true)) }
        awaitText("检查约束，保留原文。")
        compose.runOnIdle { settings = settings.copy(displaySetting = settings.displaySetting.copy(reasoningTranslationEnabled = false)) }
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看原文").assertDoesNotExist()
        assertEquals(1, calls.get())
    }

    @Test fun collapsedCardDoesNotAutoTranslateButIconCanExpandAndTranslate() {
        open = false
        settings = settings.copy(displaySetting = settings.displaySetting.copy(autoTranslateReasoning = true))
        show(); compose.waitForIdle()
        assertEquals(0, calls.get())
        compose.onNodeWithContentDescription("翻译为${reasoningLanguageName("zh-CN")}").performClick()
        awaitText("检查约束，保留原文。")
        assertEquals(1, calls.get())
        compose.onNodeWithText("翻译设置").assertDoesNotExist()
        compose.onNodeWithText("翻译为${reasoningLanguageName("zh-CN")}").assertDoesNotExist()
    }

    @Test fun disablingCancelsAnInFlightTranslationAndDoesNotCacheIt() {
        holdTranslation = true
        settings = settings.copy(displaySetting = settings.displaySetting.copy(autoTranslateReasoning = true))
        show()
        compose.waitUntil(10_000) { calls.get() == 1 }
        compose.runOnIdle { settings = settings.copy(displaySetting = settings.displaySetting.copy(reasoningTranslationEnabled = false)) }
        compose.waitUntil(10_000) { cancellations.get() == 1 }
        compose.onNodeWithText("Analyze the constraints.").assertIsDisplayed()
        compose.onNodeWithContentDescription("查看原文").assertDoesNotExist()
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun disablingInSettingsKeepsSavedAutoPreferenceWithoutShowingAnEnabledToggle() {
        var saved: Triple<Boolean, Boolean, String>? = null
        settings = settings.copy(displaySetting = settings.displaySetting.copy(autoTranslateReasoning = true))
        compose.setContent { MaterialTheme {
            CompositionLocalProvider(LocalSettings provides settings,
                LocalNavController provides Navigator(mutableListOf())) {
                ReasoningTranslationSettingsDialog(settings, {}, { enabled, auto, language ->
                    saved = Triple(enabled, auto, language)
                }, {})
            }
        } }
        compose.onAllNodes(isToggleable())[0].performClick()
        compose.onAllNodes(isToggleable())[1].assertIsNotEnabled()
        compose.onNodeWithText("保存").performClick()
        compose.runOnIdle { assertEquals(Triple(false, true, "zh-CN"), saved) }
    }

}
