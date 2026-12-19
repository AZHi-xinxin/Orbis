package me.rerere.rikkahub.ui.pages.orbis

import android.view.ViewGroup
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAspect
import me.rerere.rikkahub.data.orbis.AtlasSpectrumViewPreset
import me.rerere.rikkahub.data.orbis.OrbisAtlasBitmapRenderer
import me.rerere.rikkahub.data.orbis.OrbisAtlasDisplayMode
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMetadata
import me.rerere.rikkahub.data.orbis.resolveSpectrumStarTarget
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Isolated Android 35 real WebView/WebGL2 + native Canvas capture verification for `orbis_atlas_snapshot`.
 * Confirms real `spectrum.html` (1.1.9) renders crisp non-black JPEGs offscreen for both galaxy presets
 * and close-up single-star solar corona views, accepts `orbisOrbit`, and leaves zero leaked views behind.
 */
class OrbisAtlasSnapshotDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<SpectrumOrientationFixtureActivity>()

    private fun syntheticSnapshot(): Atlas.Snapshot {
        val types = listOf("情感", "学习", "规划", "工具")
        val stars = List(24) { i ->
            val day = 1 + (i % 15)
            val hour = 8 + (i % 12)
            Atlas.Star(
                id = (i + 1).toString(16).padStart(64, '0'),
                type = types[i % 4],
                storedAt = "2026-12-${day.toString().padStart(2, '0')}T${hour.toString().padStart(2, '0')}:00:00Z",
            )
        }
        val edges = List(16) { i -> Atlas.Edge(i, (i + 5) % stars.size) }
        return Atlas.Snapshot(
            stars = stars,
            edges = edges,
            generatedAt = "2026-12-16T12:00:00Z",
            truncated = false,
        )
    }

    @Test fun capturesRealWebGlSpectrumSpiralAndStarCloseUpAndCleansUpDecorView() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))

        compose.setContent { Text("capture-host") }
        compose.waitForIdle()

        val activity = compose.activity
        val beforeChildren = AtomicInteger(0)
        compose.runOnUiThread {
            beforeChildren.set((activity.window.decorView as ViewGroup).childCount)
        }

        val snap = syntheticSnapshot()
        val orbit = """{"identity":["我是示例测试星图"],"identityMore":false,"merges":[{"into":0,"t":1765800000000,"count":2}],"transient":[{"t":1765800000000,"expires":1965800000000,"line":"一颗掠过星海的流星。"}]}"""

        // 1. Capture landscape spiral overview with orbit payload
        val spiral = OrbisSpectrumOffscreenCapturer.capture(
            context = context,
            snapshot = snap,
            preset = AtlasSpectrumViewPreset.SPIRAL,
            resolvedStar = null,
            aspect = AtlasSnapshotAspect.LANDSCAPE,
            orbitPayload = orbit,
            activityOverride = activity,
        )
        assertNotNull("Expected non-null WebGL spiral capture", spiral)
        assertEquals(1024, spiral!!.widthPx)
        assertEquals(576, spiral.heightPx)
        assertTrue("Expected real JPEG payload (>5 KB)", spiral.bytes.size > 5_000)
        assertNotNull(OrbisAtlasBitmapRenderer.validateCapturedJpeg(spiral.bytes, 1024, 576))

        // Verify decorView has zero leftover temporary capture views
        val midChildren = AtomicInteger(-1)
        compose.runOnUiThread {
            midChildren.set((activity.window.decorView as ViewGroup).childCount)
        }
        assertEquals(beforeChildren.get(), midChildren.get())

        // 2. Capture 1.1.10 nebula 3D cloud view
        val nebula = OrbisSpectrumOffscreenCapturer.capture(
            context = context,
            snapshot = snap,
            preset = AtlasSpectrumViewPreset.NEBULA,
            resolvedStar = null,
            aspect = AtlasSnapshotAspect.LANDSCAPE,
            orbitPayload = orbit,
            activityOverride = activity,
        )
        assertNotNull("Expected non-null WebGL 1.1.10 nebula capture", nebula)
        assertEquals(1024, nebula!!.widthPx)
        assertEquals(576, nebula.heightPx)
        assertTrue("Expected real JPEG payload (>5 KB)", nebula.bytes.size > 5_000)
        assertNotNull(OrbisAtlasBitmapRenderer.validateCapturedJpeg(nebula.bytes, 1024, 576))
        assertFalse("Nebula preset must differ from spiral overview", spiral.bytes.contentEquals(nebula.bytes))

        // 3. Capture square single-star close-up (情感 / 星焰 solar corona star)
        val starTarget = resolveSpectrumStarTarget(snap, starType = "情感")
        assertNotNull(starTarget)
        val closeUp = OrbisSpectrumOffscreenCapturer.capture(
            context = context,
            snapshot = snap,
            preset = AtlasSpectrumViewPreset.STAR,
            resolvedStar = starTarget,
            aspect = AtlasSnapshotAspect.SQUARE,
            orbitPayload = null,
            activityOverride = activity,
        )
        assertNotNull("Expected non-null WebGL single-star capture", closeUp)
        assertEquals(768, closeUp!!.widthPx)
        assertEquals(768, closeUp.heightPx)
        assertTrue("Expected real JPEG payload (>5 KB)", closeUp.bytes.size > 5_000)
        assertNotNull(OrbisAtlasBitmapRenderer.validateCapturedJpeg(closeUp.bytes, 768, 768))
        assertFalse("Star close-up must differ from spiral overview", spiral.bytes.contentEquals(closeUp.bytes))

        val afterChildren = AtomicInteger(-1)
        compose.runOnUiThread {
            afterChildren.set((activity.window.decorView as ViewGroup).childCount)
        }
        assertEquals(beforeChildren.get(), afterChildren.get())
    }

    @Test fun rendersNativeLocalAtlasGalaxyAndLightweightBitmapsCleanly() {
        val local = localMemoryAtlas(
            List(18) { i ->
                val state = listOf("pinned", "conditional", "static", "paused")[i % 4]
                OrbisMemoryMetadata(
                    id = "mem-$i",
                    state = state,
                    tags = listOf("标签${i % 3}"),
                    createdAt = 1765700000000L + i * 3600_000L,
                    updatedAt = 1765700000000L + i * 3600_000L,
                    revision = 1,
                    deleted = false,
                )
            },
            availableCount = 18,
        )
        val galaxy = OrbisAtlasBitmapRenderer.render(
            graph = local,
            displayMode = OrbisAtlasDisplayMode.GALAXY,
            widthPx = 1024,
            heightPx = 576,
            isLocalStates = true,
        )
        assertEquals(1024, galaxy.widthPx)
        assertEquals(576, galaxy.heightPx)
        assertTrue(galaxy.bytes.size > 4_000)
        assertNotNull(OrbisAtlasBitmapRenderer.validateCapturedJpeg(galaxy.bytes, 1024, 576))

        val light = OrbisAtlasBitmapRenderer.render(
            graph = local,
            displayMode = OrbisAtlasDisplayMode.LIGHTWEIGHT,
            widthPx = 576,
            heightPx = 1024,
            isLocalStates = true,
        )
        assertEquals(576, light.widthPx)
        assertEquals(1024, light.heightPx)
        assertTrue(light.bytes.size > 4_000)
        assertNotNull(OrbisAtlasBitmapRenderer.validateCapturedJpeg(light.bytes, 576, 1024))
    }
}
