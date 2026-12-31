package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.data.orbis.isOrbisMiniGameBanterContext
import me.rerere.rikkahub.data.orbis.readOrbisMiniGameMoveNotice
import me.rerere.rikkahub.data.orbis.sentinel.externalWakeDisplayEvent

import me.rerere.ai.ui.isHumanThought
import me.rerere.rikkahub.data.ai.compaction.compactionDisplayRows
import androidx.compose.ui.platform.testTag

import me.rerere.rikkahub.data.model.isOrbisVoiceNote
import me.rerere.rikkahub.data.model.voiceNotePlaybackKey
import me.rerere.rikkahub.data.model.OrbisVoiceNotePlayedEdit

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.ui.components.richtext.LocalImportedHistory
import me.rerere.rikkahub.ui.components.richtext.isDeepSeekHistory
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.model.readChatVideoMeta
import me.rerere.rikkahub.data.model.readOrbisLocationCard
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.hasContentFilterNotice
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.hostToolFailure
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.orbis.privateroom.hasPrivateRoomToolContent
import me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolPart
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicParts
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.orbisChatTextStyle
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.urlDecode
import java.util.Locale
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    emotionVisible: Boolean = true,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    onVoiceNotePlayed: ((OrbisVoiceNotePlayedEdit) -> Unit)? = null,
    onRecall: (() -> Unit)? = null,
    onDeleteToolRecord: ((String) -> Unit)? = null,
    onRestoreToolRecord: ((String) -> Unit)? = null,
    contextPruningState: me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState? = null,
    onRestoreContextPruning: ((String) -> Unit)? = null,
    segmentArchive: me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRecord? = null,
    onRestoreSegmentArchive: ((String) -> Unit)? = null,
    onEventPresentation: suspend (me.rerere.rikkahub.data.model.OrbisEventPresentationEdit) -> Unit = {
        error("event_presentation_unavailable")
    },
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onOptimizeReasoning: (() -> Unit)? = null,
    onEnterMultiSelect: (() -> Unit)? = null,
    onToggleReasoningScrubExclusion: (() -> Unit)? = null,
    onQuote: ((MessageNode) -> Unit)? = null,
    onQuoteJump: ((me.rerere.ai.ui.OrbisMessageQuote) -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, remember: Boolean) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
) {
    val originalMessage = node.messages[node.selectIndex]
    val patUi = me.rerere.rikkahub.ui.pages.orbis.LocalOrbisPatInteraction.current
    if (originalMessage.orbisRecalled) {
        Box(modifier = modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
            Text(if (originalMessage.role == MessageRole.ASSISTANT) "此条消息已被对方撤回" else "该条消息已撤回",
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 7.dp))
        }
        return
    }
    originalMessage.orbisPat?.let { pat ->
        val displayLine = remember(pat, assistant?.name) {
            me.rerere.ai.ui.formatPatDisplayText(pat, assistant?.name.orEmpty())
        }
        val effectSpec = remember(pat.effectId) {
            me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.findById(pat.effectId)
        }
        val canReplay = effectSpec != null && patUi.effectsEnabled && !patUi.reducedMotion
        val label = if (effectSpec != null && patUi.reducedMotion) "${effectSpec.badgeIcon} $displayLine" else displayLine
        Box(
            modifier = modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("orbis-pat-line-${pat.patId}"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
                    .then(
                        if (canReplay) Modifier.clickable { patUi.onReplayEffect(effectSpec!!.id) } else Modifier
                    )
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
        return
    }
    val privateOperation = originalMessage.hasPrivateRoomToolContent()
    // Render public prose, but keep mutations/branch selection attached to the ORIGINAL node.
    // Saving a presentation copy would erase the assistant's tool context.
    val presentationSource = originalMessage.privateRoomSafePresentation()
    val message = presentationSource.phoneVoiceCallPresentation().let { projected ->
        if (BuildConfig.ORBIS_ENABLED && projected.role == MessageRole.ASSISTANT) {
            projected.orphanThoughtTagSafePresentation()
        } else {
            projected
        }
    }
    // A private tool anywhere in a long chain changes ONLY the content projection, not
    // the toolbar/layout. Actions below keep the original node and sanitize exports.
    val pruning = remember(presentationSource, contextPruningState) {
        if (privateOperation) null else contextPruningState?.let {
            me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForDisplay(presentationSource, it)
        }
    }
    val currentOnVoiceNotePlayed by rememberUpdatedState(onVoiceNotePlayed)
    if (showPhoneVoiceCallControlCard(presentationSource, message)) {
        // The card reads its structured marker; only prose/clipboard views use the projection.
        // Unrecognized/edited control text must remain ordinary visible prose.
        me.rerere.rikkahub.ui.pages.orbis.OrbisVoiceCallMessageCard(presentationSource, modifier)
        return
    }
    val settings = LocalSettings.current.displaySetting
    val deepSeek = LocalOrbisDeepSeekStyle.current
    val segmentedReply = BuildConfig.ORBIS_ENABLED && message.role == MessageRole.ASSISTANT &&
        settings.appearanceForStyle(LocalOrbisDeepSeekStyle.current).chatFlow.enabled
    val hasVisibleBody = !message.parts.isEmptyUIMessage() || message.hasContentFilterNotice()
    val hasSideAvatar = (!deepSeek || settings.deepSeekShowAvatars) && hasVisibleBody && when (message.role) {
        MessageRole.USER -> settings.showUserAvatar
        MessageRole.ASSISTANT -> settings.showModelIcon && (model != null || assistant?.useAssistantAvatar == true)
        else -> false
    }
    val textStyle = rememberChatMessageTextStyle(user = message.role == MessageRole.USER)
    val displayRules = LocalSettings.current.assistants.firstOrNull { it.id == assistant?.id }?.externalWakeDisplayRules.orEmpty()
    val externalEvent = remember(message, displayRules) {
        message.externalWakeDisplayEvent(displayRules)
    }
    if (externalEvent != null) {
        if (me.rerere.rikkahub.data.orbis.isImageWorkshopSource(externalEvent.source)) {
            ProvideTextStyle(textStyle) {
                WorkshopResultCard(externalEvent.recordId,
                    message.parts.filterIsInstance<UIMessagePart.Image>().map { it.url },
                    externalEvent.source, externalEvent.eventId, assistant?.id?.toString(), modifier)
            }
            return
        }
        val settingsStore = koinInject<SettingsStore>()
        ProvideTextStyle(textStyle) {
            OrbisEventMessageCard(
                event = externalEvent,
                originalText = message.toText(),
                attachments = {
                    MessagePartsBlock(assistant, message.role, model,
                        message.parts.filter { it !is UIMessagePart.Text }, emptyList(), false,
                        messageKey = message.id.toString())
                },
                modifier = modifier,
                appearance = settings.appearanceForStyle(LocalOrbisDeepSeekStyle.current),
                onOpacityChange = { settingsStore.updateOrbisEventOpacity(it, deepSeek) },
                onUpdate = { metadata ->
                    if (message.orbisEvent != null) onEventPresentation(me.rerere.rikkahub.data.model.OrbisEventPresentationEdit(
                        nodeId = node.id,
                        messageId = message.id,
                        expected = externalEvent,
                        originalText = presentationSource.toText(),
                        read = metadata.read,
                        collapsed = metadata.collapsed,
                    ))
                },
            )
        }
        return
    }
    me.rerere.rikkahub.ui.pages.orbis.MessageExpressionProvider(message.id.toString(), message.role == MessageRole.ASSISTANT) {
    me.rerere.rikkahub.ui.pages.orbis.EmotionMessagePlayback(message.id.toString(),
        message.role == MessageRole.ASSISTANT, lastMessage, emotionVisible) {
    val textStyle = rememberChatMessageTextStyle(user = message.role == MessageRole.USER)
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val longPressBubbleMode = BuildConfig.ORBIS_ENABLED && settings.longPressBubbleActions
    var showLongPressMenu by remember { mutableStateOf(false) }
    var showLongPressTranslateDialog by remember { mutableStateOf(false) }
    var showLongPressRegenerateConfirm by remember { mutableStateOf(false) }
    var showLongPressUsageDialog by remember { mutableStateOf(false) }
    val openLongPressMenu: (() -> Unit)? = if (longPressBubbleMode && !loading) {
        { showLongPressMenu = true }
    } else null
    val usagePresentation = rememberMessageUsagePresentation(message)
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val messageHaptics = LocalHapticFeedback.current
    val webViewPreviewAction: () -> Unit = {
        val textContent = message.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n\n") { it.text }
            .trim()
        if (textContent.isNotBlank()) {
            val htmlContent = buildMarkdownPreviewHtml(
                context = context,
                markdown = textContent,
                colorScheme = colorScheme
            )
            val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
            navController.navigate(Screen.WebView(contentId = contentId))
        }
    }
    val quoteAction: (() -> Unit)? = if (!loading && message.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) &&
        message.parts.filterIsInstance<UIMessagePart.Text>().any {
            !it.isHumanThought() && !it.isOrbisStickerCaption() && it.text.isNotBlank()
        }
    ) {
        onQuote?.let { callback -> { callback(node.privateRoomSafePresentation()) } }
    } else null
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!BuildConfig.ORBIS_ENABLED && hasVisibleBody) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = assistant?.effectiveUserAvatar(settings.userAvatar) ?: settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        val compactionRows = remember(message) { message.compactionDisplayRows() }
        val renderParts: @Composable (List<UIMessagePart>) -> Unit = { displayedParts ->
            CompositionLocalProvider(LocalImportedHistory provides message.parts.isDeepSeekHistory()) {
            ProvideTextStyle(textStyle) {
                MessagePartsBlock(
                    assistant = assistant,
                    role = message.role,
                    parts = if (pruning == null) displayedParts else displayedParts.filterNot { part ->
                        message.parts.indexOf(part) in pruning.hiddenPartIndexes
                    },
                    annotations = message.annotations,
                    loading = loading,
                    model = model,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onUserMessageClick = if (!privateOperation && message.role == MessageRole.USER) onEdit else null,
                    onMessageLongClick = openLongPressMenu,
                    segmentedReply = segmentedReply,
                    renderCompactionAsOrdinary = compactionRows != null,
                    messageKey = message.id.toString(),
                    onDeleteToolRecord = if (BuildConfig.ORBIS_ENABLED) onDeleteToolRecord else null,
                    // Split display rows still resolve citations against the original turn.
                    deletedCitationTools = message.parts.filterIsInstance<UIMessagePart.Tool>() +
                        message.deletedToolRecords.map { it.tool },
                )
            }
            }
        }
        val matchedMessageEffect = remember(message.id, message.parts, loading, patUi.effectsEnabled, patUi.customKeywords) {
            if (!BuildConfig.ORBIS_ENABLED || loading || !patUi.effectsEnabled || privateOperation ||
                originalMessage.orbisEvent != null || originalMessage.orbisPat != null ||
                message.role !in setOf(MessageRole.USER, MessageRole.ASSISTANT)
            ) null
            else me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.match(message.toText(), patUi.customKeywords)
        }
        val messageExtras = @Composable {
            ProvideTextStyle(textStyle) {
                OrbisContentFilterNotice(message = message)
                if (matchedMessageEffect != null) {
                    val spec = matchedMessageEffect.spec
                    Row(
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.40f))
                            .then(
                                if (!patUi.reducedMotion) Modifier.clickable { patUi.onReplayEffect(spec.id) } else Modifier
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                            .testTag("orbis-effect-replay-${message.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (patUi.reducedMotion) spec.badgeIcon else "${spec.badgeIcon} 重播特效",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
                ContextPruningNotice(pruning, onRestoreContextPruning)
                OrbisSegmentArchiveNotice(segmentArchive, onRestoreSegmentArchive)
                if (BuildConfig.ORBIS_ENABLED && message.deletedToolRecords.isNotEmpty()) {
                    OrbisDeletedToolRecords(
                        records = message.deletedToolRecords.map {
                            it.tool.toolCallId to me.rerere.rikkahub.data.model.resolveClearedToolDisplayName(it.tool)
                        },
                        onRestore = onRestoreToolRecord,
                    )
                }

                message.translation?.let { translation ->
                    CollapsibleTranslationText(
                        content = translation,
                        onClickCitation = {}
                    )
                }
            }
        }
        val voiceRows = remember(message.parts, message.role) {
            if (message.role == MessageRole.ASSISTANT || message.role == MessageRole.USER) {
                message.parts.orbisVoiceNoteDisplay()
            } else null
        }
        val processOnlySteps = remember(message.parts, message.role, settings.compactThinkingAndTools, privateOperation, hasVisibleBody) {
            if (BuildConfig.ORBIS_ENABLED && !hasVisibleBody && message.role == MessageRole.ASSISTANT && settings.compactThinkingAndTools) {
                val visibleParts = if (privateOperation) privateRoomPublicParts(message.parts) else message.parts
                extractOrbisProcessOnlySteps(visibleParts.humanVisibleAudioParts())
            } else {
                emptyList()
            }
        }
        var leadingProcessExpanded by remember(message.id) { mutableStateOf(false) }
        if (voiceRows != null) {
            OrbisVoiceNoteRows(message, voiceRows, model, assistant, loading, segmentedReply,
                onPlayed = { row -> currentOnVoiceNotePlayed?.invoke(OrbisVoiceNotePlayedEdit(node.id, message.id,
                    row.partIndex, row.outputIndex, row.audio.voiceNotePlaybackKey(message.id.toString(), row.occurrenceKey))) },
                onBubbleLongClick = openLongPressMenu,
                compactThinkingAndTools = settings.compactThinkingAndTools,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onDeleteToolRecord = if (!loading) onDeleteToolRecord else null,
                renderParts = renderParts)
            messageExtras()
        } else if (BuildConfig.ORBIS_ENABLED && compactionRows != null) {
            compactionRows.forEachIndexed { index, row ->
                // UI grouping only. Every action below remains attached to the original node.
                key(message.id, index) {
                    Column(Modifier.fillMaxWidth().testTag("orbis-compaction-display-row-$index")) {
                        OrbisChatMessageLayout(
                            message = message.copy(parts = row),
                            model = model,
                            assistant = assistant,
                            loading = loading,
                            segmentedReply = segmentedReply,
                            onBubbleLongClick = openLongPressMenu,
                            showBubbleNote = index == compactionRows.lastIndex,
                        ) {
                            renderParts(row)
                        }
                    }
                }
            }
            messageExtras()
        } else if (BuildConfig.ORBIS_ENABLED && hasVisibleBody) {
            val liftedProcess = remember(message.parts, message.role, settings.compactThinkingAndTools, privateOperation) {
                if (message.role == MessageRole.ASSISTANT && settings.compactThinkingAndTools) {
                    val visibleParts = if (privateOperation) privateRoomPublicParts(message.parts) else message.parts
                    splitLeadingOrbisProcessParts(visibleParts.humanVisibleAudioParts())
                } else {
                    OrbisLeadingProcessSplit(emptyList(), message.parts)
                }
            }
            val leadingMustExpand = remember(liftedProcess.leadingSteps) {
                hasPendingApprovalProcessStep(liftedProcess.leadingSteps)
            }
            OrbisChatMessageLayout(
                message = message,
                model = model,
                assistant = assistant,
                loading = loading,
                segmentedReply = segmentedReply,
                onBubbleLongClick = openLongPressMenu,
                overlayHeaderOverTopBand = liftedProcess.leadingSteps.isNotEmpty() && !leadingProcessExpanded && !leadingMustExpand,
                headerContent = if (liftedProcess.leadingSteps.isNotEmpty()) {
                    {
                        OrbisLeadingProcessHeader(
                            steps = liftedProcess.leadingSteps,
                            expanded = leadingProcessExpanded,
                            onExpandedChange = { leadingProcessExpanded = it },
                            model = model,
                            assistant = assistant,
                            loading = loading,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onDeleteToolRecord = if (!loading) onDeleteToolRecord else null,
                            onLongClick = openLongPressMenu,
                        )
                    }
                } else null,
            ) {
                renderParts(if (liftedProcess.leadingSteps.isNotEmpty()) liftedProcess.bodyParts else message.parts)
                messageExtras()
            }
        } else if (BuildConfig.ORBIS_ENABLED && processOnlySteps.isNotEmpty()) {
            val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
            @OptIn(ExperimentalFoundationApi::class)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (openLongPressMenu != null) {
                            Modifier.combinedClickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                                onLongClick = {
                                    messageHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    openLongPressMenu()
                                },
                            )
                        } else Modifier,
                    ),
                horizontalArrangement = Arrangement.spacedBy(smallWindow.chatAvatarBubbleGapDp.dp, Alignment.Start),
                verticalAlignment = Alignment.Top,
            ) {
                OrbisChatMessageAvatar(message, model, assistant, loading)
                Column(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OrbisLeadingProcessHeader(
                        steps = processOnlySteps,
                        expanded = leadingProcessExpanded,
                        onExpandedChange = { leadingProcessExpanded = it },
                        model = model,
                        assistant = assistant,
                        loading = loading,
                        onToolApproval = onToolApproval,
                        onToolAnswer = onToolAnswer,
                        onDeleteToolRecord = if (!loading) onDeleteToolRecord else null,
                        onLongClick = openLongPressMenu,
                    )
                    messageExtras()
                }
            }
        } else {
            @OptIn(ExperimentalFoundationApi::class)
            Column(
                modifier = if (openLongPressMenu != null) {
                    Modifier.combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = {
                            messageHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            openLongPressMenu()
                        },
                    )
                } else Modifier,
            ) {
                renderParts(message.parts)
                messageExtras()
            }
        }

        // A real tool-produced file is a chat artifact, not hidden inside collapsed tool details.
        val toolDocuments = remember(message.parts, pruning) {
            me.rerere.rikkahub.ui.pages.chat.orbisToolDocuments(
                message.parts.filterIndexed { index, _ -> index !in (pruning?.hiddenPartIndexes ?: emptySet()) },
                message.id.toString(),
            )
        }
        me.rerere.rikkahub.ui.pages.orbis.OrbisCallFileAttachments(toolDocuments, title = "生成的文件")

        val smallWindowForGutter = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
        val sideAvatarSizeDp = kotlin.math.round(settings.appearanceForStyle(LocalOrbisDeepSeekStyle.current).normalized().chatAvatarSizeDp * smallWindowForGutter.chatAvatarScale).toInt().coerceAtLeast(22)
        val sideAvatarGutterDp = me.rerere.rikkahub.data.model.computeOrbisSideAvatarGutterDp(
            sideAvatarSizeDp,
            LocalAvatarFrames.current.forRole(message.role == MessageRole.USER) != null,
        ).dp

        if (BuildConfig.ORBIS_ENABLED && message.role == MessageRole.ASSISTANT) {
            val referenceTimeMs = remember(message.id, message.createdAt) {
                message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
            }
            val orderCards = remember(message.parts, pruning, referenceTimeMs) {
                extractOrbisOrderCards(
                    parts = message.parts.filterIndexed { index, _ -> index !in (pruning?.hiddenPartIndexes ?: emptySet()) },
                    referenceTimeMs = referenceTimeMs,
                )
            }
            OrbisOrderCardList(orderCards)
            val actionCards = remember(message.parts, pruning) {
                extractOrbisActionCards(
                    parts = message.parts.filterIndexed { index, _ -> index !in (pruning?.hiddenPartIndexes ?: emptySet()) },
                )
            }
            if (actionCards.isNotEmpty()) {
                OrbisActionCardList(
                    cards = actionCards,
                    modifier = if (hasSideAvatar) Modifier.padding(start = sideAvatarGutterDp) else Modifier,
                )
            }
        }

        // A quote belongs below its reply, outside the body bubble and above the actions.
        // Match the bubble's role alignment without occupying the side-avatar column.
        message.orbisQuote?.takeIf { it.isValid() }?.let { quote ->
            OrbisQuoteCard(
                quote = quote,
                modifier = if (BuildConfig.ORBIS_ENABLED && hasSideAvatar) Modifier.padding(
                    start = if (message.role == MessageRole.USER) 0.dp else sideAvatarGutterDp,
                    end = if (message.role == MessageRole.USER) sideAvatarGutterDp else 0.dp,
                ) else Modifier,
                onJump = onQuoteJump?.let { callback -> { callback(quote) } },
            )
        }

        val showActions = if (lastMessage) {
            !loading
        } else {
            hasVisibleBody
        }

        AnimatedVisibility(
            visible = showActions && !longPressBubbleMode,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            Column(
                modifier = Modifier.animateContentSize().then(
                    if (BuildConfig.ORBIS_ENABLED && hasSideAvatar) Modifier.padding(
                        start = if (message.role == MessageRole.USER) 0.dp else sideAvatarGutterDp,
                        end = if (message.role == MessageRole.USER) sideAvatarGutterDp else 0.dp,
                    ) else Modifier
                )
            ) {
                ChatMessageActionButtons(
                    message = originalMessage,
                    onRegenerate = onRegenerate,
                    node = node,
                    onUpdate = onUpdate,
                    onOpenActionSheet = {
                        showActionsSheet = true
                    },
                    onTranslate = onTranslate.takeUnless { privateOperation },
                    onClearTranslation = onClearTranslation,
                    trailingContent = {
                        if (BuildConfig.ORBIS_ENABLED) ChatMessageNerdLine(message = message, compact = true)
                    },
                )
            }
        }

        val retainedPrunedFiles = remember(node, pruning) {
            me.rerere.rikkahub.ui.pages.chat.prunedContextFiles(node, pruning)
        }
        val retainedPrunedMedia = remember(node, pruning) {
            me.rerere.rikkahub.ui.pages.chat.prunedContextMedia(node, pruning)
        }
        if (retainedPrunedMedia.isNotEmpty()) renderParts(retainedPrunedMedia)
        me.rerere.rikkahub.ui.pages.orbis.OrbisCallFileAttachments(retainedPrunedFiles)
        EditedFilesList(
            parts = message.parts.filterIndexed { index, _ -> index !in (pruning?.hiddenPartIndexes ?: emptySet()) },
            assistant = assistant,
        )

        if (!longPressBubbleMode && (!BuildConfig.ORBIS_ENABLED || !showActions)) ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(message = message)
        }

    }
    if (showLongPressMenu && longPressBubbleMode) {
        OrbisLongPressMessageMenu(
            message = originalMessage,
            node = node,
            model = model,
            hasUsage = usagePresentation != null,
            isFavorite = isFavorite,
            onUpdateNode = onUpdate,
            onRegenerate = onRegenerate,
            onRequestUserRegenerate = { showLongPressRegenerateConfirm = true },
            onRequestTranslate = onTranslate.takeUnless { privateOperation }?.let { { showLongPressTranslateDialog = true } },
            onRequestUsage = { showLongPressUsageDialog = true },
            onEdit = onEdit,
            onQuote = quoteAction,
            onFork = onFork,
            onSelectAndCopy = { showSelectCopySheet = true },
            onToggleFavorite = onToggleFavorite,
            onWebViewPreview = webViewPreviewAction,
            onShare = onShare,
            onOptimizeReasoning = if (!loading) onOptimizeReasoning else null,
            onEnterMultiSelect = onEnterMultiSelect,
            onToggleReasoningScrubExclusion = if (!loading) onToggleReasoningScrubExclusion else null,
            onRecall = if (originalMessage.role == MessageRole.USER && originalMessage.orbisEvent == null) onRecall else null,
            onDelete = onDelete,
            onDismiss = { showLongPressMenu = false },
        )
    }
    if (showLongPressTranslateDialog && onTranslate != null && !privateOperation) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showLongPressTranslateDialog = false
                onTranslate(originalMessage.privateRoomSafePresentation(), language)
            },
            onClearTranslation = {
                showLongPressTranslateDialog = false
                onClearTranslation(originalMessage.privateRoomSafePresentation())
            },
            onDismissRequest = { showLongPressTranslateDialog = false },
        )
    }
    me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog(
        show = showLongPressRegenerateConfirm,
        title = stringResource(R.string.regenerate),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showLongPressRegenerateConfirm = false
            onRegenerate()
        },
        onDismiss = { showLongPressRegenerateConfirm = false },
        text = { Text(stringResource(R.string.regenerate_confirm_message)) },
    )
    if (showLongPressUsageDialog && usagePresentation != null) {
        OrbisMessageUsageDialog(
            presentation = usagePresentation,
            onDismiss = { showLongPressUsageDialog = false },
        )
    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = originalMessage,
            onEdit = onEdit,
            onDelete = onDelete,
            onRecall = if (originalMessage.role == MessageRole.USER && originalMessage.orbisEvent == null) onRecall else null,
            onShare = onShare,
            onFork = onFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onOptimizeReasoning = if (!loading) onOptimizeReasoning else null,
            onEnterMultiSelect = onEnterMultiSelect,
            onToggleReasoningScrubExclusion = if (!loading) onToggleReasoningScrubExclusion else null,
            onQuote = quoteAction,
            onWebViewPreview = webViewPreviewAction,
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
    }
    }
}

