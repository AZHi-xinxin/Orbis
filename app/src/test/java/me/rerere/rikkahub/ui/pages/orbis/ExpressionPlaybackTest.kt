package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test

class ExpressionPlaybackTest {
    @Test fun ViewportClipExcludesChromeWithoutChangingTheAuthoredCoordinateSpace() {
        val clip = expressionViewportClip(400f, 800f, 10f, 70f, 20f, 180f)
        assertEquals(10f, clip.left, 0f); assertEquals(70f, clip.top, 0f)
        assertEquals(380f, clip.right, 0f); assertEquals(620f, clip.bottom, 0f)
        // 50% remains x=200,y=400 in either plane; it is not relative to clip width/height.
        assertTrue(clip.contains(androidx.compose.ui.geometry.Offset(200f, 400f)))
        assertFalse(clip.contains(androidx.compose.ui.geometry.Offset(200f, 30f)))
        val covered = expressionViewportClip(400f, 100f, 0f, 200f, 0f, 200f)
        assertEquals(0f, covered.height, 0f)
    }
    @Test fun onceStopsAndLoopWrapsAtAuthoredDuration() {
        val once = ThemeExpressionPlayback(mode = "once", durationMs = 1000)
        assertEquals(1000L, expressionPlaybackTime(3000, once))
        assertEquals(0L, expressionPlaybackTime(-40, once))
        assertEquals(300L, expressionPlaybackTime(2300, once.copy(mode = "loop")))
        assertEquals(2300L, expressionPlaybackTime(2300, null))
    }
    @Test fun OnceMotionHoldsItsTerminalPositionForBothSceneAndLegacyBackdrop() {
        val playback = ThemeExpressionPlayback(mode = "once", durationMs = 1000)
        val motion = ThemeMotion(durationMs = 1000, alternate = false,
            frames = listOf(ThemeKeyframe(0f), ThemeKeyframe(1f, x = 80f, opacity = .2f)))
        val endpoint = motion.at(expressionMotionTime(expressionPlaybackTime(5000, playback), playback))
        assertEquals(80f, endpoint.x, .1f)
        assertEquals(.2f, endpoint.opacity, .001f)
        assertEquals(500L, expressionMotionTime(500, playback))
        assertEquals(1000L, expressionMotionTime(1000, playback.copy(mode = "loop")))
    }
    @Test fun ReentryRestartsOnlyWhenRequestedAndHiddenRowsDoNotAdvanceTheirDisplayedFrame() {
        for (restart in listOf(false, true)) {
            val playback = ThemeExpressionPlayback(restartOnEnter = restart)
            val head = ExpressionPlayhead()
            assertEquals(0L, head.sample(1000, true, playback))
            assertEquals(500L, head.sample(1500, true, playback))
            assertEquals(0L, head.sample(1800, false, playback))
            assertEquals(if (restart) 0L else 1500L, head.sample(2500, true, playback))
            assertEquals(if (restart) 300L else 1800L, head.sample(2800, true, playback))
        }
    }
    @Test fun ChatRegistryRetainsOnceAcrossLazyDisposalAndResetsOnExpressionChange() {
        val registry = ExpressionPlayheads()
        val effects = ThemeExpression(playback = ThemeExpressionPlayback(mode = "once", durationMs = 1000))
        val head = registry.get("message-a", effects)
        head.sample(100, true, effects.playback)
        head.leave()
        assertSame(head, registry.get("message-a", effects))
        assertEquals(1000L, registry.get("message-a", effects).sample(5000, true, effects.playback))
        assertNotSame(head, registry.get("message-b", effects))
        assertNotSame(head, registry.get("message-a", effects.copy(breathe = true)))
    }
    @Test fun ForegroundReturnCountsAsReentryWithoutResettingOtherMessagesOrLegacyClock() {
        val registry = ExpressionPlayheads()
        val effects = ThemeExpression(playback = ThemeExpressionPlayback(restartOnEnter = true))
        val head = registry.get("message-a", effects)
        head.sample(100, true, effects.playback)
        assertEquals(500L, head.sample(600, true, effects.playback))
        registry.leaveAll()
        assertEquals(0L, head.sample(600, true, effects.playback))
        assertEquals(300L, head.sample(900, true, effects.playback))
        val legacy = ExpressionPlayhead()
        legacy.sample(100, true, null)
        assertEquals(900L, legacy.sample(1000, true, null))
    }
    @Test fun SeededNoiseIsStablePerBucketAndNeverSplitsSupplementaryCodePoints() {
        val noise = ThemeNoiseText(alphabet = "🐈星01", length = 80, seed = 17, refreshMs = 240)
        val first = expressionNoise(noise, 0)
        assertEquals(first, expressionNoise(noise, 239))
        assertNotEquals(first, expressionNoise(noise, 240))
        assertEquals(80, first.codePointCount(0, first.length))
        assertTrue(first.codePoints().allMatch { it in noise.alphabet.codePoints().toArray() })
        val static = noise.copy(refreshMs = 0)
        assertEquals(expressionNoise(static, 0), expressionNoise(static, 20000))
    }
}
