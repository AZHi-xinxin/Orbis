package me.rerere.rikkahub.ui.pages.setting

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ToolTimingPreferencesDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private var timing by mutableStateOf(true)
    private var writes = 0

    private fun show(enabled: Boolean = true) {
        compose.setContent {
            OrbisVisualTheme(darkTheme = false) {
                Box(Modifier.requiredWidth(320.dp).requiredHeight(540.dp)) {
                    OrbisChatPreferencesGrid(
                        display = DisplaySetting(), startNew = false, enabled = enabled,
                        onStartNew = {}, onToggle = { _, _ -> }, onLongTextThreshold = {}, onVolumeRatio = {},
                        suggestionsEnabled = true, onSuggestionsChange = {},
                        observationEnabled = false,
                        toolTimingHintsEnabled = timing,
                        onToolTimingHintsChange = { timing = it; writes++ },
                    )
                }
            }
        }
    }

    private fun reveal(): SemanticsNodeInteraction {
        compose.onNodeWithTag("orbis-chat-preferences-grid").performScrollToNode(hasTestTag(TAG))
        return compose.onNodeWithTag(TAG)
    }

    @Test fun timingCanTurnOffAndOnWhileGlobalObservationIsOff() {
        show()
        reveal().assertIsOn().assertIsEnabled().assertIsDisplayed().performClick().assertIsOff()
        compose.runOnIdle { assertFalse(timing); assertEquals(1, writes) }
        reveal().performClick().assertIsOn()
        compose.runOnIdle { assertTrue(timing); assertEquals(2, writes) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.getExternalFilesDir(null), "dev364-feedback").apply { mkdirs() }
        File(folder, "tool-timing-preference.png").outputStream().use {
            assertTrue(compose.onNodeWithTag("orbis-chat-preferences-grid").captureToImage()
                .asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun savingKeepsTheVisibleChoiceAndBlocksDuplicateWrites() {
        timing = false
        show(enabled = false)
        reveal().assertIsOff().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertFalse(timing); assertEquals(0, writes) }
    }

    private companion object {
        const val TAG = "chat-preference-tool-timing"
    }
}
