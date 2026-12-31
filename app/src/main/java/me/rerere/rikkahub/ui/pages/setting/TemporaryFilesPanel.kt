package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.TemporaryFileCleanup
import me.rerere.rikkahub.data.files.TemporaryFileKind
import me.rerere.rikkahub.data.files.TemporaryFilePreview
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionDetailCallout
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone
import me.rerere.rikkahub.utils.fileSizeToString

@Composable
internal fun TemporaryFilesPanel(
    cleanup: TemporaryFileCleanup,
    onCleaningChanged: (Boolean) -> Unit = {},
    onCleaned: () -> Unit = {},
) {
    var preview by remember(cleanup) { mutableStateOf<TemporaryFilePreview?>(null) }
    var scanning by remember { mutableStateOf(true) }
    var cleaning by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf(TemporaryFileKind.entries.toSet()) }
    var pending by remember { mutableStateOf<Pair<TemporaryFilePreview, Set<TemporaryFileKind>>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeError by remember { mutableStateOf(false) }
    var rescanState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(cleanup, revision) {
        scanning = true
        preview = null
        try {
            preview = withContext(Dispatchers.IO) { cleanup.scan { coroutineContext.ensureActive() } }
            if (revision > 0) rescanState = OrbisActionState.Success("已更新")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            noticeError = true
            notice = "未能完成扫描，尚未删除文件；可以重新扫描。"
            rescanState = OrbisActionState.Failure("扫描失败")
        }
        finally { scanning = false }
    }
    Column(Modifier.fillMaxWidth().testTag("temporary-files-panel").padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("安全自清理（临时与中断残留）", style = MaterialTheme.typography.titleLarge)
        Text("只清理超过 24 小时的备份/导入临时文件、中断打包目录、无完成标记的孤立未完成本机存档，以及内容完全重复的旧修复备份（每组至少留一份）。",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("当前聊天、头像壁纸、完整正式自动存档和 AI 工作区绝对不会在这里删除。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (scanning) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在核对文件与重复备份…", Modifier.testTag("temporary-files-scanning"))
        }
        preview?.let { result ->
            for (kind in TemporaryFileKind.entries) {
                val kinds = setOf(kind)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = kind in selected, enabled = !cleaning && !scanning && result.count(kinds) > 0,
                        modifier = Modifier.testTag("temporary-files-${kind.name}"),
                        onCheckedChange = { checked -> selected = if (checked) selected + kind else selected - kind })
                    Column(Modifier.weight(1f)) {
                        Text(when (kind) {
                            TemporaryFileKind.BACKUP_TRANSFER -> "备份与导入临时文件"
                            TemporaryFileKind.STAGING_DIRECTORY -> "中断残留的打包临时目录"
                            TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> "未完成的孤立本机存档"
                            TemporaryFileKind.DUPLICATE_REPAIR -> "重复的旧修复备份"
                        })
                        Text(
                            when (kind) {
                                TemporaryFileKind.STAGING_DIRECTORY -> "${result.count(kinds)} 个目录 · ${result.bytes(kinds).fileSizeToString()}"
                                TemporaryFileKind.ORPHAN_LOCAL_BACKUP -> "${result.count(kinds)} 个残留 · ${result.bytes(kinds).fileSizeToString()}（无完成标记，不删正式存档）"
                                else -> "${result.count(kinds)} 个 · ${result.bytes(kinds).fileSizeToString()}"
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            if (result.candidates.isEmpty()) Text("没有符合条件的临时文件。", Modifier.testTag("temporary-files-empty"))
            else Text("选中 ${result.count(selected)} 个，约 ${result.bytes(selected).fileSizeToString()}",
                modifier = Modifier.testTag("temporary-files-total"), style = MaterialTheme.typography.titleMedium)
            Button(enabled = !cleaning && !scanning && result.count(selected) > 0,
                modifier = Modifier.fillMaxWidth().testTag("temporary-files-clean"),
                onClick = { pending = result to selected.toSet() }) {
                Text(if (cleaning) "正在清理…" else "清理选中项目")
            }
        }
        notice?.let { msg ->
            OrbisActionDetailCallout(
                state = if (noticeError) OrbisActionState.Failure(detail = msg) else OrbisActionState.Success(detail = msg),
                modifier = Modifier.testTag("temporary-files-notice"),
            )
        }
        OrbisActionButton(
            label = "重新扫描",
            enabled = !scanning && !cleaning,
            tone = OrbisActionTone.SUBTLE,
            state = if (scanning && revision > 0) OrbisActionState.Working("扫描中…") else rescanState,
            onClick = { notice = null; noticeError = false; rescanState = OrbisActionState.Working("扫描中…"); revision++ },
        )
    }
    pending?.let { (snapshot, kinds) ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text("清理这 ${snapshot.count(kinds)} 个临时文件？") },
            text = { Text("约 ${snapshot.bytes(kinds).fileSizeToString()}。这些临时副本将被删除；重复旧备份每组保留一份。正式自动存档和当前聊天保持原样。") },
            dismissButton = { TextButton(onClick = { pending = null }, modifier = Modifier.testTag("temporary-files-cancel")) { Text("取消") } },
            confirmButton = { TextButton(modifier = Modifier.testTag("temporary-files-confirm"), onClick = {
                if (!cleaning) {
                    pending = null; cleaning = true; onCleaningChanged(true)
                    scope.launch {
                        try {
                            val receipt = withContext(Dispatchers.IO) { cleanup.clean(snapshot, kinds) { coroutineContext.ensureActive() } }
                            noticeError = false
                            notice = "已清理 ${receipt.deleted} 个，约 ${receipt.bytes.fileSizeToString()}。" +
                                if (receipt.backupBusy) "正在备份，剩余文件保留，请完成后重试。"
                                else if (receipt.skipped > 0) "${receipt.skipped} 个文件已变化或未能删除，已跳过。" else "其余文件保持原样。"
                            if (receipt.deleted > 0) onCleaned()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { noticeError = true; notice = "清理已停止，剩余文件保留；重新扫描可查看当前占用。" }
                        finally { cleaning = false; onCleaningChanged(false); revision++ }
                    }
                }
            }) { Text("确认清理") } })
    }
}
