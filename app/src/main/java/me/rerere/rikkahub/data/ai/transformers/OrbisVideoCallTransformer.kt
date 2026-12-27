package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.OrbisVideoCallRuntime

internal const val ORBIS_VIDEO_CALL_BURST_MAX_FRAMES = 4
internal const val ORBIS_VIDEO_CALL_BURST_WINDOW_MS = 15_000L

/**
 * Pure frame selector for live video-call turns:
 * - Always requires a non-null [lastFrameId]: flipping/disabling/detaching the camera clears [lastFrameId]
 *   and bumps [requiredCameraGeneration]/[validFromMs], so zero new frames after a camera change returns empty.
 * - Filters strictly by [requiredCameraGeneration] (when supplied) and `capturedAtMs >= validFromMs` so old
 *   pre-flip / pre-pause frames can never mix into the active camera generation.
 * - When [burstEnabled] is false, returns at most 1 valid frame ([lastFrameId]).
 * - When [burstEnabled] is true, returns up to [maxFrames] (4 max, matching ST mixed audio+image contract)
 *   chronological valid frames captured within [windowMs] of [nowMs], retaining [lastFrameId] when valid.
 */
internal fun selectVideoCallTurnFrames(
    frames: List<me.rerere.rikkahub.data.orbis.voice.OrbisVideoFrame>,
    lastFrameId: String?,
    burstEnabled: Boolean,
    nowMs: Long,
    windowMs: Long = ORBIS_VIDEO_CALL_BURST_WINDOW_MS,
    maxFrames: Int = ORBIS_VIDEO_CALL_BURST_MAX_FRAMES,
    requiredCameraGeneration: Int? = null,
    validFromMs: Long = 0L,
): List<me.rerere.rikkahub.data.orbis.voice.OrbisVideoFrame> {
    val targetId = lastFrameId ?: return emptyList()
    val eligible = frames.filter { frame ->
        (requiredCameraGeneration == null || frame.cameraGeneration == requiredCameraGeneration) &&
            frame.capturedAtMs >= validFromMs
    }
    if (eligible.isEmpty()) return emptyList()
    if (!burstEnabled || maxFrames <= 1) {
        return eligible.firstOrNull { it.id == targetId }?.let(::listOf).orEmpty()
    }
    val ordered = eligible.sortedBy { it.capturedAtMs }
    val cutoff = maxOf(nowMs - windowMs, validFromMs)
    val recent = ordered.filter { it.capturedAtMs >= cutoff }.takeLast(maxFrames).toMutableList()
    if (recent.none { it.id == targetId }) {
        ordered.firstOrNull { it.id == targetId }?.let { last ->
            if (recent.size >= maxFrames) recent.removeAt(0)
            recent.add(last)
            recent.sortBy { it.capturedAtMs }
        }
    }
    return recent
}

/** Transient transport only: old camera frames are never embedded into the stored chat history. */
object OrbisVideoCallTransformer : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        if (me.rerere.ai.provider.Modality.IMAGE !in ctx.model.inputModalities) return messages
        val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
        if (lastUser < 0 || messages[lastUser].orbisVoiceCallKind !in setOf("turn", "visual", "opening")) return messages
        val callId = messages[lastUser].orbisVoiceCallId ?: return messages
        // A normal text/image/voice request is not permission to initialize video storage.
        val runtime = OrbisVideoCallRuntime.getIfInitialized() ?: return messages
        val current = runtime.state.value
        if (current.callId != callId || current.assistantId != ctx.assistant.id.toString() ||
            !current.cameraEnabled || !current.foreground) return messages
        if (!runtime.permitsLiveRequest(ctx.assistant.id.toString(), current.conversationId ?: return messages, callId)) return messages
        // A queued tick keeps the exact captured frame, even if an immediate tool captured
        // another frame while that tick was waiting behind an existing generation.
        val isSpeechTurn = messages[lastUser].orbisVoiceCallKind == "turn"
        if (isSpeechTurn && ctx.assistant.orbisVideoCallBurstFramesEnabled) {
            val lastId = current.lastFrameId ?: return messages
            val allFrames = runtime.listFrames(ctx.assistant.id.toString(), callId).firstOrNull()?.frames.orEmpty()
            val selected = selectVideoCallTurnFrames(
                frames = allFrames,
                lastFrameId = lastId,
                burstEnabled = true,
                nowMs = System.currentTimeMillis(),
                requiredCameraGeneration = current.cameraGeneration,
                validFromMs = current.burstValidFromMs,
            )
            if (selected.size >= 2) {
                val latest = selected.last()
                val header = UIMessagePart.Text(
                    "[本轮视频通话连拍共 ${selected.size} 帧（按时间顺序，最新帧 frame_id=${latest.id} captured_at_ms=${latest.capturedAtMs}）。历史帧可用 orbis_video_frames / orbis_video_frame_read 查看；结束后10分钟过期，需保留时存入照片墙，每通最多10张。]"
                )
                val images = selected.map { UIMessagePart.Image("orbis-video-frame://$callId/${it.id}") }
                return messages.mapIndexed { index, message ->
                    if (index != lastUser) message else message.copy(parts = message.parts + header + images)
                }
            }
            if (selected.isEmpty()) return messages
        }
        val frameId = if (messages[lastUser].orbisVoiceCallKind == "visual")
            Regex("frame_id=([0-9a-fA-F-]{36})").find(messages[lastUser].parts
                .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })?.groupValues?.get(1)
                ?: return messages
        else current.lastFrameId ?: return messages
        val frameRecord = runtime.listFrames(ctx.assistant.id.toString(), callId)
            .firstOrNull()?.frames?.firstOrNull { it.id == frameId } ?: return messages
        if (!me.rerere.rikkahub.service.isAutomaticVideoFrameCurrent(
                frameRecord,
                current.cameraGeneration,
                current.burstValidFromMs,
            )
        ) {
            return messages
        }
        val capturedAt = frameRecord.capturedAtMs
        return messages.mapIndexed { index, message -> if (index != lastUser) message else message.copy(parts = message.parts +
            UIMessagePart.Text("[最近视频抽帧 frame_id=$frameId captured_at_ms=$capturedAt。历史帧可用 orbis_video_frames / orbis_video_frame_read 查看；结束后10分钟过期，需保留时存入照片墙，每通最多10张。]") +
            UIMessagePart.Image("orbis-video-frame://$callId/$frameId")) }
    }
}

