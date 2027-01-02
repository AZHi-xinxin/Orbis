package me.rerere.rikkahub.ui.pages.orbis.character

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.rikkahub.data.orbis.character.OrbisPetPromptMode
import me.rerere.rikkahub.data.orbis.character.OrbisPetPromptTemplate

internal fun copyOrbisPetCreationPrompt(
    context: Context,
    prompt: String,
    label: String = "Orbis 桌宠制作提示词",
): Boolean {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
    return runCatching {
        cm.setPrimaryClip(ClipData.newPlainText(label, prompt))
        true
    }.getOrDefault(false)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CharacterPetPromptDialog(
    initialCharacterName: String = "",
    onDismiss: () -> Unit,
    onCopied: ((OrbisPetPromptMode) -> Unit)? = null,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(OrbisPetPromptMode.FULL_16_POSES) }
    var characterName by remember(initialCharacterName) {
        mutableStateOf(
            OrbisPetPromptTemplate.normalizeCharacterTitle(
                initialCharacterName.takeUnless { it == "伙伴" || it == "未命名角色" }
            )
        )
    }
    var appearanceNotes by remember { mutableStateOf("") }
    var copiedNotice by remember { mutableStateOf<String?>(null) }

    val promptText = remember(characterName, appearanceNotes, mode) {
        OrbisPetPromptTemplate.buildPrompt(
            characterName = characterName,
            appearanceNotes = appearanceNotes,
            mode = mode,
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp),
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 680.dp)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("AI 制作专属桌宠 · 提示词", style = MaterialTheme.typography.titleLarge)
                Text(
                    "复制后发给支持生图与打包文件的 AI（如 ChatGPT 等），附上一张角色参考图即可生成 Orbis 标准桌宠 ZIP；下载后在「形象衣柜 → ＋ 导入套装到衣柜」或「导入角色包」一键换装。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    OrbisPetPromptMode.entries.forEachIndexed { index, item ->
                        SegmentedButton(
                            selected = mode == item,
                            onClick = {
                                mode = item
                                copiedNotice = null
                            },
                            shape = SegmentedButtonDefaults.itemShape(index, OrbisPetPromptMode.entries.size),
                            modifier = Modifier.testTag("pet-prompt-mode-${item.name}"),
                        ) {
                            Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(
                    mode.shortHint,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                OutlinedTextField(
                    value = characterName,
                    onValueChange = { raw ->
                        characterName = raw.filterNot { it.isISOControl() }.take(24)
                        copiedNotice = null
                    },
                    singleLine = true,
                    label = { Text("角色 / 套装名称（可选，留空可复制后再改）") },
                    placeholder = { Text("如：桑弥 · 黑衬衫") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().testTag("pet-prompt-name-input"),
                )
                OutlinedTextField(
                    value = appearanceNotes,
                    onValueChange = { raw ->
                        appearanceNotes = raw.take(300)
                        copiedNotice = null
                    },
                    minLines = 1,
                    maxLines = 3,
                    label = { Text("穿搭 / 发色 / 小道具补充（可选，留空按参考图）") },
                    placeholder = { Text("如：黑发黑衬衫、微笑时抱着一只小渡鸦") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().testTag("pet-prompt-appearance-input"),
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 120.dp, max = 220.dp),
                ) {
                    Text(
                        text = promptText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                            .testTag("pet-prompt-preview"),
                    )
                }
                copiedNotice?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.9f),
                    ) { Text("关闭") }
                    Button(
                        onClick = {
                            val ok = copyOrbisPetCreationPrompt(context, promptText)
                            if (ok) {
                                copiedNotice = "已复制「${mode.label}」提示词到剪贴板！"
                                onCopied?.invoke(mode)
                            } else {
                                copiedNotice = "复制失败，请稍后重试。"
                            }
                        },
                        modifier = Modifier.weight(1.5f).testTag("pet-prompt-copy-button"),
                    ) { Text("一键复制完整提示词") }
                }
            }
        }
    }
}
