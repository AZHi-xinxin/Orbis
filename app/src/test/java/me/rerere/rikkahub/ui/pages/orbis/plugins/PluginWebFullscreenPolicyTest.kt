package me.rerere.rikkahub.ui.pages.orbis.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PluginWebFullscreenPolicyTest {
    @Test
    fun backActionExitsFullscreenFirstBeforeClosingPage() {
        assertEquals(PluginWebBackAction.EXIT_FULLSCREEN, resolvePluginWebBackAction(fullscreen = true))
        assertEquals(PluginWebBackAction.CLOSE_PAGE, resolvePluginWebBackAction(fullscreen = false))
    }

    @Test
    fun jsCannotReTrapUserAfterHumanExitsFullscreen() {
        assertEquals(true, resolvePluginWebJsFullscreenChange(requested = true, humanExitedFullscreen = false))
        assertEquals(false, resolvePluginWebJsFullscreenChange(requested = false, humanExitedFullscreen = false))
        assertNull(resolvePluginWebJsFullscreenChange(requested = true, humanExitedFullscreen = true))
        assertEquals(false, resolvePluginWebJsFullscreenChange(requested = false, humanExitedFullscreen = true))
    }

    @Test
    fun preferenceKeysIsolateOwnerAndPluginIdAndLabelsMatchState() {
        val k1 = pluginWebFullscreenPrefKey("assistant-a", "plugin-1")
        val k2 = pluginWebFullscreenPrefKey("assistant-b", "plugin-1")
        val k3 = pluginWebFullscreenPrefKey("assistant-a", "plugin-2")
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
        assertEquals("fs:assistant-a:plugin-1", k1)
        assertEquals("全屏", pluginWebFullscreenToggleLabel(fullscreen = false))
        assertEquals("退出全屏", pluginWebFullscreenToggleLabel(fullscreen = true))
    }
}
