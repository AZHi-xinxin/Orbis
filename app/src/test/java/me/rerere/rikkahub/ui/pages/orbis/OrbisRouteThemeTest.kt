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

        // All 10 assistant-scoped settings/detail routes resolve to their explicit assistant owner
        val assistantScoped = listOf(
            Screen.AssistantDetail(b.id.toString()),
            Screen.OrbisAssistantProfile(b.id.toString()),
            Screen.OrbisAssistantTools(b.id.toString(), "reading"),
            Screen.AssistantBasic(b.id.toString()),
            Screen.AssistantPrompt(b.id.toString()),
            Screen.AssistantMemory(b.id.toString()),
            Screen.AssistantRequest(b.id.toString()),
            Screen.AssistantMcp(b.id.toString()),
            Screen.AssistantLocalTool(b.id.toString()),
            Screen.AssistantInjections(b.id.toString()),
        )
        for (scoped in assistantScoped) {
            assertEquals(b.id.toString(), orbisRouteThemeOwner(scoped, settings))
            assertNull(orbisRouteThemeOwner(scoped, settings.copy(assistants = listOf(a))))
        }
    }
}
