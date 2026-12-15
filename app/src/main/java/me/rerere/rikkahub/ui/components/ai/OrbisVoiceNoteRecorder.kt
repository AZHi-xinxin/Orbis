package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.OrbisVoiceAcoustics
import me.rerere.rikkahub.data.model.measureOrbisVoiceAcoustics
import me.rerere.rikkahub.data.model.withSharedAcoustics
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.OrbisVoicePcmBuffer
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes
import me.rerere.rikkahub.ui.hooks.CustomAsrState
import org.koin.compose.koinInject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voice note dialog:
 * - Standard entry (`initialCapture == null`): explicit start/stop + review + draft/send.
 * - Quick hold-to-record entry (`initialCapture != null`): skips the pre-record confirmation screen
 *   and opens directly on the transcript/acoustics review screen.
 */
@Composable
internal fun OrbisVoiceNoteRecorder(
    asr: CustomAsrState,
    onDismiss: () -> Unit,
    onDraft: (UIMessagePart.Audio) -> Unit,
    initialCapture: QuickVoiceNoteCaptured? = null,
    liveTranscript: String = "",
    allowEmptyTranscript: Boolean = false,
    onSendNow: ((UIMessagePart.Audio) -> Boolean)? = null,
    saveVoiceNote: (suspend (wav: ByteArray, transcript: String, original: String, durationMs: Long) -> UIMessagePart.Audio)? = null,
) {
    val context = LocalContext.current.applicationContext
    val files = if (saveVoiceNote == null) koinInject<FilesManager>() else null
    val buffer = remember(initialCapture) { initialCapture?.buffer ?: OrbisVoicePcmBuffer() }
    val activeWindow = remember { AtomicBoolean(true) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val asrState by asr.state.collectAsState()
    var started by remember(initialCapture) { mutableStateOf(initialCapture != null) }
    var recording by remember(initialCapture) { mutableStateOf(false) }
    var elapsed by remember(initialCapture) { mutableIntStateOf(initialCapture?.elapsedSeconds ?: 0) }
    var transcript by remember(initialCapture) { mutableStateOf(initialCapture?.initialTranscript.orEmpty()) }
    var userEditedTranscript by remember(initialCapture) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember(initialCapture) { mutableStateOf(initialCapture?.initialNotice) }
    var shareAcoustics by remember { mutableStateOf(false) }
    var acoustics by remember(initialCapture) { mutableStateOf<OrbisVoiceAcoustics?>(null) }
    var pauseThreshold by remember { mutableDoubleStateOf(-35.0) }
    var minimumPause by remember { mutableIntStateOf(300) }
    val usesAsr = initialCapture?.usesAsr ?: true

    // Keep syncing late ASR finalization into the review field unless the user has started editing it.
    LaunchedEffect(initialCapture, liveTranscript, asrState.transcript) {
        if (initialCapture != null && usesAsr && !userEditedTranscript) {
            val latest = liveTranscript.ifBlank { asrState.transcript }
            if (latest.isNotBlank() && latest != transcript) {
                transcript = latest
            }
        }
    }

    LaunchedEffect(started, recording, asrState.status, pauseThreshold, minimumPause, usesAsr) {
        acoustics = null
        val waitingAsr = usesAsr && (asrState.status == ASRStatus.Stopping || asrState.status == ASRStatus.Connecting)
        if (started && !recording && !waitingAsr) {
            val snapshot = buffer.acousticSnapshot()
            acoustics = snapshot?.let { withContext(Dispatchers.Default) { measureOrbisVoiceAcoustics(it.first, it.second, pauseThreshold, minimumPause) } }
        }
    }
    fun stop() { if (recording) { recording = false; asr.stop() } }
    LaunchedEffect(asrState.status) { if (usesAsr && asrState.status == ASRStatus.Error) stop() }
    DisposableEffect(asr, buffer) {
        activeWindow.set(true)
        onDispose { activeWindow.set(false); if (recording) asr.stop(); buffer.discard() }
    }
    DisposableEffect(lifecycleOwner, asr) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(recording) {
        while (recording) {
            delay(1000); elapsed++
            if (elapsed >= 120 || buffer.limitReached) stop()
        }
    }

    val waitingAsrFinal = usesAsr && (asrState.status == ASRStatus.Stopping || asrState.status == ASRStatus.Connecting)
    val canCommit = started && !recording && !saving && !waitingAsrFinal &&
        (transcript.isNotBlank() || allowEmptyTranscript) &&
        (!shareAcoustics || acoustics != null)

    fun commitVoiceNote(sendImmediately: Boolean) {
        saving = true
        notice = null
        val sharedMeasurement = acoustics.takeIf { shareAcoustics }
        val original = if (usesAsr) {
            asr.correctionReview.value?.original?.takeIf { it.isNotBlank() }
                ?: initialCapture?.originalTranscript?.takeIf { it.isNotBlank() }
                ?: asr.state.value.transcript
        } else {
            transcript
        }
        scope.launch {
            try {
                val (wav, duration) = buffer.finish()
                val audio = saveVoiceNote?.invoke(wav, transcript.trim(), original, duration)
                    ?: OrbisVoiceNotes(context, files!!).save(wav, "wav", transcript.trim(), original, duration)
                val finalAudio = if (sharedMeasurement != null) audio.withSharedAcoustics(sharedMeasurement) else audio
                if (sendImmediately && onSendNow != null) {
                    val accepted = onSendNow(finalAudio)
                    if (accepted) {
                        onDismiss()
                    } else {
                        onDraft(finalAudio)
                        onDismiss()
                    }
                } else {
                    onDraft(finalAudio)
                    onDismiss()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice = "未能保存录音，请取消后重新录制；原聊天草稿未改变。" }
            finally { saving = false }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) { stop(); onDismiss() } },
        title = { Text("录制语音条") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("orbis-voice-note-dialog"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (allowEmptyTranscript && !usesAsr) {
                        "当前未启用语音识别，将直接向支持听觉的模型发送本机原声录音（最多 2 分钟）；下方可补充说明文字。"
                    } else if (allowEmptyTranscript) {
                        "使用当前语音识别服务同步转写，同时当前模型支持原声直传。录音保存在本机；最多 2 分钟。"
                    } else {
                        "使用当前语音识别服务同步转写，发送给 AI 的是转写文字。录音保存在本机；最多 2 分钟。录完可先核对再加入草稿或发送。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(if (recording) "正在录音 · ${elapsed}秒" else if (started) "录音已停止 · ${elapsed}秒" else "点开始后才开启麦克风")
                if (!started) Button(onClick = {
                    notice = null
                    try {
                        val accepted = asr.startVoiceNote(onTranscriptChange = { if (activeWindow.get()) transcript = it }, onPcm = buffer::append)
                        started = accepted; recording = accepted
                        if (!accepted) notice = "没有启动录音，请检查麦克风权限、识别服务和其他正在使用声音的应用。"
                    } catch (_: Exception) {
                        recording = false
                        notice = "录音没有启动，请检查语音识别设置后再试。"
                    }
                }, enabled = asrState.isAvailable && !asrState.isRecording) { Text("开始录音") }
                if (recording) Button(onClick = ::stop) { Text("停止录音") }
                if (waitingAsrFinal) Text("正在等待最后的识别结果…")
                if (usesAsr && asrState.status == ASRStatus.Error) {
                    Text(asrState.errorMessage ?: "识别失败，可手动补充文字或重试录制", color = MaterialTheme.colorScheme.error)
                }
                if (!recording && started) OutlinedTextField(
                    value = transcript,
                    onValueChange = { transcript = it; userEditedTranscript = true },
                    label = { Text(if (allowEmptyTranscript) "转写文字（可选，可核对修改）" else "转写文字（可核对修改）") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("orbis-voice-note-transcript-field"),
                    minLines = 2,
                    maxLines = 5,
                )
                notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (started && !recording) {
                    Text("低能量段判定（不等同于语义停顿）", style = MaterialTheme.typography.labelMedium)
                    me.rerere.rikkahub.ui.components.ui.SelectTextField(value = "$pauseThreshold dBFS", options = listOf(-30.0,-35.0,-40.0,-45.0), readOnly = true,
                        optionToString = { "$it dBFS" }, onOptionSelected = { pauseThreshold = it })
                    me.rerere.rikkahub.ui.components.ui.SelectTextField(value = "$minimumPause 毫秒", options = listOf(200,300,500), readOnly = true,
                        optionToString = { "$it 毫秒" }, onOptionSelected = { minimumPause = it })
                }
                acoustics?.let { measured ->
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(shareAcoustics, { shareAcoustics = it }, enabled = !saving)
                        Text("本条附带声学数据给 AI（默认不发送）")
                    }
                    Text(measured.description(transcript), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    enabled = canCommit,
                    onClick = { commitVoiceNote(sendImmediately = false) },
                    modifier = Modifier.testTag("orbis-voice-note-add-draft"),
                ) { Text(if (saving) "保存中…" else "加入草稿") }
                if (onSendNow != null) {
                    Button(
                        enabled = canCommit,
                        onClick = { commitVoiceNote(sendImmediately = true) },
                        modifier = Modifier.testTag("orbis-voice-note-send-now"),
                    ) { Text(if (saving) "发送中…" else "直接发送") }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { stop(); onDismiss() }) { Text("取消") }
        },
    )
}
