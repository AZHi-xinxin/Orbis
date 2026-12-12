package me.rerere.tts.provider.providers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val VOLCENGINE_TTS3_DEFAULT_MODEL = "doubao-seed-tts-3.0"
internal const val VOLCENGINE_TTS3_MAX_TEXT_CHARS = 10_000
private const val VOLCENGINE_TTS3_MAX_LINE_CHARS = 4 * 1024 * 1024
private const val VOLCENGINE_TTS3_MAX_AUDIO_BYTES = 32L * 1024 * 1024
private val VOLCENGINE_TTS3_SAMPLE_RATES = setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000)
private val VOLCENGINE_TTS3_BIT_RATES = setOf(64000, 160000)
private val VOLCENGINE_TTS3_SAFE_CODE = Regex("[A-Za-z0-9_.-]{1,64}")

/**
 * Volcengine Doubao Seed TTS 3.0 HTTP unidirectional streaming (JSONL).
 * Official spec: POST {baseUrl}/api/v3/text-to-speech/{voice_id}/streaming
 * Auth: X-Api-Key header. Supports 3.0 preset & 3.0 cloned voices + inline emotion tags.
 */
internal fun volcengineTts3Request(setting: TTSProviderSetting.Volcengine3, text: String): Request {
    require(text.isNotBlank()) { "朗读文字不能为空" }
    require(text.length <= VOLCENGINE_TTS3_MAX_TEXT_CHARS) { "单段朗读文字超过 10000 字符上限" }
    val apiKey = setting.apiKey.trim()
    require(apiKey.isNotBlank()) { "请填写豆包语音控制台 API Key" }
    val voiceId = setting.voiceId.trim()
    require(voiceId.isNotBlank()) { "请填写已授权的豆包 3.0 音色 ID" }
    val modelId = setting.modelId.trim().ifBlank { VOLCENGINE_TTS3_DEFAULT_MODEL }
    require(setting.format in setOf("mp3", "pcm")) { "仅支持 MP3 或 PCM 音频格式" }
    require(setting.sampleRate in VOLCENGINE_TTS3_SAMPLE_RATES) { "不支持的采样率：${setting.sampleRate}" }
    require(setting.speed.isFinite() && setting.speed in 0.5f..2.0f) { "语速需在 0.5～2.0 之间" }
    require(setting.volume.isFinite() && setting.volume in 0.5f..2.0f) { "音量需在 0.5～2.0 之间" }
    require(setting.pitch in -12..12) { "音高偏移需在 -12～12 之间" }

    val base = setting.baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
        ?: throw IllegalArgumentException("豆包 3.0 服务地址无效")
    require(base.isHttps) { "语音服务必须使用 HTTPS，避免明文发送密钥" }
    require(base.username.isEmpty() && base.password.isEmpty()) { "服务地址不允许包含凭据" }

    val url = base.newBuilder()
        .addPathSegment("api")
        .addPathSegment("v3")
        .addPathSegment("text-to-speech")
        .addPathSegment(voiceId)
        .addPathSegment("streaming")
        .build()

    val instructionItems = setting.instructions
        .split('\n', '；', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val effectiveBitRate = if (setting.sampleRate == 8000) 64000
        else setting.bitRate.takeIf { it in VOLCENGINE_TTS3_BIT_RATES } ?: 64000

    val body = buildJsonObject {
        put("text", text)
        put("model_id", modelId)
        put("language_code", setting.languageCode.trim().ifBlank { "auto" })
        put("output_format", buildJsonObject {
            put("format", setting.format)
            put("sample_rate", setting.sampleRate)
            if (setting.format == "mp3") {
                put("bit_rate", effectiveBitRate)
            }
        })
        put("voice_settings", buildJsonObject {
            put("speed", setting.speed.toDouble())
            put("volume", setting.volume.toDouble())
            put("pitch", setting.pitch)
            put("fidelity_boost", setting.fidelityBoost)
            if (setting.similarityBoost) {
                put("similarity_boost", true)
            }
            if (instructionItems.isNotEmpty()) {
                put("instructions", buildJsonArray { instructionItems.forEach(::add) })
                if (setting.dialectBoost) {
                    put("dialect_boost", true)
                }
            }
        })
        put("enable_inline_tag", setting.enableInlineTag)
        put("enable_subtitle", false)
    }

    return Request.Builder()
        .url(url)
        .header("X-Api-Key", apiKey)
        .header("X-Request-Id", UUID.randomUUID().toString())
        .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
}

internal fun parseVolcengineTts3ErrorCode(rawBody: String?): String? {
    if (rawBody.isNullOrBlank() || rawBody.length > 65_536) return null
    val obj = runCatching { Json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return null
    val errObj = obj["error"] as? JsonObject ?: return null
    val code = (errObj["code"] as? JsonPrimitive)?.contentOrNull?.trim()
    return code?.takeIf { VOLCENGINE_TTS3_SAFE_CODE.matches(it) }
}

internal fun volcengineTts3ErrorMessage(httpCode: Int?, errorCode: String?): String {
    val hint = when (errorCode) {
        "invalid_api_key", "missing_api_key", "unauthorized" -> "请检查豆包语音独立 API Key（不是火山方舟 Ark Key）"
        "voice_access_denied", "voice_not_found", "invalid_voice_id" -> "请核对 3.0 音色 ID（仅支持 3.0 音色/3.0 复刻音色，不支持 2.0/1.0 音色）并在控制台完成授权"
        "model_access_denied", "model_not_found", "unsupported_model" -> "请核对 model_id（默认 doubao-seed-tts-3.0）及账号开通权限"
        "insufficient_credits" -> "账号额度不足"
        "rate_limit_exceeded", "concurrent_limit_exceeded" -> "触发频率或并发限流，请稍后重试"
        "invalid_voice_settings" -> "请检查语速/音量/音高或复刻相似度增强参数（仅复刻音色支持 similarity_boost）"
        "invalid_output_format" -> "请检查输出格式、采样率与码率组合"
        "text_too_long" -> "单段文本超长，请缩短文本"
        else -> "请检查 API Key、3.0 音色权限与额度"
    }
    val prefix = buildString {
        append("豆包 TTS 3.0 请求失败")
        if (httpCode != null) append("（HTTP ").append(httpCode).append("）")
        if (errorCode != null) append(" [").append(errorCode).append("]")
    }
    return "$prefix：$hint"
}

internal class VolcengineTts3Decoder(private val setting: TTSProviderSetting.Volcengine3) {
    var finished = false
        private set
    private var audioBytes = 0L

    fun decodeLine(line: String): AudioChunk? {
        if (line.isBlank()) return null
        check(!finished) { "豆包 TTS 3.0 语音流已结束" }
        require(line.length <= VOLCENGINE_TTS3_MAX_LINE_CHARS) { "豆包 TTS 3.0 分片过大" }
        val obj = try {
            Json.parseToJsonElement(line).jsonObject
        } catch (_: Exception) {
            throw IllegalStateException("豆包 TTS 3.0 返回格式无效")
        }
        val event = (obj["event"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalStateException("豆包 TTS 3.0 缺少事件类型")

        val format = if (setting.format == "pcm") AudioFormat.PCM else AudioFormat.MP3
        return when (event) {
            "ready", "alignment" -> null
            "audio" -> {
                val encoded = (obj["audio"] as? JsonPrimitive)?.contentOrNull
                if (encoded.isNullOrEmpty()) return null
                val bytes = try {
                    Base64.getDecoder().decode(encoded)
                } catch (_: IllegalArgumentException) {
                    throw IllegalStateException("豆包 TTS 3.0 音频分片编码无效")
                }
                audioBytes += bytes.size
                check(audioBytes <= VOLCENGINE_TTS3_MAX_AUDIO_BYTES) { "单段语音过大，请缩短文字" }
                if (bytes.isEmpty()) null else AudioChunk(
                    data = bytes,
                    format = format,
                    sampleRate = setting.sampleRate,
                    isLast = false,
                    metadata = mapOf("provider" to "volcengine3"),
                )
            }
            "final" -> {
                val isFinal = (obj["is_final"] as? JsonPrimitive)?.booleanOrNull == true
                val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull
                check(isFinal || reason == "TTS_STREAM_FINAL_REASON_CLOSED") { "豆包 TTS 3.0 未正常结束" }
                check(audioBytes > 0L) { "豆包 TTS 3.0 没有返回音频" }
                if (setting.format == "pcm") {
                    check(audioBytes % 2L == 0L) { "豆包 TTS 3.0 PCM 音频未完整结束" }
                }
                finished = true
                AudioChunk(
                    data = byteArrayOf(),
                    format = format,
                    sampleRate = setting.sampleRate,
                    isLast = true,
                    metadata = mapOf("provider" to "volcengine3"),
                )
            }
            "error" -> {
                val errObj = obj["error"] as? JsonObject
                val code = (errObj?.get("code") as? JsonPrimitive)?.contentOrNull
                    ?.trim()?.takeIf { VOLCENGINE_TTS3_SAFE_CODE.matches(it) }
                throw IllegalStateException(volcengineTts3ErrorMessage(null, code))
            }
            else -> null
        }
    }
}

class VolcengineTTS3Provider : TTSProvider<TTSProviderSetting.Volcengine3> {
    private val client = OkHttpClient.Builder()
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    override val promptGuidance: String = VOLCENGINE_TTS3_GUIDANCE_82

    fun promptGuidanceFor(setting: TTSProviderSetting.Volcengine3): String {
        if (!setting.enableInlineTag) return ""
        return if (setting.fidelityBoost) VOLCENGINE_TTS3_GUIDANCE_36 else VOLCENGINE_TTS3_GUIDANCE_82
    }

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.Volcengine3,
        request: TTSRequest,
    ): Flow<AudioChunk> = flow {
        val httpRequest = volcengineTts3Request(providerSetting, request.text)
        val decoder = VolcengineTts3Decoder(providerSetting)
        val call = client.newCall(httpRequest)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val safeCode = parseVolcengineTts3ErrorCode(
                        runCatching { response.peekBody(65_536).string() }.getOrNull()
                    )
                    throw TTSProviderException(
                        volcengineTts3ErrorMessage(response.code, safeCode),
                        response.code,
                    )
                }
                val body = response.body
                BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = reader.readLine() ?: break
                        val chunk = decoder.decodeLine(line)
                        if (chunk != null) emit(chunk)
                        if (decoder.finished) break
                    }
                }
                if (!decoder.finished) {
                    throw IllegalStateException("豆包 TTS 3.0 连接提前断开，未收到完成标记")
                }
            }
        } finally {
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)
}