@OptIn(FlowPreview::class, ExperimentalFoundationApi::class)
@Composable
internal fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, remember: Boolean) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    onMessageLongClick: (() -> Unit)? = null,
    segmentedReply: Boolean = false,
    messageKey: String = "",
    onDeleteToolRecord: ((String) -> Unit)? = null,
    deletedCitationTools: List<UIMessagePart.Tool> = emptyList(),
    renderCompactionAsOrdinary: Boolean = false,
) {
    val privateOperation = parts.any { it.isPrivateRoomToolPart() } || deletedCitationTools.any { it.isPrivateRoomToolPart() }
    val parts = if (privateOperation) privateRoomPublicParts(parts) else parts
    val annotations = if (privateOperation) emptyList() else annotations
    val deletedCitationTools = if (privateOperation) emptyList() else deletedCitationTools
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)
    val deletedCitationToolsState by rememberUpdatedState(deletedCitationTools)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            // Undo metadata is UI-only. Keep existing citation links usable after removing
            // a search call/result from provider-visible parts; never inject this into a request.
            (partsState + deletedCitationToolsState).forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought; group consecutive images into grid)
    val visibleParts = remember(parts) { parts.humanVisibleAudioParts() }
    val groupedParts = remember(visibleParts) { visibleParts.groupMessageParts() }
    val imagePreviewIndex = remember(visibleParts) { buildChatMessageImagePreviewIndex(visibleParts) }
    groupedParts.forEachIndexed { blockIndex, block ->
        when (block) {
            is MessagePartBlock.ImageGroupBlock -> key("img-group:${block.startIndex}") {
                ChatMessageImageGrid(
                    items = block.items,
                    previewIndex = imagePreviewIndex,
                    onLongClick = onMessageLongClick,
                )
            }

            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    val useCompactSingleLine = BuildConfig.ORBIS_ENABLED &&
                        shouldCollapseProcessIntoSingleLine(
                            compactEnabled = settings.displaySetting.compactThinkingAndTools,
                            loading = loading,
                            steps = block.steps,
                        )
                    var compactExpanded by remember(messageKey, blockIndex) { mutableStateOf(false) }
                    if (useCompactSingleLine && !compactExpanded) {
                        val summary = remember(block.steps, loading) {
                            buildOrbisCompactProcessSummary(block.steps, loading = loading)
                        }
                        OrbisCompactProcessStrip(
                            summary = summary,
                            expanded = false,
                            onToggle = { compactExpanded = true },
                            onLongClick = onMessageLongClick,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (useCompactSingleLine) {
                                val summary = remember(block.steps, loading) {
                                    buildOrbisCompactProcessSummary(block.steps, loading = loading)
                                }
                                OrbisCompactProcessStrip(
                                    summary = summary,
                                    expanded = true,
                                    onToggle = { compactExpanded = false },
                                    prefix = "收起 · ",
                                    onLongClick = onMessageLongClick,
                                )
                            }
                            ChainOfThought(
                                modifier = Modifier.animateContentSize(),
                                steps = block.steps.withIndex().toList(),
                                // Paragraph bubbles change prose presentation, not chain expansion.
                                // Keep the same tail preview and reversible group toggle in both layouts.
                                collapsedVisibleCount = if (useCompactSingleLine) Int.MAX_VALUE else 2,
                                retainWhenCollapsed = { indexed ->
                                    val tool = (indexed.value as? ThinkingStep.ToolStep)?.tool
                                    tool != null && (tool.isPending || tool.hostToolFailure() != null)
                                },
                                collapsedAdaptiveWidth = segmentedReply || isReasoningOnlyBlock,
                                showTimelineLine = !BuildConfig.ORBIS_ENABLED,
                                cardColors = CardDefaults.cardColors(
                                    containerColor = if (BuildConfig.ORBIS_ENABLED) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                                ),
                                onStepLongClick = onMessageLongClick,
                            ) { indexedStep ->
                                val step = indexedStep.value
                                when (step) {
                                    is ThinkingStep.ReasoningStep -> {
                                        key(indexedStep.index, step.reasoning.createdAt) {
                                            ChatMessageReasoningStep(
                                                reasoning = step.reasoning,
                                                generating = loading && parts.lastOrNull {
                                                    it !is UIMessagePart.Text || it.text.isNotBlank()
                                                } == step.reasoning,
                                                model = model,
                                                assistant = assistant,
                                                collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                            )
                                        }
                                    }

                                    is ThinkingStep.ToolStep -> {
                                        key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                            ChatMessageToolStep(
                                                tool = step.tool,
                                                loading = loading && !step.tool.isExecuted,
                                                onToolApproval = onToolApproval,
                                                onToolAnswer = onToolAnswer,
                                                initiallyExpanded = if (BuildConfig.ORBIS_ENABLED) false else !segmentedReply,
                                                onDeleteRecord = onDeleteToolRecord?.let { action ->
                                                    { action(step.tool.toolCallId) }
                                                },
                                            )
                                        }
                                    }

                                    is ThinkingStep.ServerToolStep -> {
                                        key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                            ChatMessageServerToolStep(tool = step.tool)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> if (!(BuildConfig.ORBIS_ENABLED && role == MessageRole.USER && (block.part.isOrbisStickerCaption() || block.part.isOrbisMiniGameBanterContext()))) key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        val locationCard = remember(part) {
                            if (BuildConfig.ORBIS_ENABLED) part.readOrbisLocationCard() else null
                        }
                        val miniGameMove = remember(part, role) {
                            if (BuildConfig.ORBIS_ENABLED && role == MessageRole.USER) {
                                part.readOrbisMiniGameMoveNotice()
                            } else null
                        }
                        val textContent = @Composable {
                            if (locationCard != null) {
                                OrbisLocationCardBubble(card = locationCard)
                            } else if (miniGameMove != null) {
                                OrbisMiniGameMoveNoticeChip(notice = miniGameMove)
                            } else if (role == MessageRole.USER && part.isHumanThought()) {
                                HumanThoughtCard(content = part.text, messageKey = "$messageKey:${block.index}")
                            } else if (BuildConfig.ORBIS_ENABLED && !renderCompactionAsOrdinary &&
                                part.metadata?.get(me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER) ==
                                kotlinx.serialization.json.JsonPrimitive(true)) {
                                // A durable summary must remain inspectable even if the assistant's
                                // visual regexes or roleplay/action parser hide ordinary chat text.
                                Column {
                                    Text("上下文整理摘要 · 完整正文", style = MaterialTheme.typography.labelMedium)
                                    Text(part.text, style = orbisChatTextStyle())
                                }
                            } else if (BuildConfig.ORBIS_ENABLED) {
                                OrbisStickerMessageText(
                                    content = part.text,
                                    allowReference = { reference ->
                                        reference.replaceRegexes(
                                            assistant = assistant,
                                            scope = if (role == MessageRole.USER) AssistantAffectScope.USER else AssistantAffectScope.ASSISTANT,
                                            visual = true,
                                        ) == reference
                                    },
                                    modifier = Modifier.animateContentSize().then(
                                        if (role == MessageRole.USER && onUserMessageClick != null) {
                                            if (onMessageLongClick != null) {
                                                Modifier.combinedClickable(
                                                    onClick = { onUserMessageClick() },
                                                    onLongClick = {
                                                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        onMessageLongClick()
                                                    },
                                                )
                                            } else {
                                                Modifier.clickable { onUserMessageClick() }
                                            }
                                        } else Modifier
                                    ),
                                ) { plainText ->
                                    CompositionLocalProvider(me.rerere.rikkahub.ui.pages.orbis.LocalEmotionTextEnabled provides (role == MessageRole.ASSISTANT)) {
                                    val visualText = plainText.replaceRegexes(
                                            assistant = assistant,
                                            scope = if (role == MessageRole.USER) AssistantAffectScope.USER else AssistantAffectScope.ASSISTANT,
                                            visual = true,
                                        )
                                    if (segmentedReply) OrbisReplyText(
                                        content = visualText,
                                        appearance = settings.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current),
                                        contentKey = "$messageKey:${block.index}",
                                        onClickCitation = handleClickCitation,
                                    ) else MarkdownBlock(
                                        style = orbisChatTextStyle(),
                                        content = visualText,
                                        onClickCitation = handleClickCitation,
                                    )
                                    }
                                }
                            } else if (role == MessageRole.USER) {
                                Surface(
                                    modifier = Modifier.animateContentSize(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = settings.displaySetting.bubbleOpacity),
                                    onClick = { onUserMessageClick?.invoke() },
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        MarkdownBlock(
                                            content = part.text.replaceRegexes(
                                                assistant = assistant,
                                                scope = AssistantAffectScope.USER,
                                                visual = true,
                                            ),
                                            onClickCitation = handleClickCitation
                                        )
                                    }
                                }
                            } else {
                                if (settings.displaySetting.showAssistantBubble) {
                                    Surface(
                                        modifier = Modifier.animateContentSize(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            MarkdownBlock(
                                                content = part.text.replaceRegexes(
                                                    assistant = assistant,
                                                    scope = AssistantAffectScope.ASSISTANT,
                                                    visual = true,
                                                ),
                                                onClickCitation = handleClickCitation,
                                            )
                                        }
                                    }
                                } else {
                                    MarkdownBlock(
                                        content = part.text.replaceRegexes(
                                            assistant = assistant,
                                            scope = AssistantAffectScope.ASSISTANT,
                                            visual = true,
                                        ),
                                        onClickCitation = handleClickCitation,
                                        modifier = Modifier
                                            .animateContentSize()
                                    )
                                }
                            }
                        }

                        // 流式生成期间不启用 SelectionContainer：Markdown 在不断重渲染，
                        // 内部可选择的 Text 会频繁注册/注销，与 Compose 选择工具栏在绘制阶段
                        // 对 selectable 列表的排序产生并发修改，导致 ConcurrentModificationException。
                        // 生成结束后内容稳定，再启用文本选择。
                        // Human thought owns selection inside its expanded body. Wrapping the
                        // header in another selector can consume a rapid second collapse tap.
                        if (loading || (BuildConfig.ORBIS_ENABLED && settings.displaySetting.longPressBubbleActions) ||
                            (role == MessageRole.USER && part.isHumanThought()) || locationCard != null || miniGameMove != null
                        ) {
                            textContent()
                        } else {
                            SelectionContainer {
                                textContent()
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        val videoMeta = remember(part) { part.readChatVideoMeta() }
                        var showVideoPlayer by remember(part.url) { mutableStateOf(false) }
                        val thumbFile by androidx.compose.runtime.produceState<java.io.File?>(null, part.url, videoMeta.startMs) {
                            val file = me.rerere.rikkahub.data.model.resolveChatVideoFile(part.url) ?: return@produceState
                            value = me.rerere.rikkahub.data.orbis.video.OrbisChatVideoProcessor.extractThumbnailFile(context, file, videoMeta.startMs)
                        }
                        Surface(
                            tonalElevation = 2.dp,
                            modifier = Modifier
                                .size(width = 188.dp, height = 116.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    if (onMessageLongClick != null) {
                                        Modifier.combinedClickable(
                                            onClick = { showVideoPlayer = true },
                                            onLongClick = {
                                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onMessageLongClick()
                                            },
                                        )
                                    } else {
                                        Modifier.clickable { showVideoPlayer = true }
                                    }
                                ),
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF1A1D24),
                        ) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                if (thumbFile != null) {
                                    AsyncImage(
                                        model = thumbFile,
                                        contentDescription = "视频缩略图",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                Surface(
                                    shape = androidx.compose.foundation.shape.CircleShape,
                                    color = Color.Black.copy(alpha = 0.55f),
                                    modifier = Modifier.size(40.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(HugeIcons.Play, contentDescription = "在 Orbis 中播放视频", tint = Color.White, modifier = Modifier.size(20.dp))
                                    }
                                }
                                val badgeParts = buildList {
                                    val dur = videoMeta.selectedSpanMs.takeIf { it > 0L } ?: videoMeta.durationMs
                                    if (dur > 0L) add(me.rerere.rikkahub.data.model.OrbisAttachmentMaterialFormat.formatDurationLabel(dur))
                                    if (videoMeta.includeSubtitles) add("字幕")
                                }
                                if (badgeParts.isNotEmpty()) {
                                    Surface(
                                        modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                                        shape = RoundedCornerShape(6.dp),
                                        color = Color.Black.copy(alpha = 0.65f),
                                    ) {
                                        Text(
                                            text = badgeParts.joinToString(" · "),
                                            color = Color.White,
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                        if (showVideoPlayer) {
                            me.rerere.rikkahub.ui.components.ui.OrbisVideoPlayerDialog(
                                videoUrl = part.url,
                                videoMeta = videoMeta,
                                onDismiss = { showVideoPlayer = false },
                            )
                        }
                    }

                    is UIMessagePart.Audio -> {
                        if (part.isOrbisVoiceNote()) {
                            OrbisVoiceNoteBubble(part, messageKey, user = role == MessageRole.USER)
                        } else {
                        Column {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                        }
                    }

                        }
                    is UIMessagePart.Image -> {
                        if (part.url.startsWith("orbis-video-frame://")) {
                            Text("视频临时画面 · 到期自动清理")
                        } else {
                        val isImageLoading = isChatImageLoadingUrl(part.url)
                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.medium)
                                    .height(72.dp),
                                onLongClick = onMessageLongClick,
                                previewImages = imagePreviewIndex.previewUrls.takeIf { it.isNotEmpty() },
                                previewIndex = imagePreviewIndex.partIndexToPreviewPage[block.index] ?: 0,
                            )
                        }
                        }
                    }

                    is UIMessagePart.Document -> {
                        me.rerere.rikkahub.ui.pages.orbis.OrbisCallFileAttachments(
                            listOf(me.rerere.rikkahub.ui.pages.chat.OrbisCallFile.Document(part, messageKey)), title = "文件",
                        )
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, annotations.size))
            }
        }
    }
}
