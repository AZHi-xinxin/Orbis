package me.rerere.rikkahub.data.orbis.sentinel.lc

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.HostUserAddress
import org.junit.Assert.*
import org.junit.Test

class LcHostUserAddressTest {
    private val config = LC_TEST_CONFIG.copy(prompt = null, useLegacyFormatter = true)
    private val address = HostUserAddress("昕昕")

    @Test fun legacyAppTemplateUsesAddressWithoutChangingApplicationName() {
        val payload = lcTestPayload(type = "app_timeout", overrides = mapOf("app_label" to JsonPrimitive("用户与人类阅读器")))
        val event = validateLcAlert(payload, config, LC_TEST_NOW).event!!
        assertTrue(lcAlertText(event, config, address)!!.contains("昕昕在同一个应用「用户与人类阅读器」"))
        assertTrue(lcAlertText(event, config)!!.contains("用户在同一个应用"))
    }

    @Test fun externalObservationAndCustomPromptAreNeverSubstituted() {
        val content = "人类与用户是画面上的两个字段"
        val event = validateLcAlert(lcTestPayload(overrides = mapOf("message" to JsonPrimitive(content))), config, LC_TEST_NOW).event!!
        assertTrue(lcAlertText(event, config, address)!!.contains(content))
        assertEquals(content, lcAlertText(event, config.copy(prompt = content), address))
    }

    @Test fun changedAddressCannotReplayOrRewriteReservedEvent() {
        val storage = LcTestStorage(); val store = storage.store()
        val payload = lcTestPayload(type = "night_usage")
        val first = store.reserve(payload, "rule", LC_TEST_TARGET, config, LC_TEST_NOW, address)
        assertEquals(LcAlertDecisionKind.RESERVED, first.kind)
        val before = storage.raw
        val again = store.reserve(payload, "rule", LC_TEST_TARGET, config, LC_TEST_NOW + 1, HostUserAddress("新称呼"))
        assertEquals(LcAlertDecisionKind.DUPLICATE, again.kind)
        assertEquals(first.reservation, again.reservation); assertEquals(before, storage.raw)
        assertTrue(first.reservation!!.text.contains("昕昕仍在使用"))
    }
}
