package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.StVideoCapability
import me.rerere.ai.ui.UIMessagePart
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ChatVideoDeliveryMode
import me.rerere.rikkahub.data.model.OrbisAttachmentMaterialFormat
import me.rerere.rikkahub.data.model.readChatVideoMeta
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.model.finalizeVideoMetaOnPreviewConfirm
import me.rerere.rikkahub.data.model.resolveChatVideoDeliveryPlan
import me.rerere.rikkahub.data.model.resolveChatVideoFile
import me.rerere.rikkahub.data.model.resolveEffectiveOpenAiVideoRoute
import me.rerere.rikkahub.data.model.resolvePreparedVideoBoundsMs
import me.rerere.rikkahub.data.model.withChatVideoMeta
import me.rerere.rikkahub.data.orbis.video.OrbisChatVideoProcessor
import me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Merges a fresh local `probeVideoFile` result into preview dialog metadata without throwing on
 * inverted bounds, without silently wiping an explicit trim range when probe duration is 0, and
 * WITHOUT silently expanding a disjoint out-of-range selection (e.g. 5–8s on a 4s clip) to full
 * 0–duration (which would falsely turn a trimmed clip into full-range `NATIVE_VIDEO`).
 * - Disjoint (`startMs >= probe.durationMs`): keeps original `startMs`/`endMs` with the new
 *   `durationMs` so `meta.hasInvalidBounds == true`, `plan.mode == UNSUPPORTED`, and the UI prompts
 *   the user to re-select while disabling confirm.
 * - Partial overlap (`startMs < probe.durationMs < endMs`): preserves `[startMs, probe.durationMs]`.
 */
internal fun mergeVideoProbeIntoPreviewMeta(
    meta: ChatVideoAttachmentMeta,
    probe: me.rerere.rikkahub.data.orbis.video.ChatVideoProbeInfo,
): ChatVideoAttachmentMeta {
    // Preserve already-invalid selections (negative bounds or explicit non-zero endMs <= startMs)
    // so the preview UI keeps hasInvalidBounds=true and requires explicit re-selection.
    val hasExplicitInvalidSelection = meta.startMs < 0L ||
        meta.endMs < 0L ||
        (meta.endMs > 0L && meta.endMs <= meta.startMs)
    val probedWidth = if (probe.width > 0) probe.width else meta.width
    val probedHeight = if (probe.height > 0) probe.height else meta.height
    if (hasExplicitInvalidSelection) {
        return meta.copy(
            durationMs = if (probe.durationMs > 0L) probe.durationMs else meta.durationMs,
            hasAudio = probe.hasAudio,
            fileSizeBytes = probe.fileSizeBytes,
            mimeType = probe.mimeType,
            width = probedWidth,
            height = probedHeight,
        )
    }
    if (probe.durationMs <= 0L) {
        return meta.copy(
            hasAudio = probe.hasAudio,
            fileSizeBytes = probe.fileSizeBytes,
            mimeType = probe.mimeType,
            width = probedWidth,
            height = probedHeight,
        )
    }
    if (meta.startMs >= probe.durationMs) {
        return meta.copy(
            durationMs = probe.durationMs,
            hasAudio = probe.hasAudio,
            fileSizeBytes = probe.fileSizeBytes,
            mimeType = probe.mimeType,
            width = probedWidth,
            height = probedHeight,
        )
    }
    val s = meta.startMs.coerceIn(0L, probe.durationMs)
    val candidateEnd = meta.endMs.takeIf { it > s } ?: probe.durationMs
    val e = candidateEnd.coerceIn(s, probe.durationMs)
    if (e <= s) {
        return meta.copy(
            durationMs = probe.durationMs,
            hasAudio = probe.hasAudio,
            fileSizeBytes = probe.fileSizeBytes,
            mimeType = probe.mimeType,
            width = probedWidth,
            height = probedHeight,
        )
    }
    return meta.copy(
        durationMs = probe.durationMs,
        startMs = s,
        endMs = e,
        hasAudio = probe.hasAudio,
        fileSizeBytes = probe.fileSizeBytes,
        mimeType = probe.mimeType,
        width = probedWidth,
        height = probedHeight,
    )
}

