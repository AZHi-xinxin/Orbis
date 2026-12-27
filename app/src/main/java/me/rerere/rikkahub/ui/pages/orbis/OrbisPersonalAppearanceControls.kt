package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.DEFAULT_CHAT_AVATAR_SIZE_DP
import me.rerere.rikkahub.data.model.MAX_CHAT_AVATAR_SIZE_DP
import me.rerere.rikkahub.data.model.MIN_CHAT_AVATAR_SIZE_DP
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.model.computeOrbisSideAvatarOuterSizeDp
import me.rerere.rikkahub.data.model.deepSeekWelcomeText
import me.rerere.rikkahub.data.model.normalizeChatAvatarSizeDp
import me.rerere.rikkahub.ui.components.message.LocalAvatarFrames
import me.rerere.rikkahub.ui.components.message.OrbisAvatarWithFrame
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import kotlin.math.roundToInt

internal const val ORBIS_PERSONAL_NICKNAME_MAX_CHARS = 80
internal fun orbisNicknameWithinLimit(value: String): Boolean = value.length <= ORBIS_PERSONAL_NICKNAME_MAX_CHARS

/** A local draft: only Save updates the single existing DisplaySetting.userNickname field. */
@Composable
internal fun OrbisNicknameSetting(nickname: String, onSave: (String) -> Unit) {
    // Do not serialize even a legacy nickname into the Activity saved-state Bundle.
    var draft by remember(nickname) { mutableStateOf(nickname) }
    var rejected by remember(nickname) { mutableStateOf(false) }
    val invalid = rejected || !orbisNicknameWithinLimit(draft)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                rejected = !orbisNicknameWithinLimit(it)
                if (!rejected) draft = it
            },
            label = { Text("我的昵称") },
            placeholder = { Text("填写你想显示的名字") },
            singleLine = true,
            isError = invalid,
            supportingText = { Text(if (rejected) "昵称最多 80 字符，本次超长输入未采用；请缩短后重新填写。"
                else if (invalid) "现有昵称超过 80 字符，请改成较短昵称后保存。"
                else "${draft.length} / 80 字符") },
            modifier = Modifier.fillMaxWidth().testTag("orbis-personal-nickname"),
        )
        Text("欢迎语预览：${deepSeekWelcomeText(draft)}", style = MaterialTheme.typography.bodySmall,
            color = OrbisTheme.colors.mutedInk)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { if (!invalid) { draft = draft.trim(); onSave(draft) } }, enabled = draft != nickname && !invalid,
                modifier = Modifier.testTag("orbis-personal-nickname-save")) { Text("保存昵称") }
            TextButton(onClick = { draft = nickname; rejected = false }, enabled = draft != nickname || rejected,
                modifier = Modifier.testTag("orbis-personal-nickname-cancel")) { Text("取消修改") }
        }
        Text("用于你的显示名称与新聊天欢迎语；保存后所有主题共用。不修改 AI 名称或已有聊天正文。",
            style = MaterialTheme.typography.bodySmall, color = OrbisTheme.colors.mutedInk)
    }
}

/** Each role changes only its override; unset roles still inherit the original saved opacity. */
@Composable
internal fun OrbisBubbleOpacityControls(
    appearance: OrbisAppearance,
    onUpdateAppearance: ((OrbisAppearance) -> OrbisAppearance) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(true, false).forEach { user ->
            val label = if (user) "人类消息" else "AI 消息"
            val value = appearance.bubbleOpacityForRole(user)
            Text("$label ${(value * 100).roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = value,
                onValueChange = { opacity -> onUpdateAppearance { old ->
                    if (user) old.copy(userBubbleOpacity = opacity) else old.copy(assistantBubbleOpacity = opacity)
                } },
                valueRange = 0f..1f,
                steps = 99,
                modifier = Modifier.testTag(if (user) "orbis-user-opacity" else "orbis-assistant-opacity")
                    .semantics { contentDescription = "$label 气泡不透明度，百分之零到百分之一百" },
            )
        }
        Text("两类消息分别保存；Orbis 与 DeepSeek 主题各自保留设置。不会改变输入框或哨兵事件卡的不透明度。",
            style = MaterialTheme.typography.bodySmall, color = OrbisTheme.colors.mutedInk)
    }
}

