package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.datastore.isValidHostUserAddress

/** Local draft only. Saving uses the dedicated persisted update, not a whole settings snapshot. */
@Composable
internal fun OrbisHostUserAddressSetting(address: String, onSave: (String) -> Unit) {
    var draft by remember(address) { mutableStateOf(address) }
    var rejected by remember(address) { mutableStateOf(false) }
    val invalid = rejected || !isValidHostUserAddress(draft)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                rejected = !isValidHostUserAddress(it)
                if (!rejected) draft = it
            },
            label = { Text("系统注入称呼") },
            placeholder = { Text("例如：昕昕；留空使用原称呼") },
            singleLine = true,
            isError = invalid,
            supportingText = {
                Text(if (invalid) "最多 80 个字，不能包含换行或控制字符；本次无效输入未保存。"
                    else "${draft.codePointCount(0, draft.length)} / 80 字")
            },
            modifier = Modifier.fillMaxWidth().testTag("orbis-host-user-address"),
        )
        Text("提示预览：（${draft.trim().ifBlank { "人类" }}已读）",
            style = MaterialTheme.typography.bodySmall, color = OrbisTheme.colors.mutedInk)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { if (!invalid) { draft = draft.trim(); onSave(draft) } },
                enabled = draft != address && !invalid,
                modifier = Modifier.testTag("orbis-host-user-address-save")) { Text("保存称呼") }
            TextButton(onClick = { draft = address; rejected = false },
                enabled = draft != address || rejected,
                modifier = Modifier.testTag("orbis-host-user-address-cancel")) { Text("取消修改") }
        }
        Text("所有 AI 共用，保存后用于后续系统提示。留空并保存可恢复原称呼；显示昵称、已有聊天和原声分析称呼保持各自设置。",
            style = MaterialTheme.typography.bodySmall, color = OrbisTheme.colors.mutedInk)
    }
}
