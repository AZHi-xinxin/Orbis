package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.OrbisMessageQuote
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.OrbisMessageBatchOperation
import me.rerere.rikkahub.data.model.OrbisMessageBatchPreview
import me.rerere.rikkahub.data.model.OrbisMessageBatchResult
import me.rerere.rikkahub.data.model.selectAllMessagePreviewRows
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.ListSelectableItem
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

/** Sharing must expose each selected source node; display folding never changes export ownership. */
internal fun orbisChatListTimeline(nodes: List<MessageNode>, enabled: Boolean, selecting: Boolean) =
    orbisCallTimeline(nodes, enabled && !selecting)

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState,
    bottomFollowState: ChatBottomFollowState? = null,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onRecall: ((UIMessage) -> Unit)? = null,
    onUpdateMessage: (MessageNode) -> Unit = {},
    onVoiceNotePlayed: ((me.rerere.rikkahub.data.model.OrbisVoiceNotePlayedEdit) -> Unit)? = null,
    onDeleteToolRecord: ((Uuid, String) -> Unit)? = null,
    onRestoreToolRecord: ((Uuid, String) -> Unit)? = null,
    onEventPresentation: suspend (me.rerere.rikkahub.data.model.OrbisEventPresentationEdit) -> Unit = {
        error("event_presentation_unavailable")
    },
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, remember: Boolean) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onToggleReasoningScrubExclusion: ((UIMessage) -> Unit)? = null,
    onOptimizeMessageReasoning: ((UIMessage) -> Unit)? = null,
    selectionState: ChatMessageSelectionState? = null,
    onSelectionStateChange: ((ChatMessageSelectionState) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onQuote: ((MessageNode) -> Unit)? = null,
    onQuoteJump: ((OrbisMessageQuote) -> Unit)? = null,
    historyMutationDisabledReason: String? = null,
    notifications: List<me.rerere.rikkahub.data.orbis.OrbisInboxEvent> = emptyList(),
    onDismissNotification: (me.rerere.rikkahub.data.orbis.OrbisInboxEvent) -> Unit = {},
    onPreviewMessageBatch: (suspend (Set<Uuid>, OrbisMessageBatchOperation) -> OrbisMessageBatchPreview)? = null,
    onApplyMessageBatch: (suspend (OrbisMessageBatchPreview) -> OrbisMessageBatchResult)? = null,
    readReceiptVisible: Boolean = true,
) {
    val effectiveBottomFollow = bottomFollowState ?: remember(state, conversation.id) { ChatBottomFollowState() }
    ChatListModeContent(previewMode) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                conversation = conversation,
                settings = settings,
                hazeState = hazeState,
                onJumpToMessage = onJumpToMessage,
                historyMutationDisabledReason = historyMutationDisabledReason,
                onPreviewMessageBatch = onPreviewMessageBatch,
                onApplyMessageBatch = onApplyMessageBatch,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                notifications = notifications,
                onDismissNotification = onDismissNotification,
                state = state,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                bottomFollowState = effectiveBottomFollow,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onRecall = onRecall,
                onUpdateMessage = onUpdateMessage,
                onVoiceNotePlayed = onVoiceNotePlayed,
                onDeleteToolRecord = onDeleteToolRecord,
                onRestoreToolRecord = onRestoreToolRecord,
                onEventPresentation = onEventPresentation,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                animatedVisibilityScope = this@ChatListModeContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onToggleFavorite = onToggleFavorite,
                onToggleReasoningScrubExclusion = onToggleReasoningScrubExclusion,
                onOptimizeMessageReasoning = onOptimizeMessageReasoning,
                selectionState = selectionState,
                onSelectionStateChange = onSelectionStateChange,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                onQuote = onQuote,
                onQuoteJump = onQuoteJump,
                readReceiptVisible = readReceiptVisible && !previewMode,
            )
        }
    }
}

