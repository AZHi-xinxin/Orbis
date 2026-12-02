package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart

@Composable
internal fun OrbisAudioObservation(audio: UIMessagePart.Audio) {
    val view = remember(audio.metadata) { audio.audioObservationPresentation() } ?: return
    var expanded by remember(audio.url) { mutableStateOf(false) }
    Column(Modifier.testTag("audio-observation"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(view.statusText, style = MaterialTheme.typography.labelSmall)
        view.observation?.takeIf(String::isNotBlank)?.let { observed ->
            SelectionContainer {
                Text(observed, style = MaterialTheme.typography.bodySmall,
                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }
        }
        if (view.observation != null || !view.transcript.isNullOrBlank()) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("audio-observation-details")) {
                Text(if (expanded) "收起原声分析详情" else "原声分析详情")
            }
            if (expanded) {
                Text("声音观察不是已证实的情绪或身体原因；未使用聊天或 ST 人格。", style = MaterialTheme.typography.bodySmall)
                view.transcript?.takeIf(String::isNotBlank)?.let {
                    Text("原声模型转写（未替换原文字）", style = MaterialTheme.typography.labelSmall)
                    SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
