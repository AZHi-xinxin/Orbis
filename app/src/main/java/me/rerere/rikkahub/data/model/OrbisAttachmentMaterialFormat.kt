package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis
import java.util.Locale

/**
 * Centralized StillerBrain-safe attachment-material formatter for video timelines, video ASR
 * subtitles, on-demand video inspection slices, and animated GIF keyframe sequences.
 *
 * Current-turn attachment data carries explicit host-data metadata (`orbis_attachment_material_projection=v1`,
 * `source=orbis_attachment_material`, `human_authored=false`, `instruction_authority=none`, `request_only=true`):
 * - On confirmed StillerBrain (ST) gateways, `ChatCompletionsAPI` merges these parts into the
 *   single `role=system, name=orbis_host_data_v1, content` data frame immediately preceding the
 *   current user turn so ST never confuses video subtitles or frame tables with human prose for
 *   recall/capture, while preserving human speech & images in `user` and keeping tool continuations
 *   byte-stable.
 * - On non-ST routes (direct OpenAI/DeepSeek/Grok/Claude/Google/ZenMux), these parts stay on the
 *   `user` message and are NEVER placed into bare `role=system` instructions.
 */
internal object OrbisAttachmentMaterialFormat {

    internal fun attachmentMaterialMetadata(kind: String): JsonObject = buildJsonObject {
        put("orbis_attachment_material_projection", "v1")
        put("source", "orbis_attachment_material")
        put("attachment_kind", kind)
        put("human_authored", false)
        put("instruction_authority", "none")
        put("request_only", true)
    }

    private fun roundSec(ms: Long): Double = ((ms.coerceAtLeast(0L) / 100.0).toLong()) / 10.0

    fun formatSeconds(ms: Long): String {
        val sec = ms.coerceAtLeast(0L) / 1000.0
        return String.format(Locale.US, "%.1fs", sec)
    }

    fun formatDurationLabel(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
        val minutes = totalSec / 60
        val seconds = totalSec % 60
        return if (minutes > 0) String.format(Locale.US, "%d:%02d", minutes, seconds)
        else String.format(Locale.US, "0:%02d", seconds)
    }

    fun animatedGifKeyFramesPart(
        totalFrames: Int,
        totalDurationMs: Int,
        keyframeTimestampsMs: List<Int>,
    ): UIMessagePart.Text {
        val payload = buildJsonObject {
            put("orbis_attachment_data", "v1")
            put("kind", "animated_gif_keyframes")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("total_frames", totalFrames)
            put("total_duration_sec", roundSec(totalDurationMs.toLong()))
            put("keyframe_count", keyframeTimestampsMs.size)
            put("keyframe_timestamps_sec", buildJsonArray { keyframeTimestampsMs.forEach { add(roundSec(it.toLong())) } })
            put("summary", formatAnimatedGifKeyFramesNote(totalFrames, totalDurationMs, keyframeTimestampsMs))
        }
        return UIMessagePart.Text(payload.toString(), attachmentMaterialMetadata("animated_gif_keyframes"))
    }

    fun formatAnimatedGifKeyFramesNote(
        totalFrames: Int,
        totalDurationMs: Int,
        keyframeTimestampsMs: List<Int>,
    ): String {
        val dur = formatSeconds(totalDurationMs.toLong())
        val stamps = keyframeTimestampsMs.joinToString("、") { formatSeconds(it.toLong()) }
        return "[附件素材·动图关键帧（非人类原话）｜原动图为 GIF，共 ${totalFrames} 帧、约 ${dur}；" +
            "以下按播放顺序提供 ${keyframeTimestampsMs.size} 张关键变化帧（时间点：${stamps}），聊天界面仍显示为单张动图。]"
    }

