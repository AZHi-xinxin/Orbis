package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.asr.ASRAudioCaptureSource
import me.rerere.asr.ASRInputDeviceInfo
import me.rerere.asr.ASRInputDeviceKind
import me.rerere.asr.ASRInputSignalStatus
import me.rerere.asr.classifyInputSignal
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.OrbisVoiceCallRuntime
import me.rerere.rikkahub.service.OrbisVoiceCallState
import me.rerere.rikkahub.service.VoiceCallAudioDevice
import me.rerere.rikkahub.service.VoiceCallAudioDeviceRole
import me.rerere.rikkahub.service.VoiceCallAudioRouteSnapshot
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState

internal fun formatCallOutputDeviceRoleLabel(role: VoiceCallAudioDeviceRole): String = when (role) {
    VoiceCallAudioDeviceRole.BLUETOOTH -> "蓝牙耳机"
    VoiceCallAudioDeviceRole.WIRED -> "有线耳机"
    VoiceCallAudioDeviceRole.USB -> "USB 耳机"
    VoiceCallAudioDeviceRole.SPEAKER -> "扬声器"
    VoiceCallAudioDeviceRole.EARPIECE -> "听筒"
    VoiceCallAudioDeviceRole.OTHER -> "其他音频设备"
}

internal fun formatCallOutputDeviceLabel(device: VoiceCallAudioDevice): String {
    val base = formatCallOutputDeviceRoleLabel(device.role)
    if (device.role == VoiceCallAudioDeviceRole.SPEAKER || device.role == VoiceCallAudioDeviceRole.EARPIECE) {
        return base
    }
    val name = device.name.trim()
    return if (name.isNotEmpty() && !name.equals(base, ignoreCase = true)) "$base（$name）" else base
}

internal fun formatCallOutputSummary(
    route: VoiceCallAudioRouteSnapshot,
    switching: Boolean = false,
): String {
    if (switching) return "正在切换…"
    val modeTag = if (route.manualSelection) "手动" else "自动"
    if (route.modernRouting) {
        val active = route.activeOutput
        return when {
            active != null && route.confirmed -> "${formatCallOutputDeviceLabel(active)}（$modeTag）"
            active != null -> "${formatCallOutputDeviceLabel(active)}（待确认）"
            else -> "未知（等待确认）"
        }
    }
    return when {
        !route.confirmed && route.legacyUnconfirmedBluetooth && !route.legacyHeadsetConnected -> "未知（蓝牙通话未就绪）"
        route.legacySpeakerOn == true && route.confirmed -> "扬声器（$modeTag）"
        route.legacySpeakerOn == false && route.confirmed && route.legacyHeadsetConnected -> "耳机/蓝牙（$modeTag）"
        route.legacySpeakerOn == false && route.confirmed -> "听筒/耳机（$modeTag）"
        else -> "未知（等待确认）"
    }
}

internal fun formatCallInputMicLabel(device: ASRInputDeviceInfo): String {
    val base = when (device.kind) {
        ASRInputDeviceKind.BUILTIN_MIC -> "手机麦克风"
        ASRInputDeviceKind.BLUETOOTH_SCO -> "蓝牙麦克风"
        ASRInputDeviceKind.BLE_HEADSET -> "低功耗蓝牙麦克风"
        ASRInputDeviceKind.WIRED_HEADSET -> "有线耳机麦克风"
        ASRInputDeviceKind.USB_HEADSET -> "USB 麦克风"
        ASRInputDeviceKind.OTHER -> "外接麦克风"
        ASRInputDeviceKind.UNKNOWN -> "未知"
    }
    if (device.kind == ASRInputDeviceKind.BUILTIN_MIC || device.kind == ASRInputDeviceKind.UNKNOWN) {
        return base
    }
    val name = device.productName.trim()
    return if (name.isNotEmpty() && !name.equals(base, ignoreCase = true)) "$base（$name）" else base
}

/**
 * Formats ONLY the actual capture microphone reported by [android.media.AudioRecord.getRoutedDevice].
 * Never takes output-device state as an input so microphone reporting can never guess from output.
 */
