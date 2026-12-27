package me.rerere.rikkahub.data.model

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES
import me.rerere.ai.provider.providers.openai.ORBIS_ST_VIDEO_FALLBACK_CAPTION
import me.rerere.ai.provider.providers.openai.ORBIS_ST_VIDEO_MAX_BYTES_KEY
import me.rerere.ai.provider.providers.openai.ORBIS_ST_VIDEO_MIME_KEY
import me.rerere.ai.provider.providers.openai.ORBIS_ST_VIDEO_WIRE_KEY
import me.rerere.ai.provider.providers.openai.ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO
import me.rerere.ai.provider.providers.openai.ST_VIDEO_MODE_RESPONSES_VIDEO_READ
import me.rerere.ai.provider.providers.openai.StVideoCapability
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES
import me.rerere.ai.util.resolveLocalFileFromUri
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis
import me.rerere.rikkahub.data.orbis.audioanalysis.hasSupportedAudioAnalysisModel
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoFrameSet
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoSubtitleResult
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoInspectStore
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoProcessor
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoSampling
import me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient
import me.rerere.rikkahub.service.OrbisVoiceCallPreflight
import okhttp3.OkHttpClient
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.uuid.Uuid

internal const val ORBIS_CHAT_VIDEO_META_KEY = "orbis_chat_video_v1"
internal const val ORBIS_NATIVE_VIDEO_WIRE_KEY = "orbis_native_video_wire_v1"
internal const val ORBIS_CHAT_VIDEO_MAX_PARTS_PER_TURN = 1

internal data class ChatVideoAttachmentMeta(
    val videoRef: String,
    val durationMs: Long = 0L,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val hasAudio: Boolean = true,
    val fileSizeBytes: Long = 0L,
    val mimeType: String = "video/mp4",
    val includeSubtitles: Boolean = false,
    val preferNativeWhenSupported: Boolean = true,
    val width: Int = 0,
    val height: Int = 0,
    val confirmedStVideoMode: String? = null,
    val confirmedStVideoModelId: String? = null,
) {
    val pixelCount: Long
        get() = if (width > 0 && height > 0) width.toLong() * height.toLong() else 0L
    /**
     * True when explicit bounds are contradictory or empty (negative values, explicit non-zero
     * `endMs <= startMs`, or `startMs >= durationMs` when duration is known). Invalid bounds must
     * NEVER fall back to `durationMs`.
     */
    val hasInvalidBounds: Boolean
        get() = startMs < 0L ||
            endMs < 0L ||
            (endMs > 0L && endMs <= startMs) ||
            (durationMs > 0L && startMs >= durationMs)

    val effectiveEndMs: Long
        get() = when {
            hasInvalidBounds -> startMs.coerceAtLeast(0L)
            endMs > startMs -> if (durationMs > 0L) min(endMs, durationMs) else endMs
            else -> durationMs.coerceAtLeast(startMs.coerceAtLeast(0L))
        }

    val selectedSpanMs: Long
        get() = if (hasInvalidBounds) 0L else max(0L, effectiveEndMs - startMs.coerceAtLeast(0L))

    /**
     * Strict full-range confirmation required for raw `NATIVE_VIDEO` passthrough:
     * total duration must be positively known, start must be exact 0ms, and end must be unset
     * (0ms) or exact `durationMs`. Even a 1ms trim at either end returns false so trimmed-out
     * footage can never leak via raw file passthrough.
     */
    val isConfirmedFullRange: Boolean
        get() = !hasInvalidBounds && durationMs > 0L && startMs == 0L && (endMs == 0L || endMs == durationMs)

    /**
     * True whenever the user selected a non-full slice (even 1ms from start or end), a bounded
     * end without knowing full duration, or invalid bounds.
     */
    val isTrimmed: Boolean
        get() = hasInvalidBounds || startMs > 0L || (endMs > 0L && (durationMs <= 0L || endMs < durationMs))
}

internal enum class ChatVideoDeliveryMode {
    NATIVE_VIDEO,
    ST_VIDEO_READ,
    ST_GOOGLE_INLINE_VIDEO,
    FRAMES_WITH_SUBTITLES,
    FRAMES_ONLY,
    SUBTITLES_ONLY,
    AUDIO_ANALYSIS_ONLY,
    UNSUPPORTED,
}

internal data class ChatVideoDeliveryPlan(
    val mode: ChatVideoDeliveryMode,
    val plannedFrameCount: Int,
    val badgeText: String,
    val detailText: String,
    val asrProviderLabel: String?,
    val oversizeNativeWarning: String?,
)

internal fun stableChatVideoRef(url: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return "vid_${digest.take(8)}"
}

