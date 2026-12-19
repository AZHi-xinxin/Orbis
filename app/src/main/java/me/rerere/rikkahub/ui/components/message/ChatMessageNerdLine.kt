package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.presentMessageUsage
import me.rerere.rikkahub.data.model.MessageUsagePresentation
import me.rerere.rikkahub.ui.context.LocalSettings
import java.time.Duration

@Composable
internal fun rememberMessageUsagePresentation(message: UIMessage): MessageUsagePresentation? =
    remember(message.usage, message.turnUsage, message.createdAt, message.finishedAt) {
        val millis = message.finishedAt?.let { finished ->
            runCatching { Duration.between(message.createdAt.toJavaLocalDateTime(), finished.toJavaLocalDateTime()).toMillis() }.getOrNull()
        }
        presentMessageUsage(message.usage, millis, message.turnUsage)
    }

@Composable
internal fun OrbisMessageUsageDialog(
    presentation: MessageUsagePresentation,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("用量记录") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { MessageUsageDetails(presentation) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

/** A plain-language summary, with optional detail. The persisted display switch never deletes usage. */
@Composable
fun ChatMessageNerdLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    compact: Boolean = false,
) {
    val settings = LocalSettings.current.displaySetting
    var expanded by rememberSaveable(message.id.toString()) { mutableStateOf(false) }
    val presentation = rememberMessageUsagePresentation(message)
    if (!settings.showTokenUsage || presentation == null) return

    if (compact) {
        // Share the action FlowRow instead of reserving another full-height footer.
        // It wraps as one intact touch target on narrow/large-text screens.
        Box(modifier.clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClickLabel = "展开用量记录") { expanded = true }
            .semantics { contentDescription = presentation.summary }
            .heightIn(min = 48.dp).widthIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center) {
            Text("用量", fontSize = 11.sp, lineHeight = 17.sp, color = color)
        }
        if (expanded) OrbisMessageUsageDialog(presentation = presentation, onDismiss = { expanded = false })
        return
    }

    Column(modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClickLabel = if (expanded) "收起用量记录" else "展开用量记录") { expanded = !expanded }
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .heightIn(min = 48.dp).padding(horizontal = 5.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(presentation.summary, fontSize = 11.sp, lineHeight = 17.sp,
                    color = color, modifier = Modifier.weight(1f))
                Text(if (expanded) "收起" else "展开", fontSize = 10.sp, lineHeight = 15.sp, color = color)
            }
        }
        if (expanded) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))) {
                MessageUsageDetails(presentation, color)
            }
        }
    }
}

@Composable
private fun MessageUsageDetails(presentation: MessageUsagePresentation,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        presentation.details.forEach { detail ->
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(detail.label, fontSize = 11.sp, lineHeight = 16.sp,
                    color = color, fontWeight = FontWeight.SemiBold)
                Text(detail.value, fontSize = 12.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurface)
            }
        }
        Text("显示开关在 设置→外观与显示→消息用量记录",
            fontSize = 11.sp, lineHeight = 18.sp, color = color)
    }
}
