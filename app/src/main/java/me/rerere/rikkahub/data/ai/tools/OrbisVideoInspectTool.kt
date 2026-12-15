package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.OrbisAttachmentMaterialFormat
import me.rerere.rikkahub.data.model.ProjectedChatVideoBinding
import me.rerere.rikkahub.data.model.findCurrentTurnEligibleUserIndex
import me.rerere.rikkahub.data.model.readChatVideoMeta
import me.rerere.rikkahub.data.model.resolveChatVideoFile
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoInspectStore
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoLimits
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoProcessor
import java.io.File
import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.uuid.Uuid

internal const val ORBIS_VIDEO_INSPECT_TOOL_NAME = "orbis_video_inspect"

internal data class VideoInspectRequest(
    val videoRef: String?,
    val startSec: Double,
    val endSec: Double,
    val maxFrames: Int,
)

internal data class VideoInspectSliceResult(
    val videoRef: String,
    val startSec: Double,
    val endSec: Double,
    val durationSec: Double,
    val frameTimestampsMs: List<Long>,
    val transientImageUrls: List<String>,
)

internal fun parseVideoInspectRequest(value: JsonElement): VideoInspectRequest? {
    val obj = value as? JsonObject ?: return null
    val allowed = setOf("video_ref", "start_sec", "end_sec", "max_frames")
    if (obj.keys.any { it !in allowed }) return null
    val videoRef = (obj["video_ref"] as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    if (videoRef != null && !videoRef.matches(Regex("^vid_[0-9a-f]{8}$"))) return null
    val startSec = (obj["start_sec"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
    val endSec = (obj["end_sec"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
    if (!startSec.isFinite() || !endSec.isFinite() || startSec < 0.0 || endSec <= startSec) return null
    val maxFrames = if ("max_frames" in obj) {
        (obj["max_frames"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?.takeIf { it in 1..OrbisChatVideoLimits.MAX_INSPECT_FRAMES } ?: return null
    } else 4
    return VideoInspectRequest(videoRef, startSec, endSec, maxFrames)
}

internal class OrbisChatVideoTurnContext(
    val bindingProvider: () -> ProjectedChatVideoBinding?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OrbisChatVideoTurnContext>
}

internal sealed class CurrentTurnVideoLookup {
    data class Found(
        val part: UIMessagePart.Video,
        val meta: ChatVideoAttachmentMeta,
        val messageId: Uuid? = null,
    ) : CurrentTurnVideoLookup()
    data object NotInCurrentTurn : CurrentTurnVideoLookup()
    data object NotFound : CurrentTurnVideoLookup()
}

/**
 * Strictly restricts `orbis_video_inspect` to videos attached to the CURRENT real human user turn
 * (checking the LATEST USER message first — never backtracking over synthetic/event/recalled USER).
 */
internal fun findAuthorizedCurrentTurnVideo(
    messages: List<UIMessage>,
    requestedRef: String?,
): CurrentTurnVideoLookup {
    val lastUserIdx = messages.indexOfLast { it.role == MessageRole.USER }
    if (lastUserIdx < 0) return CurrentTurnVideoLookup.NotFound
    val eligibleIdx = findCurrentTurnEligibleUserIndex(messages)
    if (eligibleIdx >= 0) {
        val currentMsg = messages[eligibleIdx]
        val currentTurnVideos = currentMsg.parts
            .filterIsInstance<UIMessagePart.Video>()
            .map { it to it.readChatVideoMeta() }

        val matchCurrent = if (requestedRef == null) {
            currentTurnVideos.firstOrNull()
        } else {
            currentTurnVideos.firstOrNull { (_, meta) -> meta.videoRef == requestedRef }
        }
        if (matchCurrent != null) {
            return CurrentTurnVideoLookup.Found(matchCurrent.first, matchCurrent.second, currentMsg.id)
        }
    }

    // Check earlier messages (or all messages if the latest USER was synthetic/event/recalled)
    // so cross-turn / stale-turn attempts return an exact NotInCurrentTurn error.
    val searchLimit = if (eligibleIdx >= 0) eligibleIdx else messages.size
    val hasEarlierVideo = messages.take(searchLimit).any { msg ->
        msg.parts.filterIsInstance<UIMessagePart.Video>().any { v ->
            requestedRef == null || v.readChatVideoMeta().videoRef == requestedRef
        }
    }
    return if (hasEarlierVideo) CurrentTurnVideoLookup.NotInCurrentTurn else CurrentTurnVideoLookup.NotFound
}

/**
 * Validates that `[startSec, endSec]` stays strictly inside the user's selected/trimmed range
 * `[meta.startMs, meta.effectiveEndMs]` with ZERO outside-range tolerance. Returns exact
 * `(reqStartMs, reqEndMs)` or `null` when out of bounds.
 */
internal fun validateInspectTrimBoundsMs(
    meta: ChatVideoAttachmentMeta,
    startSec: Double,
    endSec: Double,
    fallbackDurationMs: Long = meta.durationMs,
): Pair<Long, Long>? {
    if (meta.hasInvalidBounds) return null
    val totalDurMs = when {
        meta.durationMs > 0L && fallbackDurationMs > 0L -> min(meta.durationMs, fallbackDurationMs)
        meta.durationMs > 0L -> meta.durationMs
        else -> fallbackDurationMs.coerceAtLeast(0L)
    }
    val allowedStartMs = meta.startMs.coerceAtLeast(0L)
    val allowedEndMs = when {
        meta.endMs > 0L -> if (totalDurMs > 0L) min(meta.endMs, totalDurMs) else meta.endMs
        totalDurMs > allowedStartMs -> totalDurMs
        else -> 0L
    }
    if (allowedEndMs <= allowedStartMs) return null

    val reqStartMs = (startSec * 1000.0).roundToLong()
    val reqEndMs = (endSec * 1000.0).roundToLong()
    if (reqStartMs < allowedStartMs || reqEndMs > allowedEndMs || reqEndMs <= reqStartMs) {
        return null
    }
    return reqStartMs to reqEndMs
}

/**
 * Phase 2 on-demand video inspection tool (`orbis_video_inspect`).
 * Allows vision+tool models to request 1–6 sharper close-up frames strictly within the CURRENT
 * user turn's actually projected video slice (`messageId`, `videoRef`, `allowedStartMs..allowedEndMs`).
 */
internal fun createOrbisVideoInspectTool(
    modelSupportsImages: Boolean,
    readConversationMessages: suspend () -> List<UIMessage>,
    extractSlice: suspend (UIMessagePart.Video, ChatVideoAttachmentMeta, Double, Double, Int) -> VideoInspectSliceResult,
    readProjectedBinding: (suspend () -> ProjectedChatVideoBinding?)? = null,
    requireProjectedBinding: Boolean = false,
): Tool = Tool(
    name = ORBIS_VIDEO_INSPECT_TOOL_NAME,
    description = "仅对当前这一轮人类发来的视频、且严格在人类所选/裁剪的时间区间内按需局部加密抽帧，用于看清某几秒画面细节或文字。参数：start_sec（起始秒）、end_sec（结束秒，须大于start_sec且在当轮所选区间内）、可选 video_ref（如 vid_a1b2c3d4）、可选 max_frames（1–6，默认4）。不支持跨轮读取历史视频，仅返回当轮临时画面。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("video_ref", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^vid_[0-9a-f]{8}$")
                    put("description", "可选：当轮视频编号（如 vid_a1b2c3d4）；省略时默认当轮视频。")
                })
                put("start_sec", buildJsonObject {
                    put("type", "number")
                    put("minimum", 0)
                    put("description", "要细看的起始时间（秒，必须在当轮视频所选/裁剪区间内）。")
                })
                put("end_sec", buildJsonObject {
                    put("type", "number")
                    put("minimum", 0.1)
                    put("description", "要细看的结束时间（秒，必须大于 start_sec 且不超过当轮视频所选/裁剪区间终点）。")
                })
                put("max_frames", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", OrbisChatVideoLimits.MAX_INSPECT_FRAMES)
                    put("default", 4)
                    put("description", "本次局部抽帧数量（1–6，默认 4）。")
                })
            },
            required = listOf("start_sec", "end_sec"),
        )
    },
    needsApproval = { false },
    execute = { arguments ->
        if (!modelSupportsImages) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "model_no_image_input")
                        put("message", "当前模型不支持图片输入，无法查看视频局部抽帧。")
                    }.toString()
                )
            )
        }
        val request = parseVideoInspectRequest(arguments)
            ?: return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "invalid_parameters")
                        put("message", "请提供合法的 start_sec 与 end_sec（end_sec > start_sec >= 0），max_frames 范围为 1–6。")
                    }.toString()
                )
            )

        try {
            val binding = readProjectedBinding?.invoke()
                ?: currentCoroutineContext()[OrbisChatVideoTurnContext]?.bindingProvider?.invoke()
            if (binding == null && requireProjectedBinding) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_not_in_current_turn")
                            put("message", "当前这一轮未投影可供局部细看的视频片段，不允许跨轮或对未展开视频细看。")
                        }.toString()
                    )
                )
            }
            if (binding != null && !binding.canInspect) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_inspect_unavailable")
                            put("message", "当前这一轮视频未启用局部画面细看。")
                        }.toString()
                    )
                )
            }
            if (binding != null && request.videoRef != null && request.videoRef != binding.videoRef) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_not_in_current_turn")
                            put("message", "请求的视频编号与本轮实际投影的视频不一致，仅支持细看本轮当前视频（${binding.videoRef}）。")
                        }.toString()
                    )
                )
            }

            val messages = readConversationMessages()
            val lookupRef = binding?.videoRef ?: request.videoRef
            val found = when (val lookup = findAuthorizedCurrentTurnVideo(messages, lookupRef)) {
                is CurrentTurnVideoLookup.Found -> lookup
                CurrentTurnVideoLookup.NotInCurrentTurn -> return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_not_in_current_turn")
                            put("message", "仅支持细看当前这一轮人类发来的视频，不允许跨轮回看历史视频附件。")
                        }.toString()
                    )
                )
                CurrentTurnVideoLookup.NotFound -> return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_not_found")
                            put("message", "当前这一轮人类消息中未找到对应的视频附件。")
                        }.toString()
                    )
                )
            }

            if (binding != null &&
                (found.messageId != binding.messageId ||
                    found.meta.videoRef != binding.videoRef ||
                    found.part.url != binding.videoUrl)
            ) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "video_not_in_current_turn")
                            put("message", "当前会话消息已变更，不再匹配本轮投影的视频片段。")
                        }.toString()
                    )
                )
            }

            val videoPart = found.part
            if (found.meta.hasInvalidBounds) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "out_of_trimmed_range")
                            put("message", "当前视频裁剪区间无效，拒绝局部细看。")
                        }.toString()
                    )
                )
            }
            val effectiveMeta = if (binding != null) {
                val liveStart = found.meta.startMs.coerceAtLeast(0L)
                val boundDur = when {
                    binding.durationMs > 0L && found.meta.durationMs > 0L -> min(binding.durationMs, found.meta.durationMs)
                    binding.durationMs > 0L -> binding.durationMs
                    else -> found.meta.durationMs.coerceAtLeast(0L)
                }
                val liveEnd = when {
                    found.meta.endMs > 0L -> if (boundDur > 0L) min(found.meta.endMs, boundDur) else found.meta.endMs
                    boundDur > 0L -> boundDur
                    else -> binding.allowedEndMs
                }
                val boundStart = max(binding.allowedStartMs.coerceAtLeast(0L), liveStart)
                val boundEnd = min(binding.allowedEndMs, liveEnd)
                if (boundEnd <= boundStart) {
                    return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("ok", false)
                                put("error", "out_of_trimmed_range")
                                put("message", "当前视频裁剪区间与本轮投影区间已无有效交集，拒绝局部细看。")
                            }.toString()
                        )
                    )
                }
                found.meta.copy(
                    videoRef = binding.videoRef,
                    durationMs = boundDur,
                    startMs = boundStart,
                    endMs = boundEnd,
                )
            } else {
                found.meta
            }

            if (effectiveMeta.hasInvalidBounds ||
                (binding != null && effectiveMeta.effectiveEndMs <= effectiveMeta.startMs)
            ) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "out_of_trimmed_range")
                            put("message", "当前视频授权时间区间无效，拒绝局部细看。")
                        }.toString()
                    )
                )
            }

            val validatedRange: Pair<Long, Long>? = if (effectiveMeta.effectiveEndMs > effectiveMeta.startMs) {
                validateInspectTrimBoundsMs(effectiveMeta, request.startSec, request.endSec)
                    ?: return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("ok", false)
                                put("error", "out_of_trimmed_range")
                                put("allowed_start_sec", effectiveMeta.startMs / 1000.0)
                                put("allowed_end_sec", effectiveMeta.effectiveEndMs / 1000.0)
                                put(
                                    "message",
                                    "请求区间超出当轮视频所选范围，仅允许在 ${
                                        OrbisAttachmentMaterialFormat.formatSeconds(effectiveMeta.startMs)
                                    }–${
                                        OrbisAttachmentMaterialFormat.formatSeconds(effectiveMeta.effectiveEndMs)
                                    } 内局部细看。",
                                )
                            }.toString()
                        )
                    )
            } else null

            val effectiveStartMs = validatedRange?.first ?: (request.startSec * 1000.0).roundToLong()
            val effectiveEndMs = validatedRange?.second ?: (request.endSec * 1000.0).roundToLong()
            val slice = extractSlice(
                videoPart,
                effectiveMeta,
                effectiveStartMs / 1000.0,
                effectiveEndMs / 1000.0,
                request.maxFrames,
            )

            // Verify every actually extracted frame timestamp stays strictly inside the authorized window.
            val allowedStartMs = if (effectiveMeta.effectiveEndMs > effectiveMeta.startMs) effectiveMeta.startMs else effectiveStartMs
            val allowedEndMs = if (effectiveMeta.effectiveEndMs > effectiveMeta.startMs) effectiveMeta.effectiveEndMs else effectiveEndMs
            if (slice.frameTimestampsMs.isEmpty() ||
                slice.frameTimestampsMs.any { ts -> ts < effectiveStartMs || ts > effectiveEndMs || ts < allowedStartMs || ts > allowedEndMs }
            ) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "frame_timestamp_out_of_range")
                            put("allowed_start_sec", allowedStartMs / 1000.0)
                            put("allowed_end_sec", allowedEndMs / 1000.0)
                            put("message", "局部抽帧返回的实际时间戳超出本轮授权区间，已拒绝返回画面。")
                        }.toString()
                    )
                )
            }
            buildInspectSuccessOutput(slice)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "video_inspect_failed")
                        put("message", error.message ?: "视频局部抽帧失败，请检查时间区间后重试。")
                    }.toString()
                )
            )
        }
    },
)

