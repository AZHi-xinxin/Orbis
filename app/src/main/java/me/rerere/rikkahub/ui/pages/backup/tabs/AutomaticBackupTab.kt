package me.rerere.rikkahub.ui.pages.backup.tabs

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.*
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionDetailCallout
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone
import me.rerere.rikkahub.ui.pages.orbis.OrbisHelpQuestionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisOpaqueSectionCard
import me.rerere.rikkahub.ui.pages.orbis.OrbisQaEntry
import me.rerere.rikkahub.ui.pages.orbis.OrbisQaHelpDialog
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonBorder
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonColors
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date

@Composable
fun AutomaticBackupTab(onRestart: () -> Unit, onConnection: (String) -> Unit, store: SettingsStore = koinInject()) {
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val status by AutoBackupRuntime.status.collectAsStateWithLifecycle()
    val ledger by ContinuousBackup.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = OrbisTheme.colors
    val config = settings.autoBackup
    var notice by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var remote by remember { mutableStateOf(false) }
    var portable by remember { mutableStateOf(false) }
    var versionSource by remember { mutableStateOf<me.rerere.rikkahub.data.datastore.Settings?>(null) }
    var versions by remember { mutableStateOf<List<BackupRestorePoint>>(emptyList()) }
    var restore by remember { mutableStateOf<BackupRestorePoint?>(null) }
    var busyConfig by remember { mutableStateOf(false) }
    var activeQa by remember { mutableStateOf<String?>(null) }

    fun change(next: AutoBackupConfig) {
        if (busyConfig) return
        busyConfig = true
        scope.launch {
            try {
                check(store.update { it.copy(autoBackup = next) })
                notice = "已保存；存档在后台跑，不影响聊天"
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                notice = "设置未保存，原设置保留"
            } finally {
                busyConfig = false
            }
        }
    }

    fun load(useRemote: Boolean, usePortable: Boolean = false) {
        if (loading) return
        loading = true
        remote = useRemote
        portable = usePortable
        versions = emptyList()
        versionSource = settings
        val selected = settings
        scope.launch {
            try {
                versions = AutoBackupRuntime.list(context, useRemote, selected, usePortable)
                notice = if (versions.isEmpty()) "这里还没有可用的存档" else "点右侧「恢复」就能回到对应时间点"
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                notice = "暂时读不到存档，请检查网络或文件夹权限；本机聊天没受影响"
            } finally {
                loading = false
            }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                change(config.copy(archiveDirectoryUri = uri.toString()))
            } catch (_: Exception) {
                notice = "没有拿到文件夹权限，原设置保留"
            }
        }
    }

    fun time(value: Long) = if (value == 0L) "暂无" else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. 本机自动存档
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("让记录有去处", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("后台自动帮你存，不用天天手动备份。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                OrbisHelpQuestionButton("查看本机自动存档说明", onClick = { activeQa = "local" })
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("本机自动存档", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                    Text("默认开启，保留最近 3 个完成版本", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                Switch(config.localEnabled, enabled = !busyConfig, onCheckedChange = { change(config.copy(localEnabled = it)) })
            }
            Text(
                if (config.archiveDirectoryUri != null) "已选手机文件夹留副本，卸载重装也能找回。"
                else "想防误卸载，点下面选一个手机文件夹自动留副本。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedInk,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    enabled = !busyConfig,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busyConfig),
                    onClick = { folderPicker.launch(null) },
                ) { Text(if (config.archiveDirectoryUri == null) "选择手机存档文件夹" else "更换存档文件夹") }
                if (config.archiveDirectoryUri != null) {
                    OutlinedButton(
                        enabled = !busyConfig,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busyConfig),
                        onClick = { change(config.copy(archiveDirectoryUri = null)); versions = emptyList() },
                    ) { Text("解绑") }
                }
            }
        }

        // 2. 云端服务器自动备份
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("你的服务器", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("可选：把存档同步到自己的网盘/VPS，换手机也不怕丢。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                OrbisHelpQuestionButton("查看服务器备份说明", onClick = { activeQa = "server" })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("webdav" to "WebDAV", "s3" to "S3").forEach { (key, label) ->
                    FilterChip(
                        selected = config.target == key,
                        onClick = { if (!busyConfig) { versions = emptyList(); change(config.copy(target = key, enabled = false)) } },
                        label = { Text(label) },
                    )
                }
                OutlinedButton(
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = true),
                    onClick = { onConnection(config.target) },
                ) { Text("填写或检查连接") }
            }
            if (!BackupRecoveryConnection.ready(settings)) {
                Text(
                    "还没填服务器连接：手机本地一样正常存档，填完连接才能自动传云端。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("允许自动上传至已填服务器", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(config.enabled, enabled = !busyConfig, onCheckedChange = { change(config.copy(enabled = it)) })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("允许使用流量网络", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(config.allowMetered, enabled = !busyConfig, onCheckedChange = { change(config.copy(allowMetered = it)) })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("最多保留版本数（当前 ${config.keepVersions} 个）", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                OrbisHelpQuestionButton("查看版本数与密钥说明", onClick = { activeQa = "secrets" })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(3, 7, 14, 30).forEach { count ->
                    FilterChip(
                        selected = config.keepVersions == count,
                        onClick = { change(config.copy(keepVersions = count)) },
                        label = { Text("$count 个") },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("对外副本同时保存连接密钥", style = MaterialTheme.typography.bodyMedium)
                    Text("默认不带密钥更安全；开启后换机免重填 API 密钥", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                Switch(config.includeConnectionSecrets, enabled = !busyConfig, onCheckedChange = { change(config.copy(includeConnectionSecrets = it)) })
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            Text(status.message, style = MaterialTheme.typography.bodySmall, color = colors.ink)
            ContinuousBackup.selected(settings).forEach { (kind, key) ->
                val progress = ledger.targets[key] ?: BackupTargetProgress()
                val name = when (kind) {
                    "local" -> "应用内副本"
                    "folder" -> "自选文件夹"
                    "webdav" -> "当前 WebDAV"
                    else -> "当前 S3"
                }
                Text(
                    "$name：${time(progress.completedAt)}\n${progress.message}${if (ledger.pending(key) && progress.completedAt > 0) " · 有新变化待补存" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedInk,
                )
                if (progress.needsReview) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = true),
                            onClick = { load(kind != "local" && kind != "folder", kind == "folder") },
                        ) { Text("查看原有存档") }
                        OutlinedButton(
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = true),
                            onClick = { scope.launch { ContinuousBackup.allowExisting(context, key) } },
                        ) { Text("继续用当前资料存档") }
                    }
                }
            }
            var backupNowState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
            OrbisActionButton(
                label = if (status.busy) "存档进行中" else "现在存一份",
                enabled = !status.busy && (config.enabled || config.localEnabled),
                tone = OrbisActionTone.PRIMARY,
                state = if (status.busy) OrbisActionState.Working("存档进行中…") else backupNowState,
                onClick = {
                    AutoBackupRuntime.now(context)
                    backupNowState = OrbisActionState.Success("已交给后台", "已交给后台慢慢存，可以安心回去聊天")
                    notice = "已交给后台慢慢存，可以安心回去聊天"
                },
            )
            val controller = config.controllerAssistant
            val workspace = config.controllerWorkspace
            if (controller != null && workspace != null && AiBackupBinding.owns(settings, controller, workspace)) {
                val key = ContinuousBackup.key(config.target, settings)
                val operation by remember(context, controller, key) {
                    AiBackupOperations.observe(context, controller, key)
                }.collectAsStateWithLifecycle(initialValue = "not_checked")
                HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
                Text("AI 协助管理的备份连接", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    when (operation) {
                        "connected_not_a_backup_receipt" -> "连接测试通过（是否已上传成功请看上方时间）。"
                        "checking" -> "正在后台检查连接。"
                        "waiting_for_call_or_reply" -> "已收到恢复请求，等这轮回复或通话结束再处理。"
                        "downloading_and_verifying" -> "正在下载并校验存档，还没动现有资料。"
                        "restore_staged_restart_required" -> "存档已校验准备好，重启应用即可生效。"
                        "timeout_originals_preserved" -> "刚才超时了，原资料完好无损，可稍后再试。"
                        "cancelled_binding_changed", "cancelled_originals_preserved" -> "已取消，原资料完好无损。"
                        "not_completed_check_connection_or_complete_version" -> "没完成，请检查网络或存档文件。"
                        else -> "已绑定当前助手，暂未执行连接检查。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedInk,
                )
                if (operation == "restore_staged_restart_required") {
                    OutlinedButton(
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = true),
                        onClick = {
                            if (me.rerere.rikkahub.service.OrbisVoiceCallRuntime.get(context).callState.value.isActive ||
                                org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>().hasActiveGeneration()
                            ) {
                                notice = "正在回复或通话，先不重启；结束后再点这里完成恢复。"
                            } else {
                                onRestart()
                            }
                        },
                    ) { Text("重启并完成恢复") }
                }
            }
        }

        // 3. 重装后找回
        OrbisOpaqueSectionCard {
            BackupRecoveryActions(settings, store, onNotice = { notice = it }, onRestart = onRestart)
        }

        // 4. 找回历史存档
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("找回存档", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("选一个来源查看历史备份，点「恢复」就能回到那一天。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                OrbisHelpQuestionButton("查看找回存档说明", onClick = { activeQa = "restore" })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    enabled = !loading,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !loading),
                    onClick = { load(false) },
                ) { Text("本机存档") }
                if (config.archiveDirectoryUri != null) {
                    OutlinedButton(
                        enabled = !loading,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !loading),
                        onClick = { load(false, true) },
                    ) { Text("自选文件夹") }
                }
                OutlinedButton(
                    enabled = !loading,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !loading),
                    onClick = { load(true) },
                ) { Text("服务器存档") }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (notice.isNotBlank()) {
                val isErr = notice.contains("未") || notice.contains("暂不能") || notice.contains("暂时读不到") || notice.contains("没有") || notice.contains("失败")
                OrbisActionDetailCallout(
                    state = if (isErr) OrbisActionState.Failure(detail = notice) else OrbisActionState.Success(detail = notice),
                )
            }
            versions.forEach { point ->
                HorizontalDivider(color = colors.border.copy(alpha = 0.45f))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(time(point.createdAt), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "${point.bytes / 1024 / 1024} MB · ${if (point.includesConnectionSecrets) "含连接密钥" else "不含密钥"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedInk,
                        )
                    }
                    OutlinedButton(
                        enabled = !loading,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !loading),
                        onClick = { restore = point },
                    ) { Text("恢复") }
                }
            }
        }
    }

    when (activeQa) {
        "local" -> OrbisQaHelpDialog(
            title = "本机自动存档 · 常见问题",
            items = listOf(
                OrbisQaEntry(
                    "它平时是怎么帮我存的？",
                    "你聊天的每句话本来就实时存在手机里；开启自动存档后，Orbis 还会每隔一段时间在后台自动打包一份完整副本，不用你天天手动点备份，也不会卡聊天。",
                ),
                OrbisQaEntry(
                    "为什么还要再选一个手机文件夹？",
                    "应用自带的存档只能防软件崩溃，如果手机卸载了 Orbis 或清了数据，自带存档也会跟着删掉。自己选一个手机文件夹后，副本存在应用外面，就算卸载重装，重新选同一个文件夹就能找回！",
                ),
                OrbisQaEntry(
                    "需要记恢复密码 / 安全码吗？",
                    "不需要！没有额外密码，直接选文件夹或云端就能恢复。",
                ),
            ),
            onDismiss = { activeQa = null },
        )
        "server" -> OrbisQaHelpDialog(
            title = "云端服务器备份 · 常见问题",
            items = listOf(
                OrbisQaEntry(
                    "WebDAV 和 S3 有什么区别？小白怎么选？",
                    "如果你用坚果云、自己的 NAS/VPS、或 AI 助手帮你搭的私服，一般选 WebDAV 就行；如果你用的是阿里云 OSS、Cloudflare R2、AWS S3 这类对象存储，就选 S3。",
                ),
                OrbisQaEntry(
                    "我聊天到一半会突然卡住去上传吗？",
                    "不会！正在回复或语音通话时只留在本机，等你聊完有空了再悄悄上传；断网或休眠也没事，连上网会自动补传。",
                ),
                OrbisQaEntry(
                    "上传到服务器安全吗？",
                    "存档只传到你自己填的私有地址，不会公开分享。建议填 https:// 开头或内网专网地址（比如 Tailscale），不要用公开网盘目录。",
                ),
            ),
            onDismiss = { activeQa = null },
        )
        "secrets" -> OrbisQaHelpDialog(
            title = "保留版本与密钥 · 常见问题",
            items = listOf(
                OrbisQaEntry(
                    "版本数选几个合适？",
                    "一般选 3 个或 7 个就够用，超出的最老版本会自动清理省空间。如果你的 WebDAV 支持安全覆盖扩展，云端会只留最新一份省体积，上传中途断网也不会弄坏上一份。",
                ),
                OrbisQaEntry(
                    "「对外副本同时保存连接密钥」要不要开？",
                    "关闭（默认）：更安全，备份文件里不带你的 API 密钥，万一备份漏出去别人也刷不了你的额度；换手机恢复后重新填一下密钥即可。\n开启：换手机恢复完直接能聊不用重填密钥，但一定要把备份存在自己私密的文件夹或私有服务器里！",
                ),
            ),
            onDismiss = { activeQa = null },
        )
        "restore" -> OrbisQaHelpDialog(
            title = "找回历史存档 · 常见问题",
            items = listOf(
                OrbisQaEntry(
                    "恢复存档会直接删掉我现在手机里的东西吗？",
                    "恢复前会先把选中的备份完整下载并校验，没问题才会在重启后生效；而且你当前被替换掉的旧数据会另留一份在本机恢复前目录里，防止误操作。",
                ),
                OrbisQaEntry(
                    "恢复时正在通话或回复怎么办？",
                    "放心，不会强行打断；恢复会先暂存好，等你结束通话或聊完这句再重开 App 就会生效。",
                ),
            ),
            onDismiss = { activeQa = null },
        )
    }

    restore?.let { point ->
        AlertDialog(
            onDismissRequest = { restore = null },
            title = { Text("恢复这个存档版本？") },
            text = {
                Text("会先校验内容没损坏，重启后把聊天、设置和学习/宠物等记录回到所选时间点（不用安全码，原数据会留一份本机恢复前备份）。请先结束语音通话和正在生成的回复。")
            },
            confirmButton = {
                TextButton(onClick = {
                    restore = null
                    loading = true
                    scope.launch {
                        try {
                            AutoBackupRuntime.stage(context, point, remote, versionSource, portable)
                            if (me.rerere.rikkahub.service.OrbisVoiceCallRuntime.get(context).callState.value.isActive ||
                                org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.service.ChatService>().hasActiveGeneration()
                            ) {
                                notice = "恢复已准备好；不打断当前回复或通话，结束后重新打开应用即可生效。"
                            } else {
                                onRestart()
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Exception) {
                            notice = "恢复没准备好，现有数据完好未动。请检查网络或手机剩余空间。"
                        } finally {
                            loading = false
                        }
                    }
                }) { Text("校验并准备恢复") }
            },
            dismissButton = { TextButton(onClick = { restore = null }) { Text("取消") } },
        )
    }
}