internal fun formatCallInputMicSummary(voice: VoiceSessionState): String = when {
    !voice.microphoneEnabled -> "已关麦"
    voice.replyBlocked || voice.audioFocusSuspended -> "已暂停"
    voice.routedInputDevice != null -> formatCallInputMicLabel(voice.routedInputDevice)
    voice.phase == VoicePhase.Connecting ||
        voice.phase == VoicePhase.Listening ||
        voice.phase == VoicePhase.Transcribing ||
        voice.phase == VoicePhase.Speaking -> "未知（系统未上报）"
    else -> "未录音"
}

internal fun formatCallAudioCaptureSourceLabel(source: ASRAudioCaptureSource): String = when (source) {
    ASRAudioCaptureSource.AUTO -> "自动（默认 · 通话音源）"
    ASRAudioCaptureSource.MIC -> "普通麦克风（MIC）"
    ASRAudioCaptureSource.VOICE_RECOGNITION -> "语音识别（VOICE_RECOGNITION）"
}

internal fun formatCallAudioCaptureSourceShortLabel(source: ASRAudioCaptureSource): String = when (source) {
    ASRAudioCaptureSource.AUTO -> "自动"
    ASRAudioCaptureSource.MIC -> "MIC"
    ASRAudioCaptureSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
}

internal fun formatCallAudioCaptureSourceDescription(source: ASRAudioCaptureSource): String = when (source) {
    ASRAudioCaptureSource.AUTO -> "使用 VOICE_COMMUNICATION，优先系统回声消除与通话蓝牙通道"
    ASRAudioCaptureSource.MIC -> "排查蓝牙无声/压缩用：走系统通用 MIC 录音通道"
    ASRAudioCaptureSource.VOICE_RECOGNITION -> "排查蓝牙兼容性用：部分机型与耳机在此音源下收音更稳定"
}

internal fun isCallInputMeterActive(voice: VoiceSessionState): Boolean =
    voice.microphoneEnabled &&
        !voice.replyBlocked &&
        !voice.audioFocusSuspended &&
        (voice.phase == VoicePhase.Listening ||
            voice.phase == VoicePhase.Transcribing ||
            voice.phase == VoicePhase.Speaking)

internal fun formatCallInputSignalSummary(voice: VoiceSessionState): String {
    val active = isCallInputMeterActive(voice)
    val levels = if (voice.recentInputLevels.isNotEmpty()) voice.recentInputLevels else listOf(voice.inputLevel)
    return when (classifyInputSignal(active = active, amplitudes = levels)) {
        ASRInputSignalStatus.INACTIVE -> if (!voice.microphoneEnabled) "已关麦" else "待收音"
        ASRInputSignalStatus.SILENT -> "未检测到声音"
        ASRInputSignalStatus.LOW -> "音量偏弱"
        ASRInputSignalStatus.ACTIVE -> "收音正常"
    }
}

internal data class UiVoiceRecoveryNotice(
    val text: String,
    val autoHideMillis: Long? = null,
)

private val CALL_NOTICE_CODE_REGEX = Regex("\\s*\\[[A-Z0-9_]+\\]")

/**
 * Presentation-only formatter for voice/video call recovery notices.
 * Strips internal `[ALL_CAPS]` diagnostic codes, shortens verbose technical recovery prose into
 * clear everyday Chinese, and marks transient "restored" confirmations for auto-dismissal
 * without modifying [me.rerere.rikkahub.ui.pages.chat.VoiceSessionController] state strings.
 */