internal fun UIMessagePart.Video.readChatVideoMeta(): ChatVideoAttachmentMeta {
    val obj = metadata?.get(ORBIS_CHAT_VIDEO_META_KEY) as? JsonObject
    val ref = (obj?.get("ref") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: stableChatVideoRef(url)
    return ChatVideoAttachmentMeta(
        videoRef = ref,
        durationMs = (obj?.get("duration_ms") as? JsonPrimitive)?.longOrNull ?: 0L,
        startMs = (obj?.get("start_ms") as? JsonPrimitive)?.longOrNull ?: 0L,
        endMs = (obj?.get("end_ms") as? JsonPrimitive)?.longOrNull ?: 0L,
        hasAudio = (obj?.get("has_audio") as? JsonPrimitive)?.booleanOrNull ?: true,
        fileSizeBytes = (obj?.get("file_size_bytes") as? JsonPrimitive)?.longOrNull ?: 0L,
        mimeType = (obj?.get("mime_type") as? JsonPrimitive)?.contentOrNull ?: "video/mp4",
        includeSubtitles = (obj?.get("include_subtitles") as? JsonPrimitive)?.booleanOrNull ?: false,
        preferNativeWhenSupported = (obj?.get("prefer_native") as? JsonPrimitive)?.booleanOrNull ?: true,
        width = (obj?.get("width") as? JsonPrimitive)?.intOrNull ?: 0,
        height = (obj?.get("height") as? JsonPrimitive)?.intOrNull ?: 0,
        confirmedStVideoMode = (obj?.get("st_video_confirmed_mode") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() },
        confirmedStVideoModelId = (obj?.get("st_video_confirmed_model") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() },
    )
}

internal fun UIMessagePart.Video.withChatVideoMeta(meta: ChatVideoAttachmentMeta): UIMessagePart.Video {
    val existing = metadata.orEmpty().toMutableMap()
    existing[ORBIS_CHAT_VIDEO_META_KEY] = buildJsonObject {
        put("ref", meta.videoRef)
        put("duration_ms", meta.durationMs)
        put("start_ms", meta.startMs)
        put("end_ms", meta.endMs)
        put("has_audio", meta.hasAudio)
        put("file_size_bytes", meta.fileSizeBytes)
        put("mime_type", meta.mimeType)
        put("include_subtitles", meta.includeSubtitles)
        put("prefer_native", meta.preferNativeWhenSupported)
        if (meta.width > 0) put("width", meta.width)
        if (meta.height > 0) put("height", meta.height)
        meta.confirmedStVideoMode?.takeIf { it.isNotBlank() }?.let { put("st_video_confirmed_mode", it) }
        meta.confirmedStVideoModelId?.takeIf { it.isNotBlank() }?.let { put("st_video_confirmed_model", it) }
    }
    return copy(metadata = JsonObject(existing))
}

/**
 * Stamps the user's explicit preview decision onto [ChatVideoAttachmentMeta] when confirming in the
 * preview dialog so a clip previewed as local keyframes can NEVER silently turn into raw ST upload
 * at send time (e.g. if ST later gains `st_video` or the user switches chat models before sending).
 */
internal fun finalizeVideoMetaOnPreviewConfirm(
    meta: ChatVideoAttachmentMeta,
    plan: ChatVideoDeliveryPlan,
    effectiveModelId: String?,
): ChatVideoAttachmentMeta {
    val confirmedMode = when (plan.mode) {
        ChatVideoDeliveryMode.ST_VIDEO_READ -> ST_VIDEO_MODE_RESPONSES_VIDEO_READ
        ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO -> ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO
        else -> null
    }
    return meta.copy(
        confirmedStVideoMode = confirmedMode,
        confirmedStVideoModelId = if (confirmedMode != null) effectiveModelId?.trim()?.takeIf { it.isNotEmpty() } else null,
    )
}

internal fun isVerifiedGoogleNativeVideoRoute(provider: ProviderSetting?, model: Model?): Boolean {
    if (provider !is ProviderSetting.Google || !provider.enabled || model == null || model.type != ModelType.CHAT) {
        return false
    }
    if (!model.modelId.contains("gemini", ignoreCase = true)) return false
    if (provider.vertexAI) return true
    val rawUrl = provider.baseUrl.trim()
    if (rawUrl.isEmpty()) return true
    val host = runCatching { URI(rawUrl).host?.lowercase() }.getOrNull() ?: return false
    return host == "generativelanguage.googleapis.com" ||
        host == "aiplatform.googleapis.com" ||
        host.endsWith(".aiplatform.googleapis.com")
}

internal const val ORBIS_ST_VIDEO_AUDIO_OMITTED_NOTE = "[音频提示：本轮已发送视频，独立原始音频未混传；如需模型收听该音频请单独发送。]"

internal data class EffectiveOpenAiVideoRoute(
    val effectiveModelId: String?,
    val hasModelOverride: Boolean,
    val hasInvalidModelOverride: Boolean,
    val hasMessagesOverride: Boolean,
)

/**
 * Mirrors `ChatCompletionsAPI`'s `effectiveModel` and `callerOwnedMessages` precedence
 * (`assistant.customBodies` followed by `model.customBodies`).
 */
internal fun resolveEffectiveOpenAiVideoRoute(
    model: Model?,
    assistant: Assistant,
): EffectiveOpenAiVideoRoute {
    val bodies = assistant.customBodies + (model?.customBodies.orEmpty())
    val hasMessagesOverride = bodies.any { it.key == "messages" }
    val modelOverride = bodies.lastOrNull { it.key == "model" }
    if (modelOverride == null) {
        return EffectiveOpenAiVideoRoute(
            effectiveModelId = model?.modelId?.trim()?.takeIf { it.isNotEmpty() },
            hasModelOverride = false,
            hasInvalidModelOverride = false,
            hasMessagesOverride = hasMessagesOverride,
        )
    }
    val parsed = (modelOverride.value as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    return EffectiveOpenAiVideoRoute(
        effectiveModelId = parsed,
        hasModelOverride = true,
        hasInvalidModelOverride = parsed == null,
        hasMessagesOverride = hasMessagesOverride,
    )
}

internal fun resolveChatVideoDeliveryPlan(
    model: Model?,
    provider: ProviderSetting?,
    settings: Settings,
    assistant: Assistant,
    meta: ChatVideoAttachmentMeta,
    stVideoCapability: StVideoCapability? = null,
    requirePreviewConfirmationForSt: Boolean = false,
): ChatVideoDeliveryPlan {
    val supportsImages = model?.inputModalities?.contains(Modality.IMAGE) == true
    val asrProvider = settings.getSelectedASRProvider()
        ?.takeIf { OrbisVoiceCallPreflight.asrFailure(it) == null }
    val asrLabel = asrProvider?.name?.ifBlank { asrProvider::class.simpleName ?: "语音识别" }

    if (meta.hasInvalidBounds) {
        return ChatVideoDeliveryPlan(
            mode = ChatVideoDeliveryMode.UNSUPPORTED,
            plannedFrameCount = 0,
            badgeText = "选区已超出片长 · 请重选",
            detailText = "原选定的视频区间已超出当前视频实际时长，请重新拖动裁剪区间或点击「重置全段」后再确认。",
            asrProviderLabel = asrLabel,
            oversizeNativeWarning = null,
        )
    }

    val bodies = assistant.customBodies + (model?.customBodies.orEmpty())
    val googleNativeEligible = isVerifiedGoogleNativeVideoRoute(provider, model) &&
        bodies.none { it.key == "contents" }
    val openAiRoute = resolveEffectiveOpenAiVideoRoute(model, assistant)
    val eligibleStOpenAiRoute = OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
        provider = provider,
        model = model,
        effectiveModelIdOverride = openAiRoute.effectiveModelId,
    )
    val stVideoCap = stVideoCapability?.takeIf {
        it.isCompatible() &&
            eligibleStOpenAiRoute &&
            !openAiRoute.hasMessagesOverride &&
            !openAiRoute.hasInvalidModelOverride
    }

    val maxNativeMb = ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES / (1024L * 1024L)
    val withinNativeSize = meta.fileSizeBytes <= 0L || meta.fileSizeBytes <= ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES
    var oversizeWarning = if (googleNativeEligible && meta.preferNativeWhenSupported && meta.fileSizeBytes > ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES) {
        "原视频体积超出原生直传上限（${maxNativeMb} MB），已自动切为本地抽帧发送；也可裁剪片段或开启音轨字幕。"
    } else if (googleNativeEligible && meta.preferNativeWhenSupported && meta.isTrimmed) {
        "已裁剪起止区间，将按所选片段本地抽帧发送（确保只传所选画面，不重复消耗原视频额度）。"
    } else null

    if (oversizeWarning == null && provider is ProviderSetting.OpenAI && provider.enabled && !provider.useResponseApi) {
        oversizeWarning = when {
            openAiRoute.hasMessagesOverride ->
                "检测到自定义请求体覆盖了 messages，原片会被替掉无法送达 ST，已改用本地抽帧（如需 ST 原片模式请先移除 messages 覆盖）。"
            openAiRoute.hasInvalidModelOverride ->
                "检测到自定义请求体中 model 覆盖值无效，无法按生效别名核验 ST 视频能力，已改用本地抽帧（请修正或移除 model 覆盖）。"
            openAiRoute.hasModelOverride &&
                stVideoCap == null &&
                eligibleStOpenAiRoute &&
                openAiRoute.effectiveModelId != model?.modelId ->
                "自定义请求体已将生效模型覆盖为「${openAiRoute.effectiveModelId}」，该生效别名未声明 ST 视频能力，已改用本地抽帧。"
            else -> null
        }
    }

    val plannedFrames = OrbisChatVideoSampling.chooseFrameCount(meta.selectedSpanMs)
    val wantSubtitles = meta.includeSubtitles && meta.hasAudio && asrProvider != null
    val wantAudioAnalysis = assistant.orbisAudioAnalysisEnabled &&
        hasSupportedAudioAnalysisModel(settings) &&
        meta.hasAudio

    if (googleNativeEligible && meta.preferNativeWhenSupported && withinNativeSize && meta.isConfirmedFullRange && !meta.isTrimmed) {
        return ChatVideoDeliveryPlan(
            mode = ChatVideoDeliveryMode.NATIVE_VIDEO,
            plannedFrameCount = 0,
            badgeText = "原生视频 · 含声音",
            detailText = "当前模型（Google 官方原片直传）支持原生视频直传，当轮将同时送入画面与原声；后续轮自动退回文字占位。",
            asrProviderLabel = asrLabel,
            oversizeNativeWarning = null,
        )
    }

    if (stVideoCap != null) {
        val maxBytes = min(stVideoCap.maxBytes, ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES)
        val mimeNormalized = meta.mimeType.trim().lowercase(Locale.ROOT)
        val mimeAllowed = mimeNormalized in stVideoCap.mimeTypes
        val sizeAllowed = meta.fileSizeBytes in 1L..maxBytes
        val durationAllowed = meta.durationMs in 1L..stVideoCap.maxDurationMs
        val pixelsAllowed = meta.pixelCount in 1L..stVideoCap.maxPixels
        val previewConfirmed = !requirePreviewConfirmationForSt || (
            meta.confirmedStVideoMode == stVideoCap.mode &&
                !meta.confirmedStVideoModelId.isNullOrBlank() &&
                meta.confirmedStVideoModelId == openAiRoute.effectiveModelId
            )
        if (previewConfirmed &&
            meta.preferNativeWhenSupported &&
            meta.isConfirmedFullRange &&
            !meta.isTrimmed &&
            mimeAllowed &&
            sizeAllowed &&
            durationAllowed &&
            pixelsAllowed
        ) {
            val withAudioText = stVideoCap.audio && meta.hasAudio
            val effectiveRouteNote = if (openAiRoute.hasModelOverride && !openAiRoute.effectiveModelId.isNullOrBlank()) {
                "（生效线路：${openAiRoute.effectiveModelId}）"
            } else {
                ""
            }
            if (stVideoCap.isGoogleInlineVideo) {
                return ChatVideoDeliveryPlan(
                    mode = ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO,
                    plannedFrameCount = 0,
                    badgeText = if (withAudioText) "原片直传 · 经 ST 到 Google（含音轨）" else "原片直传 · 经 ST 到 Google",
                    detailText = if (withAudioText) {
                        "完整视频含音轨会交给 ST 并直传到 Google 官方模型$effectiveRouteNote；裁剪选段保留本地抽帧，工具续轮与历史仅留同样文字，不重复传视频，独立音频不混传。"
                    } else {
                        "完整视频会交给 ST 并直传到 Google 官方模型$effectiveRouteNote；裁剪选段保留本地抽帧，工具续轮与历史仅留同样文字，不重复传视频。"
                    },
                    asrProviderLabel = asrLabel,
                    oversizeNativeWarning = null,
                )
            }
            return ChatVideoDeliveryPlan(
                mode = ChatVideoDeliveryMode.ST_VIDEO_READ,
                plannedFrameCount = 0,
                badgeText = if (withAudioText) "ST 按需读取（原片含音轨）" else "ST 按需读取",
                detailText = if (withAudioText) {
                    "原片含音轨将送到 ST$effectiveRouteNote，由模型按需读取画面和声音；裁剪选段保留本地抽帧，工具续轮与历史仅留同样文字，不重复传视频，独立音频不混传。"
                } else {
                    "原片将送到 ST$effectiveRouteNote，由模型按需读取画面；裁剪选段保留本地抽帧，工具续轮与历史仅留同样文字，不重复传视频。"
                },
                asrProviderLabel = asrLabel,
                oversizeNativeWarning = null,
            )
        } else if (meta.preferNativeWhenSupported && oversizeWarning == null) {
            val maxMbText = String.format(Locale.US, "%.1f MB", maxBytes.toDouble() / (1024.0 * 1024.0))
            oversizeWarning = when {
                !previewConfirmed -> "预览确认时未选择当前 ST 原片模式或线路已变更，已保持本地抽帧，避免预览抽帧发送变原片。"
                meta.isTrimmed -> "已裁剪起止区间，将保留本地抽帧发送（避免向 ST 多发未选片段）。"
                !mimeAllowed -> "当前视频封装格式（${meta.mimeType}）不在 ST 声明支持范围内（${stVideoCap.mimeTypes.joinToString("/")}），已改用本地抽帧。"
                meta.fileSizeBytes > maxBytes -> "原视频体积超出 ST 声明上限（$maxMbText），已自动改用本地抽帧。"
                meta.durationMs > stVideoCap.maxDurationMs -> "原视频时长超出 ST 声明上限（${stVideoCap.maxDurationMs / 1000L} 秒），已自动改用本地抽帧；也可裁剪片段发送。"
                meta.pixelCount > stVideoCap.maxPixels -> "原视频分辨率（${meta.width}×${meta.height}）超出 ST 像素上限，已自动改用本地抽帧。"
                else -> "未能核验完整原片规格（体积/时长/分辨率），已安全改用本地抽帧。"
            }
        }
    }

    if (supportsImages) {
        return if (wantSubtitles) {
            ChatVideoDeliveryPlan(
                mode = ChatVideoDeliveryMode.FRAMES_WITH_SUBTITLES,
                plannedFrameCount = plannedFrames,
                badgeText = if (wantAudioAnalysis) "抽帧 $plannedFrames 张 · 字幕 + 原声分析" else "抽帧 $plannedFrames 张 · 附字幕",
                detailText = if (wantAudioAnalysis) {
                    "将在本机提取 $plannedFrames 张关键变化帧，发往「$asrLabel」生成字幕，并用所选原声分析模型补充视频原声线索；AI 如需细看某几秒可按需局部抽帧。"
                } else {
                    "将在本机提取 $plannedFrames 张关键变化帧，并把所选区间音轨发往「$asrLabel」生成字幕随当轮发送；AI 如需细看某几秒可按需局部抽帧。"
                },
                asrProviderLabel = asrLabel,
                oversizeNativeWarning = oversizeWarning,
            )
        } else if (wantAudioAnalysis) {
            ChatVideoDeliveryPlan(
                mode = ChatVideoDeliveryMode.FRAMES_ONLY,
                plannedFrameCount = plannedFrames,
                badgeText = "抽帧 $plannedFrames 张 · 原声分析",
                detailText = "将在本机提取 $plannedFrames 张关键变化帧，并用所选原声分析模型独立分析所选区间原声音轨随当轮发送；AI 如需细看某几秒可按需局部抽帧。",
                asrProviderLabel = asrLabel,
                oversizeNativeWarning = oversizeWarning,
            )
        } else {
            val subtitleHint = when {
                !meta.hasAudio -> "（该视频无音轨）"
                asrProvider == null -> "（未配置语音识别，暂不可附字幕）"
                else -> "（未开启字幕，可打开上方开关附带声音文字）"
            }
            ChatVideoDeliveryPlan(
                mode = ChatVideoDeliveryMode.FRAMES_ONLY,
                plannedFrameCount = plannedFrames,
                badgeText = "抽帧 $plannedFrames 张 · 仅画面",
                detailText = "将在本机提取 $plannedFrames 张关键变化帧随当轮发送，不包含声音$subtitleHint；AI 如需细看某几秒可按需局部抽帧。",
                asrProviderLabel = asrLabel,
                oversizeNativeWarning = oversizeWarning,
            )
        }
    }

    if (wantSubtitles) {
        return ChatVideoDeliveryPlan(
            mode = ChatVideoDeliveryMode.SUBTITLES_ONLY,
            plannedFrameCount = 0,
            badgeText = if (wantAudioAnalysis) "纯字幕 + 原声分析 · 仅文字" else "纯字幕 · 仅文字",
            detailText = if (wantAudioAnalysis) {
                "当前模型为纯文本模型（不支持看画面），将把所选区间音轨发往「$asrLabel」生成字幕，并用原声分析模型补充声音线索后以文字发送。"
            } else {
                "当前模型为纯文本模型（不支持看画面），仅把所选区间音轨发往「$asrLabel」生成字幕后以文字发送。"
            },
            asrProviderLabel = asrLabel,
            oversizeNativeWarning = null,
        )
    }

    if (wantAudioAnalysis) {
        return ChatVideoDeliveryPlan(
            mode = ChatVideoDeliveryMode.AUDIO_ANALYSIS_ONLY,
            plannedFrameCount = 0,
            badgeText = "视频原声分析 · 仅声音线索",
            detailText = "当前模型为纯文本模型（不支持看画面），将用所选原声分析模型独立分析视频音轨后以文字线索与转写发送。",
            asrProviderLabel = asrLabel,
            oversizeNativeWarning = null,
        )
    }

    val reason = if (asrProvider != null && meta.hasAudio) {
        "当前模型不支持看图片/视频；可打开「附带音轨字幕」让它读声音文字，或切换支持视觉的模型。"
    } else {
        "当前模型不支持看图片/视频，且未配置可用的语音识别服务；请切换支持视觉的模型（如 Gemini / GPT / Claude）或先配置语音识别。"
    }
    return ChatVideoDeliveryPlan(
        mode = ChatVideoDeliveryMode.UNSUPPORTED,
        plannedFrameCount = 0,
        badgeText = "当前模型不支持看视频",
        detailText = reason,
        asrProviderLabel = asrLabel,
        oversizeNativeWarning = null,
    )
}

internal sealed class PreparedChatVideoTurnResult {
    data class NativeVideo(
        val url: String,
        val mimeType: String,
        val byteSize: Long,
        val durationMs: Long,
        val startMs: Long,
        val endMs: Long,
        val canInspectMore: Boolean = false,
    ) : PreparedChatVideoTurnResult()

    /** ST `st-video/1` (`responses_video_read` / `google_inline_video`) full-clip delivery. */
    data class StVideo(
        val url: String,
        val mimeType: String,
        val byteSize: Long,
        val maxBytes: Long,
        val durationMs: Long,
        val audioSupported: Boolean,
        val mode: String = ST_VIDEO_MODE_RESPONSES_VIDEO_READ,
    ) : PreparedChatVideoTurnResult()

    data class KeyFrames(
        val frameSet: ExtractedVideoFrameSet,
        val rangeStartMs: Long,
        val rangeEndMs: Long,
        val subtitles: ExtractedVideoSubtitleResult?,
        val canInspectMore: Boolean,
        val audioAnalysis: ExtractedVideoAudioAnalysis? = null,
    ) : PreparedChatVideoTurnResult()

    data class SubtitlesOnly(
        val subtitles: ExtractedVideoSubtitleResult,
        val audioAnalysis: ExtractedVideoAudioAnalysis? = null,
    ) : PreparedChatVideoTurnResult()

    data class AudioAnalysisOnly(
        val audioAnalysis: ExtractedVideoAudioAnalysis,
    ) : PreparedChatVideoTurnResult()

    data class Skipped(val reason: String) : PreparedChatVideoTurnResult()
}

internal data class ProjectedChatVideoBinding(
    val messageId: Uuid,
    val videoRef: String,
    val videoUrl: String,
    val allowedStartMs: Long,
    val allowedEndMs: Long,
    val durationMs: Long,
    val canInspect: Boolean,
)

internal fun UIMessage.isEligibleHumanAttachmentTurn(): Boolean =
    role == MessageRole.USER && orbisEvent == null && !isSynthetic && !orbisRecalled

/**
 * Finds the LATEST `USER` message first, and ONLY then checks whether that latest `USER` message
 * is an eligible real human turn (not synthetic, not an `orbisEvent`, not recalled).
 * Never backtracks past a trailing synthetic/event/recalled `USER` message to reuse an older video/GIF.
 */
internal fun findCurrentTurnEligibleUserIndex(messages: List<UIMessage>): Int {
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    if (lastUserIndex < 0) return -1
    return if (messages[lastUserIndex].isEligibleHumanAttachmentTurn()) lastUserIndex else -1
}

private fun appendPreparedChatVideoParts(
    destination: MutableList<UIMessagePart>,
    meta: ChatVideoAttachmentMeta,
    prepared: PreparedChatVideoTurnResult,
) {
    when (prepared) {
        is PreparedChatVideoTurnResult.NativeVideo -> {
            destination.add(
                OrbisAttachmentMaterialFormat.nativeVideoHeaderPart(
                    videoRef = meta.videoRef,
                    durationMs = prepared.durationMs,
                    rangeStartMs = prepared.startMs,
                    rangeEndMs = prepared.endMs,
                    mimeType = prepared.mimeType,
                    byteSize = prepared.byteSize,
                )
            )
            destination.add(
                UIMessagePart.Video(
                    url = prepared.url,
                    metadata = buildJsonObject {
                        put(ORBIS_NATIVE_VIDEO_WIRE_KEY, true)
                        put("mime_type", prepared.mimeType)
                    },
                )
            )
        }

        is PreparedChatVideoTurnResult.StVideo -> {
            destination.add(
                UIMessagePart.Video(
                    url = prepared.url,
                    metadata = buildJsonObject {
                        put(ORBIS_ST_VIDEO_WIRE_KEY, true)
                        put(ORBIS_ST_VIDEO_MIME_KEY, prepared.mimeType)
                        put(ORBIS_ST_VIDEO_MAX_BYTES_KEY, prepared.maxBytes)
                    },
                )
            )
        }

        is PreparedChatVideoTurnResult.KeyFrames -> {
            val allowedBounds = resolvePreparedVideoBoundsMs(meta)
            val wireFrames = if (allowedBounds == null ||
                prepared.rangeStartMs < allowedBounds.first ||
                prepared.rangeEndMs > allowedBounds.second ||
                prepared.rangeEndMs <= prepared.rangeStartMs
            ) {
                emptyList()
            } else {
                prepared.frameSet.frames.filter { frame ->
                    frame.timestampMs in prepared.rangeStartMs..prepared.rangeEndMs &&
                        frame.timestampMs in allowedBounds.first..allowedBounds.second
                }
            }
            if (wireFrames.size != prepared.frameSet.frames.size || wireFrames.isEmpty()) {
                destination.add(
                    UIMessagePart.Text(
                        OrbisAttachmentMaterialFormat.formatVideoSkippedNote(
                            meta.videoRef,
                            "未能从所选视频区间提取到可核验的范围内画面帧，已跳过发送。",
                        )
                    )
                )
            } else {
                destination.add(
                    OrbisAttachmentMaterialFormat.videoFramesHeaderPart(
                        videoRef = meta.videoRef,
                        durationMs = prepared.frameSet.durationMs,
                        rangeStartMs = prepared.rangeStartMs,
                        rangeEndMs = prepared.rangeEndMs,
                        frameTimestampsMs = wireFrames.map { it.timestampMs },
                        hasSubtitles = prepared.subtitles != null,
                        canInspectMore = prepared.canInspectMore,
                        hasAudioAnalysis = prepared.audioAnalysis != null,
                    )
                )
                wireFrames.forEach { frame ->
                    destination.add(UIMessagePart.Image(frame.fileUrl))
                }
                prepared.subtitles?.let { sub ->
                    destination.add(
                        OrbisAttachmentMaterialFormat.videoSubtitlesPart(
                            videoRef = meta.videoRef,
                            asrSourceLabel = sub.asrLabel,
                            transcript = sub.transcript,
                            framesAttached = true,
                        )
                    )
                }
                prepared.audioAnalysis?.let { analysis ->
                    destination.add(
                        OrbisAttachmentMaterialFormat.videoAudioAnalysisPart(
                            videoRef = meta.videoRef,
                            analysis = analysis,
                            framesAttached = true,
                        )
                    )
                }
            }
        }

        is PreparedChatVideoTurnResult.SubtitlesOnly -> {
            destination.add(
                OrbisAttachmentMaterialFormat.videoSubtitlesPart(
                    videoRef = meta.videoRef,
                    asrSourceLabel = prepared.subtitles.asrLabel,
                    transcript = prepared.subtitles.transcript,
                    framesAttached = false,
                )
            )
            prepared.audioAnalysis?.let { analysis ->
                destination.add(
                    OrbisAttachmentMaterialFormat.videoAudioAnalysisPart(
                        videoRef = meta.videoRef,
                        analysis = analysis,
                        framesAttached = false,
                    )
                )
            }
        }

        is PreparedChatVideoTurnResult.AudioAnalysisOnly -> {
            destination.add(
                OrbisAttachmentMaterialFormat.videoAudioAnalysisPart(
                    videoRef = meta.videoRef,
                    analysis = prepared.audioAnalysis,
                    framesAttached = false,
                )
            )
        }

        is PreparedChatVideoTurnResult.Skipped -> {
            destination.add(
                UIMessagePart.Text(
                    OrbisAttachmentMaterialFormat.formatVideoSkippedNote(meta.videoRef, prepared.reason)
                )
            )
        }
    }
}

/**
 * Per-turn frozen video projection carrier for `GenerationLoop`:
 * - Resolves and prepares the eligible current-turn video ONCE per user turn (caching frames &
 *   subtitles in memory so tool continuations and retries never re-extract, re-transcribe, or
 *   rearrange attachment parts mid-turn).
 * - Exposes the exact [ProjectedChatVideoBinding] (`messageId`, `videoRef`, `videoUrl`,
 *   `allowedStartMs..allowedEndMs`, `canInspect`) of the actually projected video slice (including
 *   when the first video on a message was skipped and the second succeeded) so `orbis_video_inspect`
 *   strictly binds to what this turn actually projected.
 */
internal class OrbisChatVideoTurn(
    private val maxPartsPerTurn: Int = ORBIS_CHAT_VIDEO_MAX_PARTS_PER_TURN,
    private val useStVideoUniformText: Boolean = false,
    private val prepareVideoWithSlot: (suspend (Uuid, Int, UIMessagePart.Video, ChatVideoAttachmentMeta) -> PreparedChatVideoTurnResult)? = null,
    private val prepareVideo: suspend (UIMessagePart.Video, ChatVideoAttachmentMeta) -> PreparedChatVideoTurnResult = { _, _ ->
        PreparedChatVideoTurnResult.Skipped("未配置视频准备器")
    },
) {
    private data class FrozenVideoSlotSignature(
        val url: String,
        val mimeType: String,
        val videoRef: String,
        val startMs: Long,
        val effectiveEndMs: Long,
        val durationMs: Long,
        val includeSubtitles: Boolean,
        val preferNativeWhenSupported: Boolean,
        val width: Int,
        val height: Int,
        val confirmedStVideoMode: String?,
        val confirmedStVideoModelId: String?,
    )

    private var initialized: Boolean = false
    private var frozenMessageId: Uuid? = null
    private var frozenSlotSignatures: Map<Int, FrozenVideoSlotSignature> = emptyMap()
    private var frozenResultsByPartIndex: Map<Int, PreparedChatVideoTurnResult> = emptyMap()
    private var stAudioResolved: Boolean = false
    private var stAudioEnabled: Boolean? = null

    suspend fun resolveStAudioEnabledOnce(resolver: suspend () -> Boolean?): Boolean? {
        if (stAudioResolved) return stAudioEnabled
        return resolver().also {
            stAudioEnabled = it
            stAudioResolved = true
        }
    }

    @Volatile
    var activeBinding: ProjectedChatVideoBinding? = null
        private set

    @Volatile
    var activeStVideoMode: String? = null
        private set

    val hasConfirmedStGoogleInlineVideo: Boolean
        get() = activeStVideoMode == ST_VIDEO_MODE_GOOGLE_INLINE_VIDEO

    val isInitialized: Boolean
        get() = initialized

    private fun extractVideoSlotSignatures(message: UIMessage): Map<Int, FrozenVideoSlotSignature> {
        val map = linkedMapOf<Int, FrozenVideoSlotSignature>()
        message.parts.forEachIndexed { idx, part ->
            if (part is UIMessagePart.Video) {
                val meta = part.readChatVideoMeta()
                map[idx] = FrozenVideoSlotSignature(
                    url = part.url,
                    mimeType = meta.mimeType,
                    videoRef = meta.videoRef,
                    startMs = meta.startMs,
                    effectiveEndMs = meta.effectiveEndMs,
                    durationMs = meta.durationMs,
                    includeSubtitles = meta.includeSubtitles,
                    preferNativeWhenSupported = meta.preferNativeWhenSupported,
                    width = meta.width,
                    height = meta.height,
                    confirmedStVideoMode = meta.confirmedStVideoMode,
                    confirmedStVideoModelId = meta.confirmedStVideoModelId,
                )
            }
        }
        return map
    }

    suspend fun project(messages: List<UIMessage>): List<UIMessage> {
        val eligibleIndex = findCurrentTurnEligibleUserIndex(messages)
        val isInitialHumanTurn = eligibleIndex >= 0 &&
            messages.drop(eligibleIndex + 1).none { it.role == MessageRole.ASSISTANT || it.role == MessageRole.TOOL }
        if (initialized) {
            val sameMessage = eligibleIndex >= 0 && frozenMessageId != null && messages[eligibleIndex].id == frozenMessageId
            if (!sameMessage) {
                activeBinding = null
                activeStVideoMode = null
            } else {
                val currentSignatures = extractVideoSlotSignatures(messages[eligibleIndex])
                if (currentSignatures != frozenSlotSignatures) {
                    // Same message ID had its video URL or trim range modified — refresh frozen state & binding.
                    initialized = false
                }
            }
        }
        if (!initialized) {
            initialized = true
            if (eligibleIndex >= 0) {
                val target = messages[eligibleIndex]
                frozenMessageId = target.id
                frozenSlotSignatures = extractVideoSlotSignatures(target)
                var remainingBudget = maxPartsPerTurn.coerceAtLeast(0)
                val preparedByPart = linkedMapOf<Int, PreparedChatVideoTurnResult>()
                var bound: ProjectedChatVideoBinding? = null
                target.parts.forEachIndexed { partIdx, part ->
                    if (part !is UIMessagePart.Video || remainingBudget <= 0) return@forEachIndexed
                    val meta = part.readChatVideoMeta()
                    val prepared = prepareVideoWithSlot?.invoke(target.id, partIdx, part, meta)
                        ?: prepareVideo(part, meta)
                    preparedByPart[partIdx] = prepared
                    if (prepared !is PreparedChatVideoTurnResult.Skipped) {
                        remainingBudget -= 1
                        if (bound == null) {
                            bound = when (prepared) {
                                is PreparedChatVideoTurnResult.KeyFrames -> ProjectedChatVideoBinding(
                                    messageId = target.id,
                                    videoRef = meta.videoRef,
                                    videoUrl = part.url,
                                    allowedStartMs = prepared.rangeStartMs,
                                    allowedEndMs = prepared.rangeEndMs,
                                    durationMs = prepared.frameSet.durationMs,
                                    canInspect = prepared.canInspectMore,
                                )
                                is PreparedChatVideoTurnResult.NativeVideo -> ProjectedChatVideoBinding(
                                    messageId = target.id,
                                    videoRef = meta.videoRef,
                                    videoUrl = part.url,
                                    allowedStartMs = prepared.startMs,
                                    allowedEndMs = prepared.endMs,
                                    durationMs = prepared.durationMs,
                                    canInspect = prepared.canInspectMore,
                                )
                                is PreparedChatVideoTurnResult.StVideo -> ProjectedChatVideoBinding(
                                    messageId = target.id,
                                    videoRef = meta.videoRef,
                                    videoUrl = part.url,
                                    allowedStartMs = 0L,
                                    allowedEndMs = prepared.durationMs,
                                    durationMs = prepared.durationMs,
                                    // Model reads frames/audio on demand via ST Responses video_read;
                                    // do not expose overlapping local orbis_video_inspect.
                                    canInspect = false,
                                )
                                is PreparedChatVideoTurnResult.SubtitlesOnly -> ProjectedChatVideoBinding(
                                    messageId = target.id,
                                    videoRef = meta.videoRef,
                                    videoUrl = part.url,
                                    allowedStartMs = meta.startMs.coerceAtLeast(0L),
                                    allowedEndMs = meta.effectiveEndMs,
                                    durationMs = meta.durationMs,
                                    canInspect = false,
                                )
                                is PreparedChatVideoTurnResult.AudioAnalysisOnly -> ProjectedChatVideoBinding(
                                    messageId = target.id,
                                    videoRef = meta.videoRef,
                                    videoUrl = part.url,
                                    allowedStartMs = meta.startMs.coerceAtLeast(0L),
                                    allowedEndMs = meta.effectiveEndMs,
                                    durationMs = meta.durationMs,
                                    canInspect = false,
                                )
                                is PreparedChatVideoTurnResult.Skipped -> null
                            }
                        }
                    }
                }
                frozenResultsByPartIndex = preparedByPart
                activeBinding = bound
                activeStVideoMode = preparedByPart.values
                    .filterIsInstance<PreparedChatVideoTurnResult.StVideo>()
                    .firstOrNull()
                    ?.mode
            } else {
                frozenMessageId = null
                frozenSlotSignatures = emptyMap()
                frozenResultsByPartIndex = emptyMap()
                activeBinding = null
                activeStVideoMode = null
            }
        }

        if (messages.none { msg -> msg.parts.any { it is UIMessagePart.Video } }) return messages
        val currentId = frozenMessageId

        return messages.mapIndexed { index, message ->
            if (message.parts.none { it is UIMessagePart.Video }) return@mapIndexed message
            val isCurrentFrozen = index == eligibleIndex && currentId != null && message.id == currentId
            val currentHasStVideo = isCurrentFrozen &&
                frozenResultsByPartIndex.values.any { it is PreparedChatVideoTurnResult.StVideo }

            val projectedParts = if (currentHasStVideo) {
                projectStVideoUserMessage(
                    message = message,
                    frozenResultsByPartIndex = frozenResultsByPartIndex,
                    emitWireVideo = isInitialHumanTurn,
                )
            } else if (!isCurrentFrozen && useStVideoUniformText) {
                projectStVideoHistoricalUserMessage(message)
            } else {
                buildList<UIMessagePart> {
                    message.parts.forEachIndexed { partIdx, part ->
                        if (part !is UIMessagePart.Video) {
                            add(part)
                            return@forEachIndexed
                        }
                        val meta = part.readChatVideoMeta()
                        if (!isCurrentFrozen) {
                            add(
                                UIMessagePart.Text(
                                    OrbisAttachmentMaterialFormat.formatHistoricalVideoPlaceholder(
                                        videoRef = meta.videoRef,
                                        durationMs = meta.durationMs.takeIf { it > 0L },
                                        hadSubtitles = meta.includeSubtitles,
                                    )
                                )
                            )
                            return@forEachIndexed
                        }
                        val prepared = frozenResultsByPartIndex[partIdx]
                        if (prepared == null) {
                            add(
                                UIMessagePart.Text(
                                    OrbisAttachmentMaterialFormat.formatVideoSkippedNote(
                                        meta.videoRef,
                                        "单轮最多处理 $maxPartsPerTurn 段视频，超出部分未展开。",
                                    )
                                )
                            )
                        } else {
                            appendPreparedChatVideoParts(this, meta, prepared)
                        }
                    }
                }
            }
            if (projectedParts == message.parts) message else message.copy(parts = projectedParts)
        }
    }

    private fun projectStVideoUserMessage(
        message: UIMessage,
        frozenResultsByPartIndex: Map<Int, PreparedChatVideoTurnResult>,
        emitWireVideo: Boolean,
    ): List<UIMessagePart> {
        var strippedAudio = false
        val nonVideoParts = buildList<UIMessagePart> {
            message.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Video -> {}
                    // Never mix independent input_audio with ST st_video on the same user turn.
                    is UIMessagePart.Audio -> {
                        strippedAudio = true
                    }
                    // Strip stale native-audio-attached notice produced before video projection when audio is removed.
                    is UIMessagePart.Text -> {
                        if (part.text == ORBIS_NATIVE_AUDIO_ATTACHED_NOTE) {
                            strippedAudio = true
                        } else {
                            add(part)
                        }
                    }
                    else -> add(part)
                }
            }
        }
        val hasUserOrTranscriptText = nonVideoParts.any { it is UIMessagePart.Text && it.text.isNotBlank() }
        val normalizedNonVideo = buildList<UIMessagePart> {
            if (hasUserOrTranscriptText) {
                addAll(nonVideoParts)
            } else {
                add(UIMessagePart.Text(ORBIS_ST_VIDEO_FALLBACK_CAPTION))
                nonVideoParts.filterNot { it is UIMessagePart.Text }.forEach { add(it) }
            }
            if (strippedAudio && none { it is UIMessagePart.Text && it.text == ORBIS_ST_VIDEO_AUDIO_OMITTED_NOTE }) {
                add(UIMessagePart.Text(ORBIS_ST_VIDEO_AUDIO_OMITTED_NOTE))
            }
        }
        if (!emitWireVideo) {
            // Tool continuation / resumed turn: identical text only, never re-upload st_video.
            return normalizedNonVideo
        }
        val stVideoResult = frozenResultsByPartIndex.values
            .filterIsInstance<PreparedChatVideoTurnResult.StVideo>()
            .firstOrNull() ?: return normalizedNonVideo
        return buildList {
            addAll(normalizedNonVideo)
            add(
                UIMessagePart.Video(
                    url = stVideoResult.url,
                    metadata = buildJsonObject {
                        put(ORBIS_ST_VIDEO_WIRE_KEY, true)
                        put(ORBIS_ST_VIDEO_MIME_KEY, stVideoResult.mimeType)
                        put(ORBIS_ST_VIDEO_MAX_BYTES_KEY, stVideoResult.maxBytes)
                    },
                )
            )
        }
    }

    private fun projectStVideoHistoricalUserMessage(message: UIMessage): List<UIMessagePart> {
        val nonVideoParts = message.parts.filterNot { it is UIMessagePart.Video }
        val hasNonBlankText = nonVideoParts.any { it is UIMessagePart.Text && it.text.isNotBlank() }
        if (hasNonBlankText) return nonVideoParts
        return buildList {
            add(UIMessagePart.Text(ORBIS_ST_VIDEO_FALLBACK_CAPTION))
            nonVideoParts.filterNot { it is UIMessagePart.Text }.forEach { add(it) }
        }
    }
}