@Composable
internal fun OrbisVideoPreviewDialog(
    videoPart: UIMessagePart.Video,
    settings: Settings,
    assistant: Assistant = settings.getCurrentAssistant(),
    confirmLabel: String = "添加到输入框",
    onDismiss: () -> Unit,
    onConfirm: (UIMessagePart.Video) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val initialMeta = remember(videoPart) { videoPart.readChatVideoMeta() }
    val localFile = remember(videoPart.url) { resolveChatVideoFile(videoPart.url) }

    var meta by remember(videoPart) { mutableStateOf(initialMeta) }
    var probing by remember(videoPart.url) { mutableStateOf(initialMeta.durationMs <= 0L) }
    var resolutionLabel by remember(videoPart.url) { mutableStateOf<String?>(null) }
    var showInAppPlayer by remember(videoPart.url) { mutableStateOf(false) }

    LaunchedEffect(videoPart.url) {
        val file = localFile ?: run {
            probing = false
            return@LaunchedEffect
        }
        probing = true
        val probe = withContext(Dispatchers.IO) { OrbisChatVideoProcessor.probeVideoFile(file) }
        if (probe != null) {
            if (probe.width > 0 && probe.height > 0) {
                resolutionLabel = "${probe.width}×${probe.height}"
            }
            meta = mergeVideoProbeIntoPreviewMeta(meta, probe)
        }
        probing = false
    }

    val thumbFile by produceState<File?>(null, videoPart.url, meta.startMs) {
        val file = localFile ?: return@produceState
        value = OrbisChatVideoProcessor.extractThumbnailFile(context, file, meta.startMs)
    }

    val model = remember(settings, assistant) {
        settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
    }
    val provider = remember(settings, model) {
        model?.findProvider(settings.providers)
    }
    val openAiRoute = remember(model, assistant) {
        resolveEffectiveOpenAiVideoRoute(model, assistant)
    }
    val eligibleStVideoRoute = remember(provider, model, openAiRoute) {
        !openAiRoute.hasMessagesOverride &&
            !openAiRoute.hasInvalidModelOverride &&
            OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
                provider = provider,
                model = model,
                effectiveModelIdOverride = openAiRoute.effectiveModelId,
            )
    }
    var stVideoCapability by remember(provider?.id, openAiRoute.effectiveModelId) { mutableStateOf<StVideoCapability?>(null) }
    var probingStVideo by remember(provider?.id, openAiRoute.effectiveModelId) { mutableStateOf(eligibleStVideoRoute) }
    LaunchedEffect(provider, model, openAiRoute, eligibleStVideoRoute) {
        if (!eligibleStVideoRoute) {
            stVideoCapability = null
            probingStVideo = false
            return@LaunchedEffect
        }
        probingStVideo = true
        val httpClient = runCatching {
            GlobalContext.getOrNull()?.getOrNull<OkHttpClient>()
        }.getOrNull() ?: OkHttpClient()
        stVideoCapability = OrbisStVideoCapabilityClient.resolveCapability(
            client = httpClient,
            provider = provider,
            model = model,
            effectiveModelIdOverride = openAiRoute.effectiveModelId,
            forceRefresh = true,
        )
        probingStVideo = false
    }
    val plan = remember(model, provider, settings, assistant, meta, stVideoCapability) {
        resolveChatVideoDeliveryPlan(model, provider, settings, assistant, meta, stVideoCapability)
    }
    val isGoogleProvider = provider is ProviderSetting.Google && provider.enabled
    val sizeMbText = remember(meta.fileSizeBytes) {
        String.format(Locale.US, "%.1f MB", meta.fileSizeBytes.toDouble() / (1024.0 * 1024.0))
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("发送视频预览", fontSize = 17.sp, fontWeight = FontWeight.Bold)

                // Thumbnail preview box (tap to play directly in Orbis)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A1D24))
                        .clickable(enabled = !probing) { showInAppPlayer = true },
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbFile != null) {
                        AsyncImage(
                            model = thumbFile,
                            contentDescription = "视频首帧预览",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else if (probing) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Color.White)
                    } else {
                        Icon(HugeIcons.Video01, contentDescription = null, tint = Color.White)
                    }
                    if (!probing) {
                        Surface(
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.55f),
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = HugeIcons.Play,
                                    contentDescription = "点击预览播放视频",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Black.copy(alpha = 0.65f),
                    ) {
                        val infoParts = buildList {
                            if (meta.durationMs > 0L) add(OrbisAttachmentMaterialFormat.formatDurationLabel(meta.durationMs))
                            resolutionLabel?.let { add(it) }
                            if (meta.fileSizeBytes > 0L) add(sizeMbText)
                        }
                        Text(
                            text = infoParts.joinToString(" · ").ifBlank { "视频" },
                            color = Color.White,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }

                // Live delivery mode badge
                val badgeContainerColor = when (plan.mode) {
                    ChatVideoDeliveryMode.UNSUPPORTED -> MaterialTheme.colorScheme.errorContainer
                    ChatVideoDeliveryMode.NATIVE_VIDEO,
                    ChatVideoDeliveryMode.ST_VIDEO_READ,
                    ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO,
                    -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val badgeTextColor = when (plan.mode) {
                    ChatVideoDeliveryMode.UNSUPPORTED -> MaterialTheme.colorScheme.onErrorContainer
                    ChatVideoDeliveryMode.NATIVE_VIDEO,
                    ChatVideoDeliveryMode.ST_VIDEO_READ,
                    ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO,
                    -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = badgeContainerColor,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (probingStVideo) "发送方式：正在核对当前 ST 连接能力…" else "发送方式：${plan.badgeText}",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = badgeTextColor,
                        )
                        Text(
                            text = plan.detailText,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = badgeTextColor.copy(alpha = 0.9f),
                        )
                    }
                }

                plan.oversizeNativeWarning?.let { warn ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = warn,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                val invalidSelection = meta.hasInvalidBounds || resolvePreparedVideoBoundsMs(meta) == null

                if (invalidSelection && !probing) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "当前选定区间已超出视频实际时长或无效，请重新选择后再确认。",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            if (meta.durationMs > 0L) {
                                TextButton(
                                    onClick = { meta = meta.copy(startMs = 0L, endMs = meta.durationMs) },
                                ) { Text("重置全段", fontSize = 11.sp) }
                            }
                        }
                    }
                }

                // Start / End trim RangeSlider when duration >= 2s
                if (meta.durationMs >= 2_000L) {
                    val durF = meta.durationMs.toFloat()
                    val safeStartF = meta.startMs.toFloat().coerceIn(0f, durF)
                    val safeEndF = meta.effectiveEndMs.toFloat().coerceIn(safeStartF, durF)
                    val sliderRange = safeStartF..safeEndF
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "裁剪发送区间：${OrbisAttachmentMaterialFormat.formatDurationLabel(meta.startMs)} – " +
                                    "${OrbisAttachmentMaterialFormat.formatDurationLabel(meta.effectiveEndMs)}（${
                                        OrbisAttachmentMaterialFormat.formatSeconds(meta.selectedSpanMs)
                                    }）",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            if (meta.isTrimmed || invalidSelection) {
                                TextButton(
                                    onClick = { meta = meta.copy(startMs = 0L, endMs = meta.durationMs) },
                                ) { Text("重置全段", fontSize = 11.sp) }
                            }
                        }
                        RangeSlider(
                            value = sliderRange,
                            onValueChange = { range ->
                                val s = range.start.roundToLong().coerceIn(0L, max(0L, meta.durationMs - 1000L))
                                val e = range.endInclusive.roundToLong().coerceIn(s + 1000L, meta.durationMs)
                                meta = meta.copy(startMs = s, endMs = e)
                            },
                            valueRange = 0f..durF,
                        )
                    }
                }

                // Native / ST video vs local keyframes toggle
                if (isGoogleProvider || stVideoCapability != null) {
                    val isStRoute = stVideoCapability != null && !isGoogleProvider
                    val isStGoogleInline = isStRoute && stVideoCapability?.isGoogleInlineVideo == true
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    isStGoogleInline -> if (stVideoCapability?.audio == true) {
                                        "优先原片直传 · 经 ST 到 Google（含音轨）"
                                    } else {
                                        "优先原片直传 · 经 ST 到 Google"
                                    }
                                    isStRoute -> if (stVideoCapability?.audio == true) {
                                        "优先原片走 ST 按需读取（含音轨）"
                                    } else {
                                        "优先原片走 ST 按需读取"
                                    }
                                    else -> "优先 Google 官方原片直传（含声音）"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = when {
                                    isStGoogleInline -> if (stVideoCapability?.audio == true) {
                                        "完整视频含音轨将交给 ST 并直传到 Google 官方模型；关闭或裁剪选段时改用本机抽帧。"
                                    } else {
                                        "完整视频将交给 ST 并直传到 Google 官方模型；关闭或裁剪选段时改用本机抽帧。"
                                    }
                                    isStRoute -> if (stVideoCapability?.audio == true) {
                                        "完整原片将送到 ST 由模型按需读帧与声音；关闭或裁剪选段时改用本机抽帧。"
                                    } else {
                                        "完整原片将送到 ST 由模型按需读帧；关闭或裁剪选段时改用本机抽帧。"
                                    }
                                    else -> "关闭或裁剪片段时改用本机抽帧，更省流量与额度。"
                                },
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = meta.preferNativeWhenSupported,
                            onCheckedChange = { meta = meta.copy(preferNativeWhenSupported = it) },
                        )
                    }
                }

                // Optional ASR subtitles toggle (shown whenever not using native/ST audio-bearing video)
                if (plan.mode != ChatVideoDeliveryMode.NATIVE_VIDEO &&
                    plan.mode != ChatVideoDeliveryMode.ST_VIDEO_READ &&
                    plan.mode != ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO
                ) {
                    val asrReady = plan.asrProviderLabel != null && meta.hasAudio
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("附带音轨转写字幕", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            val subtitleDesc = when {
                                !meta.hasAudio -> "这段视频不包含音轨，无需转写字幕。"
                                plan.asrProviderLabel == null -> "请先在「音色与语音」中配置语音识别服务后即可开启。"
                                else -> "发送时将把所选区间音轨发往「${plan.asrProviderLabel}」识别为文字（最多转写前 3 分钟）。"
                            }
                            Text(
                                text = subtitleDesc,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = meta.includeSubtitles && asrReady,
                            enabled = asrReady,
                            onCheckedChange = { meta = meta.copy(includeSubtitles = it) },
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = !probing && !probingStVideo && !invalidSelection && plan.mode != ChatVideoDeliveryMode.UNSUPPORTED,
                        onClick = {
                            val confirmedMeta = finalizeVideoMetaOnPreviewConfirm(
                                meta = meta,
                                plan = plan,
                                effectiveModelId = openAiRoute.effectiveModelId,
                            )
                            onConfirm(videoPart.withChatVideoMeta(confirmedMeta))
                        },
                    ) {
                        Text(confirmLabel)
                    }
                }
            }
        }
    }
    if (showInAppPlayer) {
        me.rerere.rikkahub.ui.components.ui.OrbisVideoPlayerDialog(
            videoUrl = videoPart.url,
            videoMeta = meta,
            onDismiss = { showInAppPlayer = false },
        )
    }
}
