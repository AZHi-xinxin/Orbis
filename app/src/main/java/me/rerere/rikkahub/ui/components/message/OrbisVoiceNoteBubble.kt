package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.rikkahub.data.orbis.voice.VoiceNoteExport
import me.rerere.rikkahub.data.orbis.voice.ExportedVoice
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import me.rerere.rikkahub.data.orbis.music.MusicRuntime
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.voiceNoteDurationMs
import me.rerere.rikkahub.data.model.voiceNoteTranscript
import me.rerere.rikkahub.data.model.voiceNotePlaybackKey
import me.rerere.rikkahub.data.model.voiceNotePlayed
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.tts.controller.AudioPlayer
import java.io.File
import java.security.MessageDigest

/** One playback at a time, no auto-play, and no remote URL fetching during rendering. */
private object VoiceNotePlayback {
    val active = MutableStateFlow<String?>(null)
    val level = mutableFloatStateOf(0f)
    private var meterJob: kotlinx.coroutines.Job? = null
    private var player: AudioPlayer? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var playbackJob: kotlinx.coroutines.Job? = null
    fun stop(key: String? = null) {
        if (key != null && active.value != key) return
        val ownedJob = playbackJob
        val ownedPlayer = player
        playbackJob = null
        player = null
        active.value = null
        meterJob?.cancel(); meterJob = null; level.floatValue = 0f
        val manager = audioManager
        val focus = focusRequest
        audioManager = null
        focusRequest = null
        ownedJob?.cancel()
        ownedPlayer?.let { runCatching { it.stop() }; runCatching { it.release() } }
        if (manager != null && focus != null) runCatching { manager.abandonAudioFocusRequest(focus) }
    }
    fun play(context: Context, key: String, url: String, started: () -> Unit, failed: () -> Unit) {
        stop()
        try {
            val uri = url.toUri()
            if (uri.scheme != "file" || !uri.authority.isNullOrEmpty()) { failed(); return }
            val file = File(uri.path ?: "").canonicalFile
            val root = File(context.filesDir, "upload").canonicalFile
            if (!file.toPath().startsWith(root.toPath()) || !file.isFile) { failed(); return }
            val next = AudioPlayer(context, observeAmplitude = true)
            player = next
            active.value = key
            val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val manager = context.getSystemService(AudioManager::class.java)
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                    if (change <= AudioManager.AUDIOFOCUS_LOSS && player === next) stop(key)
                }, Handler(Looper.getMainLooper())).build()
            audioManager = manager
            focusRequest = focus
            check(manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            if (player !== next) return
            meterJob = scope.launch { next.audioLevel.collect { if (player === next) level.floatValue = it } }
            val nextJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    next.playFile(file) { if (player === next) started() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (player === next) failed()
                } finally {
                    // A late completion from an earlier note cannot stop a newer one.
                    if (player === next) stop(key)
                }
            }
            playbackJob = nextJob
            nextJob.start()
        } catch (_: Exception) { stop(key); failed() }
    }
}