/**
 * Projects `UIMessagePart.Video` onto the request copy without mutating persisted chat history:
 * - Current real human user turn only (never backtracks past a synthetic/event/recalled USER).
 * - Earlier turns ALWAYS degrade to a short text placeholder (or uniform caption text under ST `st-video/1`).
 * - Never sends both raw video and extracted frames for the same attachment.
 */
internal suspend fun projectOrbisChatVideoForRequest(
    messages: List<UIMessage>,
    maxPartsPerTurn: Int = ORBIS_CHAT_VIDEO_MAX_PARTS_PER_TURN,
    useStVideoUniformText: Boolean = false,
    prepareVideo: suspend (UIMessagePart.Video, ChatVideoAttachmentMeta) -> PreparedChatVideoTurnResult,
): List<UIMessage> {
    if (messages.none { msg -> msg.parts.any { it is UIMessagePart.Video } }) return messages
    return OrbisChatVideoTurn(
        maxPartsPerTurn = maxPartsPerTurn,
        useStVideoUniformText = useStVideoUniformText,
        prepareVideo = prepareVideo,
    ).project(messages)
}

/**
 * Resolves transient Phase 2 `orbis_video_inspect` frame handles ONLY inside current-turn tool
 * outputs at provider-request time, folding older turns cleanly to text placeholders.
 */
