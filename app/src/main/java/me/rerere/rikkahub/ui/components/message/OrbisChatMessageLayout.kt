package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.data.sync.importer.deepSeekTimeUnknown

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.computeOrbisSideAvatarGutterDp
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.toMessageTimeString

/** Shared by the main conversation and garden drawer; presentation only, never a ChatVM. */
@Composable
internal fun rememberChatMessageTextStyle(user: Boolean = false): TextStyle {
    val display = LocalSettings.current.displaySetting
    val selectedTheme = me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current
    val theme = selectedTheme?.body
    val themeType = (if(user) theme?.bubbles?.user else theme?.bubbles?.assistant)?.typography ?: theme?.typography
    val customFont = me.rerere.rikkahub.ui.theme.LocalOrbisCustomFont.current
    val customFamily = customFont?.takeIf {
        it.font.scope == me.rerere.rikkahub.data.orbis.theme.THEME_FONT_SCOPE_GLOBAL ||
            (!user && it.font.scope == me.rerere.rikkahub.data.orbis.theme.THEME_FONT_SCOPE_ASSISTANT_ONLY)
    }?.fontFamily
    val family = customFamily
        ?: themeType?.fontFamily?.takeUnless { selectedTheme?.followHumanFont != false || it == "default" }?.let { me.rerere.rikkahub.ui.pages.orbis.themeFont(it) }
        ?: LocalChatFontFamily.current ?: rememberChatFontFamily(display)
    val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
    val smallWindowFontScale = if (BuildConfig.ORBIS_ENABLED) smallWindow.chatMessageFontScale else 1f
    return LocalTextStyle.current.copy(
        fontSize = (if (BuildConfig.ORBIS_ENABLED) 14.sp else LocalTextStyle.current.fontSize) * display.fontSizeRatio * (themeType?.fontSizeScale ?: 1f) * smallWindowFontScale,
        lineHeight = (if (BuildConfig.ORBIS_ENABLED) (14 * (themeType?.lineHeight ?: 1.6f)).sp else LocalTextStyle.current.lineHeight) * display.fontSizeRatio * (themeType?.fontSizeScale ?: 1f) * smallWindowFontScale,
        fontFamily = family,
        fontWeight = themeType?.let { FontWeight(it.weight) } ?: LocalTextStyle.current.fontWeight,
        fontStyle = themeType?.let { if(it.italic) FontStyle.Italic else FontStyle.Normal } ?: LocalTextStyle.current.fontStyle,
        letterSpacing = themeType?.letterSpacing?.em ?: LocalTextStyle.current.letterSpacing,
    )
}

