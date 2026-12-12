package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasBootstrapPhase
import me.rerere.rikkahub.data.orbis.integration.OrbisConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisConnectionsPresentationTest {
    private val active = OrbisConnectionState(loaded = true, enabled = true, configured = true)

    @Test fun oldDisplaySettingsKeepNavigationAndNewPreferenceSurvivesRoundTrip() {
        val old = Json.decodeFromString<DisplaySetting>("""{"showTokenUsage":false,"userNickname":"本机昵称"}""")
        assertFalse(old.orbisChatDockHidden)
        val saved = Json.decodeFromString<DisplaySetting>(Json.encodeToString(old.copy(orbisChatDockHidden = true)))
        assertTrue(saved.orbisChatDockHidden)
        assertFalse(saved.showTokenUsage)
        assertEquals("本机昵称", saved.userNickname)
        assertEquals(old, saved.copy(orbisChatDockHidden = false))
    }

    @Test fun enabledFlagWithoutLoadedCredentialsNeverCountsAsEnabled() {
        listOf(
            active.copy(loaded = false), active.copy(configured = false),
            active.copy(enabled = false), active.copy(error = "synthetic-read-error"),
        ).forEach { assertFalse(orbisConnectionStatus(it).enabled) }
        assertTrue(orbisConnectionStatus(active).enabled)
    }

    @Test fun uncertainOrRevokedAtlasStateOverridesStaleActiveConnection() {
        listOf(OrbisAtlasBootstrapPhase.PENDING, OrbisAtlasBootstrapPhase.REVOKING,
            OrbisAtlasBootstrapPhase.REVOKED, OrbisAtlasBootstrapPhase.UNREADABLE).forEach { phase ->
            assertFalse("$phase must not advertise enabled", orbisConnectionStatus(active, phase).enabled)
        }
        assertEquals("待确认", orbisConnectionStatus(active, OrbisAtlasBootstrapPhase.PENDING).label)
        assertEquals("已撤销", orbisConnectionStatus(active, OrbisAtlasBootstrapPhase.REVOKED).label)
        assertEquals("待处理", orbisConnectionStatus(active, OrbisAtlasBootstrapPhase.UNREADABLE).label)
    }
}