private fun buildInspectSuccessOutput(slice: VideoInspectSliceResult): List<UIMessagePart> {
    val json = buildJsonObject {
        put("ok", true)
        put("video_ref", slice.videoRef)
        put("start_sec", slice.startSec)
        put("end_sec", slice.endSec)
        put("duration_sec", slice.durationSec)
        put("frame_count", slice.transientImageUrls.size)
        put("timestamps_ms", buildJsonArray { slice.frameTimestampsMs.forEach { add(it) } })
        put("transient_current_turn_only", true)
    }
    return buildList {
        add(
            UIMessagePart.Text(
                "${json}\n${
                    OrbisAttachmentMaterialFormat.formatVideoInspectSliceNote(
                        videoRef = slice.videoRef,
                        startSec = slice.startSec,
                        endSec = slice.endSec,
                        frameTimestampsMs = slice.frameTimestampsMs,
                    )
                }"
            )
        )
        slice.transientImageUrls.forEach { url ->
            add(UIMessagePart.Image(url))
        }
    }
}

internal fun createAndroidOrbisVideoInspectTool(
    context: Context,
    assistantId: String,
    conversationId: String,
    modelSupportsImages: Boolean,
    readBoundConversation: suspend () -> Conversation?,
): Tool = createOrbisVideoInspectTool(
    modelSupportsImages = modelSupportsImages,
    readConversationMessages = { readBoundConversation()?.currentMessages.orEmpty() },
    requireProjectedBinding = true,
    extractSlice = { videoPart, meta, startSec, endSec, maxFrames ->
        val file = resolveChatVideoFile(videoPart.url) ?: error("视频文件不可用或已删除")
        require(file.isFile && file.length() > 0L) { "本机视频文件已缺失" }
        val probe = OrbisChatVideoProcessor.probeVideoFile(file) ?: error("无法读取视频信息")
        val durMs = max(probe.durationMs, meta.durationMs)
        require(durMs > 0L) { "视频时长无效" }

        val (clampedStartMs, clampedEndMs) = validateInspectTrimBoundsMs(meta, startSec, endSec, fallbackDurationMs = durMs)
            ?: throw IllegalArgumentException(
                "请求区间超出当轮视频所选范围（允许区间：${
                    OrbisAttachmentMaterialFormat.formatSeconds(meta.startMs)
                }–${
                    OrbisAttachmentMaterialFormat.formatSeconds(if (meta.endMs > meta.startMs) min(meta.endMs, durMs) else durMs)
                }）。"
            )

        val frameSet = OrbisChatVideoProcessor.extractKeyFrames(
            context = context,
            file = file,
            startMs = clampedStartMs,
            endMs = clampedEndMs,
            targetCount = maxFrames,
            maxEdgePx = OrbisChatVideoLimits.INSPECT_FRAME_MAX_EDGE_PX,
            exactSeek = true,
            strictBounds = true,
        )
        val inBoundsFrames = frameSet.frames.filter { it.timestampMs in clampedStartMs..clampedEndMs }
        require(inBoundsFrames.isNotEmpty()) { "该时间区间未能提取到有效画面" }
        val handles = inBoundsFrames.map { frame ->
            val f = File(URI(frame.fileUrl))
            OrbisChatVideoInspectStore.register(assistantId, conversationId, f)
        }
        VideoInspectSliceResult(
            videoRef = meta.videoRef,
            startSec = clampedStartMs / 1000.0,
            endSec = clampedEndMs / 1000.0,
            durationSec = durMs / 1000.0,
            frameTimestampsMs = inBoundsFrames.map { it.timestampMs },
            transientImageUrls = handles,
        )
    },
)
