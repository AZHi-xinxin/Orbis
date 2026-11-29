package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.body.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

class OrbisBodyMoodDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun realChatProviderFollowsThresholdPerConversationAndHumanPauseSurvivesManualExpressionAndReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val owner = UUID.randomUUID().toString()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val body = OrbisBody.open(context, owner)
        val store = openThemes(context, owner)
        try {
            body.define(BodyDefinition(dimensions = listOf(BodyDimension("signal", "测试信号",
                baseline = 0.0, maxDelta = 100.0, halfLifeMinutes = 1440.0)),
                rules = listOf(BodyRule("raise", mapOf("signal" to 80.0)))), 0, "define")
            body.activate(1, "activate")
            body.setRunning(true)
            fun publish(name: String, expression: Boolean): ThemeRef {
                val draft = store.write(themeJson.encodeToString(ThemePackage(name = name,
                    expression = if (expression) ThemeExpression() else null)))
                val version = store.publish(draft.id, draft.revision)
                return ThemeRef(version.id, version.revision)
            }
            val base = publish("原本设计", false)
            val automatic = publish("信号设计", true)
            val manual = publish("主动展示", true)
            store.confirm(base)
            store.allowMoodEffects(true)
            store.configureBodyFollow(true, listOf(ThemeBodyBinding("signal-rule", "signal", 50.0, automatic, holdMs = 0)),
                0, bodyThemeSample(first, body.viewSnapshot(), true))
            val conversation = mutableStateOf(first)
            val remount = mutableIntStateOf(0)
            var shown: String? = null
            var paused = false
            compose.setContent {
                CompositionLocalProvider(LocalSettings provides Settings()) {
                    MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                        key(remount.intValue) {
                            AssistantThemeProvider(owner, conversation.value, bodyEnabled = true) {
                                val name = LocalChatTheme.current?.body?.name
                                val isPaused = LocalEmotionDisplay.current.autoPaused
                                SideEffect { shown = name; paused = isPaused }
                                Column {
                                    Text("设计：$name")
                                    BodyMoodControls()
                                }
                            }
                        }
                    } }
                }
            }
            compose.waitUntil(5000) { shown == "原本设计" }
            body.event(first, "raise", 0, true, "first-raise")
            compose.waitUntil(5000) { shown == "信号设计" }
            assertNull("Automatic rendering never persists a global manual expression", store.snapshot().expression)
            val bodyRevision = body.snapshot().revision
            compose.runOnIdle { conversation.value = second }
            compose.waitUntil(5000) { shown == "原本设计" }
            compose.runOnIdle { conversation.value = first }
            compose.waitUntil(5000) { shown == "信号设计" }
            assertEquals("Rendering must not write body events", bodyRevision, body.snapshot().revision)

            compose.onNodeWithTag("body-mood-return").performClick()
            compose.waitUntil(5000) { shown == "原本设计" && paused }
            assertTrue(store.snapshot().allowMoodEffects)
            assertTrue(openThemes(context, owner).snapshot().bodyFollowPaused)
            store.setExpression(manual, bodySample = bodyThemeSample(first, body.viewSnapshot(), true))
            compose.waitUntil(5000) { shown == "主动展示" && paused }
            compose.onNodeWithText("自动跟随已暂停").assertExists()
            compose.onNodeWithTag("body-mood-return").assertExists()
            compose.onNodeWithTag("body-mood-resume").assertExists()

            compose.runOnIdle { remount.intValue++ }
            compose.waitUntil(5000) { shown == "主动展示" && paused }
            assertTrue(openThemes(context, owner).snapshot().bodyFollowPaused)
            compose.onNodeWithTag("body-mood-resume").performClick()
            compose.waitUntil(5000) { shown == "信号设计" && !paused }
            assertFalse(store.snapshot().bodyFollowPaused)
            assertEquals(manual, store.snapshot().expression)
            assertEquals(bodyRevision, body.snapshot().revision)
        } finally {
            File(context.filesDir, "orbis-themes/$owner").deleteRecursively()
            File(context.filesDir, "orbis-activities/$owner").deleteRecursively()
        }
    }

    @Test fun continuousThresholdMaturesWithoutNewEventAndResetsAfterDipOrLeavingForeground() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        val owner = UUID.randomUUID().toString()
        val conversation = UUID.randomUUID().toString()
        val body = OrbisBody.open(context, owner)
        val store = openThemes(context, owner)
        lateinit var testLifecycle: LifecycleRegistry
        val lifecycleOwner = object : LifecycleOwner {
            override val lifecycle: Lifecycle get() = testLifecycle
        }
        compose.runOnUiThread {
            testLifecycle = LifecycleRegistry(lifecycleOwner).apply { currentState = Lifecycle.State.RESUMED }
        }
        try {
            body.define(BodyDefinition(dimensions = listOf(BodyDimension("signal", "合成信号",
                baseline = 0.0, maxDelta = 100.0, halfLifeMinutes = 1440.0)),
                rules = listOf(BodyRule("raise", mapOf("signal" to 80.0)),
                    BodyRule("lower", mapOf("signal" to -100.0)))), 0, "define")
            body.activate(1, "activate")
            body.setRunning(true)
            fun publish(name: String, expression: Boolean): ThemeRef {
                val draft = store.write(themeJson.encodeToString(ThemePackage(name = name,
                    expression = if (expression) ThemeExpression() else null)))
                val version = store.publish(draft.id, draft.revision)
                return ThemeRef(version.id, version.revision)
            }
            val base = publish("等待中的原设计", false)
            val automatic = publish("连续过线设计", true)
            val manual = publish("立即主动展示", true)
            store.confirm(base)
            store.allowMoodEffects(true)
            fun bind(holdMs: Long) = store.configureBodyFollow(true,
                listOf(ThemeBodyBinding("held-signal", "signal", 50.0, automatic, holdMs = holdMs)),
                store.snapshot().bodyFollow.revision, bodyThemeSample(conversation, body.viewSnapshot(), true))
            bind(2000)
            val shown = AtomicReference<String?>()
            val watchMatureDesign = AtomicBoolean(false)
            val unrelatedDraftChangedDisplay = AtomicBoolean(false)
            val hostFocused = AtomicBoolean(true)
            val dialogVisible = mutableStateOf(false)
            compose.setContent {
                CompositionLocalProvider(LocalSettings provides Settings(), LocalLifecycleOwner provides lifecycleOwner) {
                    MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                        AssistantThemeProvider(owner, conversation, bodyEnabled = true) {
                            val name = LocalChatTheme.current?.body?.name
                            val focused = LocalWindowInfo.current.isWindowFocused
                            SideEffect {
                                shown.set(name)
                                hostFocused.set(focused)
                                if (watchMatureDesign.get() && name != "连续过线设计") unrelatedDraftChangedDisplay.set(true)
                            }
                            Column { Text("设计：$name"); BodyMoodControls() }
                            if (dialogVisible.value) Dialog(onDismissRequest = { dialogVisible.value = false }) {
                                Text("身体面板失焦探针")
                            }
                        }
                    } }
                }
            }
            fun assertBase() = compose.runOnIdle { assertEquals("等待中的原设计", shown.get()) }
            compose.waitUntil(5000) { shown.get() == "等待中的原设计" }
            body.event(conversation, "raise", 0, true, "first-raise")
            Thread.sleep(1000)
            assertBase()
            body.event(conversation, "lower", 0, true, "dip")
            Thread.sleep(1200)
            assertBase()
            body.event(conversation, "raise", 0, true, "second-raise")
            Thread.sleep(1000)
            assertBase() // Time before the dip must not be added to this new interval.
            val revisionBeforeDeadline = body.snapshot().revision
            compose.waitUntil(5000) { shown.get() == "连续过线设计" }
            assertEquals("Deadline is a read-only projection, not a new body event",
                revisionBeforeDeadline, body.snapshot().revision)
            assertNull(store.snapshot().expression)
            watchMatureDesign.set(true)
            store.write(themeJson.encodeToString(ThemePackage(name = "不相关草稿")))
            Thread.sleep(1200)
            compose.runOnIdle {
                watchMatureDesign.set(false)
                assertFalse("An unrelated draft must not flash a mature expression back to base",
                    unrelatedDraftChangedDisplay.get())
                assertEquals("连续过线设计", shown.get())
            }

            // A real dialog removes focus from the chat window. Freeze the drawn design;
            // after focus returns, a fresh still-matching sample may retain that same design.
            watchMatureDesign.set(true)
            unrelatedDraftChangedDisplay.set(false)
            compose.runOnIdle { dialogVisible.value = true }
            compose.waitUntil(5000) { !hostFocused.get() }
            Thread.sleep(2200)
            compose.runOnIdle { dialogVisible.value = false }
            compose.waitUntil(5000) { hostFocused.get() }
            Thread.sleep(1000)
            compose.runOnIdle {
                watchMatureDesign.set(false)
                assertFalse("Opening and closing a dialog must not flash the drawn expression",
                    unrelatedDraftChangedDisplay.get())
                assertEquals("连续过线设计", shown.get())
            }

            // A new rule revision starts a fresh hold. Background time cannot satisfy it.
            bind(2000)
            compose.waitUntil(5000) { shown.get() == "等待中的原设计" }
            Thread.sleep(500)
            compose.runOnUiThread { testLifecycle.currentState = Lifecycle.State.CREATED }
            Thread.sleep(2200)
            compose.runOnUiThread { testLifecycle.currentState = Lifecycle.State.RESUMED }
            Thread.sleep(1000)
            assertBase()
            compose.waitUntil(5000) { shown.get() == "连续过线设计" }

            // A long pending automatic rule never delays an explicit AI expression.
            bind(20_000)
            compose.waitUntil(5000) { shown.get() == "等待中的原设计" }
            store.setExpression(manual, bodySample = bodyThemeSample(conversation, body.viewSnapshot(), true))
            compose.waitUntil(5000) { shown.get() == "立即主动展示" }
            compose.onNodeWithTag("body-mood-return").performClick()
            compose.waitUntil(5000) { shown.get() == "等待中的原设计" }
            assertTrue(store.snapshot().bodyFollowPaused)
            store.setExpression(manual, bodySample = bodyThemeSample(conversation, body.viewSnapshot(), true))
            compose.waitUntil(5000) { shown.get() == "立即主动展示" }
            assertTrue("Manual display must not resume automatic following", store.snapshot().bodyFollowPaused)
        } finally {
            compose.runOnUiThread { testLifecycle.currentState = Lifecycle.State.DESTROYED }
            File(context.filesDir, "orbis-themes/$owner").deleteRecursively()
            File(context.filesDir, "orbis-activities/$owner").deleteRecursively()
        }
    }

}
