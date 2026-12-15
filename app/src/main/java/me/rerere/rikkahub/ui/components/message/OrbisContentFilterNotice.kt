package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.CONTENT_FILTER_EXECUTED_TOOLS_HINT
import me.rerere.ai.ui.CONTENT_FILTER_NOTICE_TEXT
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.hasContentFilterNotice
import me.rerere.ai.ui.hasExecutedToolsForContentFilterNotice
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02

@Composable
internal fun OrbisContentFilterNotice(
    message: UIMessage,
    modifier: Modifier = Modifier,
) {
    if (!message.hasContentFilterNotice()) return
    val executedTools = message.hasExecutedToolsForContentFilterNotice()
    val containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
    val contentColor = MaterialTheme.colorScheme.onErrorContainer
    val borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .testTag("orbis-content-filter-notice"),
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = HugeIcons.Alert02,
                contentDescription = null,
                modifier = Modifier.padding(top = 1.dp).size(16.dp),
                tint = contentColor,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = CONTENT_FILTER_NOTICE_TEXT,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                )
                if (executedTools) {
                    Text(
                        text = CONTENT_FILTER_EXECUTED_TOOLS_HINT,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.88f),
                    )
                }
            }
        }
    }
}