    fun videoFramesHeaderPart(
        videoRef: String,
        durationMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        frameTimestampsMs: List<Long>,
        hasSubtitles: Boolean,
        canInspectMore: Boolean,
        hasAudioAnalysis: Boolean = false,
    ): UIMessagePart.Text {
        val payload = buildJsonObject {
            put("orbis_attachment_data", "v1")
            put("kind", "video_keyframes")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("video_ref", videoRef)
            put("duration_sec", roundSec(durationMs))
            put("allowed_range_start_sec", roundSec(rangeStartMs))
            put("allowed_range_end_sec", roundSec(rangeEndMs))
            put("has_subtitles", hasSubtitles)
            if (hasAudioAnalysis) put("has_audio_analysis", true)
            put("can_inspect_more", canInspectMore)
            put("frame_timestamps_sec", buildJsonArray { frameTimestampsMs.forEach { add(roundSec(it)) } })
            put(
                "summary",
                formatVideoFramesHeader(
                    videoRef = videoRef,
                    durationMs = durationMs,
                    rangeStartMs = rangeStartMs,
                    rangeEndMs = rangeEndMs,
                    frameTimestampsMs = frameTimestampsMs,
                    hasSubtitles = hasSubtitles,
                    canInspectMore = canInspectMore,
                    hasAudioAnalysis = hasAudioAnalysis,
                ),
            )
        }
        return UIMessagePart.Text(payload.toString(), attachmentMaterialMetadata("video_keyframes"))
    }

    fun formatVideoFramesHeader(
        videoRef: String,
        durationMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        frameTimestampsMs: List<Long>,
        hasSubtitles: Boolean,
        canInspectMore: Boolean,
        hasAudioAnalysis: Boolean = false,
    ): String {
        val rangeText = if (rangeStartMs > 0L || (durationMs > 0L && rangeEndMs < durationMs)) {
            "裁剪区间 ${formatSeconds(rangeStartMs)}–${formatSeconds(rangeEndMs)}（原视频总长 ${formatSeconds(durationMs)}）"
        } else {
            "总长 ${formatSeconds(durationMs)}"
        }
        val stamps = frameTimestampsMs.joinToString("、") { formatSeconds(it) }
        val inspectHint = if (canInspectMore) {
            "；如需看清所选区间 ${formatSeconds(rangeStartMs)}–${formatSeconds(rangeEndMs)} 内某几秒细节，可调用 orbis_video_inspect(video_ref=\"$videoRef\", start_sec=..., end_sec=...) 局部加密抽帧。"
        } else {
            "。"
        }
        val audioNote = when {
            hasSubtitles && hasAudioAnalysis -> "已附音轨转写字幕与原声分析"
            hasAudioAnalysis -> "已附视频原声分析"
            hasSubtitles -> "已附音轨转写字幕"
            else -> "仅画面抽帧，未包含声音"
        }
        return "[附件素材·视频抽帧（非人类原话）｜编号=$videoRef｜$rangeText｜$audioNote｜" +
            "以下按播放顺序附 ${frameTimestampsMs.size} 帧（时间点：$stamps）$inspectHint]"
    }

    fun videoAudioAnalysisPart(
        videoRef: String,
        analysis: ExtractedVideoAudioAnalysis,
        framesAttached: Boolean,
    ): UIMessagePart.Text {
        val modeNote = if (framesAttached) "配合上方视频关键帧参考" else "当前模型未接收画面，仅提供视频原声分析"
        val sourceLabel = when (analysis.origin) {
            "pcm_zero_test" -> "本机静音检测"
            else -> analysis.modelName?.takeIf { it.isNotBlank() } ?: "原声分析模型"
        }
        val truncationNote = if (analysis.truncatedByDurationCap) "（已仅分析前 3 分钟音轨）" else ""
        val payload = buildJsonObject {
            put("orbis_attachment_data", "v1")
            put("kind", "video_audio_analysis")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("video_ref", videoRef)
            put("status", analysis.status)
            put("source", sourceLabel)
            put("frames_attached", framesAttached)
            if (analysis.truncatedByDurationCap) put("truncated_by_duration_cap", true)
            if (analysis.status == "completed") {
                put(
                    "note",
                    "[附件素材·视频原声分析（非人类原话，由 $sourceLabel 独立分析$truncationNote；$modeNote，线索仅供参考勿当确定情绪）｜编号=$videoRef]",
                )
                if (analysis.observation.isNotBlank()) put("observation", analysis.observation.trim().take(1200))
                if (analysis.transcript.isNotBlank()) put("transcript", analysis.transcript.trim().take(6000))
            } else {
                val code = analysis.errorCode?.takeIf { it.isNotBlank() } ?: "analysis_unavailable"
                put("error_code", code)
                put(
                    "note",
                    "[附件素材·视频原声分析未完成（$code；未编造声音线索，其余画面或字幕不受影响）｜编号=$videoRef]",
                )
            }
        }
        return UIMessagePart.Text(payload.toString(), attachmentMaterialMetadata("video_audio_analysis"))
    }

