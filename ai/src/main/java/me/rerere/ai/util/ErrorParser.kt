package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response

class HttpException(
    message: String,
    val code: String? = null,
    val errorType: String? = null,
    /** Actual transport status, not a provider business code or text parsed from its message. */
    val httpStatus: Int? = null,
    /** Finite request-field identity only; never an upstream message, value or JSON path. */
    val rejectedParameter: String? = null,
    /** Parsed only from the exact ST pre-generation busy contract, never free-form prose. */
    val gatewayBusyBeforeGeneration: Boolean = false,
    /** Bounded numeric Retry-After seconds parsed from response header, if present. */
    val retryAfterSeconds: Long? = null,
    /** True when response headers positively identify a StillerBrain gateway response. */
    val isStGatewayResponse: Boolean = false,
    /** Independent veto for conflicting status fields or a response that already contains output. */
    internal val blocksKeyFailover: Boolean = false,
) : RuntimeException(message)

/** Parses positive integer Retry-After seconds in [1, 600]; ignores HTTP dates or malformed values. */
fun parseRetryAfterSeconds(headerValue: String?): Long? {
    val parsed = headerValue?.trim()?.toLongOrNull() ?: return null
    return parsed.takeIf { it in 1L..600L }
}

private val ST_GATEWAY_RESPONSE_HEADERS = setOf(
    "x-st-turn-control",
    "x-st-image-files",
    "x-st-usage-id",
    "x-st-attachment-data-projection",
    "x-st-thread-recovery",
)

internal fun Response.hasStGatewayHeader(): Boolean =
    headers.names().any { it.lowercase() in ST_GATEWAY_RESPONSE_HEADERS }

/**
 * Bounded UTF-8 error-body read (<= 64 KiB) that works across both RealResponseBody and synthetic
 * interceptor bodies without allocating unbounded memory.
 */
internal fun Response.readBoundedErrorBodyUtf8(maxBytes: Long = 65_536L): String? {
    return runCatching {
        val source = this.body.source()
        if (source.request(maxBytes + 1)) return@runCatching null
        source.buffer.readUtf8().takeIf { it.isNotBlank() }
    }.getOrNull()
}

private val statusFields = listOf("code", "type", "status", "status_code")

private fun JsonObject.hasConflictingStatus(): Boolean = statusFields.any {
    (this[it] as? JsonPrimitive)?.contentOrNull.isConflictingNonQuotaCodeOrStatus()
}