internal fun projectOrbisChatVideoInspectHandles(
    assistantId: String,
    conversationId: String?,
    messages: List<UIMessage>,
    modelSupportsImages: Boolean,
    resolveHandle: (String) -> String? = { handle ->
        if (conversationId == null) null
        else OrbisChatVideoInspectStore.resolveFileUrl(assistantId, conversationId, handle)
    },
): List<UIMessage> {
    val prefix = me.rerere.rikkahub.data.orbis.video.OrbisChatVideoLimits.INSPECT_HANDLE_PREFIX
    val hasAnyHandle = messages.any { msg ->
        msg.parts.any { part ->
            (part is UIMessagePart.Image && part.url.startsWith(prefix)) ||
                (part is UIMessagePart.Tool && part.output.any { it is UIMessagePart.Image && it.url.startsWith(prefix) })
        }
    }
    if (!hasAnyHandle) return messages

    val eligibleUserIndex = findCurrentTurnEligibleUserIndex(messages)
    fun projectList(parts: List<UIMessagePart>, allowResolve: Boolean): List<UIMessagePart> = parts.map { part ->
        if (part is UIMessagePart.Image && part.url.startsWith(prefix)) {
            val resolved = if (allowResolve && modelSupportsImages) resolveHandle(part.url) else null
            if (resolved != null) UIMessagePart.Image(resolved)
            else UIMessagePart.Text("[历史视频局部细看画面已自动折叠；如需重新查看请再次调用 orbis_video_inspect。]")
        } else part
    }

    return messages.mapIndexed { idx, msg ->
        msg.copy(parts = msg.parts.map { part ->
            if (part is UIMessagePart.Tool) {
                part.copy(output = projectList(part.output, eligibleUserIndex >= 0 && idx > eligibleUserIndex))
            } else {
                projectList(listOf(part), eligibleUserIndex >= 0 && idx >= eligibleUserIndex).single()
            }
        })
    }
}

