package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val EXPLICIT_NON_GOOGLE_HOSTS = setOf(
    "api.openai.com",
    "api.deepseek.com",
    "api.anthropic.com",
    "api.mistral.ai",
    "api.moonshot.cn",
    "api.x.ai",
    "api.groq.com",
    "dashscope.aliyuncs.com",
    "ark.cn-beijing.volces.com",
    "open.bigmodel.cn",
    "api.xiaomimimo.com",
    "token-plan-cn.xiaomimimo.com",
    "chat.intern-ai.org.cn",
)

private val GEMINI_MODEL_TOKEN = Regex("""(^|[-_])gemini([-_.\d]|$)""")

/**
 * Matches explicit Google / Gemini OpenAI-compatible targets (official Google / Vertex endpoints or
 * explicit Gemini model slugs on third-party relays, including `customBody` model overrides), while
 * excluding explicit non-Google hosts and OpenAI fine-tuned user suffixes (`ft:<base>:<org>:<suffix>:<id>`).
 */
internal fun isGoogleOpenAICompatibleTarget(host: String, effectiveModelId: String): Boolean {
    val normalizedHost = host.trim().lowercase()
    if (normalizedHost == "generativelanguage.googleapis.com" ||
        normalizedHost == "aiplatform.googleapis.com" ||
        normalizedHost.endsWith(".aiplatform.googleapis.com") ||
        normalizedHost.endsWith("-aiplatform.googleapis.com")
    ) {
        return true
    }
    if (normalizedHost in EXPLICIT_NON_GOOGLE_HOSTS ||
        normalizedHost.endsWith(".openai.com") ||
        normalizedHost.endsWith(".openai.azure.com")
    ) {
        return false
    }
    return isExplicitGeminiModelId(effectiveModelId)
}

internal fun isExplicitGeminiModelId(modelId: String): Boolean {
    val raw = modelId.trim().lowercase()
    if (raw.isEmpty()) return false
    if (raw.startsWith("ft:")) {
        val base = raw.split(':').getOrNull(1).orEmpty().substringAfterLast('/')
        return GEMINI_MODEL_TOKEN.containsMatchIn(base)
    }
    val slug = raw.substringBefore(':').substringAfterLast('/')
    return GEMINI_MODEL_TOKEN.containsMatchIn(slug)
}

/**
 * Sanitizes OpenAI `tools[].function.parameters` JSON Schema for Google / Gemini OpenAI-compatible
 * relays (e.g. MMDB-PG -> Google Playground RPC):
 * - Removes empty string `""` elements from schema-level `"enum"` arrays (`enum[i]: cannot be empty`).
 * - Omits `"enum"` if no non-empty values remain after stripping empty strings.
 * - Traverses only schema positions, leaving property names and literal values (`default`, `example`, etc.) untouched.
 */
internal fun JsonElement.forGoogleOpenAICompatibleToolParameters(): JsonElement =
    sanitizeSchemaObject(this)

private fun sanitizeSchemaObject(element: JsonElement): JsonElement {
    val obj = element as? JsonObject ?: return element
    return buildJsonObject {
        for ((key, value) in obj) {
            when (key) {
                "enum" -> {
                    if (value is JsonArray) {
                        val filtered = value.filterNot { it is JsonPrimitive && it.isString && it.content.isEmpty() }
                        if (filtered.isNotEmpty()) {
                            put(key, JsonArray(filtered))
                        }
                    } else {
                        put(key, value)
                    }
                }
                "properties", "\$defs", "definitions", "patternProperties", "dependentSchemas" -> {
                    if (value is JsonObject) {
                        put(key, buildJsonObject {
                            for ((propName, propSchema) in value) {
                                put(propName, sanitizeSchemaObject(propSchema))
                            }
                        })
                    } else {
                        put(key, value)
                    }
                }
                "additionalProperties", "unevaluatedProperties" -> {
                    if (value is JsonObject) {
                        put(key, sanitizeSchemaObject(value))
                    } else {
                        put(key, value)
                    }
                }
                "items", "not", "if", "then", "else", "contains", "propertyNames" -> {
                    when (value) {
                        is JsonObject -> put(key, sanitizeSchemaObject(value))
                        is JsonArray -> put(key, JsonArray(value.map(::sanitizeSchemaObject)))
                        else -> put(key, value)
                    }
                }
                "prefixItems", "anyOf", "oneOf", "allOf" -> {
                    if (value is JsonArray) {
                        put(key, JsonArray(value.map(::sanitizeSchemaObject)))
                    } else {
                        put(key, value)
                    }
                }
                else -> put(key, value)
            }
        }
    }
}
