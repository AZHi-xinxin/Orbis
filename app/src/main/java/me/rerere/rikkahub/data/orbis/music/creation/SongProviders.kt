package me.rerere.rikkahub.data.orbis.music.creation

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.IOException

internal data class KitsVoice(val id: Long, val title: String, val isUsable: Boolean = false)
internal data class SongRemoteFile(val role: SongFileRole, val url: String)
internal data class KitsJobResult(val id: String, val status: String, val files: List<SongRemoteFile>)
internal class SongProviderHttpError(val status: Int) : IOException("服务返回 HTTP $status")

/** Runs before a durable submission intent; invalid files have made no network request. */
internal fun validateKitsSongSubmission(action: String, source: File, voiceId: Long? = null) {
    require(action in setOf("convert", "separate")) { "不支持的Kits任务" }
    require(source.isFile && source.length() > 0) { "音轨文件为空或不存在" }
    val limit = if(action == "convert") 100L * 1024 * 1024 else 50L * 1024 * 1024
    require(source.length() <= limit) { if(action == "convert") "Kits换声文件需小于100 MB" else "Kits分轨文件需小于50 MB" }
    val ext = source.extension.lowercase()
    require(ext in (if(action == "convert") setOf("wav", "mp3", "flac") else setOf("wav", "webm", "mp3", "flac"))) { "请使用Kits支持的WAV、MP3或FLAC音频" }
    if(action == "convert") require(voiceId != null && voiceId > 0) { "请先选择Kits音色" }
}

internal fun parseKitsSongJob(action: String, value: JsonObject): KitsJobResult {
    val id = value["id"]?.jsonPrimitive?.content?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true }
        ?: error("Kits回执缺少任务ID，提交结果需要人工核对")
    val status = value["status"]?.jsonPrimitive?.content.orEmpty()
    require(status in setOf("running", "success", "error", "cancelled")) { "Kits返回了未知任务状态，请先到官网核对" }
    val files = mutableListOf<SongRemoteFile>()
    fun add(role: SongFileRole, url: String?) { if(!url.isNullOrBlank()) files += SongRemoteFile(role, requireSongDownloadUrl(url).toString()) }
    if(status == "success") {
        if(action == "convert") add(SongFileRole.CONVERTED,
            value["outputFileUrl"]?.jsonPrimitive?.contentOrNull ?: value["lossyOutputFileUrl"]?.jsonPrimitive?.contentOrNull)
        else {
            val stems = value["stemFileUrls"] as? JsonArray ?: value["lossyStemFileUrls"] as? JsonArray ?: JsonArray(emptyList())
            fun stem(instrument: String) = stems.firstOrNull { (it as? JsonObject)?.get("instrument")?.jsonPrimitive?.content == instrument }
                ?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            add(SongFileRole.VOCALS, stem("vocals") ?: value["vocalAudioFileUrl"]?.jsonPrimitive?.contentOrNull
                ?: value["lossyVocalAudioFileUrl"]?.jsonPrimitive?.contentOrNull)
            // Official modern backing field first; retained deprecated field supports older completed jobs.
            add(SongFileRole.BACKING, stem("backing") ?: value["backingAudioFileUrl"]?.jsonPrimitive?.contentOrNull)
        }
    }
    return KitsJobResult(id, status, files.distinct())
}

internal fun requireSongDownloadUrl(value: String): HttpUrl {
    require(value.length <= 8192) { "下载地址过长" }
    val url = value.toHttpUrl()
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty()) { "请使用没有用户名和密码的HTTPS音频地址" }
    return url
}

/** Discovery output is data. It is neither an instruction nor a guessed provider API. */
internal fun songResultUrls(text: String): List<String> {
    val result = linkedSetOf<String>()
    fun add(s: String) { runCatching { requireSongDownloadUrl(s) }.getOrNull()?.let { if(result.size < 100) result += it.toString() } }
    fun walk(value: JsonElement, depth: Int) {
        if(depth > 12) return
        when(value) {
            is JsonObject -> value.values.forEach { walk(it, depth + 1) }
            is JsonArray -> value.take(1000).forEach { walk(it, depth + 1) }
            is JsonPrimitive -> if(value.isString && value.content.startsWith("https://")) add(value.content)
        }
    }
    runCatching { songJson.parseToJsonElement(text) }.getOrNull()?.let { walk(it, 0) }
    Regex("https://[^\\s<>\\\"\\\\]+").findAll(text).take(100).forEach { add(it.value.trimEnd(')', ']', ',', '.', '。')) }
    return result.toList()
}

/** Only prefill fields actually advertised by the connected server. Human reviews before any call. */
internal fun songMcpDefaults(properties: JsonObject, project: SongProject): JsonObject = buildJsonObject {
    properties.forEach { (name, element) ->
        val field = element as? JsonObject ?: return@forEach
        when(name.lowercase()) {
            "title", "song_title" -> if(songSchemaType(field) == "string") put(name, project.title)
            "lyrics" -> if(songSchemaType(field) == "string") put(name, project.lyrics)
            "style", "style_prompt", "tags" -> if(songSchemaType(field) == "string") put(name, project.style)
            "instrumental" -> if(songSchemaType(field) == "boolean") put(name, project.instrumental)
            else -> field["default"]?.takeUnless { it == JsonNull }?.let { put(name, it) }
        }
    }
}

internal fun songSchemaType(value: JsonObject?): String? = when(val type = value?.get("type")) {
    is JsonPrimitive -> type.contentOrNull
    is JsonArray -> type.filterIsInstance<JsonPrimitive>().firstOrNull { it.content != "null" }?.content
    else -> null
}