/**
 * Pure-JVM reconciliation between persisted attachment metadata and live probed video facts.
 * - Live probed duration always takes precedence over stale metadata duration.
 * - Whenever live duration could not be probed OR differs from non-zero metadata duration, raw
 *   `NATIVE_VIDEO` passthrough is disabled and bounds are re-clamped strictly inside the live file.
 */
internal fun reconcileChatVideoMetaWithProbe(
    meta: ChatVideoAttachmentMeta,
    probedDurationMs: Long?,
    probedHasAudio: Boolean?,
    probedMimeType: String?,
    fileSizeBytes: Long,
    probedWidth: Int? = null,
    probedHeight: Int? = null,
): ChatVideoAttachmentMeta {
    val liveDurationMs = probedDurationMs?.takeIf { it > 0L }
    val durationMismatch = liveDurationMs == null || (meta.durationMs > 0L && meta.durationMs != liveDurationMs)
    val effectiveDurationMs = liveDurationMs ?: meta.durationMs.coerceAtLeast(0L)
    val reconciledEndMs = when {
        meta.hasInvalidBounds -> meta.endMs
        meta.endMs > 0L && effectiveDurationMs > 0L -> min(meta.endMs, effectiveDurationMs)
        else -> meta.endMs
    }
    return meta.copy(
        durationMs = effectiveDurationMs,
        endMs = reconciledEndMs,
        hasAudio = probedHasAudio ?: meta.hasAudio,
        fileSizeBytes = fileSizeBytes,
        mimeType = probedMimeType ?: meta.mimeType,
        preferNativeWhenSupported = meta.preferNativeWhenSupported && !durationMismatch,
        width = probedWidth?.takeIf { it > 0 } ?: meta.width,
        height = probedHeight?.takeIf { it > 0 } ?: meta.height,
    )
}