/** Keep the provider identity together. A conflicting outer status can veto a retry. */
internal fun JsonElement.providerErrorOrNull(outer: JsonObject? = null): HttpException? {
    val root = this as? JsonObject ?: return parseRecognizedOpenAIErrorDetail()
    val body = if (root["type"] == JsonPrimitive("response.failed")) {
        root["response"] as? JsonObject ?: root
    } else root
    val error = body["error"] as? JsonObject ?: body["detail"] as? JsonObject ?: body
    val detail = body.parseRecognizedOpenAIErrorDetail()
    val code = (error["code"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val type = (error["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (error["status"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val message = detail?.message ?: code ?: type ?: return null
    val identified = detail?.code != null || detail?.errorType != null
    val directStatus = if (error === body || error["message"] is JsonPrimitive) type else null
    return HttpException(
        message = message.take(MAX_ERROR_MESSAGE_LENGTH),
        code = if (identified) detail.code else code,
        errorType = if (identified) detail.errorType ?: directStatus?.takeIf { detail.code == code } else type,
        rejectedParameter = detail?.rejectedParameter,
        gatewayBusyBeforeGeneration = detail?.gatewayBusyBeforeGeneration == true,
        blocksKeyFailover = outer?.hasConflictingStatus() == true || root.hasConflictingStatus() || body.hasConflictingStatus() ||
            error.hasConflictingStatus() || (body["output"] as? JsonArray)?.isNotEmpty() == true,
    )
}

internal fun parseBoundedStructuredError(response: Response?): HttpException? {
    val text = response?.readBoundedErrorBodyUtf8() ?: return null
    return runCatching { Json.parseToJsonElement(text).providerErrorOrNull() }.getOrNull()
}

/**
 * Inspects a non-streaming HTTP 200 JSON payload for an embedded non-null `error` envelope BEFORE
 * parsing `choices`/`output`, so upstream/ST HTTP 200 error bodies throw a structured [HttpException]
 * preserving `error.type` (including `stiller_gateway_error`) and `error.code` even when `message`
 * is absent. When [hasValidOutput] is true (non-empty `choices`/`output` already present), returns
 * null so valid responses are preserved without replaying to another key.
 */
internal fun JsonObject.embeddedHttp200ErrorOrNull(
    response: Response,
    hasValidOutput: Boolean = false,
): HttpException? {
    if (hasValidOutput) return null
    val errElement = this["error"] ?: return null
    if (errElement is JsonNull) return null
    if (errElement is JsonPrimitive && errElement.contentOrNull.isNullOrBlank()) return null
    val detail = providerErrorOrNull()
    return HttpException(
        message = detail?.message ?: errElement.toString().take(MAX_ERROR_MESSAGE_LENGTH),
        code = detail?.code,
        errorType = detail?.errorType,
        blocksKeyFailover = detail?.blocksKeyFailover == true,
        httpStatus = response.code,
        rejectedParameter = detail?.rejectedParameter,
        gatewayBusyBeforeGeneration = detail?.gatewayBusyBeforeGeneration == true,
        retryAfterSeconds = parseRetryAfterSeconds(response.header("Retry-After")),
        isStGatewayResponse = response.hasStGatewayHeader(),
    )
}

private val diagnosticRequestParameters = setOf(
    "model", "messages", "max_tokens", "max_completion_tokens", "temperature", "top_p", "top_k",
    "stream", "stream_options", "enable_thinking", "thinking_budget", "reasoning_effort",
    "tools", "tool_choice", "response_format", "stop", "frequency_penalty", "presence_penalty",
    "seed", "n",
)

/** Reused at persistence / clipboard boundaries. Never infer a field from free-form error prose. */
fun safeRejectedParameter(value: String?): String? = value?.takeIf { it in diagnosticRequestParameters }

private fun JsonObject.rejectedRequestParameter(): String? =
    listOf("param", "parameter").firstNotNullOfOrNull { key ->
        safeRejectedParameter((this[key] as? JsonPrimitive)?.contentOrNull)
    }

private const val MAX_ERROR_DEPTH = 16
private const val MAX_ERROR_MESSAGE_LENGTH = 2000
private const val MAX_ERROR_ARRAY_ITEMS = 3

private val PRIMARY_ENVELOPE_KEYS = listOf("error", "errors", "detail")
private val TEXT_FIELD_KEYS = listOf("message", "msg", "description")
private val SUPPLEMENTAL_DETAIL_KEYS = listOf("details", "fieldViolations")

private data class RecognizedParse(
    val message: String,
    val code: String? = null,
    val errorType: String? = null,
    val rejectedParameter: String? = null,
    val gatewayBusyBeforeGeneration: Boolean = false,
    val sawGenerationStartedTrue: Boolean = false,
)

/**
 * Extracts bounded, human-readable error details ONLY from recognized error envelope / message /
 * validation field paths (`error`, `errors`, `detail`, `details`, `message`, `msg`, `description`,
 * FastAPI `loc`+`msg`, Google RPC `fieldViolations`). Returns null rather than stringifying unknown
 * objects, booleans, nulls, empty strings, or unverified diagnostic payloads.
 */
fun JsonElement.parseRecognizedOpenAIErrorDetail(maxLength: Int = MAX_ERROR_MESSAGE_LENGTH): HttpException? =
    parseRecognizedErrorDetail(allowRootPrimitive = false, maxLength = maxLength)

private fun JsonElement.parseRecognizedErrorDetail(
    allowRootPrimitive: Boolean,
    maxLength: Int = MAX_ERROR_MESSAGE_LENGTH,
): HttpException? = extractRecognizedDetail(
    element = this,
    remainingDepth = MAX_ERROR_DEPTH,
    inEnvelope = allowRootPrimitive,
)?.let { detail ->
    val bounded = normalizeErrorMessage(detail.message, maxLength)
    if (bounded.isEmpty()) null else HttpException(
        message = bounded,
        code = detail.code,
        errorType = detail.errorType,
        rejectedParameter = detail.rejectedParameter,
        gatewayBusyBeforeGeneration = detail.gatewayBusyBeforeGeneration,
    )
}

private fun extractRecognizedDetail(
    element: JsonElement,
    remainingDepth: Int,
    inEnvelope: Boolean,
): RecognizedParse? {
    if (remainingDepth <= 0) return null
    return when (element) {
        is JsonObject -> {
            // Try primary envelopes first, skipping null/boolean/unrecognized siblings so later keys still apply.
            val primaryEnvelope = PRIMARY_ENVELOPE_KEYS.firstNotNullOfOrNull { key ->
                element[key]?.let { child ->
                    extractRecognizedDetail(child, remainingDepth - 1, inEnvelope = true)
                }
            }
            if (primaryEnvelope != null) {
                return element.mergeRecognizedMetadata(primaryEnvelope)
            }

            // Try structured FastAPI validation entry (loc + msg) or Google fieldViolations (field + description).
            val structuredEntry = element.extractStructuredViolation()
            if (structuredEntry != null) {
                return element.mergeRecognizedMetadata(structuredEntry)
            }

            val primaryText = TEXT_FIELD_KEYS.firstNotNullOfOrNull { key ->
                element[key]?.let { child ->
                    extractRecognizedDetail(child, remainingDepth - 1, inEnvelope = true)
                }
            }
            val supplemental = SUPPLEMENTAL_DETAIL_KEYS.firstNotNullOfOrNull { key ->
                element[key]?.let { child ->
                    extractRecognizedDetail(child, remainingDepth - 1, inEnvelope = true)
                }
            }

            val chosen = when {
                primaryText != null && supplemental != null -> {
                    val primaryMsg = primaryText.message.trim()
                    val suppMsg = supplemental.message.trim()
                    val combinedMsg = when {
                        suppMsg.isEmpty() || primaryMsg.contains(suppMsg) -> primaryMsg
                        suppMsg.contains(primaryMsg) -> suppMsg
                        else -> "$primaryMsg ($suppMsg)"
                    }
                    // Keep machine identity strictly from primaryText; supplemental details are display-only.
                    primaryText.copy(
                        message = combinedMsg,
                        sawGenerationStartedTrue = primaryText.sawGenerationStartedTrue || supplemental.sawGenerationStartedTrue,
                    )
                }
                primaryText != null -> primaryText
                supplemental != null -> RecognizedParse(
                    message = supplemental.message,
                    sawGenerationStartedTrue = supplemental.sawGenerationStartedTrue,
                )
                else -> null
            } ?: return null

            element.mergeRecognizedMetadata(chosen)
        }

        is JsonArray -> {
            if (element.isEmpty() || remainingDepth <= 1) return null
            val anyGenStartedInArray = element.any { item ->
                (item as? JsonObject)?.get("generation_started") == JsonPrimitive(true)
            }
            val extracted = element.mapNotNull { item ->
                extractRecognizedDetail(item, remainingDepth - 1, inEnvelope = inEnvelope)
            }
            if (extracted.isEmpty()) return null
            val messages = extracted.mapNotNull { it.message.trim().takeIf(String::isNotEmpty) }.distinct()
            if (messages.isEmpty()) return null
            val joined = if (messages.size > MAX_ERROR_ARRAY_ITEMS) {
                messages.take(MAX_ERROR_ARRAY_ITEMS).joinToString("; ") + "; ..."
            } else {
                messages.joinToString("; ")
            }
            val sawGenStarted = anyGenStartedInArray || extracted.any { it.sawGenerationStartedTrue }
            if (element.size == 1 && extracted.size == 1) {
                val single = extracted.single()
                RecognizedParse(
                    message = joined,
                    code = single.code,
                    errorType = single.errorType,
                    rejectedParameter = single.rejectedParameter,
                    gatewayBusyBeforeGeneration = !sawGenStarted && single.gatewayBusyBeforeGeneration,
                    sawGenerationStartedTrue = sawGenStarted,
                )
            } else {
                // Multi-item arrays aggregate display text only; never synthesize machine identity across items.
                RecognizedParse(
                    message = joined,
                    sawGenerationStartedTrue = sawGenStarted,
                )
            }
        }

        is JsonPrimitive -> {
            if (!inEnvelope || !element.isString) return null
            val content = element.content.trim()
            if (content.isEmpty()) null else RecognizedParse(content)
        }
    }
}

private fun JsonObject.extractStructuredViolation(): RecognizedParse? {
    val msg = (this["msg"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    if (msg != null && this["loc"] is JsonArray) {
        val locPath = formatFastApiLoc(this["loc"] as JsonArray)
        val combined = if (locPath.isNotEmpty()) "$locPath: $msg" else msg
        return RecognizedParse(combined)
    }
    val field = (this["field"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    val description = (this["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    if (field != null && description != null) {
        return RecognizedParse("$field: $description")
    }
    return null
}

private fun formatFastApiLoc(loc: JsonArray): String {
    val sb = StringBuilder()
    for (segment in loc) {
        val primitive = segment as? JsonPrimitive ?: continue
        if (primitive.isString) {
            val part = primitive.content.trim()
            if (part.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(part)
        } else {
            val index = primitive.intOrNull ?: continue
            sb.append('[').append(index).append(']')
        }
    }
    return sb.toString()
}

private fun RecognizedParse.hasMachineIdentity(): Boolean =
    code != null || errorType != null || rejectedParameter != null || gatewayBusyBeforeGeneration

private fun JsonObject.mergeRecognizedMetadata(child: RecognizedParse): RecognizedParse {
    val ownGenStarted = this["generation_started"] == JsonPrimitive(true)
    val effectiveGenStarted = ownGenStarted || child.sawGenerationStartedTrue
    if (child.hasMachineIdentity()) {
        // Select machine identity as a single coherent source; never backfill missing fields from outer envelopes.
        return child.copy(
            gatewayBusyBeforeGeneration = !effectiveGenStarted && child.gatewayBusyBeforeGeneration,
            sawGenerationStartedTrue = effectiveGenStarted,
        )
    }
    val ownCode = (this["code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val ownType = (this["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
    val ownBusy = this["type"] == JsonPrimitive("stiller_gateway_error") &&
        this["code"] == JsonPrimitive("human_turn_in_progress") &&
        this["retry_class"] == JsonPrimitive("busy_before_generation") &&
        this["generation_started"] == JsonPrimitive(false)
    return RecognizedParse(
        message = child.message,
        code = ownCode,
        errorType = ownType,
        rejectedParameter = rejectedRequestParameter(),
        gatewayBusyBeforeGeneration = !effectiveGenStarted && ownBusy,
        sawGenerationStartedTrue = effectiveGenStarted,
    )
}

private fun normalizeErrorMessage(raw: String, maxLength: Int): String {
    val trimmed = raw.trim()
    if (trimmed.length <= maxLength) return trimmed
    if (maxLength <= 3) return trimmed.take(maxLength)
    return trimmed.take(maxLength - 3).trimEnd() + "..."
}

fun JsonElement.parseErrorDetail(): HttpException {
    parseRecognizedErrorDetail(allowRootPrimitive = true)?.let { return it }
    return parseLegacyErrorDetail()
}

private fun JsonElement.parseLegacyErrorDetail(): HttpException {
    return when (this) {
        is JsonObject -> {
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                val detail = this[foundField]!!.parseLegacyErrorDetail()
                // Keep machine-readable failure identity separate from display text. A user's
                // prose containing an error-code name must never authorize an automatic retry.
                HttpException(
                    message = detail.message.orEmpty(),
                    code = detail.code ?: (this["code"] as? JsonPrimitive)?.contentOrNull,
                    errorType = detail.errorType ?: (this["type"] as? JsonPrimitive)?.contentOrNull,
                    rejectedParameter = detail.rejectedParameter ?: rejectedRequestParameter(),
                    gatewayBusyBeforeGeneration = detail.gatewayBusyBeforeGeneration ||
                        (this["type"] == JsonPrimitive("stiller_gateway_error") &&
                            this["code"] == JsonPrimitive("human_turn_in_progress") &&
                            this["retry_class"] == JsonPrimitive("busy_before_generation") &&
                            this["generation_started"] == JsonPrimitive(false)),
                )
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this))
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array")
            } else {
                // 递归解析数组的第一个元素
                this.first().parseLegacyErrorDetail()
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容
            HttpException(this.jsonPrimitive.content)
        }

        else -> {
            // 其他情况，序列化整个元素
            HttpException(Json.encodeToString(JsonElement.serializer(), this))
        }
    }
}