internal const val VOLCENGINE_TTS3_GUIDANCE_82 = """当前豆包 TTS 3.0 语音引擎已开启行内音频情感标签（82 标签全集），可在 text_to_speech 工具的 text 参数中直接嵌入标签控制情绪与副语言人声（仅放在 text_to_speech 的 text 参数里，不要出现在给用户看的普通文字正文里；仅用英文方括号 []，不要用中文括号，标签本身不会被朗读）。
1. 情绪/语气控制标签（作用于后续文本直到下一个标签）：[开心]/[happy] [兴奋] [伤心] [生气] [紧张] [惊讶] [好奇] [疑惑] [自信] [安抚] [讽刺] [边笑边说] [边哭边说] [失望] [担心] [尴尬] [愧疚] [若有所思] [耳语] [轻柔发声] [大喊] [咕哝] [无力] [疲惫] [声音颤抖] [结巴] [同情] [严肃] [急促] [慢速] [快速] [低音量] [高音量]。
2. 副语言拟声标签（在当前位置触发一次，不要在后面重复写“哈哈哈/唉”等拟声词）：[笑声]/[laughs] [轻笑]/[chuckles] [咯咯笑] [抽泣] [哭声] [呜咽] [轻蔑哼声] [吸气] [深吸气] [倒吸气] [呼气] [急促呼气] [叹气]/[sighs] [喘息] [清嗓] [咳嗽] [闷哼] [呻吟] [抽鼻子] [打喷嚏] [咂嘴] [啧舌] [打哈欠] [吞咽]。
按自然对话节奏适度使用，不要每句堆砌；情绪转折时切换对应标签。"""

internal const val VOLCENGINE_TTS3_GUIDANCE_36 = """当前豆包 TTS 3.0 语音引擎已开启高保真优先模式（支持 36 个核心行内音频情感标签），可在 text_to_speech 工具的 text 参数中用英文方括号 [] 嵌入以下标签（仅放在 text_to_speech 的 text 参数里，不要出现在给用户看的普通文字正文里；不支持中文括号，超出清单的标签不会生效）：
1. 情绪控制（19个）：[开心] [兴奋] [伤心] [生气] [紧张] [害怕] [惊慌] [惊讶] [厌恶] [急切] [懊恼] [讽刺] [结巴] [耳语] [大喊] [嘟囔] [疲惫] [哭着说] [声音发抖]。
2. 副语言拟声（17个，不要重复写拟声词）：[笑声] [轻笑] [咯咯笑] [抽泣] [嗤笑] [深吸气] [倒吸气] [急呼气] [叹气] [急喘] [喘鸣声] [清嗓子] [咳嗽声] [痛哼] [吸鼻子] [喷嚏声] [打哈欠]。
按自然对话节奏适度使用。"""