/**
 * Android-side executor for [projectOrbisChatVideoForRequest].
 * Evaluates the live model/provider plan, extracts deterministic cached keyframes and/or ASR
 * subtitles, or prepares verified native Gemini passthrough cleanly.
 */
/**
 * Resolves the exact bounded `[startMs, endMs)` slice for `prepareAndroidChatVideoTurn`.
 * - When `durationMs > 0`: clamps into `[0, durationMs]` and rejects empty spans.
 * - When `durationMs <= 0` (both stored and live probe durations unknown): preserves an explicit
 *   valid trim range (`startMs >= 0 && endMs > startMs`), and returns `null` (fail-closed) when
 *   no verifiable range exists (including `0..0`) rather than silently expanding to `0..180s`.
 */
internal fun resolvePreparedVideoBoundsMs(meta: ChatVideoAttachmentMeta): Pair<Long, Long>? {
    if (meta.hasInvalidBounds) return null
    if (meta.durationMs > 0L) {
        val startMs = meta.startMs.coerceIn(0L, meta.durationMs)
        val endMs = meta.effectiveEndMs.coerceIn(startMs, meta.durationMs)
        return if (endMs > startMs) startMs to endMs else null
    }
    return if (meta.startMs >= 0L && meta.endMs > meta.startMs) {
        meta.startMs to meta.endMs
    } else {
        null
    }
}