internal fun formatVoiceRecoveryNoticeForUi(raw: String?): UiVoiceRecoveryNotice? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return when {
        trimmed.contains("[AUDIO_FOCUS_RESUMED]") && trimmed.contains("回复仍暂停") ->
            UiVoiceRecoveryNotice("音频已恢复，请先回聊天核对回复", autoHideMillis = null)
        trimmed.contains("[AUDIO_FOCUS_RESUMED]") ->
            UiVoiceRecoveryNotice("通话音频已恢复", autoHideMillis = 3_000L)
        trimmed.contains("[AUDIO_FOCUS_PAUSED]") ->
            UiVoiceRecoveryNotice("通话音频已暂停", autoHideMillis = null)
        trimmed.contains("[ASR_RECONNECTED]") ->
            UiVoiceRecoveryNotice("语音识别已恢复", autoHideMillis = 3_000L)
        trimmed.contains("[ASR_MANUAL_RESUMED]") ->
            UiVoiceRecoveryNotice("收音已恢复，可重新说刚才那句", autoHideMillis = 4_000L)
        trimmed.contains("[ASR_MANUAL_RESUME_REQUIRED]") ->
            UiVoiceRecoveryNotice("语音识别已暂停，请重新开麦说话", autoHideMillis = null)
        trimmed.contains("[ASR_IDLE_RECONNECT]") && trimmed.contains("本轮") -> {
            val prefix = trimmed.replace(CALL_NOTICE_CODE_REGEX, "").substringBefore("；").trim()
            UiVoiceRecoveryNotice(prefix.ifEmpty { "识别连接暂断，正在重连…" }, autoHideMillis = null)
        }
        trimmed.contains("[ASR_IDLE_RECONNECT]") ->
            UiVoiceRecoveryNotice("正在重新连接语音识别…", autoHideMillis = null)
        trimmed.contains("[FRESH_VOICE_INPUT]") ->
            UiVoiceRecoveryNotice("本轮回复未完成，可直接继续说话", autoHideMillis = 4_000L)
        else -> {
            val cleaned = trimmed.replace(CALL_NOTICE_CODE_REGEX, "").trim()
            if (cleaned.isEmpty()) null else UiVoiceRecoveryNotice(cleaned, autoHideMillis = null)
        }
    }
}

internal fun formatCallAudioInterruptionForUi(raw: String?): String? {
    val cleaned = raw?.replace(CALL_NOTICE_CODE_REGEX, "")?.trim().orEmpty()
    return cleaned.takeIf { it.isNotEmpty() }
}

private val VIDEO_NOTICE_HAS_CJK_REGEX = Regex("[\\u4E00-\\u9FFF]")
private val VIDEO_NOTICE_RAW_TECH_REGEX = Regex(
    "(Exception|Error:|CameraX|ImageCapture|IllegalState|IllegalArgument|TimeoutCancellation|Timed out|Check failed|Required value was null)",
    RegexOption.IGNORE_CASE,
)

/**
 * Presentation-only formatter for video call notices ([me.rerere.rikkahub.service.OrbisVideoCallState.notice]).
 * Translates verbose frame-skip / retry / raw exception messages into concise everyday Chinese and
 * auto-dismisses transient notices, while keeping persistent camera permission, hardware, storage
 * limit, and queue pause notices visible.
 */
internal fun formatVideoCallNoticeForUi(raw: String?): UiVoiceRecoveryNotice? {
    val cleaned = raw?.replace(CALL_NOTICE_CODE_REGEX, "")?.trim().orEmpty()
    if (cleaned.isEmpty()) return null
    return when {
        cleaned.contains("未获得相机权限") ->
            UiVoiceRecoveryNotice("还没有相机权限，语音照常继续", autoHideMillis = null)
        cleaned.contains("相机暂不可用") ->
            UiVoiceRecoveryNotice("相机暂不可用，可检查权限或翻转镜头（语音照常）", autoHideMillis = null)
        cleaned.contains("相机初始化失败") ->
            UiVoiceRecoveryNotice("相机暂时打不开，语音照常继续", autoHideMillis = null)
        cleaned.contains("已达 360 张") ->
            UiVoiceRecoveryNotice("本通临时画面已达上限（360 张），已停止新增", autoHideMillis = null)
        cleaned.contains("已达 96 MiB") ->
            UiVoiceRecoveryNotice("临时画面缓存已满，已停止新增", autoHideMillis = null)
        cleaned.contains("空间不足") ->
            UiVoiceRecoveryNotice("手机存储空间不足，已暂停发送画面", autoHideMillis = null)
        cleaned.contains("临时画面整理失败") ->
            UiVoiceRecoveryNotice("临时画面异常，已暂停相机（语音照常）", autoHideMillis = null)
        cleaned.contains("聊天队列已暂停") ->
            UiVoiceRecoveryNotice("消息队列已暂停，可回聊天恢复", autoHideMillis = null)
        cleaned.contains("当前消息队列卡顿") ->
            UiVoiceRecoveryNotice("消息队列有点忙，请稍候", autoHideMillis = null)
        cleaned.contains("本次画面未获得回复") ||
            cleaned.contains("本次画面已跳过") ||
            cleaned.contains("画面暂未发送") ->
            UiVoiceRecoveryNotice("这一帧先跳过了，语音照常继续", autoHideMillis = 3_500L)
        cleaned.contains("上一张画面仍在处理") ->
            UiVoiceRecoveryNotice("上一张画面还在看，稍等一下", autoHideMillis = 3_000L)
        cleaned.contains("抽帧过于频繁") ->
            UiVoiceRecoveryNotice("看画面太快啦，稍等几秒再看", autoHideMillis = 3_000L)
        cleaned.contains("摄像头尚未准备好") ->
            UiVoiceRecoveryNotice("相机还在准备中…", autoHideMillis = 3_000L)
        cleaned.contains("相机已暂停") ->
            UiVoiceRecoveryNotice("相机已暂停，语音照常继续", autoHideMillis = 3_500L)
        cleaned.contains("当前没有已授权且在前台的视频画面") ->
            UiVoiceRecoveryNotice("当前不在前台，暂停发送画面", autoHideMillis = 3_500L)
        cleaned.contains("画面压缩后仍过大") ->
            UiVoiceRecoveryNotice("这一帧图片太大，已跳过", autoHideMillis = 3_500L)
        !VIDEO_NOTICE_HAS_CJK_REGEX.containsMatchIn(cleaned) || VIDEO_NOTICE_RAW_TECH_REGEX.containsMatchIn(cleaned) ->
            UiVoiceRecoveryNotice("这一帧没发出去，语音照常继续", autoHideMillis = 3_500L)
        else -> UiVoiceRecoveryNotice(cleaned, autoHideMillis = null)
    }
}