/** Preserve normal-list UI state when AnimatedContent disposes it for preview. */
@Composable
internal fun ChatListModeContent(
    previewMode: Boolean,
    content: @Composable AnimatedVisibilityScope.(Boolean) -> Unit,
) {
    val normalState = rememberSaveableStateHolder()
    AnimatedContent(
        targetState = previewMode,
        label = "ChatListMode",
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        },
    ) { target ->
        if (target) {
            content(true)
        } else {
            normalState.SaveableStateProvider("normal") {
                content(this@AnimatedContent, false)
            }
        }
    }
}

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    notifications: List<me.rerere.rikkahub.data.orbis.OrbisInboxEvent>,
    onDismissNotification: (me.rerere.rikkahub.data.orbis.OrbisInboxEvent) -> Unit,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    bottomFollowState: ChatBottomFollowState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onRecall: ((UIMessage) -> Unit)?,
    onUpdateMessage: (MessageNode) -> Unit,
    onVoiceNotePlayed: ((me.rerere.rikkahub.data.model.OrbisVoiceNotePlayedEdit) -> Unit)?,
    onDeleteToolRecord: ((Uuid, String) -> Unit)?,
    onRestoreToolRecord: ((Uuid, String) -> Unit)?,
    onEventPresentation: suspend (me.rerere.rikkahub.data.model.OrbisEventPresentationEdit) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, remember: Boolean) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onToggleReasoningScrubExclusion: ((UIMessage) -> Unit)? = null,
    onOptimizeMessageReasoning: ((UIMessage) -> Unit)? = null,
    selectionState: ChatMessageSelectionState? = null,
    onSelectionStateChange: ((ChatMessageSelectionState) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onQuote: ((MessageNode) -> Unit)? = null,
    onQuoteJump: ((OrbisMessageQuote) -> Unit)? = null,
    readReceiptVisible: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var isRecentScroll by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val activity = LocalContext.current as? me.rerere.rikkahub.RouteActivity

    DisposableEffect(activity, bottomFollowState) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (settings.displaySetting.enableVolumeKeyScroll) {
                val reservedVerticalPx = with(density) {
                    (32.dp + innerPadding.calculateBottomPadding() +
                        if (BuildConfig.ORBIS_ENABLED) innerPadding.calculateTopPadding() else 0.dp).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - reservedVerticalPx) *
                    settings.displaySetting.volumeKeyScrollRatio
                bottomFollowState.stopForNavigation()
                scope.launch {
                    state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount)
                    if (!state.canScrollForward) bottomFollowState.followBottom()
                }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    // 聊天多选（优先使用宿主 ChatPage 托管状态，兼容独立调用时的内部状态）
    var internalSelection by remember(conversation.id) { mutableStateOf(ChatMessageSelectionState()) }
    val currentSelection = selectionState ?: internalSelection
    val updateSelection: (ChatMessageSelectionState) -> Unit = { next ->
        if (onSelectionStateChange != null) onSelectionStateChange(next)
        else internalSelection = next
    }
    val selecting = currentSelection.active
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state)

    // 对话大小警告对话框
    val sizeInfo = rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    // Orbis sends the user-configured advisory to the AI, not a fixed 300K human popup.
    if (!BuildConfig.ORBIS_ENABLED && sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    val assistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val pruningContext = LocalContext.current
    val pruningRepository = remember(conversation.id, conversation.assistantId) {
        me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
            pruningContext, conversation.assistantId, conversation.id)
    }
    var pruningState by remember(pruningRepository) {
        mutableStateOf<me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState?>(null)
    }
    LaunchedEffect(pruningRepository) {
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pruningRepository.snapshot() }
            pruningRepository.states.collect { pruningState = it }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { pruningState = null }
    }
    val segmentArchiveRepository = remember(conversation.id, conversation.assistantId) {
        me.rerere.rikkahub.data.ai.segmentarchive.AndroidSegmentArchive.open(
            pruningContext, conversation.assistantId, conversation.id)
    }
    var segmentArchiveState by remember(segmentArchiveRepository) {
        mutableStateOf<me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveState?>(null)
    }
    LaunchedEffect(segmentArchiveRepository) {
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { segmentArchiveRepository.snapshot() }
            segmentArchiveRepository.states.collect { segmentArchiveState = it }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { segmentArchiveState = null }
    }
    val activeSegmentEndByMessageId = remember(
        segmentArchiveState,
        if (loading) conversation.messageNodes.size else conversation.messageNodes,
    ) {
        val state = segmentArchiveState ?: return@remember emptyMap()
        if (state.archives.none { !it.restored }) return@remember emptyMap()
        val liveMessages = conversation.currentMessages
        buildMap {
            for (archive in state.archives) {
                if (!archive.restored &&
                    me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveMatchRange(liveMessages, archive) != null
                ) {
                    archive.sourceMessageIds.lastOrNull()?.let { endId -> put(endId, archive) }
                }
            }
        }
    }
    val lastMessageIndex = conversation.messageNodes.lastIndex
    val gameArchives=remember(pruningContext) {me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(pruningContext)}
    var gameIndexes by remember(conversation.id,conversation.assistantId) {mutableStateOf(emptyList<me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex>())}
    LaunchedEffect(gameArchives,conversation.id,conversation.assistantId) {
        gameArchives.revision.collect {
            gameIndexes=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                gameArchives.indexes(conversation.assistantId.toString()).filter {it.conversation==conversation.id.toString()}
            }
        }
    }
    val timeline = remember(conversation.messageNodes, selecting, gameIndexes, segmentArchiveState) {
        val withGames = orbisGameArchiveTimeline(
            conversation.messageNodes,
            orbisChatListTimeline(conversation.messageNodes, BuildConfig.ORBIS_ENABLED, selecting),
            gameIndexes,
            BuildConfig.ORBIS_ENABLED && !selecting,
        )
        orbisSegmentArchiveTimeline(
            nodes = conversation.messageNodes,
            entries = withGames,
            state = segmentArchiveState,
            enabled = BuildConfig.ORBIS_ENABLED && !selecting,
        )
    }
    ObserveHumanReadReceipts(
        enabled = BuildConfig.ORBIS_ENABLED && conversation.orbisPrompt.humanReadReceipts &&
            readReceiptVisible && !selecting && !settings.init,
        assistant = conversation.assistantId, conversation = conversation.id, listState = state,
        messagesByRow = remember(timeline) {
            timeline.filter { it.callId == null && it.gameArchive == null && it.segmentArchive == null }
                .associate { it.key to it.nodes.single().currentMessage }
        },
        unfinishedMessage = if (loading) conversation.messageNodes.lastOrNull()?.currentMessage?.id else null,
    )
    val orderedNodeIds = remember(conversation.messageNodes) {
        conversation.messageNodes.map { it.id }
    }
    val nodeIdByTimelineKey = remember(timeline) {
        timeline
            .filter { it.callId == null && it.gameArchive == null && it.segmentArchive == null }
            .associate { it.key to it.nodes.first().id }
    }
    val selectHereCandidate by remember(state, orderedNodeIds, nodeIdByTimelineKey, currentSelection) {
        derivedStateOf {
            if (!currentSelection.active || currentSelection.anchorNodeId == null) return@derivedStateOf null
            val visibleNodeIds = state.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                nodeIdByTimelineKey[info.key]
            }
            computeSelectHereCandidate(
                orderedNodeIds = orderedNodeIds,
                visibleNodeIds = visibleNodeIds,
                state = currentSelection,
            )
        }
    }
    // The same renderer is used for ordinary messages and a missing/unreadable call archive.
    // Never replace source nodes with an archive-only UI that cannot show imported chat history.
    val renderSourceMessage: @Composable (MessageNode, Int, Boolean) -> Unit = { node, index, emotionVisible ->
        Column {
            OrbisSelectableMessageRow(
                selected = node.id in currentSelection.selectedNodeIds,
                selecting = selecting,
                onToggle = { updateSelection(currentSelection.toggle(node.id)) },
            ) {
                ChatMessage(
                    node = node,
                    contextPruningState = pruningState,
                    onRestoreContextPruning = { batchId -> scope.launch {
                        try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pruningRepository.restore(batchId) }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { android.widget.Toast.makeText(pruningContext,
                            "恢复未完成，原记录没有删除。请稍后重试。", android.widget.Toast.LENGTH_LONG).show() }
                    } },
                    segmentArchive = activeSegmentEndByMessageId[node.currentMessage.id.toString()],
                    onRestoreSegmentArchive = { archiveId -> scope.launch {
                        try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { segmentArchiveRepository.restore(archiveId) }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { android.widget.Toast.makeText(pruningContext,
                            "恢复局部归档失败，聊天原文没有丢失，请稍后重试。", android.widget.Toast.LENGTH_LONG).show() }
                    } },
                    model = node.currentMessage.modelId?.let(modelById::get),
                    assistant = assistant,
                    loading = loading && index == lastMessageIndex,
                    onRegenerate = { onRegenerate(node.currentMessage) },
                    onEdit = { onEdit(node.currentMessage) },
                    onFork = { onForkMessage(node.currentMessage) },
                    onDelete = { onDelete(node.currentMessage) },
                    onRecall = onRecall?.let { action -> { action(node.currentMessage) } },
                    onShare = {
                        updateSelection(
                            currentSelection.enterWithMultiple(
                                nodeIds = conversation.messageNodes.take(index + 1).map { it.id },
                                anchor = node.id,
                            )
                        )
                    },
                    onUpdate = onUpdateMessage,
                    onVoiceNotePlayed = onVoiceNotePlayed,
                    onEventPresentation = onEventPresentation,
                    onDeleteToolRecord = onDeleteToolRecord?.let { action ->
                        { toolCallId -> action(node.currentMessage.id, toolCallId) }
                    },
                    onRestoreToolRecord = onRestoreToolRecord?.let { action ->
                        { toolCallId -> action(node.currentMessage.id, toolCallId) }
                    },
                    isFavorite = node.isFavorite,
                    onToggleFavorite = { onToggleFavorite?.invoke(node) },
                    onOptimizeReasoning = onOptimizeMessageReasoning?.let { action ->
                        { action(node.currentMessage) }
                    },
                    onEnterMultiSelect = {
                        updateSelection(currentSelection.enter(node.id))
                    },
                    onToggleReasoningScrubExclusion = onToggleReasoningScrubExclusion?.let { action ->
                        { action(node.currentMessage) }
                    },
                    onQuote = onQuote,
                    onQuoteJump = onQuoteJump,
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    lastMessage = index == lastMessageIndex,
                    emotionVisible = emotionVisible,
                )
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        if (LocalOrbisDeepSeekStyle.current && conversation.messageNodes.isEmpty() && !loading) {
            Text(
                text = me.rerere.rikkahub.data.model.deepSeekWelcomeText(settings.displaySetting.userNickname),
                style = MaterialTheme.typography.headlineSmall,
                color = me.rerere.rikkahub.ui.pages.orbis.OrbisTheme.colors.ink,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }
        ChatListAutoFollow(state, bottomFollowState,
            enabled = settings.displaySetting.enableAutoScroll && !selecting && !LocalScrollCaptureInProgress.current)

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
        ChatFontProvider(displaySetting = settings.displaySetting) {
            LazyColumn(
                state = state,
                contentPadding = PaddingValues(
                    horizontal = if (BuildConfig.ORBIS_ENABLED) smallWindow.chatListHorizontalPaddingDp.dp else 12.dp,
                    vertical = if (BuildConfig.ORBIS_ENABLED && smallWindow.isCompact) 4.dp else 8.dp,
                ) +
                    PaddingValues(
                        top = if (BuildConfig.ORBIS_ENABLED) innerPadding.calculateTopPadding() else 0.dp,
                        bottom = (if (BuildConfig.ORBIS_ENABLED) (if (smallWindow.isCompact) 6.dp else 12.dp) else 32.dp) + innerPadding.calculateBottomPadding(),
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (BuildConfig.ORBIS_ENABLED) smallWindow.chatListVerticalSpacingDp.dp else 12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .hazeSource(state = hazeState)
                    .then(if (BuildConfig.ORBIS_ENABLED) Modifier else Modifier.padding(top = innerPadding.calculateTopPadding())),
            ) {
            itemsIndexed(
                items = timeline,
                key = { _, item -> item.key },
            ) { _, entry ->
                if (entry.callId != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    me.rerere.rikkahub.ui.pages.orbis.OrbisCallTimelineCard(entry.callId,
                        conversation.id.toString(), sourceNodes = entry.nodes, sourceDetails = {
                            me.rerere.rikkahub.ui.pages.orbis.OrbisCallSourceMessages(entry.nodes)
                        }, sourceFallback = {
                            Text("聊天中仍保留 ${entry.nodes.size} 条原始消息，可打开下方只读记录查看。")
                        })
                    val callFiles = remember(entry.nodes) { orbisCallFiles(entry.nodes) }
                    me.rerere.rikkahub.ui.pages.orbis.OrbisCallFileAttachments(callFiles)
                    }
                } else if(entry.gameArchive!=null) {
                    OrbisGameArchiveCard(entry.gameArchive) {
                        me.rerere.rikkahub.ui.pages.orbis.OrbisCallSourceMessages(conversation.messageNodes.filter {
                            it.currentMessage.id.toString() in entry.gameArchive.sourceDigests
                        })
                    }
                } else if (entry.segmentArchive != null) {
                    me.rerere.rikkahub.ui.components.message.OrbisSegmentArchiveTimelineCard(
                        archive = entry.segmentArchive,
                        sourceNodes = entry.nodes,
                        sourceDetails = {
                            me.rerere.rikkahub.ui.pages.orbis.OrbisCallSourceMessages(entry.nodes)
                        },
                        onRestore = { archiveId ->
                            scope.launch {
                                try {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        segmentArchiveRepository.restore(archiveId)
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    android.widget.Toast.makeText(
                                        pruningContext,
                                        "恢复局部归档失败，聊天原文没有丢失，请稍后重试。",
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        },
                        onToggleColdArchive = { archiveId, cold ->
                            scope.launch {
                                try {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        segmentArchiveRepository.setColdArchived(archiveId, cold)
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    android.widget.Toast.makeText(
                                        pruningContext,
                                        "更新冷归档状态失败，原记录未受影响，请稍后重试。",
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        },
                    )
                } else {
                    val coveredTop = with(density) { (if (BuildConfig.ORBIS_ENABLED) innerPadding.calculateTopPadding() else 0.dp).roundToPx() }
                    val coveredBottom = with(density) { innerPadding.calculateBottomPadding().roundToPx() }
                    val emotionVisible by remember(state, entry.key, coveredTop, coveredBottom) { derivedStateOf {
                        val info = state.layoutInfo
                        info.visibleItemsInfo.any { it.key == entry.key &&
                            it.offset + it.size > info.viewportStartOffset + coveredTop &&
                            it.offset < info.viewportEndOffset - coveredBottom }
                    } }
                    renderSourceMessage(entry.nodes.first(), entry.firstSourceIndex, emotionVisible)
                }
            }

            itemsIndexed(
                notifications.filterNot { me.rerere.rikkahub.data.orbis.isHumanPatEventSource(it.source) },
                key = { _, event -> "sentinel-notice-${event.id}" },
            ) { _, event ->
                OrbisPendingNotificationCard(event, onDismiss = { onDismissNotification(event) })
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                    )
                }
            }

            if (loading) {
                item(LoadingIndicatorKey) {
                    if (BuildConfig.ORBIS_ENABLED) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OrbisHeartbeatLoading(
                                visible = LocalOrbisChatAnimationVisible.current &&
                                    state.layoutInfo.visibleItemsInfo.any { it.key == LoadingIndicatorKey } &&
                                    !LocalScrollCaptureInProgress.current,
                                reduceMotion = settings.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current).reduceMotion,
                                textColor = settings.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current)
                                    .chatTextColor?.let { Color(it) },
                            )
                            AnimatedVisibility(visible = processingStatus != null) {
                                Text(
                                    text = processingStatus ?: "",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            RabbitLoadingIndicator(modifier = Modifier.size(28.dp))
                            AnimatedVisibility(visible = processingStatus != null) {
                                Text(
                                    text = processingStatus ?: "",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                assistantId = conversation.assistantId.toString(),
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 微信式悬浮「↓ 选择到这里 / ↑ 选择到这里」区间连选胶囊
            OrbisSelectHerePill(
                candidate = selectHereCandidate?.takeIf { it.direction == SelectHereDirection.DOWN },
                onClick = { cand -> updateSelection(currentSelection.selectRangeTo(orderedNodeIds, cand.targetNodeId)) },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 10.dp, start = 14.dp)
                    .zIndex(6f),
            )
            OrbisSelectHerePill(
                candidate = selectHereCandidate?.takeIf { it.direction == SelectHereDirection.UP },
                onClick = { cand -> updateSelection(currentSelection.selectRangeTo(orderedNodeIds, cand.targetNodeId)) },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(bottom = 14.dp, start = 14.dp)
                    .zIndex(6f),
            )

            // 独立调用时的兜底工具栏（ChatPage 托管多选时由顶部/底部批量栏接管）
            AnimatedVisibility(
                visible = selectionState == null && selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                ) {
                    Tooltip(
                        tooltip = {
                            Text("Clear selection")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                updateSelection(currentSelection.exit())
                            }
                        ) {
                            Icon(HugeIcons.Cancel01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Select all")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                if (currentSelection.selectedNodeIds.isNotEmpty()) {
                                    updateSelection(currentSelection.clearSelection())
                                } else {
                                    updateSelection(currentSelection.selectAll(orderedNodeIds))
                                }
                            }
                        ) {
                            Icon(HugeIcons.CursorPointer01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Confirm")
                        }
                    ) {
                        FilledIconButton(
                            onClick = {
                                val selectedIds = currentSelection.selectedNodeIds
                                if (selectedIds.isNotEmpty()) {
                                    updateSelection(currentSelection.copy(active = false))
                                    showExportSheet = true
                                } else {
                                    updateSelection(currentSelection.exit())
                                }
                            }
                        ) {
                            Icon(HugeIcons.Tick01, null)
                        }
                    }
                }
            }

            // 独立调用时的导出对话框
            if (selectionState == null) {
                ChatExportSheet(
                    visible = showExportSheet,
                    onDismissRequest = {
                        showExportSheet = false
                        updateSelection(currentSelection.exit())
                    },
                    conversation = conversation,
                    selectedMessages = conversation.messageNodes.filter { it.id in currentSelection.selectedNodeIds }
                        .map { it.currentMessage }
                )
            }

            val captureProgress = LocalScrollCaptureInProgress.current

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state,
                bottomFollowState = bottomFollowState,
            )

            // Suggestion
            ChatSuggestionsRow(
                conversationId = conversation.id.toString(),
                latestMessageId = conversation.messageNodes.lastOrNull()?.let { node ->
                    node.messages.getOrNull(node.selectIndex)?.id?.toString()
                },
                suggestions = conversation.chatSuggestions,
                onClickSuggestion = onClickSuggestion,
                visible = settings.enableSuggestion && !captureProgress,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

/**
 * 提取包含搜索词的文本片段，确保匹配词在开头可见
 */
private fun extractMatchingSnippet(
    text: String,
    query: String
): String {
    if (query.isBlank()) {
        return text
    }

    val matchIndex = text.indexOf(query, ignoreCase = true)
    if (matchIndex == -1) {
        return text
    }

    // 直接从匹配词开始显示，确保匹配词在最前面
    val snippet = text.substring(matchIndex)

    // 只在前面有内容时添加省略号
    return if (matchIndex > 0) {
        "...$snippet"
    } else {
        snippet
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    color = Color.Black
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@Composable
internal fun ChatListPreview(
    innerPadding: PaddingValues,
    conversation: Conversation,
    settings: Settings,
    hazeState: HazeState,
    onJumpToMessage: (Int) -> Unit,
    historyMutationDisabledReason: String? = null,
    onPreviewMessageBatch: (suspend (Set<Uuid>, OrbisMessageBatchOperation) -> OrbisMessageBatchPreview)? = null,
    onApplyMessageBatch: (suspend (OrbisMessageBatchPreview) -> OrbisMessageBatchResult)? = null,
) {
    var searchQuery by remember(conversation.id, conversation.assistantId) { mutableStateOf("") }
    var selectingBatch by remember(conversation.id, conversation.assistantId) { mutableStateOf(false) }
    var selectedIds by remember(conversation.id, conversation.assistantId) { mutableStateOf(emptySet<Uuid>()) }
    var batchPreview by remember(conversation.id, conversation.assistantId) { mutableStateOf<OrbisMessageBatchPreview?>(null) }
    var previewSource by remember(conversation.id, conversation.assistantId) { mutableStateOf<Conversation?>(null) }
    var batchBusy by remember(conversation.id, conversation.assistantId) { mutableStateOf(false) }
    var feedback by remember(conversation.id, conversation.assistantId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val latestConversation by rememberUpdatedState(conversation)
    val latestDisabledReason by rememberUpdatedState(historyMutationDisabledReason)
    val latestPreviewAction by rememberUpdatedState(onPreviewMessageBatch)
    val latestApplyAction by rememberUpdatedState(onApplyMessageBatch)
    val batchAvailable = onPreviewMessageBatch != null && onApplyMessageBatch != null
    val mutationEnabled = batchAvailable && historyMutationDisabledReason == null && !batchBusy

    fun changeSearch(value: String) {
        searchQuery = value
        // A hidden selection must never be accidentally included in a later confirmation.
        selectedIds = emptySet()
        batchPreview = null
        previewSource = null
    }

    fun toggle(id: Uuid) {
        if (!mutationEnabled) return
        selectingBatch = true
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
        feedback = null
    }

    fun prepare(operation: OrbisMessageBatchOperation) {
        if (!mutationEnabled || selectedIds.isEmpty()) return
        val source = conversation
        val ids = selectedIds.toSet()
        batchBusy = true
        feedback = null
        scope.launch {
            try {
                val action = latestPreviewAction ?: return@launch
                val prepared = action(ids, operation)
                // Avoid hashing a very long conversation on every UI frame. The service also
                // verifies the complete durable fingerprint under its history-edit mutex.
                if (latestConversation !== source || latestDisabledReason != null ||
                    prepared.conversationId != source.id || prepared.assistantId != source.assistantId) {
                    feedback = "记录或运行状态已变化，请重新选择并预览。"
                } else {
                    previewSource = source
                    batchPreview = prepared
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                feedback = error.message ?: "无法预览，原记录未改变。"
            } finally {
                batchBusy = false
            }
        }
    }

    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找
    val filteredMessages = remember(conversation.messageNodes, searchQuery) {
        if (searchQuery.isBlank()) {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
        } else {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
                .filter { (_, node) -> node.currentMessage.privateRoomSafePresentation().toText().contains(searchQuery, ignoreCase = true) }
        }
    }

    Column(
        modifier = Modifier
            .padding(top = innerPadding.calculateTopPadding())
            .fillMaxSize()
            .hazeSource(state = hazeState),
    ) {
        // 搜索框
        OutlinedTextField(
            value = searchQuery,
            onValueChange = ::changeSearch,
            enabled = !batchBusy,
            modifier = Modifier
                .testTag("orbis-preview-search")
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.history_page_search)) },
            leadingIcon = {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { changeSearch("") }, enabled = !batchBusy) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "Clear",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            maxLines = 1,
        )

        if (batchAvailable) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                if (!selectingBatch) {
                    TextButton(
                        onClick = { selectingBatch = true; feedback = null },
                        enabled = mutationEnabled,
                        modifier = Modifier.testTag("orbis-preview-select"),
                    ) { Text("多选消息（也可长按）") }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("已选 ${selectedIds.size} 条", modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = { selectedIds = selectAllMessagePreviewRows(filteredMessages.map { it.second.id }) },
                            enabled = mutationEnabled,
                            modifier = Modifier.testTag("orbis-preview-select-all"),
                        ) { Text("全选当前筛选") }
                        TextButton(
                            onClick = { selectingBatch = false; selectedIds = emptySet(); batchPreview = null; previewSource = null },
                            enabled = !batchBusy,
                            modifier = Modifier.testTag("orbis-preview-cancel"),
                        ) { Text("取消") }
                    }
                    Row {
                        TextButton(
                            onClick = { prepare(OrbisMessageBatchOperation.ARCHIVE) },
                            enabled = mutationEnabled && selectedIds.isNotEmpty(),
                            modifier = Modifier.testTag("orbis-preview-archive"),
                        ) { Text("归档所选") }
                        TextButton(
                            onClick = { prepare(OrbisMessageBatchOperation.DELETE) },
                            enabled = mutationEnabled && selectedIds.isNotEmpty(),
                            modifier = Modifier.testTag("orbis-preview-delete"),
                        ) { Text("删除所选", color = MaterialTheme.colorScheme.error) }
                    }
                    Text("整条消息及其所有分支一起处理；关联的工具记录或通话会在确认时列入范围。", style = MaterialTheme.typography.bodySmall)
                }
                historyMutationDisabledReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                feedback?.let { Text(it, modifier = Modifier.testTag("orbis-preview-feedback"), style = MaterialTheme.typography.bodySmall) }
                if (batchBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }

        // 消息预览
        LazyColumn(
            contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + innerPadding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(
                items = filteredMessages,
                key = { index, item -> item.second.id },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage.privateRoomSafePresentation()
                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .testTag("orbis-preview-row-${node.id}")
                                .combinedClickable(
                                    enabled = !batchBusy,
                                    onClick = { if (selectingBatch) toggle(node.id) else onJumpToMessage(originalIndex) },
                                    onLongClick = if (mutationEnabled) ({ toggle(node.id) }) else null,
                                )
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selectingBatch) {
                                Checkbox(
                                    checked = node.id in selectedIds,
                                    onCheckedChange = { toggle(node.id) },
                                    enabled = mutationEnabled,
                                    modifier = Modifier.testTag("orbis-preview-check-${node.id}"),
                                )
                            }
                            val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
                            val highlightedText = remember(searchQuery, message) {
                                val fullText = message.toText().trim().ifBlank { "[...]" }
                                val messageText = extractMatchingSnippet(
                                    text = fullText,
                                    query = searchQuery
                                )
                                buildHighlightedText(
                                    text = messageText,
                                    query = searchQuery,
                                    highlightColor = highlightColor
                                )
                            }
                            Text(
                                text = highlightedText,
                                modifier = Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    batchPreview?.let { preview ->
        val isArchive = preview.operation == OrbisMessageBatchOperation.ARCHIVE
        val stale = previewSource !== conversation
        AlertDialog(
            onDismissRequest = { if (!batchBusy) { batchPreview = null; previewSource = null } },
            title = { Text(if (isArchive) "确认归档所选记录" else "确认删除所选记录") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("选中 ${preview.requestedNodeIds.size} 条；本次处理 ${preview.affectedCount} 条消息节点。")
                    if (preview.additionalCount > 0) Text("为保持工具调用与结果、完整通话的关联，额外纳入 ${preview.additionalCount} 条。")
                    if (preview.alternativeCount > 0) Text("包括 ${preview.alternativeCount} 个其他回答分支，不会改成显示另一个分支。")
                    if (preview.voiceCallCount > 0) Text("涉及 ${preview.voiceCallCount} 次通话的完整消息组。")
                    if (isArchive) {
                        Text("完整原窗口另存为“原文存档”，可从聊天列表查看。所选记录移出当前上下文，不再随此窗口发送；只添加人工操作说明，不联网、不生成摘要。")
                        Text("可用“上下文整理 → 撤销上次整理”恢复最近一次；即使后来再次整理，独立原文存档仍保留。")
                    } else {
                        Text("从当前窗口删除这些消息及其所有分支，不能用本次操作直接撤销。已有独立存档和文件不会因此被一并清除。请先备份重要内容。")
                        if (preview.replacementNodes.isEmpty()) Text("本次会清空当前窗口的全部消息；窗口本身保留。")
                    }
                    if (stale) Text("记录已变化，请取消后重新预览。", color = MaterialTheme.colorScheme.error)
                    historyMutationDisabledReason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (batchBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { batchPreview = null; previewSource = null },
                    enabled = !batchBusy,
                    modifier = Modifier.testTag("orbis-preview-cancel-confirm"),
                ) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = mutationEnabled && !stale,
                    modifier = Modifier.testTag("orbis-preview-confirm"),
                    onClick = {
                        if (batchBusy || latestDisabledReason != null || latestConversation !== previewSource) return@TextButton
                        batchBusy = true
                        scope.launch {
                            try {
                                val apply = latestApplyAction ?: return@launch
                                val result = apply(preview)
                                selectedIds = emptySet()
                                selectingBatch = false
                                feedback = if (result.operation == OrbisMessageBatchOperation.ARCHIVE)
                                    "已归档 ${result.affectedCount} 条；完整原文保存在聊天列表的“原文存档”窗口。"
                                else "已从当前窗口删除 ${result.affectedCount} 条消息。"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                feedback = error.message ?: "操作未完成，请核对当前记录后重试。"
                            } finally {
                                batchPreview = null
                                previewSource = null
                                batchBusy = false
                            }
                        }
                    },
                ) { Text(if (isArchive) "确认归档" else "确认删除") }
            },
        )
    }
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState,
    bottomFollowState: ChatBottomFollowState,
) {
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(
            initialOffsetX = { if (onLeft) -it * 2 else it * 2 },
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { if (onLeft) -it * 2 else it * 2 },
        )
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    bottomFollowState.stopForNavigation()
                    scope.launch {
                        state.scrollToItem(0)
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUpDouble,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    bottomFollowState.stopForNavigation()
                    scope.launch {
                        state.animateScrollToItem(
                            (state.firstVisibleItemIndex - 1).fastCoerceAtLeast(
                                0
                            )
                        )
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUp01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    bottomFollowState.stopForNavigation()
                    scope.launch {
                        state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                        if (!state.canScrollForward) bottomFollowState.followBottom()
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    bottomFollowState.followBottom()
                    scope.launch {
                        state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDownDouble,
                    contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
        }
    }
}