internal suspend fun prepareAndroidChatVideoTurn(
    context: Context,
    httpClient: OkHttpClient,
    model: Model?,
    provider: ProviderSetting?,
    settings: Settings,
    assistant: Assistant,
    canInspectMore: Boolean,
    part: UIMessagePart.Video,
    meta: ChatVideoAttachmentMeta,
    stVideoCapability: StVideoCapability? = null,
    conversationId: Uuid? = null,
    messageId: Uuid? = null,
    partIndex: Int = 0,
): PreparedChatVideoTurnResult {
    val file = resolveChatVideoFile(part.url)
        ?: return PreparedChatVideoTurnResult.Skipped("本机视频文件不可用或已被移除")
    if (!file.isFile || file.length() <= 0L) {
        return PreparedChatVideoTurnResult.Skipped("本机视频文件已缺失")
    }

    val probed = OrbisChatVideoProcessor.probeVideoFile(file)
    val hydratedMeta = reconcileChatVideoMetaWithProbe(
        meta = meta,
        probedDurationMs = probed?.durationMs,
        probedHasAudio = probed?.hasAudio,
        probedMimeType = probed?.mimeType,
        fileSizeBytes = file.length(),
        probedWidth = probed?.width,
        probedHeight = probed?.height,
    )
    val (startMs, endMs) = resolvePreparedVideoBoundsMs(hydratedMeta)
        ?: return PreparedChatVideoTurnResult.Skipped("所选视频时间区间无效、未知或超出实际片长，已拒绝发送")
    val openAiRoute = resolveEffectiveOpenAiVideoRoute(model, assistant)
    val resolvedStCap = if (openAiRoute.hasMessagesOverride || openAiRoute.hasInvalidModelOverride) {
        null
    } else {
        stVideoCapability ?: OrbisStVideoCapabilityClient.resolveCapability(
            client = httpClient,
            provider = provider,
            model = model,
            effectiveModelIdOverride = openAiRoute.effectiveModelId,
        )
    }
    val plan = resolveChatVideoDeliveryPlan(
        model = model,
        provider = provider,
        settings = settings,
        assistant = assistant,
        meta = hydratedMeta,
        stVideoCapability = resolvedStCap,
        requirePreviewConfirmationForSt = true,
    )

    val videoAudioConfig = if (hydratedMeta.hasAudio && conversationId != null && messageId != null) {
        OrbisAudioAnalysis.captureConfig(settings, assistant)
    } else null

    suspend fun runOptionalVideoAudioAnalysis(rangeStartMs: Long, rangeEndMs: Long): ExtractedVideoAudioAnalysis? {
        val cfg = videoAudioConfig ?: return null
        val convId = conversationId ?: return null
        val msgId = messageId ?: return null
        if (cfg.errorCode != null) {
            return ExtractedVideoAudioAnalysis(
                status = "failed",
                modelName = cfg.modelName,
                errorCode = cfg.errorCode,
            )
        }
        val wav = runCatching {
            OrbisChatVideoProcessor.extractAudioTrackToAnalysisWav(context, file, rangeStartMs, rangeEndMs)
        }.getOrElse {
            return ExtractedVideoAudioAnalysis(
                status = "failed",
                modelName = cfg.modelName,
                errorCode = "video_audio_extract_failed",
            )
        }
        return OrbisAudioAnalysis.analyzeVideoAudio(
            context = context,
            config = cfg,
            conversationId = convId,
            messageId = msgId,
            partIndex = partIndex,
            wavFile = wav.wavFile,
            truncatedByDurationCap = wav.truncatedByDurationCap,
        )
    }

    return when (plan.mode) {
        ChatVideoDeliveryMode.NATIVE_VIDEO -> {
            if (file.length() <= ORBIS_DEFAULT_WIRE_VIDEO_MAX_BYTES &&
                hydratedMeta.isConfirmedFullRange && !hydratedMeta.isTrimmed) {
                PreparedChatVideoTurnResult.NativeVideo(
                    url = part.url,
                    mimeType = hydratedMeta.mimeType,
                    byteSize = file.length(),
                    durationMs = hydratedMeta.durationMs,
                    startMs = startMs,
                    endMs = endMs,
                    canInspectMore = canInspectMore,
                )
            } else {
                // Safety fallback: never double-send; switch cleanly to local keyframes (+ optional audio analysis)
                extractFramesAndOptionalSubtitles(
                    context = context,
                    httpClient = httpClient,
                    settings = settings,
                    file = file,
                    startMs = startMs,
                    endMs = endMs,
                    withSubtitles = false,
                    canInspectMore = canInspectMore,
                    strictBounds = hydratedMeta.isTrimmed,
                    analyzeAudio = ::runOptionalVideoAudioAnalysis,
                )
            }
        }

        ChatVideoDeliveryMode.ST_VIDEO_READ, ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO -> {
            val cap = resolvedStCap?.takeIf { it.isCompatible() }
            val maxBytes = cap?.let { min(it.maxBytes, ORBIS_ST_VIDEO_DEFAULT_MAX_BYTES) } ?: 0L
            val mimeNorm = hydratedMeta.mimeType.trim().lowercase(Locale.ROOT)
            val confirmedMatch = cap != null &&
                hydratedMeta.confirmedStVideoMode == cap.mode &&
                !hydratedMeta.confirmedStVideoModelId.isNullOrBlank() &&
                hydratedMeta.confirmedStVideoModelId == openAiRoute.effectiveModelId
            if (confirmedMatch &&
                hydratedMeta.isConfirmedFullRange &&
                !hydratedMeta.isTrimmed &&
                file.length() in 1L..maxBytes &&
                hydratedMeta.durationMs in 1L..cap.maxDurationMs &&
                hydratedMeta.pixelCount in 1L..cap.maxPixels &&
                mimeNorm in cap.mimeTypes
            ) {
                PreparedChatVideoTurnResult.StVideo(
                    url = part.url,
                    mimeType = mimeNorm,
                    byteSize = file.length(),
                    maxBytes = maxBytes,
                    durationMs = hydratedMeta.durationMs,
                    audioSupported = cap.audio,
                    mode = cap.mode,
                )
            } else {
                extractFramesAndOptionalSubtitles(
                    context = context,
                    httpClient = httpClient,
                    settings = settings,
                    file = file,
                    startMs = startMs,
                    endMs = endMs,
                    withSubtitles = hydratedMeta.includeSubtitles,
                    canInspectMore = canInspectMore,
                    strictBounds = hydratedMeta.isTrimmed,
                    analyzeAudio = ::runOptionalVideoAudioAnalysis,
                )
            }
        }

        ChatVideoDeliveryMode.FRAMES_WITH_SUBTITLES -> extractFramesAndOptionalSubtitles(
            context = context,
            httpClient = httpClient,
            settings = settings,
            file = file,
            startMs = startMs,
            endMs = endMs,
            withSubtitles = true,
            canInspectMore = canInspectMore,
            strictBounds = hydratedMeta.isTrimmed,
            analyzeAudio = ::runOptionalVideoAudioAnalysis,
        )

        ChatVideoDeliveryMode.FRAMES_ONLY -> extractFramesAndOptionalSubtitles(
            context = context,
            httpClient = httpClient,
            settings = settings,
            file = file,
            startMs = startMs,
            endMs = endMs,
            withSubtitles = false,
            canInspectMore = canInspectMore,
            strictBounds = hydratedMeta.isTrimmed,
            analyzeAudio = ::runOptionalVideoAudioAnalysis,
        )

        ChatVideoDeliveryMode.SUBTITLES_ONLY -> {
            val asr = settings.getSelectedASRProvider()
                ?: return PreparedChatVideoTurnResult.Skipped("未配置可用的语音识别服务")
            val sub = runCatching {
                OrbisChatVideoProcessor.extractAndTranscribeSubtitles(context, httpClient, asr, file, startMs, endMs)
            }.getOrElse { err ->
                return PreparedChatVideoTurnResult.Skipped("视频音轨字幕转写失败：${err.message ?: "请稍后重试"}")
            }
            val analysis = runOptionalVideoAudioAnalysis(startMs, endMs)
            PreparedChatVideoTurnResult.SubtitlesOnly(sub, audioAnalysis = analysis)
        }

        ChatVideoDeliveryMode.AUDIO_ANALYSIS_ONLY -> {
            val analysis = runOptionalVideoAudioAnalysis(startMs, endMs)
                ?: return PreparedChatVideoTurnResult.Skipped("当前未开启或未配置可用的原声分析模型")
            PreparedChatVideoTurnResult.AudioAnalysisOnly(analysis)
        }

        ChatVideoDeliveryMode.UNSUPPORTED -> PreparedChatVideoTurnResult.Skipped(plan.detailText)
    }
}

