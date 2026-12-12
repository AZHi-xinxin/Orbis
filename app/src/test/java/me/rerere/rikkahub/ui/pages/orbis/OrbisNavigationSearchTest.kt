package me.rerere.rikkahub.ui.pages.orbis

import com.lover.connect.BridgeSection
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.theme.themeLauncherCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisNavigationSearchTest {
    private val azhi = Assistant(id = Uuid.parse("11111111-1111-1111-1111-111111111111"), name = "阿止")
    private val other = Assistant(id = Uuid.parse("22222222-2222-2222-2222-222222222222"), name = "小星")
    private val convId = "33333333-3333-3333-3333-333333333333"

    private fun settings(init: Boolean = false) = Settings(
        init = init,
        assistantId = azhi.id,
        assistants = listOf(azhi, other),
    )

    @Test
    fun catalog_hasUniqueIds_andCoversAllToolsAndPhoneSections() {
        val entries = buildOrbisNavigationCatalog(
            settings = settings(),
            ownerAssistantId = azhi.id.toString(),
            conversationId = convId,
            consultationVisible = false,
        )
        assertEquals(entries.size, entries.map { it.id }.distinct().size)
        assertTrue(entries.all { it.title.isNotBlank() && it.subtitle.isNotBlank() && it.breadcrumb.isNotBlank() })

        // Every OrbisToolDestination is indexed
        val ids = entries.map { it.id }.toSet()
        OrbisToolDestination.entries.forEach { dest ->
            assertTrue("Missing tool destination ${dest.name}", "tool_${dest.name.lowercase()}" in ids)
        }
        // Every themeLauncherCatalog item is indexed
        themeLauncherCatalog.keys.forEach { key ->
            assertTrue("Missing launcher tool $key", "tool_${key.lowercase()}" in ids)
        }
        // Every BridgeSection is indexed with direct route
        BridgeSection.entries.forEach { section ->
            val item = entries.firstOrNull { it.id == "phone_${section.name.lowercase()}" }
            assertNotNull("Missing phone section ${section.name}", item)
            assertEquals(
                OrbisNavigationDestination.Route(Screen.OrbisPhoneSection(section.name)),
                item!!.destination,
            )
        }
        // Consultation hidden when flag is false
        assertFalse(entries.any { it.id == "core_consultation" })
    }

    @Test
    fun consultationEntry_onlyAppearsWhenExplicitlyVisible() {
        val visible = buildOrbisNavigationCatalog(
            settings = settings(),
            ownerAssistantId = azhi.id.toString(),
            conversationId = convId,
            consultationVisible = true,
        )
        val item = visible.firstOrNull { it.id == "core_consultation" }
        assertNotNull(item)
        assertEquals(OrbisNavigationDestination.Route(Screen.OrbisConsultation), item!!.destination)
    }

    @Test
    fun searchRanking_findsCoreSettingsToolsAndAliasesDirectly() {
        val entries = buildOrbisNavigationCatalog(
            settings = settings(),
            ownerAssistantId = azhi.id.toString(),
            conversationId = convId,
        )

        // Exact & alias lookups
        val dsHits = searchOrbisNavigationTargets(entries, "ds 思考")
        assertEquals("assistant_ds_reasoning_filter", dsHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.AssistantRequest(azhi.id.toString())),
            dsHits.first().destination,
        )

        val fenceHits = searchOrbisNavigationTargets(entries, "位置围栏")
        assertEquals("phone_location", fenceHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.OrbisPhoneSection("LOCATION")),
            fenceHits.first().destination,
        )

        val miHealthHits = searchOrbisNavigationTargets(entries, "小米健康")
        assertEquals("tool_human_health", miHealthHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.OrbisToolTarget("HUMAN_HEALTH", azhi.id.toString(), convId)),
            miHealthHits.first().destination,
        )

        val wakeHits = searchOrbisNavigationTargets(entries, "语音唤醒")
        assertEquals("setting_voice_wake", wakeHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.OrbisSettingTarget(OrbisSettingsTarget.VOICE_WAKE, azhi.id.toString(), convId)),
            wakeHits.first().destination,
        )

        val diyHits = searchOrbisNavigationTargets(entries, "聊天背景")
        assertEquals("appearance_diy", diyHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.OrbisAppearance(azhi.id.toString())),
            diyHits.first().destination,
        )

        val recallHits = searchOrbisNavigationTargets(entries, "ai 撤回")
        assertEquals("assistant_local_tools", recallHits.first().id)
        assertEquals(
            OrbisNavigationDestination.Route(Screen.AssistantLocalTool(azhi.id.toString())),
            recallHits.first().destination,
        )

        val stHits = searchOrbisNavigationTargets(entries, "st 星盘")
        assertTrue(stHits.any { it.id == "setting_connections_hub" })

        val emptyHits = searchOrbisNavigationTargets(entries, "   ")
        assertEquals(entries.size, emptyHits.size)

        val noHits = searchOrbisNavigationTargets(entries, "不存在的神秘设置xyz999")
        assertTrue(noHits.isEmpty())
    }

    @Test
    fun missingExplicitOwner_neverFallsBackToAnotherAssistant() {
        val deletedId = "99999999-9999-9999-9999-999999999999"
        val entries = buildOrbisNavigationCatalog(
            settings = settings(),
            ownerAssistantId = deletedId,
            conversationId = convId,
        )
        // Assistant-scoped settings and tools fail closed (destination = null)
        val dsItem = entries.first { it.id == "assistant_ds_reasoning_filter" }
        assertNull(dsItem.destination)
        assertNotNull(dsItem.unavailableReason)

        val healthItem = entries.first { it.id == "tool_human_health" }
        assertNull(healthItem.destination)

        val workshopItem = entries.first { it.id == "tool_image_workshop" }
        assertNull(workshopItem.destination)

        // Global tools & system settings remain available
        val workspaceItem = entries.first { it.id == "tool_workspace" }
        assertEquals(OrbisNavigationDestination.Route(Screen.Workspaces), workspaceItem.destination)

        val providerItem = entries.first { it.id == "setting_provider" }
        assertEquals(OrbisNavigationDestination.Route(Screen.SettingProvider), providerItem.destination)
    }

    @Test
    fun generalNavigation_withoutExplicitOwner_usesGlobalAssistantAndGeneralToolRoute() {
        val entries = buildOrbisNavigationCatalog(
            settings = settings(),
            ownerAssistantId = null,
            conversationId = null,
        )
        val healthItem = entries.first { it.id == "tool_human_health" }
        assertEquals(
            OrbisNavigationDestination.Route(Screen.OrbisToolTarget("HUMAN_HEALTH")),
            healthItem.destination,
        )
        val dsItem = entries.first { it.id == "assistant_ds_reasoning_filter" }
        assertEquals(
            OrbisNavigationDestination.Route(Screen.AssistantRequest(azhi.id.toString())),
            dsItem.destination,
        )
    }

    @Test
    fun settingsDeepLinkHelpers_preserveLegacyBehaviorAndResolveNewTargets() {
        assertEquals(0, orbisSettingsInitialItem(false))
        assertEquals(1, orbisSettingsInitialItem(true))

        assertEquals(0, orbisSettingsInitialItem(false, OrbisSettingsTarget.CONNECTIONS))
        assertEquals(1, orbisSettingsInitialItem(false, OrbisSettingsTarget.SOUP_DM))
        assertEquals(2, orbisSettingsInitialItem(false, OrbisSettingsTarget.THINKING_TRANSLATION))
        assertEquals(3, orbisSettingsInitialItem(false, OrbisSettingsTarget.VOICE_WAKE))
        assertEquals(4, orbisSettingsInitialItem(false, OrbisSettingsTarget.DATA))
        assertEquals(5, orbisSettingsInitialItem(false, OrbisSettingsTarget.VERSION_UPDATE))
        assertEquals(1, orbisSettingsInitialItem(true, "unknown"))

        assertEquals(setOf(OrbisSettingsTarget.CONNECTION), orbisSettingsExpandedSections(false, null))
        assertEquals(setOf(OrbisSettingsTarget.CONNECTION, OrbisSettingsTarget.MCP), orbisSettingsExpandedSections(true, null))
        assertEquals(setOf(OrbisSettingsTarget.SPEECH), orbisSettingsExpandedSections(false, OrbisSettingsTarget.VOICE_WAKE))
        assertEquals(setOf(OrbisSettingsTarget.DISPLAY), orbisSettingsExpandedSections(false, OrbisSettingsTarget.THINKING_TRANSLATION))
        assertEquals(setOf(OrbisSettingsTarget.ADVANCED), orbisSettingsExpandedSections(false, OrbisSettingsTarget.VERSION_UPDATE))
    }

    @Test
    fun routeThemeOwner_respectsExplicitAssistantOnNewRoutes() {
        val s = settings()
        assertEquals(other.id.toString(), orbisRouteThemeOwner(Screen.OrbisToolTarget("PET", other.id.toString(), convId), s))
        assertEquals(other.id.toString(), orbisRouteThemeOwner(Screen.OrbisSettingTarget("speech", other.id.toString(), convId), s))
        assertEquals(other.id.toString(), orbisRouteThemeOwner(Screen.OrbisAppearance(other.id.toString()), s))
        // Deleted explicit owner never borrows global assistant's theme
        val missing = "99999999-9999-9999-9999-999999999999"
        assertNull(orbisRouteThemeOwner(Screen.OrbisToolTarget("PET", missing, convId), s))
        assertNull(orbisRouteThemeOwner(Screen.OrbisSettingTarget("speech", missing, convId), s))
        assertNull(orbisRouteThemeOwner(Screen.OrbisAppearance(missing), s))
        // General routes fall back to global assistant when initialized
        assertEquals(azhi.id.toString(), orbisRouteThemeOwner(Screen.OrbisToolTarget("PET"), s))
        assertEquals(azhi.id.toString(), orbisRouteThemeOwner(Screen.OrbisAppearance(null), s))
    }
}
