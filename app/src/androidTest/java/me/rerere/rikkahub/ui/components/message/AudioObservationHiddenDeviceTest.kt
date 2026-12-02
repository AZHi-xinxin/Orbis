package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Shared native renderers only, with synthetic metadata and no media, provider or database access. */
@RunWith(AndroidJUnit4::class)
class AudioObservationHiddenDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val preferences = ReadOnlyPreferences()
    private fun audio(only: Boolean = false) = UIMessagePart.Audio("file:///synthetic/voice.wav",
        buildJsonObject {
            orbisVoiceNoteMetadata("原 ASR 转写不覆盖", durationMs = 2200, noteId = "hidden-display-test")
                .forEach { (key, value) -> put(key, value) }
            if (only) put("orbis_audio_observation_only", true)
            put("orbis_audio_observation_v1", buildJsonObject {
                put("schema", 1); put("status", "completed"); put("model_name", "合成原声模型名")
                put("observation", "合成声音观察不展示"); put("transcript", "模型另行转写不展示")
            })
        })

    private fun show(content: @Composable () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "orbis_voice_note_played" && mode == Context.MODE_PRIVATE)
                return preferences
            }
            override fun getFilesDir(): File = error("Display must not open audio storage")
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context,
                LocalActivityResultRegistryOwner provides compose.activity, LocalSettings provides Settings()) {
                MaterialTheme { OrbisVisualTheme(darkTheme = false) { content() } }
            }
        }
    }

    @Test fun ordinaryVoiceKeepsWaveAndOriginalTranscriptWithoutObservationDetails() {
        val source = audio()
        val before = source.metadata.toString()
        show { OrbisVoiceNoteBubble(source, "synthetic-message", user = true) }
        compose.onNodeWithTag("orbis-voice-note").assertIsDisplayed()
        compose.onNodeWithText("3″").assertIsDisplayed()
        compose.onNodeWithTag("audio-observation").assertDoesNotExist()
        compose.onNodeWithTag("audio-observation-details").assertDoesNotExist()
        for (text in listOf("合成原声模型名", "合成声音观察不展示", "模型另行转写不展示", "正在分析原声…")) {
            compose.onNodeWithText(text, substring = true).assertDoesNotExist()
        }
        compose.onNodeWithText("▂ ▄ ▆ ▃ ▅").performTouchInput { longClick() }
        compose.onNodeWithText("转文字").performClick()
        compose.onNodeWithText("原 ASR 转写不覆盖").assertIsDisplayed()
        compose.runOnIdle { assertEquals(before, source.metadata.toString()); assertEquals(0, preferences.writes) }
    }

    @Test fun callObservationAudioHasNoBubbleInSharedRendererOrDirectVoiceRenderer() {
        val source = audio(only = true)
        val before = source.metadata.toString()
        show {
            Column {
                Text("已有通话原文")
                MessagePartsBlock(null, MessageRole.USER, null, listOf(source), emptyList(), false)
                OrbisVoiceNoteBubble(source, "synthetic-call-message", user = true)
            }
        }
        compose.onNodeWithText("已有通话原文").assertIsDisplayed()
        compose.onNodeWithTag("orbis-voice-note").assertDoesNotExist()
        compose.onNodeWithTag("audio-observation").assertDoesNotExist()
        compose.onNodeWithText("▂ ▄ ▆ ▃ ▅").assertDoesNotExist()
        compose.runOnIdle { assertEquals(before, source.metadata.toString()); assertEquals(0, preferences.writes) }
    }

    @Test fun callAnalysisSwitchCanBeChangedSeparatelyFromVoiceNotesAndName() {
        val masterChanges = mutableListOf<Boolean>()
        val callChanges = mutableListOf<Boolean>()
        show {
            me.rerere.rikkahub.ui.components.ai.OrbisAudioAnalysisSettingContent(
                enabled = true, available = true, modelName = "合成模型", editable = true, error = null,
                onChange = { masterChanges += it }, speakerNameEnabled = false, speakerName = "", savedSpeakerName = "",
                effectiveSpeakerName = "说话者", onSpeakerNameEnabled = { error("unrelated name switch") },
                onSpeakerNameChange = {}, onSaveSpeakerName = {}, onChooseModel = {},
                callEnabled = true, onCallChange = { callChanges += it })
        }
        compose.onNodeWithTag("call-audio-analysis-switch").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(false), callChanges); assertEquals(emptyList<Boolean>(), masterChanges) }
    }

    @Test fun masterOffDisablesCallSwitchWithoutEnablingAnyAnalysis() {
        show {
            me.rerere.rikkahub.ui.components.ai.OrbisAudioAnalysisSettingContent(
                enabled = false, available = true, modelName = "合成模型", editable = true, error = null,
                onChange = { error("not clicked") }, speakerNameEnabled = false, speakerName = "", savedSpeakerName = "",
                effectiveSpeakerName = "说话者", onSpeakerNameEnabled = {}, onSpeakerNameChange = {}, onSaveSpeakerName = {},
                onChooseModel = {}, callEnabled = true, onCallChange = { error("master off") })
        }
        compose.onNodeWithTag("call-audio-analysis-switch").assertIsNotEnabled()
    }

    private class ReadOnlyPreferences : SharedPreferences {
        var writes = 0
        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getString(key: String?, defValue: String?): String? = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues?.toMutableSet()
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = false
        override fun edit(): SharedPreferences.Editor { writes++; error("Display must not write preferences") }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
