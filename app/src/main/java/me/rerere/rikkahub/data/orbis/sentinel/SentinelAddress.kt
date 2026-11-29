package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.Serializable

/** Presentation only: never changes a destination, trigger, observed fact or frozen outbox. */
@Serializable
data class SentinelAddressSettings(val enabled: Boolean = false, val name: String = "")

fun validateSentinelAddress(name: String, allowEmpty: Boolean = false) {
    require((allowEmpty && name.isEmpty() || name.isNotBlank()) &&
        name.codePointCount(0, name.length) <= 40 &&
        name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
        "invalid_sentinel_custom_address"
    }
}

fun sentinelAddress(rule: OrbisSentinelRule?, settings: SentinelAddressSettings): String =
    rule?.customAddress ?: if (settings.enabled) settings.name else "用户"

/** Only authored notification templates are substituted; stored originals stay exact. */
fun renderSentinelAddressTemplate(text: String, address: String): String =
    if (address == "用户") text else text.replace("用户", address)
