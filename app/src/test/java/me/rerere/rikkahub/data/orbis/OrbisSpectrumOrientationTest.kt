package me.rerere.rikkahub.data.orbis

import android.content.pm.ActivityInfo
import org.junit.Assert.*
import org.junit.Test

/** Verifies spectrum.orientation prompt validation and pre-roaming host orientation preservation. */
class OrbisSpectrumOrientationTest {
    @Test fun parseOrientationPromptAcceptsOnlyThreeExactValues() {
        assertEquals(OrbisSpectrumOrientation.LANDSCAPE, parseSpectrumOrientationPrompt("landscape"))
        assertEquals(OrbisSpectrumOrientation.PORTRAIT, parseSpectrumOrientationPrompt("portrait"))
        assertEquals(OrbisSpectrumOrientation.AUTO, parseSpectrumOrientationPrompt("auto"))

        listOf(null, "", "LANDSCAPE", "Portrait", "Auto", " landscape", "landscape ", "sensor", "reverse", "0:1").forEach {
            assertNull("Expected rejection for $it", parseSpectrumOrientationPrompt(it))
        }
    }

    @Test fun switchesManualOrientationsAndRestoresPreRoamingOrientationOnAutoAndExit() {
        var current = ActivityInfo.SCREEN_ORIENTATION_USER
        val writes = mutableListOf<Int>()
        val controller = OrbisSpectrumOrientationController(
            canApply = { true },
            readOrientation = { current },
            writeOrientation = { next ->
                writes += next
                current = next
                true
            },
        )

        // Manual landscape captures original USER orientation once
        assertTrue(controller.apply(OrbisSpectrumOrientation.LANDSCAPE))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, current)

        // Switching to portrait preserves the original pre-roaming USER orientation
        assertTrue(controller.apply(OrbisSpectrumOrientation.PORTRAIT))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, current)

        // Auto restores the exact pre-roaming orientation (USER, not hardcoded UNSPECIFIED)
        assertTrue(controller.apply(OrbisSpectrumOrientation.AUTO))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, current)

        // Re-entering landscape then leaving roaming restores pre-roaming orientation
        assertTrue(controller.apply(OrbisSpectrumOrientation.LANDSCAPE))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, current)
        controller.restore()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, current)
        assertEquals(
            listOf(
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_USER,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_USER,
            ),
            writes,
        )

        // Idempotent restore and closed rejection after leaving roaming
        controller.restore()
        assertEquals(5, writes.size)
        assertFalse(controller.apply(OrbisSpectrumOrientation.LANDSCAPE))
        assertEquals(5, writes.size)
    }

    @Test fun untouchedSessionOrInitialAutoNeverWritesHostOrientation() {
        val current = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val writes = mutableListOf<Int>()
        val controller = OrbisSpectrumOrientationController(
            canApply = { true },
            readOrientation = { current },
            writeOrientation = { writes += it; true },
        )

        // Auto before any manual override succeeds cleanly without redundant Activity write
        assertTrue(controller.apply(OrbisSpectrumOrientation.AUTO))
        controller.restore()
        assertTrue(writes.isEmpty())
    }

    @Test fun unavailableOrFailingHostReturnsFalseWithoutMarkingOverridden() {
        var available = false
        var allowWrite = false
        val writes = mutableListOf<Int>()
        val controller = OrbisSpectrumOrientationController(
            canApply = { available },
            readOrientation = { ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED },
            writeOrientation = {
                if (!allowWrite) throw IllegalStateException("blocked")
                writes += it
                true
            },
        )

        assertFalse(controller.apply(OrbisSpectrumOrientation.LANDSCAPE))
        available = true
        assertFalse(controller.apply(OrbisSpectrumOrientation.LANDSCAPE))
        // Because write failed, restore does not attempt to overwrite host orientation
        controller.restore()
        assertTrue(writes.isEmpty())
    }

    @Test fun exitPromptAcceptsOnlyExactMarkerAndChromeScriptHandlesCutoutsCleanly() {
        assertTrue(parseSpectrumExitPrompt("1"))
        listOf(null, "", "0", "true", " 1", "1 ").forEach {
            assertFalse("Expected rejection for $it", parseSpectrumExitPrompt(it))
        }

        val noCutout = formatSpectrumHostChromeScript(0, 0, 0, 0, showExitHint = true)
        assertTrue(noCutout.contains("spectrum.exit"))
        assertTrue(noCutout.contains("↑ 点击这里退出漫游"))
        assertTrue(noCutout.contains("if(true&&"))
        assertFalse(noCutout.contains("header,.mobile header{top:"))

        val leftAndTopCutout = formatSpectrumHostChromeScript(40, 0, 0, 36, showExitHint = false)
        assertTrue(leftAndTopCutout.contains("if(false&&"))
        assertTrue(leftAndTopCutout.contains("top:46px!important"))
        assertTrue(leftAndTopCutout.contains("44px"))
    }
}