private suspend fun extractFramesAndOptionalSubtitles(
    context: Context,
    httpClient: OkHttpClient,
    settings: Settings,
    file: File,
    startMs: Long,
    endMs: Long,
    withSubtitles: Boolean,
    canInspectMore: Boolean,
    strictBounds: Boolean = false,
    analyzeAudio: (suspend (Long, Long) -> ExtractedVideoAudioAnalysis?)? = null,
): PreparedChatVideoTurnResult {
    val frameSet = runCatching {
        OrbisChatVideoProcessor.extractKeyFrames(
            context = context,
            file = file,
            startMs = startMs,
            endMs = endMs,
            strictBounds = strictBounds,
        )
    }.getOrElse { err ->
        return PreparedChatVideoTurnResult.Skipped("本地视频抽帧失败：${err.message ?: "视频编码暂不受本机解码器支持"}")
    }
    if (frameSet.frames.isEmpty()) {
        return PreparedChatVideoTurnResult.Skipped("未能从该视频所选区间提取到有效画面帧")
    }
    val effectiveEndMs = if (frameSet.durationMs > 0L) min(endMs, frameSet.durationMs) else endMs
    if (effectiveEndMs <= startMs || frameSet.frames.any { it.timestampMs !in startMs..effectiveEndMs }) {
        return PreparedChatVideoTurnResult.Skipped("所选视频区间与实际片长无有效交集或存在越界帧，已拒绝发送")
    }
    val subtitles = if (withSubtitles) {
        val asr = settings.getSelectedASRProvider()
        if (asr != null && OrbisVoiceCallPreflight.asrFailure(asr) == null) {
            runCatching {
                OrbisChatVideoProcessor.extractAndTranscribeSubtitles(context, httpClient, asr, file, startMs, effectiveEndMs)
            }.getOrNull()
        } else null
    } else null
    val audioAnalysis = analyzeAudio?.invoke(startMs, effectiveEndMs)

    return PreparedChatVideoTurnResult.KeyFrames(
        frameSet = frameSet,
        rangeStartMs = startMs,
        rangeEndMs = effectiveEndMs,
        subtitles = subtitles,
        canInspectMore = canInspectMore,
        audioAnalysis = audioAnalysis,
    )
}

internal fun resolveChatVideoFile(url: String): File? = resolveLocalFileFromUri(url)