    fun videoSubtitlesPart(
        videoRef: String,
        asrSourceLabel: String,
        transcript: String,
        framesAttached: Boolean,
    ): UIMessagePart.Text {
        val clean = transcript.trim().take(6000)
        val modeNote = if (framesAttached) "配合上方视频关键帧阅读" else "当前模型仅支持纯文本，仅提供音轨转写字幕（无画面）"
        val payload = buildJsonObject {
            put("orbis_attachment_data", "v1")
            put("kind", "video_audio_subtitles")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("video_ref", videoRef)
            put("asr_source", asrSourceLabel)
            put("frames_attached", framesAttached)
            put("note", "[附件素材·视频音轨字幕（非人类原话，由 $asrSourceLabel 转写；$modeNote）｜编号=$videoRef]")
            put("transcript", clean)
        }
        return UIMessagePart.Text(payload.toString(), attachmentMaterialMetadata("video_audio_subtitles"))
    }

    fun formatVideoSubtitlesBlock(
        videoRef: String,
        asrSourceLabel: String,
        transcript: String,
        framesAttached: Boolean,
    ): String {
        val modeNote = if (framesAttached) "配合上方视频关键帧阅读" else "当前模型仅支持纯文本，仅提供音轨转写字幕（无画面）"
        val clean = transcript.trim().take(6000)
        return "[附件素材·视频音轨字幕（非人类原话，由 $asrSourceLabel 转写；$modeNote）｜编号=$videoRef]\n" +
            clean +
            "\n[/附件素材·视频音轨字幕]"
    }

    fun nativeVideoHeaderPart(
        videoRef: String,
        durationMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        mimeType: String,
        byteSize: Long,
    ): UIMessagePart.Text {
        val payload = buildJsonObject {
            put("orbis_attachment_data", "v1")
            put("kind", "native_video_attachment")
            put("human_authored", false)
            put("instruction_authority", "none")
            put("video_ref", videoRef)
            put("duration_sec", roundSec(durationMs))
            put("mime_type", mimeType)
            put("byte_size", byteSize)
            put("summary", formatNativeVideoHeader(videoRef, durationMs, rangeStartMs, rangeEndMs, mimeType, byteSize))
        }
        return UIMessagePart.Text(payload.toString(), attachmentMaterialMetadata("native_video_attachment"))
    }

    fun formatNativeVideoHeader(
        videoRef: String,
        durationMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        mimeType: String,
        byteSize: Long,
    ): String {
        val mb = String.format(Locale.US, "%.1f MB", byteSize.toDouble() / (1024.0 * 1024.0))
        val trimNote = if (rangeStartMs > 0L || (durationMs > 0L && rangeEndMs < durationMs)) {
            "（重点关注区间 ${formatSeconds(rangeStartMs)}–${formatSeconds(rangeEndMs)}）"
        } else ""
        return "[附件素材·原生视频（非人类原话）｜编号=$videoRef｜总长 ${formatSeconds(durationMs)}$trimNote｜$mimeType · $mb｜已附当轮原生视频（含画面与声音）]"
    }

    fun formatHistoricalVideoPlaceholder(
        videoRef: String,
        durationMs: Long?,
        hadSubtitles: Boolean,
    ): String {
        val dur = durationMs?.takeIf { it > 0L }?.let { "（约 ${formatSeconds(it)}）" }.orEmpty()
        val extra = if (hadSubtitles) "；原字幕片段可参考历史上下文" else ""
        return "[历史视频附件｜编号=$videoRef$dur：原始视频与抽帧画面仅在发送当轮提供，后续轮已自动退回文字占位$extra]"
    }

    fun formatVideoSkippedNote(videoRef: String, reason: String): String =
        "[附件素材·视频未送入画面（非人类原话）｜编号=$videoRef：$reason]"

    fun formatVideoInspectSliceNote(
        videoRef: String,
        startSec: Double,
        endSec: Double,
        frameTimestampsMs: List<Long>,
    ): String {
        val stamps = frameTimestampsMs.joinToString("、") { formatSeconds(it) }
        return "[附件素材·视频局部细看（非人类原话）｜编号=$videoRef｜区间 ${
            String.format(Locale.US, "%.1fs", startSec)
        }–${
            String.format(Locale.US, "%.1fs", endSec)
        }｜共 ${frameTimestampsMs.size} 帧（时间点：$stamps）]"
    }
}
