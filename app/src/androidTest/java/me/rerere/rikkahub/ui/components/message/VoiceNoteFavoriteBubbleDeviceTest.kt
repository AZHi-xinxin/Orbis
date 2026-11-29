package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.model.OrbisChatFlowSettings
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.voiceNotePlaybackKey
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The real shared main/drawer rows and menu; synthetic saver, no media/network/database writes. */
@RunWith(AndroidJUnit4::class)
class VoiceNoteFavoriteBubbleDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private val audio = UIMessagePart.Audio("file:///synthetic/voice.wav",
        orbisVoiceNoteMetadata("合成转写不应成为收藏标题", durationMs = 2200, noteId = "favorite-synthetic-note"))
    private val tool = UIMessagePart.Tool("synthetic-call", "orbis_voice_note", "{}", listOf(audio))
    private val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool),
        createdAt = LocalDateTime(2026, 11, 29, 8, 9))
    private val current = mutableStateOf(original)
    private val visible = mutableStateOf(true)
    private val preferences = ReadOnlyPreferences()
    private var played = 0

    private fun show(saver: suspend (UIMessagePart.Audio, String, String) -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "orbis_voice_note_played" && mode == Context.MODE_PRIVATE)
                return preferences
            }
            override fun getFilesDir(): File = error("Rendering/fake favorite must not open media storage")
        }
        val settings = Settings(displaySetting = DisplaySetting(showUserAvatar = false,
            showModelIcon = false, showDateTimeInMessage = false,
            orbisAppearance = OrbisAppearance(floatingStars = false,
                chatFlow = OrbisChatFlowSettings(enabled = false))))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalContext provides context, LocalSettings provides settings,
                LocalActivityResultRegistryOwner provides compose.activity,
                LocalNavController provides Navigator(mutableListOf()), LocalOrbisDeepSeekStyle provides false,
                LocalDensity provides Density(density.density, 1.6f)) {
                MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                    Column(Modifier.requiredWidth(320.dp)) {
                        if (visible.value) OrbisVoiceNoteRows(current.value,
                            checkNotNull(current.value.parts.orbisVoiceNoteDisplay()), null, null, false, false,
                            onPlayed = { played++ }, saveFavorite = saver, renderParts = {})
                    }
                } }
            }
        }
    }

    private fun openMenu() = compose.onNodeWithText("▂ ▄ ▆ ▃ ▅").performTouchInput { longClick() }
    private fun favorite() { openMenu(); compose.onNodeWithTag("orbis-voice-favorite-action").performClick() }
    private fun awaitFeedback(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(text).assertIsDisplayed()
    }
    private fun assertUnchanged() {
        compose.runOnIdle {
            assertEquals(original, current.value)
            assertEquals(0, preferences.writes)
            assertEquals(0, played)
        }
        compose.onNodeWithTag("orbis-voice-note-unheard", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun explicitFavoriteUsesIoAndMessageTimeAndDuplicateHasItsOwnFeedback() {
        val calls = AtomicInteger()
        val request = AtomicReference<Triple<UIMessagePart.Audio, String, String>>()
        show { value, key, title ->
            check(Looper.myLooper() != Looper.getMainLooper()) { "Favorite IO must not run on Main" }
            request.set(Triple(value, key, title))
            calls.incrementAndGet() == 1
        }
        compose.waitForIdle()
        assertEquals(0, calls.get())
        openMenu()
        compose.onNodeWithTag("orbis-voice-favorite-action").assertIsDisplayed()
        assertEquals(0, calls.get())
        compose.onNodeWithTag("orbis-voice-favorite-action").performClick()
        compose.waitUntil(5_000) { calls.get() == 1 }
        awaitFeedback("已收藏，可在星河音乐 → 语音条收藏 → 我收藏的语音条查看")
        assertEquals(audio, request.get().first)
        assertEquals(audio.voiceNotePlaybackKey(original.id.toString(), "0:0"), request.get().second)
        assertEquals("语音条 2026-11-29 08:09", request.get().third)
        assertUnchanged()
        capture("voice-favorite-saved.png")
        favorite()
        compose.waitUntil(5_000) { calls.get() == 2 }
        awaitFeedback("已收藏过这条语音，可在星河音乐 → 语音条收藏 → 我收藏的语音条查看")
        assertUnchanged()
    }

    @Test fun failedSaveShowsSafeFeedbackAndExplicitRetryCanSucceed() {
        val calls = AtomicInteger()
        show { _, _, _ ->
            if (calls.incrementAndGet() == 1) throw IOException("/private/synthetic-name.wav secret=synthetic")
            true
        }
        favorite()
        compose.waitUntil(5_000) { calls.get() == 1 }
        awaitFeedback("收藏未完成：未能保存本机语音副本，请确认原语音文件仍在并稍后重试。")
        compose.onNodeWithText("synthetic-name", substring = true).assertDoesNotExist()
        assertUnchanged()
        favorite()
        compose.waitUntil(5_000) { calls.get() == 2 }
        awaitFeedback("已收藏，可在星河音乐 → 语音条收藏 → 我收藏的语音条查看")
        assertUnchanged()
    }

    @Test fun busyActionCannotRepeatAndLeavingTheBubbleCancelsWithoutFalseSuccess() {
        val calls = AtomicInteger()
        val cancelled = AtomicBoolean()
        show { _, _, _ ->
            calls.incrementAndGet()
            try { awaitCancellation() } finally { cancelled.set(true) }
        }
        favorite()
        compose.waitUntil(5_000) { calls.get() == 1 }
        compose.onNodeWithTag("orbis-voice-favorite-progress").assertIsDisplayed()
        openMenu()
        compose.onNodeWithTag("orbis-voice-favorite-action").assertIsNotEnabled()
        assertEquals(1, calls.get())
        compose.runOnIdle { visible.value = false }
        compose.waitUntil(5_000) { cancelled.get() }
        compose.runOnIdle { visible.value = true }
        compose.onNodeWithTag("orbis-voice-favorite-feedback").assertDoesNotExist()
        compose.onNodeWithTag("orbis-voice-favorite-progress").assertDoesNotExist()
        assertEquals(1, calls.get())
        assertUnchanged()
    }

    private fun capture(name: String) {
        val bitmap = compose.onNodeWithTag("orbis-voice-note").captureToImage().asAndroidBitmap()
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "voice-favorite-previews")
        check(root.mkdirs() || root.isDirectory)
        File(root, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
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
        override fun edit(): SharedPreferences.Editor { writes++; error("Favorite must not mark a voice note heard") }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
