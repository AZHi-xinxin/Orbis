package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.blur.material3.Material3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.chatgpt.ChatGptPlanCapabilities
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRStatus
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getQuickMessagesOfAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ChatAudioRoute
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.chatAudioRoute
import me.rerere.rikkahub.data.model.OrbisComposerPanel
import me.rerere.rikkahub.data.model.OrbisComposerAction
import me.rerere.rikkahub.data.model.OrbisDictationDraft
import me.rerere.rikkahub.data.model.OrbisVoicePcmBuffer
import me.rerere.rikkahub.data.orbis.audioanalysis.hasSupportedAudioAnalysisModel
import me.rerere.rikkahub.data.model.toggleOrbisComposerPanel
import me.rerere.rikkahub.data.model.orbisComposerPanelAfterCapability
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import me.rerere.rikkahub.data.model.orbisStickerSendUnavailableReason
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes
import me.rerere.rikkahub.service.OrbisVoiceCallPreflight
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.blocksExplicitImmediateInput
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionContext
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.rikkahub.utils.SoundEffectPlayer
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState
import kotlin.uuid.Uuid

@Composable
fun ChatInput(
    state: ChatInputState,
    loading: Boolean,
    settings: Settings,
    assistant: Assistant?,
    chatModel: Model?,
    hazeState: HazeState,
    enableSearch: Boolean,
    onUpdateSearchMode: (SearchMode) -> Unit,
    modifier: Modifier = Modifier,
    completionProviders: List<ChatCompletionProvider> = emptyList(),
    onUpdateChatModel: (Model) -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onMoreClick: () -> Unit,
    onCancelClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
    messageQueue: MessageQueueState = MessageQueueState(),
    onRemoveQueuedMessage: (Uuid) -> Unit = {},
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage? = { null },
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>?) -> Unit = { _, _ -> },
    onResumeMessageQueue: () -> Unit = {},
    onContinueFreshInput: () -> Unit = {},
    onStopGatewayWait: () -> Unit = {},
    gatewayStopNotice: String? = null,
    queueRecovery: me.rerere.rikkahub.service.QueueRecoveryState = me.rerere.rikkahub.service.QueueRecoveryState(),
    onDismissQueueRecoveryResult: (me.rerere.rikkahub.service.QueueRecoveryState) -> Unit = {},
    onStartVoiceMode: (() -> Unit)? = null,
    onStartVideoMode: (() -> Unit)? = null,
    voiceState: VoiceSessionState = VoiceSessionState(),
    onStopVoiceMode: () -> Unit = {},
    onOrbisCapability: ((OrbisComposerAction) -> Unit)? = null,
    onOrbisPromptClick: (() -> Unit)? = null,
    orbisPromptActive: Boolean = false,
    onOrbisSendSticker: (suspend (String) -> Boolean)? = null,
    onOrbisAttachSticker: (suspend (String) -> Boolean)? = null,
    onOrbisSendTextEmotion: ((String) -> Boolean)? = null,
    onOrbisSendVoiceNote: ((UIMessagePart.Audio) -> Boolean)? = null,
    onSetOrbisNavigationHidden: ((Boolean) -> Unit)? = null,
    onClearWindowToolRecords: (() -> Unit)? = null,
    onClearStuckQueueAndTools: (() -> Unit)? = null,
    embeddedInFloatingWindow: Boolean = false,
) {
    val toaster = LocalToaster.current
    if (assistant == null) {
        Column(modifier.padding(16.dp)) {
            Text("当前对话所属 AI 暂不可用，输入草稿已保留。请返回选择或恢复该 AI。")
            if (BuildConfig.ORBIS_ENABLED && onSetOrbisNavigationHidden != null)
                OrbisNavigationVisibilityPill(settings.displaySetting.orbisChatDockHidden, onSetOrbisNavigationHidden)
        }
        return
    }
    val hazeTintColor = MaterialTheme.colorScheme.surfaceContainerLow
    val inputHazeStyle = HazeBlurStyle.Material3 {
        blurRadius(12.dp)
    }

    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val orbis = BuildConfig.ORBIS_ENABLED
    val composerColor = if (orbis) OrbisTheme.colors.raisedPanel.copy(
        alpha = settings.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current).composerOpacity,
    ) else if (settings.displaySetting.enableBlurEffect) Color.Transparent else hazeTintColor
    val navController = LocalNavController.current
    var composerPanel by remember { mutableStateOf<OrbisComposerPanel?>(null) }
    var voiceNoteOpen by remember { mutableStateOf(false) }
    var connectionsOpen by remember(assistant.id) { mutableStateOf(false) }
    val unfinishedConnections = settings.connectionProposals.any { it.owner == assistant.id.toString() && it.setupPromptPending }
    LaunchedEffect(unfinishedConnections) { if (!unfinishedConnections) connectionsOpen = false }
    if (orbis && connectionsOpen) me.rerere.rikkahub.ui.pages.orbis.OrbisConnectionProposals(
        owner = assistant.id.toString(), onClose = { connectionsOpen = false })
    var composerExpanded by rememberSharedPreferenceBoolean("orbis_composer_expanded", false)
    val tts = LocalTTSState.current
    val ttsAvailable by tts.isAvailable.collectAsState()
    val ttsSpeaking by tts.isSpeaking.collectAsState()
    val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics(embeddedInFloatingWindow)
    val containerShape = if (orbis) RoundedCornerShape(smallWindow.composerCornerRadiusDp.dp) else MaterialTheme.shapes.largeIncreased
    val choiceContext = androidx.compose.ui.platform.LocalContext.current
    val choiceHost = remember(choiceContext) { me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(choiceContext) }
    val choiceStates by choiceHost.states.collectAsState()
    val ownChoices = choiceStates[assistant.id.toString()] ?: me.rerere.rikkahub.data.orbis.boundary.AssistantBoundary()
    val modelListState = rememberModelListState(
        modelId = chatModel?.id,
        disabledModels = ownChoices.models.keys.filter { !ownChoices.permits("model", it) }.mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }.toSet(),
        providers = settings.providers.map { provider -> provider.copyProvider(models = provider.models.filter { !ownChoices.hidden("model", it.id.toString()) }.map { if (ownChoices.permits("model", it.id.toString())) it else it.copy(displayName = "${it.displayName} · AI 已停用") }) },
        type = ModelType.CHAT,
    )

    fun sendMessage() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) {
            onCancelClick()
        } else if (chatModel == null) {
            modelListState.open()
        } else {
            onSendClick()
        }
    }

    fun sendMessageWithoutAnswer() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onCancelClick() else onLongSendClick()
    }

    val asr = LocalASRState.current
    val asrState by asr.state.collectAsState()
    val stickerUnavailableReason = orbisStickerSendUnavailableReason(
        generating = loading,
        editing = state.isEditing(),
        voiceUnavailable = voiceState.phase != VoicePhase.Off,
        recording = asrState.isRecording,
        queued = messageQueue.messages.any { it.isEditing },
    )
    val voiceUnavailableReason = when {
        voiceState.phase != VoicePhase.Off -> "已有通话正在进行或收尾，请先结束当前通话。"
        loading -> "当前回复尚未结束，请完成或停止本轮后再发起通话。"
        asrState.isRecording || asrState.status == ASRStatus.Connecting || asrState.status == ASRStatus.Stopping ->
            "请先结束当前录音或识别，再发起通话。"
        // A fresh human call has its own continuation lane. Old paused inputs and tools
        // remain held; entering a call must not require replaying that backlog first.
        onStartVoiceMode == null -> "当前页面暂不能发起通话，请回到聊天页面。"
        else -> OrbisVoiceCallPreflight.firstFailure(settings, assistant)?.explanation
    }
    val asrCorrectionNotice by asr.correctionNotice.collectAsState()
    val videoUnavailableReason = when {
        voiceUnavailableReason != null -> voiceUnavailableReason
        onStartVideoMode == null -> "当前页面暂不能发起视频，请回到聊天页面。"
        me.rerere.ai.provider.Modality.IMAGE !in chatModel?.inputModalities.orEmpty() ->
            "请先选择支持图片输入的模型。"
        else -> null
    }
    val hapticFeedback = LocalHapticFeedback.current
    val soundEffectPlayer: SoundEffectPlayer = koinInject()
    LaunchedEffect(Unit) {
        soundEffectPlayer.preload(R.raw.asr_start, R.raw.asr_stop)
    }
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permissionState = asrPermission)
    val filesManager = koinInject<FilesManager>()
    val quickVoiceScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val hostView = LocalView.current
    val inputFocusRequester = remember { FocusRequester() }
    var textInputFocused by remember { mutableStateOf(false) }
    var textInputLineCount by remember { mutableIntStateOf(1) }
    var fullScreenEditorOpen by remember { mutableStateOf(false) }
    var quickVoiceHoldBarMode by rememberSaveable { mutableStateOf(false) }
    var quickVoiceRecording by remember { mutableStateOf(false) }
    var quickVoiceDirectSending by remember { mutableStateOf(false) }
    var quickVoiceZone by remember { mutableStateOf(QuickVoiceZone.REVIEW) }
    var quickVoiceElapsed by remember { mutableIntStateOf(0) }
    var quickVoiceWaveLevels by remember { mutableStateOf(List(18) { 0.16f }) }
    var quickVoiceLiveTranscript by remember { mutableStateOf("") }
    var quickVoiceCaptured by remember { mutableStateOf<QuickVoiceNoteCaptured?>(null) }
    val quickVoiceRawRecorder = remember { OrbisRawPcmRecorder() }
    var quickVoiceBuffer by remember { mutableStateOf<OrbisVoicePcmBuffer?>(null) }
    var quickVoiceUsesAsr by remember { mutableStateOf(true) }
    var quickVoiceEpoch by remember { mutableIntStateOf(0) }
    var quickVoiceTriggerCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var quickVoiceLastWaveMs by remember { mutableStateOf(0L) }

    val chatProvider = chatModel?.findProvider(settings.providers)
    val baseChatAudioRoute = if (orbis) {
        assistant.chatAudioRoute(chatModel, chatProvider)
    } else {
        ChatAudioRoute.TEXT
    }
    val stAudioEnabled by androidx.compose.runtime.produceState<Boolean?>(
        initialValue = null,
        orbis,
        baseChatAudioRoute,
        chatProvider,
        chatModel?.modelId,
    ) {
        value = if (
            orbis &&
            baseChatAudioRoute == ChatAudioRoute.NATIVE &&
            me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
                provider = chatProvider,
                model = chatModel,
            )
        ) {
            val httpClient = runCatching {
                org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
            }.getOrElse { okhttp3.OkHttpClient() }
            me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.resolveAudioEnabled(
                client = httpClient,
                provider = chatProvider,
                model = chatModel,
            )
        } else {
            null
        }
    }
    val resolvedChatAudioRoute = if (orbis) {
        assistant.chatAudioRoute(chatModel, chatProvider, stAudioEnabled = stAudioEnabled)
    } else {
        ChatAudioRoute.TEXT
    }
    val nativeAudioCapable = resolvedChatAudioRoute == ChatAudioRoute.NATIVE
    val audioAnalysisCapable = resolvedChatAudioRoute == ChatAudioRoute.ANALYSIS && hasSupportedAudioAnalysisModel(settings)
    val allowEmptyVoiceNoteTranscript = canDirectSendVoiceNoteWithoutTranscript(nativeAudioCapable, audioAnalysisCapable)
    val quickVoiceAvailable = canQuickRecordVoiceNote(asrState.isAvailable, nativeAudioCapable, audioAnalysisCapable)
    val canStartQuickVoice = orbis && !loading && !voiceState.isActive && !asrState.isRecording &&
        !state.isEditing() && !quickVoiceRecording && !quickVoiceDirectSending && !voiceNoteOpen && quickVoiceCaptured == null

    LaunchedEffect(state.isEditing(), voiceState.phase) {
        if (state.isEditing() || voiceState.phase != VoicePhase.Off) {
            quickVoiceHoldBarMode = false
        }
    }
    LaunchedEffect(state.textContent.text.isEmpty()) {
        if (state.textContent.text.isEmpty()) {
            textInputLineCount = 1
        }
    }
    val canToggleQuickVoiceMode = orbis && !state.isEditing() && voiceState.phase == VoicePhase.Off
    val isMultilineInput = !quickVoiceHoldBarMode && state.textContent.text.isNotEmpty() &&
        (textInputLineCount >= 2 || state.textContent.text.contains('\n'))

    var asrBaseText by remember { mutableStateOf("") }
    val dictationDraft = remember(state) { OrbisDictationDraft() }
    var ownsManualDictation by remember { mutableStateOf(false) }
    fun closeManualDictation() {
        dictationDraft.cancel()
        if (ownsManualDictation) {
            ownsManualDictation = false
            if (asr.state.value.status == ASRStatus.Connecting || asr.state.value.status == ASRStatus.Listening) {
                asr.stop()
            }
        }
    }

    fun toggleQuickVoiceHoldMode(haptic: Boolean = false) {
        if (!canToggleQuickVoiceMode || quickVoiceRecording || quickVoiceDirectSending) return
        val nextMode = !quickVoiceHoldBarMode
        quickVoiceHoldBarMode = nextMode
        if (haptic) hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
        if (nextMode) {
            closeManualDictation()
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            composerExpanded = false
            composerPanel = null
        }
    }

    fun abortQuickVoiceRecording(discardBuffer: Boolean = true) {
        if (!quickVoiceRecording) return
        quickVoiceRecording = false
        if (quickVoiceUsesAsr) asr.stop() else quickVoiceRawRecorder.stop()
        if (discardBuffer) {
            quickVoiceBuffer?.discard()
            quickVoiceBuffer = null
        }
    }

    fun beginQuickVoiceCapture(): Boolean {
        if (!canStartQuickVoice) return false
        if (!asrPermission.allRequiredPermissionsGranted) {
            asrPermission.requestPermissions()
            return false
        }
        if (!quickVoiceAvailable) {
            toaster.show(
                message = "请先配置语音识别服务，或为支持听觉的模型开启原生听觉直传。",
                type = ToastType.Normal,
            )
            return false
        }
        closeManualDictation()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        composerExpanded = false
        composerPanel = null

        val epoch = quickVoiceEpoch + 1
        quickVoiceEpoch = epoch
        val buf = OrbisVoicePcmBuffer()
        quickVoiceBuffer = buf
        quickVoiceLiveTranscript = ""
        quickVoiceElapsed = 0
        quickVoiceZone = QuickVoiceZone.REVIEW
        quickVoiceWaveLevels = List(18) { 0.16f }
        quickVoiceLastWaveMs = 0L

        val onPcmChunk: (ByteArray, Int) -> Unit = { data, rate ->
            buf.append(data, rate)
            val now = System.currentTimeMillis()
            if (now - quickVoiceLastWaveMs >= 75L) {
                quickVoiceLastWaveMs = now
                val level = computePcmNormalizedLevel(data)
                quickVoiceScope.launch(Dispatchers.Main.immediate) {
                    if (quickVoiceEpoch == epoch && quickVoiceRecording) {
                        quickVoiceWaveLevels = (quickVoiceWaveLevels.drop(1) + level)
                    }
                }
            }
        }

        val useAsr = asrState.isAvailable
        val accepted = try {
            if (useAsr) {
                asr.startVoiceNote(
                    onTranscriptChange = { text ->
                        quickVoiceScope.launch(Dispatchers.Main.immediate) {
                            if (quickVoiceEpoch == epoch) quickVoiceLiveTranscript = text
                        }
                    },
                    onPcm = onPcmChunk,
                )
            } else {
                quickVoiceRawRecorder.start(quickVoiceScope, onPcmChunk)
            }
        } catch (_: Exception) {
            false
        }

        if (!accepted) {
            buf.discard()
            quickVoiceBuffer = null
            toaster.show(
                message = "没有启动录音，请检查麦克风权限或语音设置。",
                type = ToastType.Error,
            )
            return false
        }

        quickVoiceUsesAsr = useAsr
        quickVoiceRecording = true
        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
        if (!useAsr) soundEffectPlayer.play(R.raw.asr_start)
        return true
    }

    fun updateQuickVoicePointer(windowX: Float, windowY: Float) {
        if (!quickVoiceRecording) return
        val viewportW = hostView.rootView.width.toFloat().takeIf { it > 0f } ?: hostView.width.toFloat()
        val viewportH = hostView.rootView.height.toFloat().takeIf { it > 0f } ?: hostView.height.toFloat()
        val next = resolveQuickVoiceZone(windowX, windowY, viewportW, viewportH)
        if (next != quickVoiceZone) {
            quickVoiceZone = next
            hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun finishQuickVoiceCapture(autoStoppedByLimit: Boolean) {
        if (!quickVoiceRecording) return
        val epoch = quickVoiceEpoch
        val zone = quickVoiceZone
        val elapsed = quickVoiceElapsed
        val usesAsr = quickVoiceUsesAsr
        val buf = quickVoiceBuffer
        quickVoiceRecording = false
        quickVoiceBuffer = null
        if (usesAsr) asr.stop() else {
            quickVoiceRawRecorder.stop()
            soundEffectPlayer.play(R.raw.asr_stop)
        }
        val hasAudio = buf?.acousticSnapshot() != null
        val action = decideQuickVoiceReleaseAction(zone, autoStoppedByLimit, hasAudio)
        when (action) {
            QuickVoiceReleaseAction.CANCELLED -> {
                buf?.discard()
                if (zone != QuickVoiceZone.CANCEL && !hasAudio) {
                    toaster.show("说话时间太短，已取消", type = ToastType.Normal)
                }
            }
            QuickVoiceReleaseAction.OPEN_REVIEW -> {
                if (buf != null) {
                    val original = if (usesAsr) {
                        asr.correctionReview.value?.original?.takeIf { it.isNotBlank() } ?: quickVoiceLiveTranscript
                    } else ""
                    quickVoiceCaptured = QuickVoiceNoteCaptured(
                        buffer = buf,
                        initialTranscript = quickVoiceLiveTranscript,
                        originalTranscript = original,
                        elapsedSeconds = elapsed,
                        usesAsr = usesAsr,
                        initialNotice = if (autoStoppedByLimit) "已达到 2 分钟录音上限，请核对后发送或加入草稿。" else null,
                    )
                }
            }
            QuickVoiceReleaseAction.SEND_DIRECTLY -> {
                if (buf == null) return
                quickVoiceDirectSending = true
                quickVoiceScope.launch {
                    try {
                        if (usesAsr) {
                            var waited = 0
                            while (waited < 12_000) {
                                val st = asr.state.value.status
                                if (st != ASRStatus.Stopping && st != ASRStatus.Connecting) break
                                delay(80L)
                                waited += 80
                            }
                        }
                        if (quickVoiceEpoch != epoch) {
                            buf.discard()
                            return@launch
                        }
                        val finalTranscript = if (usesAsr) {
                            quickVoiceLiveTranscript.ifBlank { asr.state.value.transcript }.trim()
                        } else ""
                        val original = if (usesAsr) {
                            asr.correctionReview.value?.original?.takeIf { it.isNotBlank() } ?: finalTranscript
                        } else ""
                        if (finalTranscript.isBlank() && !allowEmptyVoiceNoteTranscript) {
                            quickVoiceDirectSending = false
                            quickVoiceCaptured = QuickVoiceNoteCaptured(
                                buffer = buf,
                                initialTranscript = "",
                                originalTranscript = "",
                                elapsedSeconds = elapsed,
                                usesAsr = usesAsr,
                                initialNotice = "未能识别到文字，可手动补充后发送或取消。",
                            )
                            return@launch
                        }
                        val (wav, duration) = withContext(Dispatchers.Default) { buf.finish() }
                        val audio = OrbisVoiceNotes(choiceContext.applicationContext, filesManager)
                            .save(wav, "wav", finalTranscript, original, duration)
                        val sent = onOrbisSendVoiceNote?.invoke(audio) == true
                        if (!sent) {
                            state.messageContent = state.messageContent + audio
                            toaster.show("已保存语音条到草稿，可随时发送。", type = ToastType.Normal)
                        }
                    } catch (cancelled: CancellationException) {
                        buf.discard()
                        throw cancelled
                    } catch (_: Exception) {
                        buf.discard()
                        toaster.show("录音太短或保存失败，请重新录制。", type = ToastType.Error)
                    } finally {
                        quickVoiceDirectSending = false
                    }
                }
            }
        }
    }

    val currentBeginQuickVoice by rememberUpdatedState(::beginQuickVoiceCapture)
    val currentUpdateQuickVoice by rememberUpdatedState(::updateQuickVoicePointer)
    val currentFinishQuickVoice by rememberUpdatedState(::finishQuickVoiceCapture)
    val currentAbortQuickVoice by rememberUpdatedState(::abortQuickVoiceRecording)
    val currentIsQuickVoiceRecording by rememberUpdatedState(quickVoiceRecording)
    val currentFocusInputForTyping by rememberUpdatedState {
        inputFocusRequester.requestFocus()
        keyboardController?.show()
    }

    LaunchedEffect(quickVoiceRecording, quickVoiceEpoch) {
        val epoch = quickVoiceEpoch
        while (quickVoiceRecording && quickVoiceEpoch == epoch) {
            delay(1000L)
            if (!quickVoiceRecording || quickVoiceEpoch != epoch) break
            quickVoiceElapsed += 1
            if (quickVoiceElapsed >= 120 || quickVoiceBuffer?.limitReached == true) {
                finishQuickVoiceCapture(autoStoppedByLimit = true)
                break
            }
        }
    }

    LaunchedEffect(asrState.status) {
        if (quickVoiceRecording && quickVoiceUsesAsr && asrState.status == ASRStatus.Error) {
            finishQuickVoiceCapture(autoStoppedByLimit = true)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && quickVoiceRecording) {
                abortQuickVoiceRecording(discardBuffer = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(asr, state) {
        onDispose {
            if (orbis) closeManualDictation()
            abortQuickVoiceRecording(discardBuffer = true)
            quickVoiceRawRecorder.stop()
        }
    }
    fun toggleAsr() {
        when (asrState.status) {
            ASRStatus.Listening -> asr.stop()
            ASRStatus.Idle, ASRStatus.Error -> {
                if (!asrPermission.allRequiredPermissionsGranted) {
                    asrPermission.requestPermissions()
                } else {
                    asrBaseText = state.textContent.text.toString()
                    val ticket = dictationDraft.begin(asrBaseText)
                    ownsManualDictation = true
                    asr.start { transcript ->
                        val update = dictationDraft.update(ticket, state.textContent.text.toString(), transcript)
                        if (update.stopCapture) closeManualDictation()
                        update.text?.let(state::setMessageText)
                    }
                }
            }
            ASRStatus.Connecting, ASRStatus.Stopping -> {}
        }
    }
    LaunchedEffect(asrState.status) {
        when (asrState.status) {
            ASRStatus.Listening -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                soundEffectPlayer.play(R.raw.asr_start)
            }

            ASRStatus.Stopping -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                soundEffectPlayer.play(R.raw.asr_stop)
            }

            else -> {}
        }
    }
    LaunchedEffect(asrState.errorMessage) {
        asrState.errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            toaster.show(message = message, type = ToastType.Error)
        }
    }

    Surface(
        color = Color.Transparent,
    ) {
        Column(
            modifier = modifier
                .then(if (!embeddedInFloatingWindow) Modifier.imePadding().navigationBarsPadding() else Modifier)
                .padding(horizontal = if (orbis) smallWindow.composerOuterHorizontalPaddingDp.dp else 8.dp)
                .padding(bottom = if (orbis) smallWindow.composerOuterBottomPaddingDp.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (orbis) smallWindow.composerColumnSpacingDp.dp else 8.dp)
        ) {
            if (orbis) AsrCorrectionReview(
                review = asrCorrectionNotice.review,
                eventId = asrCorrectionNotice.eventId,
                dismissed = asrCorrectionNotice.dismissed,
                onDismiss = { asr.dismissCorrectionNotice(asrCorrectionNotice.eventId) },
            )
            if (orbis && voiceState.phase == VoicePhase.Off && unfinishedConnections) {
                androidx.compose.material3.TextButton(onClick = { connectionsOpen = true },
                    modifier = Modifier.testTag("orbis-connection-setup-launcher")) {
                    val pending = settings.connectionProposals.count { it.owner == assistant.id.toString() && it.setupPromptPending && it.status == "pending" }
                    Text(if (pending > 0) "连接设置 · $pending 项待完成" else "连接设置")
                }
            }
            MessageQueuePanel(
                state = messageQueue,
                onRemove = onRemoveQueuedMessage,
                onBeginEdit = onBeginEditQueuedMessage,
                onFinishEdit = onFinishEditQueuedMessage,
                onResume = onResumeMessageQueue,
                onContinueFreshInput = onContinueFreshInput,
                onStopGatewayWait = onStopGatewayWait,
                gatewayStopNotice = gatewayStopNotice,
                recovery = queueRecovery,
                onDismissRecoveryResult = onDismissQueueRecoveryResult,
                onClearStuckQueueAndTools = onClearStuckQueueAndTools,
            )
            ChatComposerSurface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(containerShape)
                    .then(
                        if (!orbis && settings.displaySetting.enableBlurEffect) Modifier.hazeBlur(
                            input = HazeInput.Sources(hazeState),
                            style = inputHazeStyle,
                        )
                        else Modifier
                    ),
                shape = containerShape,
                orbis = orbis,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                color = composerColor,
                contentColor = if (orbis) me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current?.body?.chrome?.onComposer?.let { androidx.compose.ui.graphics.Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(it)) } ?: OrbisTheme.colors.ink else contentColorFor(composerColor),
            ) {
                Column(
                    modifier = Modifier.padding(
                        horizontal = if (orbis) smallWindow.composerInnerHorizontalPaddingDp.dp else 8.dp,
                        vertical = if (orbis) smallWindow.composerInnerVerticalPaddingDp.dp else 4.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    state.orbisQuote?.let { quote ->
                        me.rerere.rikkahub.ui.components.message.OrbisQuotePreview(
                            quote = quote, onCancel = { state.orbisQuote = null },
                        )
                    }
                    if (voiceState.phase != VoicePhase.Off) {
                        VoiceModeRow(
                            state = voiceState,
                            onStop = onStopVoiceMode,
                            onRetry = { onStartVoiceMode?.invoke() },
                        )
                        androidx.compose.material3.HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                    if (state.messageContent.any { !it.isOrbisStickerCaption() }) {
                        MediaFileInputRow(state = state)
                    }
                    if (state.isEditing() && state.editingTextSegmentCount > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "正文共 ${state.editingTextSegmentCount} 段",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            for (segIdx in 0 until state.editingTextSegmentCount) {
                                val selectedSeg = state.activeEditingTextSegmentIndex == segIdx
                                val isBlankSeg = state.isEditingTextSegmentBlank(segIdx)
                                androidx.compose.material3.FilterChip(
                                    selected = selectedSeg,
                                    onClick = { state.selectEditingTextSegment(segIdx) },
                                    label = {
                                        Text(
                                            text = if (isBlankSeg) "第 ${segIdx + 1} 段(已清空)" else "第 ${segIdx + 1} 段",
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    val humanThoughtInput = if (state.isEditing()) state.hasExistingHumanThought
                        else assistant.allowHumanThought && assistant.humanThoughtEnabled || state.hasExistingHumanThought
                    if (orbis && humanThoughtInput && voiceState.phase == VoicePhase.Off) {
                        HumanThoughtInput(state)
                    } else if (orbis && state.humanThoughtContent.text.isNotBlank()) {
                        Text("思考链草稿已保留，当前消息只发送正文。",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp))
                    }
                    if (loading) KeepScreenOn()

                    Row(verticalAlignment = Alignment.Top) {
                        if (orbis) {
                            Column(
                                modifier = Modifier.width(smallWindow.expandButtonWidthDp.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(
                                            width = smallWindow.expandButtonWidthDp.dp,
                                            height = smallWindow.expandButtonHeightDp.dp,
                                        )
                                        .clip(CircleShape)
                                        .combinedClickable(
                                            enabled = !quickVoiceRecording && !quickVoiceDirectSending,
                                            onClick = {
                                                if (quickVoiceHoldBarMode) {
                                                    toggleQuickVoiceHoldMode()
                                                } else {
                                                    val expanded = !composerExpanded
                                                    composerExpanded = expanded
                                                    if (!expanded) { closeManualDictation(); composerPanel = null }
                                                }
                                            },
                                            onLongClick = {
                                                if (canToggleQuickVoiceMode) {
                                                    toggleQuickVoiceHoldMode(haptic = true)
                                                }
                                            },
                                        )
                                        .testTag("orbis-composer-expand"),
                                ) {
                                    Icon(
                                        imageVector = when {
                                            quickVoiceHoldBarMode -> HugeIcons.Edit01
                                            composerExpanded -> HugeIcons.Cancel01
                                            else -> HugeIcons.Add01
                                        },
                                        contentDescription = when {
                                            quickVoiceHoldBarMode -> "切回键盘输入"
                                            composerExpanded -> "收起输入功能"
                                            else -> "展开输入功能，长按切换按住说语音条"
                                        },
                                        modifier = Modifier.size(smallWindow.expandIconSizeDp.dp),
                                    )
                                }
                                if (canToggleQuickVoiceMode && isMultilineInput) {
                                    IconButton(
                                        onClick = { toggleQuickVoiceHoldMode() },
                                        enabled = !quickVoiceRecording && !quickVoiceDirectSending,
                                        modifier = Modifier
                                            .size(smallWindow.auxIconButtonSizeDp.dp)
                                            .testTag("orbis-voice-hold-toggle"),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Voice,
                                            contentDescription = "切换到按住说语音条",
                                            modifier = Modifier.size(smallWindow.auxIconSizeDp.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (orbis && quickVoiceHoldBarMode && !state.isEditing() && voiceState.phase == VoicePhase.Off) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = if (quickVoiceRecording) OrbisTheme.colors.accent.copy(alpha = 0.22f)
                                else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp, vertical = 4.dp)
                                    .height(smallWindow.holdToTalkHeightDp.dp)
                                    .onGloballyPositioned { quickVoiceTriggerCoords = it }
                                    .pointerInput(Unit) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            down.consume()
                                            var startedHere = false
                                            try {
                                                startedHere = currentBeginQuickVoice()
                                                if (!startedHere) {
                                                    waitForUpOrCancellation()
                                                    return@awaitEachGesture
                                                }
                                                quickVoiceTriggerCoords?.let { coords ->
                                                    val win = coords.localToWindow(down.position)
                                                    currentUpdateQuickVoice(win.x, win.y)
                                                }
                                                var activeId = down.id
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    val change = event.changes.firstOrNull { it.id == activeId }
                                                        ?: event.changes.firstOrNull()
                                                        ?: break
                                                    activeId = change.id
                                                    if (!change.pressed) {
                                                        change.consume()
                                                        break
                                                    }
                                                    change.consume()
                                                    quickVoiceTriggerCoords?.let { coords ->
                                                        val win = coords.localToWindow(change.position)
                                                        currentUpdateQuickVoice(win.x, win.y)
                                                    }
                                                }
                                                startedHere = false
                                                currentFinishQuickVoice(false)
                                            } finally {
                                                if (startedHere && currentIsQuickVoiceRecording) {
                                                    currentAbortQuickVoice(true)
                                                }
                                            }
                                        }
                                    }
                                    .testTag("orbis-hold-to-talk-bar"),
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                    Text(
                                        text = if (quickVoiceRecording) "松开 结束录音" else "按住 说话",
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    )
                                }
                            }
                        } else {
                            val enableEmptyLongPressVoice = quickVoiceRecording || (orbis && !textInputFocused &&
                                state.textContent.text.isEmpty() && !state.isEditing() &&
                                voiceState.phase == VoicePhase.Off && !loading &&
                                !quickVoiceDirectSending)
                            Box(modifier = Modifier.weight(1f)) {
                                TextInputRow(
                                    assistant = assistant,
                                    state = state,
                                    modifier = Modifier.fillMaxWidth(),
                                    completionProviders = completionProviders,
                                    onSendMessage = { sendMessage() },
                                    placeholderOverride = if (orbis && !state.isEditing() && voiceState.phase == VoicePhase.Off) {
                                        "输入消息，长按＋或此处发语音…"
                                    } else null,
                                    focusRequester = inputFocusRequester,
                                    onFocusStateChanged = { textInputFocused = it },
                                    onLineCountChanged = { textInputLineCount = it },
                                    showInlineFullscreenIcon = !orbis,
                                    smallWindowMetrics = smallWindow,
                                )
                                if (enableEmptyLongPressVoice) {
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .onGloballyPositioned { quickVoiceTriggerCoords = it }
                                            .pointerInput(Unit) {
                                                awaitEachGesture {
                                                    val down = awaitFirstDown(requireUnconsumed = false)
                                                    val upBeforeLongPress = withTimeoutOrNull(220L) {
                                                        waitForUpOrCancellation()
                                                    }
                                                    if (upBeforeLongPress != null) {
                                                        currentFocusInputForTyping()
                                                        return@awaitEachGesture
                                                    }
                                                    var startedHere = false
                                                    try {
                                                        startedHere = currentBeginQuickVoice()
                                                        if (!startedHere) {
                                                            waitForUpOrCancellation()
                                                            return@awaitEachGesture
                                                        }
                                                        quickVoiceTriggerCoords?.let { coords ->
                                                            val win = coords.localToWindow(down.position)
                                                            currentUpdateQuickVoice(win.x, win.y)
                                                        }
                                                        var activeId = down.id
                                                        while (true) {
                                                            val event = awaitPointerEvent()
                                                            val change = event.changes.firstOrNull { it.id == activeId }
                                                                ?: event.changes.firstOrNull()
                                                                ?: break
                                                            activeId = change.id
                                                            if (!change.pressed) {
                                                                change.consume()
                                                                break
                                                            }
                                                            change.consume()
                                                            quickVoiceTriggerCoords?.let { coords ->
                                                                val win = coords.localToWindow(change.position)
                                                                currentUpdateQuickVoice(win.x, win.y)
                                                            }
                                                        }
                                                        startedHere = false
                                                        currentFinishQuickVoice(false)
                                                    } finally {
                                                        if (startedHere && currentIsQuickVoiceRecording) {
                                                            currentAbortQuickVoice(true)
                                                        }
                                                    }
                                                }
                                            }
                                            .testTag("orbis-quick-voice-input-trigger"),
                                    )
                                }
                            }
                        }
                        if (orbis) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                AnimatedVisibility(visible = !asrState.isRecording && !quickVoiceRecording,
                                    enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
                                    SendButton(loading = loading, empty = state.isEmpty(),
                                        onClick = { sendMessage() },
                                        onLongClick = { sendMessageWithoutAnswer() },
                                        smallWindowMetrics = smallWindow,
                                        modifier = Modifier.padding(top = 2.dp))
                                }
                                if (isMultilineInput && !asrState.isRecording && !quickVoiceRecording) {
                                    IconButton(
                                        onClick = { fullScreenEditorOpen = true },
                                        modifier = Modifier
                                            .size(smallWindow.auxIconButtonSizeDp.dp)
                                            .testTag("orbis-input-fullscreen"),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Fullscreen,
                                            contentDescription = stringResource(R.string.text_area_fullscreen_edit),
                                            modifier = Modifier.size(smallWindow.auxIconSizeDp.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (!orbis || composerExpanded) Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            // Model Picker
                            ModelSelectorButton(
                                state = modelListState,
                                onlyIcon = true,
                                compact = orbis,
                                modifier = Modifier,
                            )

                            // Search
                            val enableSearchMsg = stringResource(R.string.web_search_enabled)
                            val disableSearchMsg = stringResource(R.string.web_search_disabled)
                            SearchPickerButton(
                                compact = orbis,
                                enableSearch = enableSearch,
                                settings = settings,
                                onUpdateSearchMode = { mode ->
                                    onUpdateSearchMode(mode)
                                    val enabled = mode != SearchMode.OFF
                                    toaster.show(
                                        message = if (enabled) enableSearchMsg else disableSearchMsg,
                                        duration = 1.seconds,
                                        type = if (enabled) {
                                            ToastType.Success
                                        } else {
                                            ToastType.Normal
                                        }
                                    )
                                },
                                onUpdateSearchService = onUpdateSearchService,
                                model = chatModel,
                            )

                            // Reasoning
                            val model = chatModel
                            val provider = model?.findProvider(settings.providers)
                            if (model != null && ChatGptPlanCapabilities.supportsReasoning(model, provider)) {
                                ReasoningButton(
                                    compact = orbis,
                                    model = model,
                                    provider = provider,
                                    reasoningLevel = assistant.reasoningLevel,
                                    onUpdateReasoningLevel = {
                                        onUpdateAssistant(assistant.copy(reasoningLevel = it))
                                    },
                                    onlyIcon = true,
                                )
                            }

                            if (orbis && onSetOrbisNavigationHidden != null) {
                                OrbisNavigationVisibilityPill(settings.displaySetting.orbisChatDockHidden, onSetOrbisNavigationHidden)
                            }
                        }

                        if (!orbis) ActionIconButton(
                            onClick = onMoreClick
                        ) {
                            Icon(
                                imageVector = HugeIcons.Add01,
                                contentDescription = stringResource(R.string.more_options)
                            )
                        }

                        if (!orbis && !voiceState.isActive && (asrState.isAvailable || asrState.isRecording)) {
                            AsrButton(
                                state = asrState,
                                onClick = {
                                    when (asrState.status) {
                                        ASRStatus.Listening -> asr.stop()
                                        ASRStatus.Idle, ASRStatus.Error -> {
                                            if (!asrPermission.allRequiredPermissionsGranted) {
                                                asrPermission.requestPermissions()
                                            } else {
                                                asrBaseText = state.textContent.text.toString()
                                                asr.start { transcript ->
                                                    val spacer =
                                                        if (asrBaseText.isBlank() || transcript.isBlank()) "" else " "
                                                    state.setMessageText(asrBaseText + spacer + transcript)
                                                }
                                            }
                                        }

                                        ASRStatus.Connecting, ASRStatus.Stopping -> {}
                                    }
                                }
                            )
                        }

                        AnimatedVisibility(
                            visible = !orbis && !asrState.isRecording,
                            enter = fadeIn() + scaleIn(),
                            exit = fadeOut() + scaleOut(),
                        ) {
                            SendButton(
                                loading = loading,
                                empty = state.isEmpty(),
                                onClick = { sendMessage() },
                                onLongClick = { sendMessageWithoutAnswer() },
                            )
                        }
                    }
                    val workspaceServiceHandle = if (orbis && assistant.workspaceId != null) {
                        rememberOrbisWorkspaceServiceQuickHandle(
                            assistant = assistant,
                            onOpenWorkspaceDetail = {
                                navController.navigate(Screen.WorkspaceDetail(assistant.workspaceId.toString())) {
                                    launchSingleTop = true
                                }
                            },
                        )
                    } else null
                    if (orbis && composerExpanded) {
                        OrbisComposerControls {
                        OrbisComposerTabs(composerPanel, orbisPromptActive,
                            onPanel = { panel ->
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                val next = toggleOrbisComposerPanel(composerPanel, panel)
                                if (next != OrbisComposerPanel.VOICE) closeManualDictation()
                                composerPanel = next
                            },
                            onPrompt = onOrbisPromptClick?.let { open -> { 
                                closeManualDictation()
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                composerPanel = null
                                open()
                            } },
                            onSettings = {
                                closeManualDictation()
                                navController.navigate(Screen.OrbisPhone) { launchSingleTop = true }
                            })
                        when (composerPanel) {
                            OrbisComposerPanel.CAPABILITIES -> OrbisCapabilityPanel(
                                onClearWindowToolRecords = onClearWindowToolRecords?.let { clearAction ->
                                    {
                                        composerPanel = null
                                        clearAction()
                                    }
                                },
                                onClearStuckQueueAndTools = onClearStuckQueueAndTools?.let { clearAction ->
                                    {
                                        composerPanel = null
                                        clearAction()
                                    }
                                },
                                extraTiles = listOfNotNull(
                                    workspaceServiceHandle?.let { handle ->
                                        OrbisCapabilityExtraTile(
                                            testTag = "orbis-workspace-services-tile",
                                            glyph = if (handle.totalActive > 0) "●" else "◎",
                                            title = if (handle.totalActive > 0) "后台服务 · ${handle.totalActive}" else "后台服务",
                                            onClick = {
                                                closeManualDictation()
                                                focusManager.clearFocus(force = true)
                                                keyboardController?.hide()
                                                composerPanel = null
                                                composerExpanded = false
                                                handle.openSheet()
                                            },
                                        )
                                    },
                                ),
                            ) { action ->
                                composerPanel = orbisComposerPanelAfterCapability(composerPanel, action)
                                if (action == OrbisComposerAction.SCREEN_SHARE) {
                                    closeManualDictation()
                                    focusManager.clearFocus(force = true)
                                    keyboardController?.hide()
                                    composerExpanded = false
                                }
                                onOrbisCapability?.invoke(action)
                                    ?: toaster.show(message = "这个入口尚未接通。", type = ToastType.Normal)
                            }
                            OrbisComposerPanel.EMOTIONS -> OrbisStickerPanel(
                                onSendImage = onOrbisSendSticker,
                                onAttachToDraft = onOrbisAttachSticker,
                                onSendText = onOrbisSendTextEmotion,
                                sendEnabled = stickerUnavailableReason == null,
                                sendUnavailableReason = stickerUnavailableReason,
                            )
                            OrbisComposerPanel.VOICE -> OrbisVoicePanel(
                                canRecognize = asrState.isAvailable || asrState.isRecording,
                                recording = asrState.isRecording,
                                busy = asrState.status == ASRStatus.Connecting || asrState.status == ASRStatus.Stopping,
                                canStartVoice = voiceUnavailableReason == null,
                                voiceUnavailableReason = voiceUnavailableReason,
                                canStartVideo = videoUnavailableReason == null,
                                videoUnavailableReason = videoUnavailableReason,
                                batchVoiceMode = settings.getSelectedASRProvider().let {
                                    it is ASRProviderSetting.MiMo || it is ASRProviderSetting.Step || it is ASRProviderSetting.SiliconFlow || it is ASRProviderSetting.DeepSeek
                                },
                                canSpeak = ttsAvailable,
                                speaking = ttsSpeaking,
                                autoRead = settings.displaySetting.autoPlayTTSAfterGeneration,
                                onRecognize = ::toggleAsr,
                                onStartVoice = {
                                    closeManualDictation()
                                    onStartVoiceMode?.invoke()
                                },
                                onStartVideo = {
                                    closeManualDictation()
                                    focusManager.clearFocus(force = true)
                                    keyboardController?.hide()
                                    onStartVideoMode?.invoke()
                                },
                                onStopVoice = onStopVoiceMode,
                                voiceActive = voiceState.isActive,
                                onSpeak = { tts.speak("我在这里。这是当前音色的试听。") },
                                onStopSpeaking = tts::stop,
                                onConfigure = {
                                    closeManualDictation()
                                    navController.navigate(Screen.SettingSpeech) { launchSingleTop = true }
                                },
                                onVoiceNote = {
                                    closeManualDictation()
                                    if (!asrPermission.allRequiredPermissionsGranted) asrPermission.requestPermissions()
                                    else voiceNoteOpen = true
                                },
                                canRecordNote = !loading && !voiceState.isActive && !asrState.isRecording && !state.isEditing(),
                            )
                            null -> Unit
                        }
                        }
                    }
                }
            }

        }
    }

    if (orbis && (quickVoiceRecording || quickVoiceDirectSending)) {
        OrbisQuickVoiceOverlay(
            zone = quickVoiceZone,
            elapsedSeconds = quickVoiceElapsed,
            waveLevels = quickVoiceWaveLevels,
            directSending = quickVoiceDirectSending,
            directSendHint = when {
                nativeAudioCapable -> "当前模型支持原声直传，松手即发"
                audioAnalysisCapable -> "将附带原声分析并直接发出"
                else -> "识别完成后直接发出"
            },
        )
    }

    if (voiceNoteOpen) OrbisVoiceNoteRecorder(
        asr = asr,
        onDismiss = { voiceNoteOpen = false },
        onDraft = { state.messageContent = state.messageContent + it },
        allowEmptyTranscript = allowEmptyVoiceNoteTranscript,
        onSendNow = onOrbisSendVoiceNote,
    )
    quickVoiceCaptured?.let { captured ->
        OrbisVoiceNoteRecorder(
            asr = asr,
            onDismiss = { quickVoiceCaptured = null },
            onDraft = { state.messageContent = state.messageContent + it },
            initialCapture = captured,
            liveTranscript = quickVoiceLiveTranscript,
            allowEmptyTranscript = allowEmptyVoiceNoteTranscript,
            onSendNow = onOrbisSendVoiceNote,
        )
    }
    if (orbis && fullScreenEditorOpen) {
        FullScreenEditor(state = state) {
            fullScreenEditorOpen = false
        }
    }
    ModelListSheet(
        state = modelListState,
        onSelect = onUpdateChatModel,
    )
}

@Composable
internal fun SendButton(
    loading: Boolean,
    empty: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    smallWindowMetrics: me.rerere.rikkahub.ui.pages.orbis.OrbisSmallWindowMetrics =
        me.rerere.rikkahub.ui.pages.orbis.OrbisSmallWindowMetrics.Normal,
) {
    val showStop = loading && empty
    val containerColor = when {
        showStop -> MaterialTheme.colorScheme.errorContainer
        empty -> if (BuildConfig.ORBIS_ENABLED) OrbisTheme.colors.accent else MaterialTheme.colorScheme.surfaceContainerHigh
        else -> if (BuildConfig.ORBIS_ENABLED) OrbisTheme.colors.accent else MaterialTheme.colorScheme.primary
    }
    val contentColor = when {
        showStop -> MaterialTheme.colorScheme.onErrorContainer
        empty -> if (BuildConfig.ORBIS_ENABLED) OrbisTheme.colors.onAccent.copy(alpha = .6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        else -> if (BuildConfig.ORBIS_ENABLED) OrbisTheme.colors.onAccent else MaterialTheme.colorScheme.onPrimary
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(if (BuildConfig.ORBIS_ENABLED) smallWindowMetrics.sendButtonOuterSizeDp.dp else 30.dp)
            .testTag("chat_send_button")
            .clip(if (BuildConfig.ORBIS_ENABLED) RoundedCornerShape(smallWindowMetrics.sendButtonOuterRadiusDp.dp) else CircleShape)
            .combinedClickable(
                enabled = showStop || !empty,
                onClick = onClick,
                onLongClick = onLongClick,
            )
    ) {
        me.rerere.rikkahub.ui.components.message.ThemeChromeSurface(
            role = "send", radius = smallWindowMetrics.sendButtonInnerRadiusDp.toInt(), contentColor = contentColor,
            enabled = BuildConfig.ORBIS_ENABLED && !showStop,
            // Keep the outer hit target while matching the compact send surface.
            modifier = if (BuildConfig.ORBIS_ENABLED) Modifier.size(smallWindowMetrics.sendButtonInnerSizeDp.dp) else Modifier.fillMaxSize(),
            shape = if (BuildConfig.ORBIS_ENABLED) RoundedCornerShape(smallWindowMetrics.sendButtonInnerRadiusDp.dp) else CircleShape,
            color = containerColor,
            content = {},
        )
        Icon(
            imageVector = if (showStop) HugeIcons.Cancel01 else HugeIcons.ArrowUp02,
            contentDescription = stringResource(if (showStop) R.string.stop else R.string.send),
            tint = contentColor,
            modifier = Modifier.size(if (BuildConfig.ORBIS_ENABLED) smallWindowMetrics.sendIconSizeDp.dp else 18.dp)
        )
    }
}

@Composable
private fun ActionIconButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(30.dp),
        shape = CircleShape,
        tonalElevation = 0.dp,
        color = Color.Transparent,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@Composable
private fun TextInputRow(
    state: ChatInputState,
    assistant: Assistant,
    modifier: Modifier = Modifier,
    completionProviders: List<ChatCompletionProvider>,
    onSendMessage: () -> Unit,
    placeholderOverride: String? = null,
    focusRequester: FocusRequester? = null,
    onFocusStateChanged: ((Boolean) -> Unit)? = null,
    onLineCountChanged: ((Int) -> Unit)? = null,
    showInlineFullscreenIcon: Boolean = true,
    smallWindowMetrics: me.rerere.rikkahub.ui.pages.orbis.OrbisSmallWindowMetrics =
        me.rerere.rikkahub.ui.pages.orbis.OrbisSmallWindowMetrics.Normal,
) {
    val settings = LocalSettings.current
    val filesManager: FilesManager = koinInject()
    val quickMessages = remember(settings.quickMessages, assistant.quickMessageIds) {
        settings.getQuickMessagesOfAssistant(assistant)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (state.isEditing()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = stringResource(R.string.editing))
                    Spacer(Modifier.weight(1f))
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.cancel_edit),
                        modifier = Modifier.clickable { state.clearInput() }
                    )
                }
            }
        }

        var isFocused by remember { mutableStateOf(false) }
        var isFullScreen by remember { mutableStateOf(false) }
        var completionList by remember { mutableStateOf<ChatCompletionList?>(null) }
        val receiveContentListener = remember(
            settings.displaySetting.pasteLongTextAsFile, settings.displaySetting.pasteLongTextThreshold
        ) {
            ReceiveContentListener { transferableContent ->
                when {
                    transferableContent.hasMediaType(MediaType.Image) -> {
                        transferableContent.consume { item ->
                            val uri = item.uri
                            if (uri != null) {
                                state.addImages(
                                    filesManager.createChatFilesByContents(
                                        listOf(uri)
                                    )
                                )
                            }
                            uri != null
                        }
                    }

                    settings.displaySetting.pasteLongTextAsFile && transferableContent.hasMediaType(MediaType.Text) -> {
                        transferableContent.consume { item ->
                            val text = item.text?.toString()
                            if (text != null && text.length > settings.displaySetting.pasteLongTextThreshold) {
                                val document = filesManager.createChatTextFile(text)
                                state.addFiles(listOf(document))
                                true
                            } else {
                                false
                            }
                        }
                    }

                    else -> transferableContent
                }
            }
        }

        LaunchedEffect(completionProviders, isFocused) {
            if (!isFocused || completionProviders.isEmpty()) {
                completionList = null
                return@LaunchedEffect
            }

            snapshotFlow {
                ChatCompletionContext(
                    text = state.textContent.text.toString(),
                    selection = state.textContent.selection,
                )
            }.collectLatest { context ->
                val lists = completionProviders.mapNotNull { provider ->
                    try {
                        provider.complete(context)
                            ?.takeIf { it.items.isNotEmpty() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val primary = lists.firstOrNull()
                completionList = primary?.let { list ->
                    val mergedItems = lists
                        .filter { it.replacementRange == list.replacementRange }
                        .flatMap { it.items }
                        .distinctBy { it.label to it.insertText }
                        .sortedWith(
                            compareByDescending<ChatCompletionItem> { it.sortScore }
                                .thenBy { it.label.length }
                                .thenBy { it.label.lowercase() }
                        )
                        .take(8)
                    list.copy(items = mergedItems)
                }
            }
        }

        completionList?.takeIf { it.items.isNotEmpty() }?.let { list ->
            CompletionPopup(
                completionList = list,
                onItemClick = { item ->
                    state.applyCompletion(list.replacementRange, item)
                    completionList = null
                },
            )
        }

        TextField(
            state = state.textContent,
            inputTransformation = if (BuildConfig.ORBIS_ENABLED) OrbisStickerDraftInputTransformation else null,
            outputTransformation = if (BuildConfig.ORBIS_ENABLED) OrbisStickerDraftOutputTransformation else null,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .testTag("chat_input")
                .contentReceiver(receiveContentListener)
                .onFocusChanged {
                    isFocused = it.isFocused
                    onFocusStateChanged?.invoke(it.isFocused)
                },
            shape = MaterialTheme.shapes.largeIncreased,
            textStyle = if (BuildConfig.ORBIS_ENABLED) {
                MaterialTheme.typography.bodyMedium.copy(
                    fontSize = smallWindowMetrics.inputFontSizeSp.sp,
                    lineHeight = smallWindowMetrics.inputLineHeightSp.sp,
                )
            } else MaterialTheme.typography.bodyLarge,
            contentPadding = if (BuildConfig.ORBIS_ENABLED) {
                PaddingValues(
                    horizontal = smallWindowMetrics.inputHorizontalPaddingDp.dp,
                    vertical = smallWindowMetrics.inputVerticalPaddingDp.dp,
                )
            } else TextFieldDefaults.contentPaddingWithoutLabel(),
            placeholder = {
                Text(
                    text = placeholderOverride ?: if (BuildConfig.ORBIS_ENABLED) "输入消息，与我聊聊…" else stringResource(R.string.chat_input_placeholder),
                    style = if (BuildConfig.ORBIS_ENABLED) {
                        MaterialTheme.typography.bodyMedium.copy(
                            fontSize = smallWindowMetrics.inputFontSizeSp.sp,
                            lineHeight = smallWindowMetrics.inputLineHeightSp.sp,
                        )
                    } else MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            lineLimits = TextFieldLineLimits.MultiLine(
                maxHeightInLines = if (BuildConfig.ORBIS_ENABLED) smallWindowMetrics.inputMaxLines else 5,
            ),
            onTextLayout = if (onLineCountChanged != null) {
                { getResult ->
                    onLineCountChanged(getResult()?.lineCount ?: 1)
                }
            } else null,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = if (settings.displaySetting.sendOnEnter) ImeAction.Send else ImeAction.Default
            ),
            onKeyboardAction = {
                if (settings.displaySetting.sendOnEnter && !state.isEmpty()) {
                    onSendMessage()
                }
            },
            colors = chatInputFieldColors(),
            trailingIcon = if (showInlineFullscreenIcon) {
                {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (isFocused) {
                            IconButton(
                                onClick = {
                                    isFullScreen = !isFullScreen
                                }) {
                                Icon(HugeIcons.Fullscreen, null)
                            }
                        }
                    }
                }
            } else null,
            leadingIcon = if (!BuildConfig.ORBIS_ENABLED && quickMessages.isNotEmpty()) {
                {
                    QuickMessageButton(quickMessages = quickMessages, state = state)
                }
            } else null,
        )
        if (isFullScreen) {
            FullScreenEditor(state = state) {
                isFullScreen = false
            }
        }
    }
}

@Composable
private fun CompletionPopup(
    completionList: ChatCompletionList,
    onItemClick: (ChatCompletionItem) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp),
        shape = RoundedCornerShape(18.dp),
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        ) {
            items(
                items = completionList.items,
                key = { item -> "${item.label}:${item.insertText}" },
            ) { item ->
                Surface(
                    onClick = { onItemClick(item) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item.icon?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            item.detail?.let { detail ->
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ChatInputState.applyCompletion(
    replacementRange: TextRange,
    item: ChatCompletionItem,
) {
    val textLength = textContent.text.length
    val start = replacementRange.min.coerceIn(0, textLength)
    val end = replacementRange.max.coerceIn(start, textLength)
    textContent.edit {
        replace(start, end, item.insertText)
        selection = TextRange(start + item.insertText.length)
    }
}

@Composable
private fun QuickMessageButton(
    quickMessages: List<QuickMessage>,
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(
        onClick = {
            expanded = !expanded
        }) {
        Icon(HugeIcons.Zap, null)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 200.dp, max = 360.dp)
        ) {
            quickMessages.forEach { quickMessage ->
                Surface(
                    onClick = {
                        state.appendText(quickMessage.content)
                        expanded = false
                    },
                    color = Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Text(
                            text = quickMessage.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = quickMessage.content,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenEditor(
    state: ChatInputState, onDone: () -> Unit
) {
    BasicAlertDialog(
        onDismissRequest = {
            onDone()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding(),
            verticalArrangement = Arrangement.Bottom
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row {
                        TextButton(
                            onClick = {
                                onDone()
                            }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    TextField(
                        state = state.textContent,
                        inputTransformation = if (BuildConfig.ORBIS_ENABLED) OrbisStickerDraftInputTransformation else null,
                        outputTransformation = if (BuildConfig.ORBIS_ENABLED) OrbisStickerDraftOutputTransformation else null,
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .fillMaxSize(),
                        shape = RoundedCornerShape(32.dp),
                        placeholder = {
                            Text(stringResource(R.string.chat_input_placeholder))
                        },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                        ),
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                    )
                }
            }
        }
    }
}