/** All role opacity, bubble style, side-avatar, timestamp and custom prose-color rules live here. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OrbisChatMessageLayout(
    message: UIMessage,
    model: Model?,
    assistant: Assistant?,
    loading: Boolean,
    segmentedReply: Boolean,
    onBubbleLongClick: (() -> Unit)? = null,
    headerContent: (@Composable () -> Unit)? = null,
    overlayHeaderOverTopBand: Boolean = false,
    isVoiceNoteRow: Boolean = false,
    showDateTime: Boolean = true,
    showBubbleNote: Boolean = showDateTime,
    content: @Composable () -> Unit,
) {
    val display = LocalSettings.current.displaySetting
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    val appearance = display.appearanceForStyle(deepSeekStyle)
    val customBubble = me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current?.body?.bubbles?.let {
        if (isVoiceNoteRow) {
            if (message.role == MessageRole.USER) it.voiceUser else it.voiceAssistant
        } else {
            if (message.role == MessageRole.USER) it.user else it.assistant
        }
    }
    val bubbleTopBandDp = customBubble?.let { computeThemedBubbleVerticalInsets(it, continuation = false).topBandDp } ?: 0f
    val hasTopStartCornerSticker = customBubble?.stickers?.any { it.anchor == "topStart" && it.travel == null } == true
    val avatarTopOffset = computeThemedBubbleAvatarTopOffsetDp(customBubble).dp
    val showSideAvatar = shouldShowOrbisSideAvatar(message, model, assistant, display, deepSeekStyle)
    val haptics = LocalHapticFeedback.current
    val longPressModifier = if (onBubbleLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {},
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onBubbleLongClick()
            },
        )
    } else Modifier
    val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics()
    val resolvedFrames = LocalAvatarFrames.current
    val avatarSizeDp = kotlin.math.round(appearance.normalized().chatAvatarSizeDp * smallWindow.chatAvatarScale).toInt().coerceAtLeast(22)
    val baseHeaderStartDp = if (message.role != MessageRole.USER && showSideAvatar) {
        computeOrbisSideAvatarGutterDp(avatarSizeDp, resolvedFrames.forRole(false) != null).dp
    } else 0.dp
    val shouldOverlayInTopBand = headerContent != null && overlayHeaderOverTopBand && bubbleTopBandDp >= 12f
    val messageRow: @Composable () -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(
                smallWindow.chatAvatarBubbleGapDp.dp, if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
            ),
            verticalAlignment = Alignment.Top,
        ) {
            if (message.role != MessageRole.USER && showSideAvatar) {
                Box(Modifier.padding(top = avatarTopOffset)) {
                    OrbisChatMessageAvatar(message, model, assistant, loading)
                }
            }
            val isUser = message.role == MessageRole.USER
            Column(
                modifier = Modifier.weight(1f, fill = false),
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (segmentedReply) {
                    CompositionLocalProvider(
                        LocalOrbisChatTextColor provides (me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current?.body?.bubbles?.let {
                            if (isUser) it.user.text else it.assistant.text
                        }
                            ?.let { Color(android.graphics.Color.parseColor(it)) }
                            ?: appearance.normalized().chatTextColor?.let { Color(it) }),
                    ) {
                        Column(modifier = longPressModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            content()
                        }
                    }
                } else {
                    OrbisMessageBubble(
                        user = isUser,
                        appearance = appearance,
                        modifier = longPressModifier,
                    ) {
                        content()
                    }
                }
                if (!isUser && showBubbleNote) {
                    val bubbleNote = me.rerere.rikkahub.ui.pages.orbis.LocalMessageNotes.current[message.id.toString()]
                    if (bubbleNote != null) {
                        OrbisMessageBubbleNoteAttachment(
                            messageId = message.id.toString(),
                            note = bubbleNote,
                        )
                    }
                }
                if (!loading && showDateTime && display.showDateTimeInMessage) {
                    Text(
                        text = if (message.deepSeekTimeUnknown()) "原时间未知" else message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(horizontal = 4.dp),
                        color = OrbisTheme.colors.mutedInk,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                    )
                }
            }
            if (message.role == MessageRole.USER && showSideAvatar) {
                Box(Modifier.padding(top = avatarTopOffset)) {
                    OrbisChatMessageAvatar(message, model, assistant, loading)
                }
            }
        }
    }

    if (shouldOverlayInTopBand) {
        val density = LocalDensity.current
        val topBandPx = with(density) { bubbleTopBandDp.dp.roundToPx() }
        val clearancePx = with(density) { 2.dp.roundToPx() }
        val headerStartDp = baseHeaderStartDp + if (hasTopStartCornerSticker) 18.dp else 0.dp
        // Draw the bubble row first and the translucent header pill second so moving top-edge
        // decorations (such as a walking cat) pass softly behind and emerge from the pill,
        // without wasting a separate blank row above the decoration.
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                Box { messageRow() }
                Box(Modifier.padding(start = headerStartDp)) { headerContent!!() }
            },
        ) { measurables, constraints ->
            val loose = constraints.copy(minHeight = 0)
            val rowPlaceable = measurables[0].measure(loose)
            val headerPlaceable = measurables[1].measure(loose.copy(minWidth = 0))
            val availableBand = (topBandPx - clearancePx).coerceAtLeast(0)
            val overlap = minOf(headerPlaceable.height, availableBand)
            val rowY = (headerPlaceable.height - overlap).coerceAtLeast(0)
            val headerY = (rowY + topBandPx - clearancePx - headerPlaceable.height).coerceAtLeast(0)
            val totalHeight = maxOf(rowY + rowPlaceable.height, headerY + headerPlaceable.height)
            layout(constraints.maxWidth, totalHeight) {
                rowPlaceable.placeRelative(0, rowY)
                headerPlaceable.placeRelative(0, headerY)
            }
        }
    } else {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (headerContent != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = baseHeaderStartDp,
                            bottom = 4.dp,
                        ),
                ) {
                    headerContent()
                }
            }
            messageRow()
        }
    }
}
