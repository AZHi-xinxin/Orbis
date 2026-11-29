package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test

class OrbisRouteThemeTest {
    @Test fun allBackgroundPagesUseSelectionButConversationRoutesRetainTheirOwner() {
        val a = Assistant(name = "A"); val b = Assistant(name = "B")
        val settings = Settings(assistantId = a.id, assistants = listOf(a, b))
        for (route in listOf(Screen.Setting, Screen.OrbisGroups, Screen.OrbisPhone, Screen.OrbisMemoryAtlas,
            Screen.SettingProvider, Screen.SettingSpeech)) assertEquals(a.id.toString(), orbisRouteThemeOwner(route, settings))
        val route = Screen.OrbisConversationTools(b.id.toString(), "conversation")
        assertEquals(b.id.toString(), orbisRouteThemeOwner(route, settings))
        assertNull(orbisRouteThemeOwner(route, settings.copy(assistants = listOf(a))))
        assertNull(orbisRouteThemeOwner(Screen.Setting, settings.copy(init = true)))
        assertNull(orbisRouteThemeOwner(Screen.Setting, settings.copy(assistants = listOf(a,a))))
    }
}
