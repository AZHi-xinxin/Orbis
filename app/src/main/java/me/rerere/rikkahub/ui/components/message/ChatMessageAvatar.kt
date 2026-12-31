package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.computeOrbisSideAvatarOuterSizeDp
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalSettings

internal fun shouldShowOrbisSideAvatar(
    message: UIMessage,
    model: Model?,
    assistant: Assistant?,
    display: me.rerere.rikkahub.data.datastore.DisplaySetting,
    deepSeekStyle: Boolean,
): Boolean {
    if (message.parts.isEmptyUIMessage()) return false
    val user = message.role == MessageRole.USER
    val assistantRole = message.role == MessageRole.ASSISTANT
    if (deepSeekStyle && !display.deepSeekShowAvatars) return false
    val useAssistant = assistant?.useAssistantAvatar == true
    if (user && !display.showUserAvatar) return false
    if (!user && (!assistantRole || !display.showModelIcon || (model == null && !useAssistant))) return false
    return true
}

/** Small side avatar from the real message role and selected configuration, not a second name row. */
@Composable
internal fun OrbisChatMessageAvatar(
    message: UIMessage,
    model: Model?,
    assistant: Assistant?,
    loading: Boolean,
) {
    val display = LocalSettings.current.displaySetting
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    if (!shouldShowOrbisSideAvatar(message, model, assistant, display, deepSeekStyle)) return
    val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
    val avatarSizeDp = kotlin.math.round(display.appearanceForStyle(deepSeekStyle).normalized().chatAvatarSizeDp * smallWindow.chatAvatarScale).toInt().coerceAtLeast(22)
    val user = message.role == MessageRole.USER
    val useAssistant = assistant?.useAssistantAvatar == true
    val name = if (user) display.userNickname.ifBlank { stringResource(R.string.user_default_name) }
    else if (useAssistant) assistant!!.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
    else model!!.displayName
    val patUi by rememberUpdatedState(me.rerere.rikkahub.ui.pages.orbis.LocalOrbisPatInteraction.current)
    val haptic = LocalHapticFeedback.current
    val patTarget = if (user) "human" else "ai"
    val wiggle = remember { Animatable(0f) }
    val animScope = rememberCoroutineScope()
    fun triggerWiggle() {
        animScope.launch {
            wiggle.snapTo(0f)
            wiggle.animateTo(-14f, tween(55))
            wiggle.animateTo(14f, tween(70))
            wiggle.animateTo(-8f, tween(60))
            wiggle.animateTo(8f, tween(60))
            wiggle.animateTo(0f, tween(55))
        }
    }
    val resolvedFrames = LocalAvatarFrames.current
    val activeFrame = resolvedFrames.forRole(user)
    val outerTouchSize = computeOrbisSideAvatarOuterSizeDp(avatarSizeDp, activeFrame != null).dp
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(outerTouchSize)
            .pointerInput(patTarget) {
                detectTapGestures(
                    onDoubleTap = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        triggerWiggle()
                        patUi.onPatAvatar(patTarget, false)
                    },
                    onLongPress = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        triggerWiggle()
                        patUi.onPatAvatar(patTarget, true)
                    },
                )
            }
            .clearAndSetSemantics { contentDescription = name },
    ) {
        OrbisAvatarWithFrame(
            avatarSize = avatarSizeDp.dp,
            frame = activeFrame,
            assets = resolvedFrames.assets,
            modifier = Modifier.graphicsLayer { rotationZ = wiggle.value },
        ) { clippedAvatarModifier ->
            Box(modifier = clippedAvatarModifier) {
                if (user || useAssistant) {
                    UIAvatar(
                        name = name,
                        value = if (user) (assistant?.effectiveUserAvatar(display.userAvatar) ?: display.userAvatar) else assistant!!.avatar,
                        modifier = Modifier.size(avatarSizeDp.dp),
                        loading = !user && loading,
                    )
                } else {
                    AutoAIIcon(name = model!!.modelId, modifier = Modifier.size(avatarSizeDp.dp), loading = loading)
                }
            }
        }
    }
}

@Composable
fun ChatMessageUserAvatar(
    message: UIMessage,
    avatar: Avatar,
    nickname: String,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    if (message.role == MessageRole.USER && !message.parts.isEmptyUIMessage() && settings.displaySetting.showUserAvatar) {
        val patUi by rememberUpdatedState(me.rerere.rikkahub.ui.pages.orbis.LocalOrbisPatInteraction.current)
        val haptic = LocalHapticFeedback.current
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = nickname.ifEmpty { stringResource(R.string.user_default_name) },
                style = MaterialTheme.typography.labelLargeEmphasized,
                maxLines = 1,
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .pointerInput("human") {
                        detectTapGestures(
                            onDoubleTap = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                patUi.onPatAvatar("human", false)
                            },
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                patUi.onPatAvatar("human", true)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                UIAvatar(
                    name = nickname,
                    modifier = Modifier.size(28.dp),
                    value = avatar,
                    loading = false,
                )
            }
        }
    }
}

@Composable
fun ChatMessageAssistantAvatar(
    message: UIMessage,
    loading: Boolean,
    model: Model?,
    assistant: Assistant?,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    val showIcon = settings.displaySetting.showModelIcon
    val useAssistantAvatar = assistant?.useAssistantAvatar == true
    if (message.role == MessageRole.ASSISTANT && (model != null || useAssistantAvatar)) {
        val patUi by rememberUpdatedState(me.rerere.rikkahub.ui.pages.orbis.LocalOrbisPatInteraction.current)
        val haptic = LocalHapticFeedback.current
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
        ) {
            if (useAssistantAvatar) {
                if (showIcon) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .pointerInput("ai") {
                                detectTapGestures(
                                    onDoubleTap = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        patUi.onPatAvatar("ai", false)
                                    },
                                    onLongPress = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        patUi.onPatAvatar("ai", true)
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        UIAvatar(
                            name = assistant.name,
                            modifier = Modifier.size(28.dp),
                            value = assistant.avatar,
                            loading = loading,
                        )
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (settings.displaySetting.showModelName) {
                        Text(
                            text = assistant.name.ifEmpty { stringResource(R.string.assistant_page_default_assistant) },
                            style = MaterialTheme.typography.labelLargeEmphasized,
                            maxLines = 1,
                        )
                    }
                }
            } else if (model != null) {
                if (showIcon) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .pointerInput("ai") {
                                detectTapGestures(
                                    onDoubleTap = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        patUi.onPatAvatar("ai", false)
                                    },
                                    onLongPress = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        patUi.onPatAvatar("ai", true)
                                    },
                                )
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        AutoAIIcon(
                            name = model.modelId,
                            modifier = Modifier.size(28.dp),
                            loading = loading
                        )
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (settings.displaySetting.showModelName) {
                        Text(
                            text = model.displayName,
                            style = MaterialTheme.typography.labelLargeEmphasized,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
