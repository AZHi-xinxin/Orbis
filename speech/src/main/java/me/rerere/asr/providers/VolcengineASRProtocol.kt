package me.rerere.asr.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRVoiceTurn
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** V3 binary framing and full-result decoding, shared by dictation and voice mode. */
internal object VolcengineASRProtocol {
    fun request(provider: ASRProviderSetting.Volcengine): ByteArray = buildJsonObject {
        putJsonObject("user") { put("uid", "rikkahub") }
        putJsonObject("audio") {
            put("format", "pcm")
            put("codec", "raw")
            put("rate", 16000)
            put("bits", 16)
            put("channel", 1)
            if (provider.language.isNotBlank()) put("language", provider.language)
        }
        putJsonObject("request") {
            put("model_name", "bigmodel")
            put("enable_itn", true)
            put("enable_punc", true)
            put("show_utterances", true)
            put("result_type", "full")
            // Second-pass recognition enables VAD and marks its finalized sentences definite=true.
            put("enable_nonstream", true)
            put("end_window_size", provider.silenceDurationMs.coerceIn(300, 5000))
        }
    }.toString().toByteArray(Charsets.UTF_8)

    fun initialFrame(provider: ASRProviderSetting.Volcengine): ByteArray = frame(1, 0, 1, 1, gzip(request(provider)))
    fun audioFrame(pcm: ByteArray, last: Boolean = false): ByteArray = frame(2, if (last) 2 else 0, 0, 0, pcm)

    private fun frame(type: Int, flags: Int, serialization: Int, compression: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0x11, ((type shl 4) or flags).toByte(), ((serialization shl 4) or compression).toByte(), 0) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array() + payload

    data class Response(val result: JsonObject?, val isLast: Boolean, val error: String? = null)

    fun decode(data: ByteArray): Response {
        require(data.size >= 4) { "ASR response header is truncated" }
        val headerSize = (data[0].toInt() and 15) * 4
        require((data[0].toInt() ushr 4) == 1 && headerSize >= 4 && headerSize <= data.size) { "Invalid ASR response header" }
        val type = (data[1].toInt() and 255) ushr 4
        val flags = data[1].toInt() and 15
        val compression = data[2].toInt() and 15
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN).apply { position(headerSize) }
        fun readInt(): Int {
            require(buffer.remaining() >= 4) { "ASR response is truncated" }
            return buffer.int
        }
        require(type == 9 || type == 15) { "Unsupported ASR response type: $type" }
        val code = if (type == 15) readInt() else 0
        val sequence = if (type == 9 && flags and 1 != 0) readInt() else 0
        if (type == 9 && flags and 4 != 0) readInt() // Optional event number.
        val size = readInt()
        require(size >= 0 && size <= buffer.remaining()) { "Invalid ASR payload size" }
        var payload = ByteArray(size).also { buffer.get(it) }
        payload = when (compression) {
            0 -> payload
            1 -> GZIPInputStream(payload.inputStream()).use { it.readBytes() }
            else -> error("Unsupported ASR compression: $compression")
        }
        val text = payload.toString(Charsets.UTF_8)
        if (type == 15) return Response(null, true, "ASR error $code: $text")
        val json = if (text.isBlank()) null else Json.parseToJsonElement(text).jsonObject
        return Response(json?.get("result")?.jsonObject, flags and 2 != 0 || sequence < 0)
    }

    // A full response replaces the preceding preview. Only join segments within this packet.
    fun transcript(result: JsonObject?): String? {
        val full = result?.get("text")?.jsonPrimitive?.contentOrNull
        if (!full.isNullOrBlank()) return full
        val segments = result?.get("utterances")?.jsonArray ?: return full
        if (segments.isEmpty()) return full
        return buildString {
            for (segment in segments) {
                append(segment.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: return null)
            }
        }
    }

    fun voiceTurn(
        current: ASRVoiceTurn,
        result: JsonObject?,
        text: String? = transcript(result),
    ): ASRVoiceTurn {
        if (result == null || current.isComplete) return current
        val segments = result["utterances"]?.jsonArray
        val first = segments?.firstOrNull()?.jsonObject
        // A definite prefix can be followed by a partial sentence in the same full response.
        val definite = !segments.isNullOrEmpty() && segments.all {
            it.jsonObject["definite"]?.jsonPrimitive?.booleanOrNull == true
        }
        if (text.isNullOrBlank() && !definite) return current
        val id = current.itemId ?: "volc:${first?.get("start_time")?.jsonPrimitive?.contentOrNull ?: "0"}"
        val startMs = first?.get("start_time")?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
        val turn = current.started(id, startMs)
        if (!definite || text == null) return turn
        val endMs = segments?.lastOrNull()?.jsonObject?.get("end_time")?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
        return turn.stopped(id, endMs).completed(id, text)
    }

    private fun gzip(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(data) }
        return output.toByteArray()
    }
}
