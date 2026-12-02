package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY

internal data class AudioObservationPresentation(
    val source: String, val observation: String?, val transcript: String?, val statusText: String,
)

/** Read-only bounded presentation. No audio reads, model calls or writes while rendering. */
internal fun UIMessagePart.Audio.audioObservationPresentation(): AudioObservationPresentation? {
    val value = metadata?.get(AUDIO_OBSERVATION_KEY) as? JsonObject ?: return null
    if ((value["schema"] as? JsonPrimitive)?.intOrNull != 1) return null
    fun text(key: String, max: Int) = (value[key] as? JsonPrimitive)?.takeIf { it.isString }
        ?.content?.takeIf { it.length <= max }
    val status = text("status", 32) ?: return null
    if (status !in setOf("completed", "failed", "unconfirmed")) return null
    val source = if (text("origin", 64) == "pcm_zero_test") "本机数字静音检测"
        else text("model_name", 256)?.takeIf(String::isNotBlank) ?: "原声分析模型"
    val observation = if (status == "completed") text("observation", 1200) else null
    val transcript = if (status == "completed") text("transcript", 32000) else null
    val statusText = when (status) {
        "completed" -> "原声观察 · $source"
        "unconfirmed" -> "原声分析结果未确认；原文字保留，没有自动重发。"
        else -> when (text("error_code", 80)) {
            "model_not_configured" -> "未配置原声分析模型，本条保留原文字。"
            "model_not_supported" -> "所选模型暂不支持原声分析，本条保留原文字。"
            "analysis_budget_expired" -> "原声分析等待超时，本条保留原文字。"
            else -> "原声分析未完成，本条原文字与音频保留。"
        }
    }
    return AudioObservationPresentation(source, observation, transcript, statusText)
}
