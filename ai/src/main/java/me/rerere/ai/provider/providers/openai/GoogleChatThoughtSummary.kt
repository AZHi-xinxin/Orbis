package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val GOOGLE_THOUGHT_SUMMARY_MODELS = setOf(
    "gemini-3.8-flash",
    "gemini-4-argon",
    "gemini-4-carbon",
    "gemini-4-neon",
)

/** Request provider-generated summaries without changing official Gemini thinking levels. */
internal fun googleChatThoughtSummary(payload: JsonObject, baseUrl: String): JsonObject {
    val url = baseUrl.toHttpUrlOrNull() ?: return payload
    val modelId = (payload["model"] as? JsonPrimitive)?.contentOrNull
    if (url.scheme != "https" || url.host != "generativelanguage.googleapis.com" || url.port != 443 ||
        modelId !in GOOGLE_THOUGHT_SUMMARY_MODELS) return payload
    val effort = payload["reasoning_effort"]
    val level = if (effort == null) null else when (effort) {
        JsonPrimitive("minimal"), JsonPrimitive("low") -> "low"
        JsonPrimitive("medium") -> "medium"
        JsonPrimitive("high") -> "high"
        else -> return payload // Preserve unsupported explicit controls for upstream validation.
    }
    fun objectOrEmpty(parent: JsonObject, key: String): JsonObject? =
        if (key in parent) parent[key] as? JsonObject else JsonObject(emptyMap())
    val extra = objectOrEmpty(payload, "extra_body") ?: return payload
    val google = objectOrEmpty(extra, "google") ?: return payload
    val thinking = objectOrEmpty(google, "thinking_config") ?: return payload
    if (level != null && ("thinking_level" in thinking || "thinking_budget" in thinking)) return payload
    val updated = thinking.toMutableMap().apply {
        putIfAbsent("include_thoughts", JsonPrimitive(true))
        if (level != null) put("thinking_level", JsonPrimitive(level))
    }
    return JsonObject(payload.toMutableMap().apply {
        if (level != null) remove("reasoning_effort")
        put("extra_body", JsonObject(extra + ("google" to JsonObject(google +
            ("thinking_config" to JsonObject(updated))))))
    })
}