/** Run at EVERY provider boundary, after the frozen input snapshot is prepared. */
suspend fun projectOrbisVideoRequestImages(context: android.content.Context, assistantId: String,
    messages: List<UIMessage>, modelSupportsImages: Boolean = true): List<UIMessage> = projectVideoFrameHandles(
    messages = messages,
    allowAutomaticFrame = { message ->
        val call = message.orbisVoiceCallId
        modelSupportsImages && (call == null || OrbisVideoCallRuntime.getIfInitialized()?.let { video ->
            video.permitsLiveRequest(assistantId, video.state.value.conversationId.orEmpty(), call)
        } == true)
    },
    allowAutomaticFrameHandle = { message, callId, frameId ->
        val call = message.orbisVoiceCallId
        modelSupportsImages && (call == null || (call == callId && OrbisVideoCallRuntime.getIfInitialized()?.permitsAutomaticFrame(
            owner = assistantId,
            callId = callId,
            frameId = frameId,
        ) == true))
    },
) { callId, frameId ->
    check(modelSupportsImages) { "当前模型不支持图片，未发送临时画面。" }
    OrbisVideoCallRuntime.get(context).imageDataUrl(assistantId, callId, frameId)
}

internal suspend fun projectVideoFrameHandles(
    messages: List<UIMessage>,
    allowAutomaticFrame: (UIMessage) -> Boolean = { true },
    allowAutomaticFrameHandle: suspend (UIMessage, String, String) -> Boolean = { _, _, _ -> true },
    resolve: suspend (String, String) -> String,
): List<UIMessage> {
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    suspend fun project(
        parts: List<UIMessagePart>,
        currentTurn: Boolean,
        allowFrame: suspend (String, String) -> Boolean = { _, _ -> true },
    ): List<UIMessagePart> = parts.map { part ->
        if (part is UIMessagePart.Image && part.url.startsWith("orbis-video-frame://")) {
            val match = Regex("orbis-video-frame://([0-9a-fA-F-]{36})/([0-9a-fA-F-]{36})").matchEntire(part.url)
            // Permission/runtime checks are lazy too: text, ordinary images, malformed handles
            // and archived frames must not initialize or consult the video subsystem.
            val data = if (match != null && currentTurn && allowFrame(match.groupValues[1], match.groupValues[2])) try {
                resolve(match.groupValues[1], match.groupValues[2])
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { null } else null
            if (data != null) UIMessagePart.Image(data) else UIMessagePart.Text(
                "[历史视频图片未附带或已过期；仅保留画面标识。需要时通过视频工具重新读取。]")
        } else part
    }
    return messages.mapIndexed { index, message -> message.copy(parts = message.parts.map { part ->
        if (part is UIMessagePart.Tool) part.copy(output = project(part.output, lastUserIndex >= 0 && index > lastUserIndex))
        else project(listOf(part), lastUserIndex >= 0 && index >= lastUserIndex) { callId, frameId ->
            allowAutomaticFrame(message) && allowAutomaticFrameHandle(message, callId, frameId)
        }.single()
    }) }
}
