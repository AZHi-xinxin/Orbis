package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic local preferences only: no account, real SettingsStore or model requests. */
@RunWith(AndroidJUnit4::class)
class AiModelTimelinePreferencesDeviceTest {
    @get:Rule val compose = createShellComposeRule()
    private var observation by mutableStateOf(false)
    private var timeline by mutableStateOf(false)
    private var parentWrites = 0
    private var childWrites = 0

    private fun show(enabled: Boolean = true, width: Int = 390, fontScale: Float = 1f) {
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                OrbisVisualTheme(darkTheme = false) {
                    Box(Modifier.requiredWidth(width.dp).requiredHeight(540.dp)) {
                        OrbisChatPreferencesGrid(
                            display = DisplaySetting(), startNew = false, enabled = enabled,
                            onStartNew = {}, onToggle = { _, _ -> }, onLongTextThreshold = {}, onVolumeRatio = {},
                            suggestionsEnabled = true, onSuggestionsChange = {},
                            observationEnabled = observation,
                            onObservationChange = { observation = it; parentWrites++ },
                            modelTimelineAwareness = timeline,
                            onModelTimelineAwarenessChange = { timeline = it; childWrites++ },
                        )
                    }
                }
            }
        }
    }

    private fun reveal(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("orbis-chat-preferences-grid").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    @Test fun childIsDirectlyBelowParentAndOffByDefault() {
        show()
        reveal(CHILD).assertIsOff().assertIsNotEnabled().assertIsDisplayed()
        val child = compose.onNodeWithTag(CHILD).fetchSemanticsNode().boundsInRoot
        val parent = compose.onNodeWithTag(PARENT).fetchSemanticsNode().boundsInRoot
        assertTrue(child.top >= parent.bottom)
        assertEquals(parent.left, child.left, 1f)
        assertEquals(parent.right, child.right, 1f)
        compose.runOnIdle { assertEquals(0, parentWrites); assertEquals(0, childWrites) }
    }

    @Test fun disablingParentPreservesChildChoiceAndReenablingRestoresAvailability() {
        observation = true
        show()
        reveal(CHILD).performClick().assertIsOn()
        compose.runOnIdle { assertTrue(observation); assertTrue(timeline); assertEquals(1, childWrites) }
        reveal(PARENT).performClick().assertIsOff()
        reveal(CHILD).assertIsOn().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertTrue(timeline); assertEquals(1, childWrites); assertEquals(1, parentWrites) }
        reveal(PARENT).performClick().assertIsOn()
        reveal(CHILD).assertIsEnabled().assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertTrue(observation); assertFalse(timeline); assertEquals(2, childWrites) }
    }

    @Test fun pendingSaveDisablesBothControlsWithoutChangingTheirValues() {
        observation = true
        timeline = true
        show(enabled = false)
        reveal(PARENT).assertIsOn().assertIsNotEnabled().performTouchInput { click() }
        reveal(CHILD).assertIsOn().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(0, parentWrites); assertEquals(0, childWrites) }
    }

    @Test fun narrowLargeTextKeepsChildAndEndOfGridReachable() {
        observation = true
        show(width = 320, fontScale = 1.6f)
        reveal(CHILD).assertIsDisplayed().assertIsEnabled().performClick().assertIsOn()
        reveal("chat-preferences-end").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, childWrites); assertEquals(0, parentWrites) }
    }

    private companion object {
        const val PARENT = "chat-preference-observation"
        const val CHILD = "chat-preference-model-timeline"
    }
}