/**
 * Draggable slider for chat side avatar & avatar-frame size, bounded strictly within
 * [MIN_CHAT_AVATAR_SIZE_DP]..[MAX_CHAT_AVATAR_SIZE_DP] so bubbles always keep comfortable width.
 */
@Composable
internal fun OrbisChatAvatarSizeControl(
    appearance: OrbisAppearance,
    previewName: String,
    previewAvatar: Avatar,
    onUpdateAppearance: ((OrbisAppearance) -> OrbisAppearance) -> Unit,
) {
    val colors = OrbisTheme.colors
    val sizeDp = normalizeChatAvatarSizeDp(appearance.chatAvatarSizeDp)
    val resolvedFrames = LocalAvatarFrames.current
    val activeFrame = resolvedFrames.assistant ?: resolvedFrames.user
    val outerDp = computeOrbisSideAvatarOuterSizeDp(sizeDp, activeFrame != null)
    val sizeTierLabel = when {
        sizeDp == DEFAULT_CHAT_AVATAR_SIZE_DP -> "默认"
        sizeDp <= 30 -> "小巧"
        sizeDp <= 39 -> "适中"
        else -> "大号 · 头像框更醒目"
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "聊天头像大小 · ${sizeDp} dp（$sizeTierLabel）",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.ink,
            )
            if (sizeDp != DEFAULT_CHAT_AVATAR_SIZE_DP) {
                TextButton(
                    onClick = { onUpdateAppearance { it.copy(chatAvatarSizeDp = DEFAULT_CHAT_AVATAR_SIZE_DP) } },
                    modifier = Modifier.testTag("orbis-avatar-size-reset"),
                ) {
                    Text("恢复默认")
                }
            }
        }

        // Live real-scale avatar + frame + chat bubble proportion preview
        Surface(
            color = colors.page.copy(alpha = 0.78f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(outerDp.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbisAvatarWithFrame(
                        avatarSize = sizeDp.dp,
                        frame = activeFrame,
                        assets = resolvedFrames.assets,
                    ) { clippedMod ->
                        Box(clippedMod) {
                            UIAvatar(
                                name = previewName,
                                value = previewAvatar,
                                modifier = Modifier.size(sizeDp.dp),
                            )
                        }
                    }
                }
                Surface(
                    color = colors.panel.copy(alpha = 0.94f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, colors.border.copy(alpha = 0.7f)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "拖动滑条实时看效果，头像框变明显也不会挤坏对话气泡～",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.ink,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    )
                }
            }
        }

        Slider(
            value = sizeDp.toFloat(),
            onValueChange = { raw ->
                val snapped = normalizeChatAvatarSizeDp(raw.roundToInt())
                if (snapped != sizeDp) {
                    onUpdateAppearance { it.copy(chatAvatarSizeDp = snapped) }
                }
            },
            valueRange = MIN_CHAT_AVATAR_SIZE_DP.toFloat()..MAX_CHAT_AVATAR_SIZE_DP.toFloat(),
            steps = MAX_CHAT_AVATAR_SIZE_DP - MIN_CHAT_AVATAR_SIZE_DP - 1,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("orbis-chat-avatar-size-slider")
                .semantics {
                    contentDescription = "聊天头像大小，${MIN_CHAT_AVATAR_SIZE_DP} 到 ${MAX_CHAT_AVATAR_SIZE_DP} dp，当前 $sizeDp dp"
                },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(
                27 to "默认 27",
                36 to "清晰 36",
                44 to "醒目 44",
            ).forEach { (preset, label) ->
                FilterChip(
                    selected = sizeDp == preset,
                    onClick = { onUpdateAppearance { it.copy(chatAvatarSizeDp = preset) } },
                    label = { Text(label) },
                )
            }
        }

        Text(
            text = "可调范围 ${MIN_CHAT_AVATAR_SIZE_DP}–${MAX_CHAT_AVATAR_SIZE_DP} dp（头像框会同比例放大）；气泡缩进、引用卡与操作栏会自动同步避让。",
            style = MaterialTheme.typography.bodySmall,
            color = colors.mutedInk,
        )
    }
}
