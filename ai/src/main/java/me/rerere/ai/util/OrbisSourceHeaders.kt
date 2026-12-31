package me.rerere.ai.util

import me.rerere.ai.provider.TextGenerationParams
import okhttp3.Headers

internal val VALID_ORBIS_WAKE_SOURCES = setOf(
    "human",
    "sentinel",
    "geofence",
    "body_drive",
    "event",
    "voice",
    "hidden_decision",
)

private val ST_USAGE_ID_REGEX = Regex("[0-9a-f]{32}")
private val ORBIS_TURN_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")

internal fun parseStUsageIdHeader(value: String?): String? =
    value?.trim()?.takeIf { ST_USAGE_ID_REGEX.matches(it) }

/** These are routing labels, not identity/authentication. No title, user text or device ID is sent. */
fun TextGenerationParams.orbisSourceHeaders(): Headers {
    val reserved = setOf(
        "x-st-thread-id",
        "x-session-id",
        "x-st-client-id",
        "x-st-request-id",
        "x-st-auto-memory",
        "x-orbis-turn-id",
        "x-orbis-step-index",
        "x-orbis-wake-source",
    )
    val headers = customHeaders.filterNot { it.name.lowercase() in reserved }.toHeaders().newBuilder()
    val thread = orbisConversationId?.takeIf { it.matches(Regex("[A-Za-z0-9_.:/@-]{1,200}")) }
    if (thread != null && !model.modelId.endsWith("--auxiliary-no-memory")) {
        headers.set("X-ST-Thread-ID", "orbis:$thread")
        headers.set("X-ST-Client-ID", "orbis-dev")
        // Fresh 32-char lowercase hex for every provider HTTP dispatch, including continuations/retries.
        headers.set("X-ST-Request-ID", java.util.UUID.randomUUID().toString().replace("-", ""))
        if (skipStAutoMemory) {
            headers.set("X-ST-Auto-Memory", "off")
        }
        orbisTurnId?.trim()?.takeIf { ORBIS_TURN_ID_REGEX.matches(it) }?.let {
            headers.set("X-Orbis-Turn-ID", it)
        }
        orbisStepIndex?.takeIf { it >= 0 }?.let {
            headers.set("X-Orbis-Step-Index", it.toString())
        }
        orbisWakeSource?.trim()?.takeIf { it in VALID_ORBIS_WAKE_SOURCES }?.let {
            headers.set("X-Orbis-Wake-Source", it)
        }
    }
    return headers.build()
}