@Composable
internal fun OrbisVideoCallNoticeBanner(
    rawNotice: String?,
    modifier: Modifier = Modifier,
) {
    val formatted = remember(rawNotice) { formatVideoCallNoticeForUi(rawNotice) } ?: return
    var visible by remember(rawNotice) { mutableStateOf(true) }
    LaunchedEffect(rawNotice, formatted.autoHideMillis) {
        val ttl = formatted.autoHideMillis ?: return@LaunchedEffect
        delay(ttl)
        visible = false
    }
    if (visible) {
        Surface(
            modifier = modifier.testTag("orbis-video-call-notice"),
            shape = RoundedCornerShape(14.dp),
            color = Color.Black.copy(alpha = .58f),
            border = BorderStroke(0.5.dp, Color.White.copy(alpha = .18f)),
        ) {
            Text(
                text = formatted.text,
                color = Color.White.copy(alpha = .92f),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}

@Composable
internal fun OrbisVoiceRecoveryNoticeText(
    rawNotice: String?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val formatted = remember(rawNotice) { formatVoiceRecoveryNoticeForUi(rawNotice) } ?: return
    var visible by remember(rawNotice) { mutableStateOf(true) }
    LaunchedEffect(rawNotice, formatted.autoHideMillis) {
        val ttl = formatted.autoHideMillis ?: return@LaunchedEffect
        delay(ttl)
        visible = false
    }
    if (visible) {
        Text(
            text = formatted.text,
            color = color,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = modifier,
        )
    }
}

/** Shared output-route switcher + honest actual-microphone readout for both voice and video calls. */
@Composable
internal fun OrbisCallAudioDeviceBar(
    callId: String,
    call: OrbisVoiceCallState,
    voice: VoiceSessionState,
    runtime: OrbisVoiceCallRuntime,
    foreground: Color,
    containerColor: Color,
    modifier: Modifier = Modifier,
) {
    var pickerOpen by remember(callId) { mutableStateOf(false) }
    val settingsStore = remember {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<SettingsStore>()
    }
    val liveSettings by (settingsStore?.settingsFlow?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(Settings.dummy()) })
    val captureSource = liveSettings.displaySetting.voiceCallAudioSource
    val scope = rememberCoroutineScope()
    val outputText = formatCallOutputSummary(call.audioRoute, call.audioRouteSwitching)
    val micText = formatCallInputMicSummary(voice)
    val sourceTag = if (captureSource != ASRAudioCaptureSource.AUTO) {
        " · 音源：${formatCallAudioCaptureSourceShortLabel(captureSource)}"
    } else ""

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-call-audio-device-bar"),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(0.5.dp, foreground.copy(alpha = .2f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    enabled = !call.audioRouteSwitching,
                    role = Role.Button,
                    onClickLabel = "切换通话声音输出与收音音源",
                ) { pickerOpen = true }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "输出：$outputText",
                    color = foreground.copy(alpha = .92f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("orbis-call-output-device"),
                )
                Text(
                    text = "收音：$micText$sourceTag",
                    color = foreground.copy(alpha = .7f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("orbis-call-input-mic"),
                )
                OrbisCallInputLevelMeterRow(
                    voice = voice,
                    foreground = foreground,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = foreground.copy(alpha = if (call.audioRouteSwitching) .06f else .14f),
                modifier = Modifier.testTag("orbis-call-switch-output"),
            ) {
                Text(
                    text = if (call.audioRouteSwitching) "切换中" else "切换 ▾",
                    color = foreground.copy(alpha = if (call.audioRouteSwitching) .55f else .95f),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }

    if (pickerOpen) {
        OrbisCallAudioOutputPickerDialog(
            call = call,
            voice = voice,
            captureSource = captureSource,
            onSelectCaptureSource = { next ->
                scope.launch {
                    settingsStore?.update { current ->
                        current.copy(displaySetting = current.displaySetting.copy(voiceCallAudioSource = next))
                    }
                }
            },
            onDismiss = { pickerOpen = false },
            onRestoreAuto = {
                pickerOpen = false
                runtime.restoreAutoAudioOutput(callId)
            },
            onSelectModernDevice = { deviceId ->
                pickerOpen = false
                runtime.selectAudioOutput(callId, deviceId)
            },
            onSelectLegacySpeaker = { speaker ->
                pickerOpen = false
                runtime.selectLegacySpeakerOutput(callId, speaker)
            },
        )
    }
}

@Composable
private fun OrbisCallInputLevelMeterRow(
    voice: VoiceSessionState,
    foreground: Color,
) {
    val active = isCallInputMeterActive(voice)
    val bars = remember(voice.recentInputLevels, voice.inputLevel, active) {
        if (!active) List(12) { 0f }
        else {
            val raw = if (voice.recentInputLevels.isNotEmpty()) voice.recentInputLevels else listOf(voice.inputLevel)
            val padded = List((12 - raw.size).coerceAtLeast(0)) { 0f } + raw.takeLast(12)
            padded.map { it.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f }
        }
    }
    val statusText = formatCallInputSignalSummary(voice)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("orbis-call-input-level-meter"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Canvas(
            modifier = Modifier
                .width(68.dp)
                .height(12.dp),
        ) {
            val count = bars.size
            val gap = 2.dp.toPx()
            val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1f)
            val minHeight = 2.dp.toPx()
            for (i in 0 until count) {
                val amp = bars[i]
                val h = (minHeight + (size.height - minHeight) * amp).coerceIn(minHeight, size.height)
                val x = i * (barWidth + gap)
                val y = (size.height - h) / 2f
                val alpha = when {
                    !active -> 0.2f
                    amp >= 0.14f -> 0.92f
                    amp >= 0.03f -> 0.58f
                    else -> 0.25f
                }
                drawRoundRect(
                    color = foreground.copy(alpha = alpha),
                    topLeft = Offset(x, y),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                )
            }
        }
        Text(
            text = "电平：$statusText",
            color = foreground.copy(alpha = if (active) .72f else .48f),
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OrbisCallAudioOutputPickerDialog(
    call: OrbisVoiceCallState,
    voice: VoiceSessionState,
    captureSource: ASRAudioCaptureSource,
    onSelectCaptureSource: (ASRAudioCaptureSource) -> Unit,
    onDismiss: () -> Unit,
    onRestoreAuto: () -> Unit,
    onSelectModernDevice: (Int) -> Unit,
    onSelectLegacySpeaker: (Boolean) -> Unit,
) {
    val route = call.audioRoute
    val ink = Color(0xFFF6F4EE)
    val mutedInk = ink.copy(alpha = .7f)
    val accent = Color(0xFFFFD693)

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("orbis-call-output-picker"),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF1A1F2E),
            border = BorderStroke(1.dp, ink.copy(alpha = .14f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("切换通话声音输出", color = ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "当前输出：${formatCallOutputSummary(route, call.audioRouteSwitching)}\n当前收音：${formatCallInputMicSummary(voice)}",
                    color = mutedInk,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )

                CallAudioOptionRow(
                    title = "自动选择（推荐）",
                    subtitle = "有可用耳机时优先耳机，否则使用扬声器",
                    selected = !route.manualSelection,
                    enabled = !call.audioRouteSwitching,
                    ink = ink,
                    accent = accent,
                    tag = "orbis-call-output-auto",
                    onClick = onRestoreAuto,
                )

                if (route.modernRouting) {
                    if (route.availableOutputs.isEmpty()) {
                        Text(
                            text = "系统暂未上报可用的通话输出设备。",
                            color = mutedInk,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    } else {
                        route.availableOutputs.forEach { device ->
                            val isActive = route.confirmed && route.activeOutput?.id == device.id
                            val isPinned = route.manualSelection && route.selectedDeviceId == device.id
                            val sub = when {
                                isActive && isPinned -> "当前生效 · 已手动固定"
                                isActive -> "当前生效"
                                isPinned -> "已手动选定，等待系统确认"
                                else -> null
                            }
                            CallAudioOptionRow(
                                title = formatCallOutputDeviceLabel(device),
                                subtitle = sub,
                                selected = isActive || isPinned,
                                enabled = !call.audioRouteSwitching,
                                ink = ink,
                                accent = accent,
                                tag = "orbis-call-output-device-${device.id}",
                                onClick = { onSelectModernDevice(device.id) },
                            )
                        }
                    }
                } else {
                    val speakerSelected = route.confirmed && route.legacySpeakerOn == true
                    val headsetSelected = route.confirmed && route.legacySpeakerOn == false
                    val canSelectNonSpeaker = route.legacyHeadsetConnected || !route.legacyUnconfirmedBluetooth
                    CallAudioOptionRow(
                        title = "扬声器",
                        subtitle = if (speakerSelected) "当前生效" else null,
                        selected = speakerSelected,
                        enabled = !call.audioRouteSwitching,
                        ink = ink,
                        accent = accent,
                        tag = "orbis-call-output-legacy-speaker",
                        onClick = { onSelectLegacySpeaker(true) },
                    )
                    CallAudioOptionRow(
                        title = if (route.legacyHeadsetConnected) "耳机 / 蓝牙" else "听筒 / 耳机",
                        subtitle = when {
                            headsetSelected -> "当前生效"
                            !canSelectNonSpeaker -> "蓝牙通话通道未就绪，暂不可切换"
                            else -> null
                        },
                        selected = headsetSelected,
                        enabled = !call.audioRouteSwitching && canSelectNonSpeaker,
                        ink = ink,
                        accent = accent,
                        tag = "orbis-call-output-legacy-earpiece",
                        onClick = { onSelectLegacySpeaker(false) },
                    )
                }

                HorizontalDivider(color = ink.copy(alpha = .12f))
                Text("收音音源对照（蓝牙排查）", color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "切换后将在重新开麦或下一句收音时生效；默认「自动」保留原有回声消除与通话蓝牙策略。",
                    color = mutedInk,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                ASRAudioCaptureSource.entries.forEach { source ->
                    CallAudioOptionRow(
                        title = formatCallAudioCaptureSourceLabel(source),
                        subtitle = formatCallAudioCaptureSourceDescription(source),
                        selected = captureSource == source,
                        enabled = true,
                        ink = ink,
                        accent = accent,
                        tag = "orbis-call-audio-source-${source.name.lowercase()}",
                        onClick = { onSelectCaptureSource(source) },
                    )
                }

                Text(
                    text = "输出与收音均以系统实测上报为准，不会互相猜测；拔出耳机或蓝牙断连时不会自动切到外放。",
                    color = ink.copy(alpha = .55f),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = ink)
                    }
                }
            }
        }
    }
}

@Composable
private fun CallAudioOptionRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    enabled: Boolean,
    ink: Color,
    accent: Color,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) accent.copy(alpha = .14f) else ink.copy(alpha = .06f),
        border = BorderStroke(
            width = if (selected) 1.dp else 0.5.dp,
            color = if (selected) accent.copy(alpha = .65f) else ink.copy(alpha = .12f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    color = if (enabled) ink else ink.copy(alpha = .45f),
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        color = if (selected) accent else ink.copy(alpha = .6f),
                        fontSize = 11.sp,
                    )
                }
            }
            if (selected) {
                Text("✓", color = accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