/** Shared main/drawer display path; rows are not database messages or provider requests. */
@Composable
internal fun OrbisVoiceNoteRows(
    message: UIMessage,
    rows: List<OrbisVoiceNoteDisplayItem>,
    model: Model?,
    assistant: Assistant?,
    loading: Boolean,
    segmentedReply: Boolean,
    onPlayed: ((OrbisVoiceNoteDisplayItem.Voice) -> Unit)? = null,
    saveFavorite: (suspend (UIMessagePart.Audio, String, String) -> Boolean)? = null,
    renderParts: @Composable (List<UIMessagePart>) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { row ->
            when (row) {
                is OrbisVoiceNoteDisplayItem.Content -> key("voice-prose", row.startIndex) {
                    Column(Modifier.testTag("orbis-voice-prose-row")) {
                        if (BuildConfig.ORBIS_ENABLED) {
                            OrbisChatMessageLayout(message.copy(parts = row.parts), model, assistant, loading, segmentedReply) {
                                renderParts(row.parts)
                            }
                        } else renderParts(row.parts)
                    }
                }
                is OrbisVoiceNoteDisplayItem.Voice -> key("voice-note", row.occurrenceKey) {
                    val voiceContent = @Composable {
                        OrbisVoiceNoteBubble(row.audio, message.id.toString(), row.occurrenceKey, row.details,
                            user = message.role == me.rerere.ai.core.MessageRole.USER,
                            createdAt = message.createdAt, saveFavorite = saveFavorite, onPlayed = onPlayed?.let { callback -> { callback(row) } })
                    }
                    Column(Modifier.testTag("orbis-voice-independent-row")) {
                        if (BuildConfig.ORBIS_ENABLED) {
                            // The native voice Surface is already a bubble. Never wrap it in a prose bubble.
                            OrbisChatMessageLayout(message.copy(parts = listOf(row.audio)), model, assistant, loading,
                                segmentedReply = true, content = voiceContent)
                        } else voiceContent()
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbisVoiceNoteBubble(
    audio: UIMessagePart.Audio,
    messageKey: String,
    occurrenceKey: String = "",
    details: List<UIMessagePart> = emptyList(),
    onPlayed: (() -> Unit)? = null,
    user: Boolean = false,
    createdAt: LocalDateTime? = null,
    saveFavorite: (suspend (UIMessagePart.Audio, String, String) -> Boolean)? = null,
) {
    if (audio.isHiddenAudioObservation()) return
    val context = LocalContext.current.applicationContext
    val key = remember(audio.metadata, messageKey, occurrenceKey) { audio.voiceNotePlaybackKey(messageKey, occurrenceKey) }
    // Read the previous URL-based key for an existing installation. New state uses persistent identity.
    val legacyKey = remember(audio.url, messageKey) {
        MessageDigest.getInstance("SHA-256").digest("$messageKey|${audio.url}".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    val preferences = remember(context) { context.getSharedPreferences("orbis_voice_note_played", Context.MODE_PRIVATE) }
    var heard by remember(key) { mutableStateOf(audio.voiceNotePlayed() ||
        preferences.getBoolean(key, false) || preferences.getBoolean(legacyKey, false)) }
    LaunchedEffect(key, audio.voiceNotePlayed()) { if (audio.voiceNotePlayed()) heard = true }
    val currentOnPlayed by rememberUpdatedState(onPlayed)
    var menu by remember(key) { mutableStateOf(false) }
    var detailsVisible by remember(key) { mutableStateOf(false) }
    var transcriptVisible by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val exportScope = rememberCoroutineScope()
    var exporting by remember(key) { mutableStateOf(false) }
    var exportPath by rememberSaveable(key) { mutableStateOf<String?>(null) }
    var exportTemporary by rememberSaveable(key) { mutableStateOf(false) }
    var saved by remember(key) { mutableStateOf(false) }
    var favoriting by remember(key) { mutableStateOf(false) }
    var favoriteFeedback by remember(key) { mutableStateOf<String?>(null) }
    var favoriteFailed by remember(key) { mutableStateOf(false) }
    var favoriteJob by remember(key) { mutableStateOf<Job?>(null) }
    val currentSaveFavorite by rememberUpdatedState(saveFavorite)
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) { uri ->
        val path = exportPath
        exportPath = null
        if (path != null) {
            val prepared = ExportedVoice(File(path), exportTemporary)
            if (uri == null) { VoiceNoteExport.discard(context, prepared); exporting = false }
            else exportScope.launch {
                try { VoiceNoteExport.save(context, prepared, uri); saved = true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { error = "保存未完成：" + (e.message ?: "请重新选择保存位置") }
                finally { VoiceNoteExport.discard(context, prepared); exporting = false }
            }
        } else exporting = false
    }
    val active by VoiceNotePlayback.active.collectAsState()
    val motionEnabled = LocalThemeMotionAllowed.current && androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused &&
        android.animation.ValueAnimator.areAnimatorsEnabled()
    val duration = audio.voiceNoteDurationMs()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(key) {
        onDispose { favoriteJob?.cancel(); VoiceNotePlayback.stop(key) }
    }
    DisposableEffect(key, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) VoiceNotePlayback.stop(key)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    Column(Modifier.testTag("orbis-voice-note"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box {
          CompositionLocalProvider(LocalThemeAudioLevel provides if(active == key && motionEnabled) VoiceNotePlayback.level else null) {
            OrbisVoiceNoteSurface(user) {
                OrbisVoiceNoteVisual(user, duration, active == key, heard, Modifier.combinedClickable(
                    onClick = {
                        if (active == key) VoiceNotePlayback.stop(key) else {
                            error = null
                            VoiceNotePlayback.play(context, key, audio.url,
                                started = {
                                    heard = true
                                    preferences.edit().putBoolean(key, true).apply()
                                    if (!audio.voiceNotePlayed()) {
                                        currentOnPlayed?.invoke()
                                    }
                                },
                                failed = { error = "暂时无法播放，请检查本机语音文件是否仍在。" })
                        }
                    }, onLongClick = { menu = true },
                    onClickLabel = if (active == key) "停止语音条" else "播放语音条",
                    onLongClickLabel = "语音条菜单",
                ))
            }
          }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(if (favoriting) "正在收藏…" else "收藏") },
                    enabled = !favoriting, modifier = Modifier.testTag("orbis-voice-favorite-action"),
                    onClick = {
                        if (!favoriting) {
                            menu = false; favoriting = true; favoriteFeedback = null; favoriteFailed = false
                            val title = voiceNoteFavoriteTitle(createdAt ?: Clock.System.now()
                                .toLocalDateTime(TimeZone.currentSystemDefault()))
                            // Even initial music-library loading belongs off the UI thread. No runtime,
                            // media service or file is opened merely by displaying this menu.
                            val saver = currentSaveFavorite
                            favoriteJob = exportScope.launch {
                                try {
                                    val added = withContext(Dispatchers.IO) {
                                        saver?.invoke(audio, key, title)
                                            ?: MusicRuntime.get(context).favoriteVoice(audio, key, title).added
                                    }
                                    favoriteFeedback = if (added) "已收藏，可在星河音乐 → 语音条收藏 → 我收藏的语音条查看"
                                        else "已收藏过这条语音，可在星河音乐 → 语音条收藏 → 我收藏的语音条查看"
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    favoriteFailed = true
                                    favoriteFeedback = "收藏未完成：" + voiceNoteFavoriteError(e)
                                } finally { favoriting = false }
                            }
                        }
                    })
                DropdownMenuItem(text = { Text(if (exporting) "正在准备 MP3…" else "保存为 MP3") }, enabled = !exporting,
                    onClick = {
                        menu = false; exporting = true; error = null; saved = false
                        exportScope.launch {
                            var prepared: ExportedVoice? = null
                            try {
                                prepared = VoiceNoteExport.prepare(context, audio.url)
                                exportPath = prepared.file.path; exportTemporary = prepared.temporary
                                exportLauncher.launch("Orbis-语音-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date()) + ".mp3")
                                prepared = null // The document picker now owns cleanup.
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (e: Exception) { error = "暂时无法导出：" + (e.message ?: "请稍后再试"); exporting = false }
                            finally { prepared?.let { VoiceNoteExport.discard(context,it) } }
                        }
                    })
                DropdownMenuItem(text = { Text(if (transcriptVisible) "收起文字" else "转文字") },
                    onClick = { menu = false; transcriptVisible = !transcriptVisible })
                if (details.isNotEmpty()) DropdownMenuItem(text = { Text("生成详情") },
                    onClick = { menu = false; detailsVisible = true })
            }
        }
        if (favoriting) Text("正在收藏语音条…", Modifier.testTag("orbis-voice-favorite-progress"),
            style = MaterialTheme.typography.bodySmall)
        favoriteFeedback?.let { feedback ->
            Text(feedback, Modifier.testTag("orbis-voice-favorite-feedback"), style = MaterialTheme.typography.bodySmall,
                color = if (favoriteFailed) MaterialTheme.colorScheme.error else LocalOrbisChatTextColor.current ?: Color.Unspecified)
        }
        if (exporting) Text("正在准备并保存原语音…", style = MaterialTheme.typography.bodySmall)
        if (saved) Text("MP3 已保存到你选择的位置", style = MaterialTheme.typography.bodySmall)
        if (transcriptVisible) OrbisVoiceNoteTranscript(
            audio.voiceNoteTranscript().ifBlank { "这条语音没有保存转写文字。" }, user)
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
    if (detailsVisible) {
        AlertDialog(
            onDismissRequest = { detailsVisible = false },
            title = { Text("语音条生成详情") },
            text = {
                // An explicit, read-only view of the original records; never a second tool execution.
                SelectionContainer {
                    Text(remember(details) { JsonInstantPretty.encodeToString(ListSerializer(UIMessagePart.serializer()), details) },
                        Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                            .testTag("orbis-voice-note-details"), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { detailsVisible = false }) { Text("关闭") } },
        )
    }
}

/** Rendering only: playback, export and original metadata stay with the caller. */
@Composable internal fun OrbisVoiceNoteTranscript(text: String, user: Boolean) {
    val theme=me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current
    val bubbles=theme?.body?.bubbles
    val voice=if(user) bubbles?.voiceUser else bubbles?.voiceAssistant
    val prose=if(user) bubbles?.user else bubbles?.assistant
    val type=voice?.typography ?: prose?.typography ?: theme?.body?.typography
    val style=type?.let { me.rerere.rikkahub.ui.pages.orbis.themePreviewTextStyle(it).copy(
        fontFamily=if(theme?.followHumanFont != false) me.rerere.rikkahub.ui.theme.LocalChatFontFamily.current
            else me.rerere.rikkahub.ui.pages.orbis.themeFont(it.fontFamily)) } ?: MaterialTheme.typography.bodyMedium
    val color=(voice?.text ?: prose?.text)?.let {Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(it))}
        ?: LocalOrbisChatTextColor.current ?: androidx.compose.material3.LocalContentColor.current
    Text(text,modifier=Modifier.testTag("orbis-voice-note-transcript"),style=style,color=color)
}

@Composable internal fun OrbisVoiceNoteSurface(user: Boolean, content: @Composable () -> Unit) {
    val bubbles = me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current?.body?.bubbles
    val custom = if (user) bubbles?.voiceUser else bubbles?.voiceAssistant
    if (custom == null) Surface(shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer, content = content)
    else OrbisThemedBubble(user, custom, Modifier, contentPadding = 0) { content() }
}


/** Shared idle/playback layout, also used by artwork preview without creating a player or reading messages. */
@Composable internal fun OrbisVoiceNoteVisual(user: Boolean, duration: Long, playing: Boolean, heard: Boolean,
    modifier: Modifier = Modifier) {
    val voiceTheme = me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current
    val voiceBubble = if (user) voiceTheme?.body?.bubbles?.voiceUser else voiceTheme?.body?.bubbles?.voiceAssistant
    val voiceType = voiceBubble?.typography
    val voiceStyle = voiceType?.let { me.rerere.rikkahub.ui.pages.orbis.themePreviewTextStyle(it).copy(
        fontFamily = if (voiceTheme?.followHumanFont != false) me.rerere.rikkahub.ui.theme.LocalChatFontFamily.current
            else me.rerere.rikkahub.ui.pages.orbis.themeFont(it.fontFamily)) } ?: MaterialTheme.typography.bodyMedium
    Row(Modifier.widthIn(min = 128.dp, max = 280.dp).then(modifier)
        .padding(horizontal = ((voiceBubble?.padding ?: 12) + 6).dp, vertical = ((voiceBubble?.padding ?: 12) + 2).dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (playing) "Ⅱ" else "▷", style = voiceStyle.copy(fontSize = voiceStyle.fontSize * 1.3f))
        Text(if (playing) "播放中" else "▂ ▄ ▆ ▃ ▅", style = voiceStyle)
        Text(if (duration > 0) "${(duration + 999) / 1000}″" else "语音", style = voiceStyle)
        if (!heard) Text("●", Modifier.testTag("orbis-voice-note-unheard"),
            color = Color(0xffd84c55), style = MaterialTheme.typography.labelSmall)
    }
}
