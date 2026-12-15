package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.UIMessagePart
import java.util.Locale

const val ST_VIDEO_CONTRACT_VERSION = "st-video/1"
const val ST_VIDEO_MODE_RESPONSES_VIDEO_READ = "responses_video_read"
const val ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO = "google_inline_video"
val ST_VIDEO_SUPPORTED_MODES: Set<String> = setOf(
    ST_VIDEO_MODE_RESPONSES_VIDEO_READ,
    ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO,
)
const val ORBIS_ST_VIDEO_WIRE_KEY = "orbis_st_video_wire_v1"
const val ORBIS_ST_VIDEO_MIME_KEY = "mime_type"
const val ORBIS_ST_VIDEO_MAX_BYTES_KEY = "max_bytes"
const val ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES = 14_680_064L
const val ORBIS_ST_VIDEO_FALLBACK_CAPTION = "[视频]"

data class StVideoCapability(
    val contract: String,
    val mode: String,
    val mimeTypes: Set<String>,
    val maxBytes: Long,
    val maxDurationMs: Long,
    val maxPixels: Long,
    val maxPerTurn: Int,
    val audio: Boolean,
) {
    val isResponsesVideoRead: Boolean
        get() = mode == ST_VIDEO_MODE_RESPONSES_VIDEO_READ

    val isGoogleInlineVideo: Boolean
        get() = mode == ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO

    fun isCompatible(): Boolean =
        contract == ST_VIDEO_CONTRACT_VERSION &&
            mode in ST_VIDEO_SUPPORTED_MODES &&
            mimeTypes.isNotEmpty() &&
            maxBytes > 0L &&
            maxDurationMs > 0L &&
            maxPixels > 0L &&
            maxPerTurn >= 1
}

private val stVideoDirectoryJson = Json { ignoreUnknownKeys = true }

/**
 * Parses authenticated `GET /v1/models` JSON and extracts exact alias -> [StVideoCapability]
 * declarations matching `st-video/1` with supported modes (`responses_video_read` or `google_inline_video`).
 * Missing, malformed, or mismatched entries are ignored fail-closed.
 */
fun parseStVideoCapabilitiesFromModelsJson(body: String): Map<String, StVideoCapability> {
    val root = runCatching { stVideoDirectoryJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        ?: return emptyMap()
    val data = root["data"] as? JsonArray ?: return emptyMap()
    val result = linkedMapOf<String, StVideoCapability>()
    for (element in data) {
        val entry = element as? JsonObject ?: continue
        val id = (entry["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: continue
        val raw = entry["st_video"] as? JsonObject ?: continue
        val parsed = parseSingleStVideoCapability(raw) ?: continue
        result[id] = parsed
    }
    return result
}

private fun parseSingleStVideoCapability(obj: JsonObject): StVideoCapability? {
    fun reqStr(key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    fun reqLong(key: String): Long? =
        (obj[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0L }

    fun reqInt(key: String): Int? =
        (obj[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }

    fun reqBool(key: String): Boolean? =
        (obj[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    val contract = reqStr("contract") ?: return null
    val mode = reqStr("mode") ?: return null
    val rawMimes = obj["mime_types"] as? JsonArray ?: return null
    val mimeTypes = linkedSetOf<String>()
    for (item in rawMimes) {
        val mime = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.startsWith("video/") && it.length in 7..64 } ?: return null
        mimeTypes.add(mime)
    }
    val maxBytes = reqLong("max_bytes") ?: return null
    val maxDurationMs = reqLong("max_duration_ms") ?: return null
    val maxPixels = reqLong("max_pixels") ?: return null
    val maxPerTurn = reqInt("max_per_turn") ?: return null
    val audio = reqBool("audio") ?: return null

    val cap = StVideoCapability(
        contract = contract,
        mode = mode,
        mimeTypes = mimeTypes,
        maxBytes = maxBytes,
        maxDurationMs = maxDurationMs,
        maxPixels = maxPixels,
        maxPerTurn = maxPerTurn,
        audio = audio,
    )
    return cap.takeIf { it.isCompatible() }
}

internal fun UIMessagePart.Video.isStVideoWirePart(): Boolean =
    (metadata?.get(ORBIS_ST_VIDEO_WIRE_KEY) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

internal fun UIMessagePart.Video.stVideoWireMimeType(): String? =
    (metadata?.get(ORBIS_ST_VIDEO_MIME_KEY) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

internal fun UIMessagePart.Video.stVideoWireMaxBytes(): Long {
    val raw = (metadata?.get(ORBIS_ST_VIDEO_MAX_BYTES_KEY) as? JsonPrimitive)
        ?.takeUnless { it.isString }?.longOrNull
    return (raw ?: ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES).coerceIn(1L, ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES)
}
