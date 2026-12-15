package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.ombre.OMBRE_RUNTIME_ENTRY_ENABLED
import me.rerere.rikkahub.data.orbis.ombre.OmbreRuntimeHost
import me.rerere.rikkahub.data.orbis.ombre.OmbreRuntimeState
import me.rerere.rikkahub.data.orbis.st.StRuntimeHost
import me.rerere.rikkahub.data.orbis.st.StRuntimeState
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceServicePreset
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceServicePresetStore
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceSessionHost
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.workspace.WorkspaceSessionScope
import me.rerere.workspace.WorkspaceSessionState
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject

internal data class OrbisWorkspaceServiceQuickHandle(
    val totalActive: Int,
    val openSheet: () -> Unit,
)

@Composable
internal fun rememberOrbisWorkspaceServiceQuickHandle(
    assistant: Assistant,
    onOpenWorkspaceDetail: (() -> Unit)? = null,
): OrbisWorkspaceServiceQuickHandle? {
    val workspaceId = assistant.workspaceId?.toString() ?: return null
    val context = LocalContext.current
    val workspaceRepo = koinInject<WorkspaceRepository>()
    val sessionHost = remember(context) { WorkspaceSessionHost.get(context) }
    val stHost = remember(context) { StRuntimeHost.get(context) }
    val ombreHost = remember(context) { OmbreRuntimeHost.get(context) }

    var workspace by remember(workspaceId) { mutableStateOf<WorkspaceEntity?>(null) }
    LaunchedEffect(workspaceId) {
        workspace = runCatching { workspaceRepo.getById(workspaceId) }.getOrNull()
    }
    val ws = workspace ?: return null

    val sessionRev by sessionHost.changes.collectAsStateWithLifecycle()
    val stStates by stHost.states.collectAsStateWithLifecycle()
    val ombreStates by ombreHost.states.collectAsStateWithLifecycle()

    var activeSessions by remember(ws.root) { mutableIntStateOf(0) }
    LaunchedEffect(ws.root, sessionRev) {
        activeSessions = runCatching {
            withContext(Dispatchers.IO) { sessionHost.sessions.humanList(ws.root).count { it.active } }
        }.getOrDefault(0)
    }
    val stActive = (stStates[ws.root] ?: StRuntimeState()).active
    val ombreActive = OMBRE_RUNTIME_ENTRY_ENABLED && (ombreStates[ws.root] ?: OmbreRuntimeState()).active
    val totalActive = activeSessions + (if (stActive) 1 else 0) + (if (ombreActive) 1 else 0)

    var sheetOpen by remember(ws.root) { mutableStateOf(false) }

    if (sheetOpen) {
        OrbisWorkspaceServiceQuickSheet(
            assistant = assistant,
            workspace = ws,
            onDismiss = { sheetOpen = false },
            onOpenWorkspaceDetail = onOpenWorkspaceDetail?.let { open ->
                {
                    sheetOpen = false
                    open()
                }
            },
        )
    }

    return OrbisWorkspaceServiceQuickHandle(
        totalActive = totalActive,
        openSheet = { sheetOpen = true },
    )
}

@Composable
internal fun OrbisWorkspaceServiceQuickPill(
    assistant: Assistant,
    onOpenWorkspaceDetail: (() -> Unit)? = null,
) {
    val handle = rememberOrbisWorkspaceServiceQuickHandle(assistant, onOpenWorkspaceDetail) ?: return
    OrbisInputPill(
        label = if (handle.totalActive > 0) "服务 · ${handle.totalActive}" else "后台服务",
        icon = HugeIcons.Codesandbox,
        onClick = handle.openSheet,
        active = handle.totalActive > 0,
        maxWidth = 140.dp,
        modifier = Modifier.testTag("orbis-workspace-services-pill"),
    )
}

@Composable
internal fun OrbisWorkspaceServiceQuickSheet(
    assistant: Assistant,
    workspace: WorkspaceEntity,
    onDismiss: () -> Unit,
    onOpenWorkspaceDetail: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val sessionHost = remember(context) { WorkspaceSessionHost.get(context) }
    val presetStore = remember(context) { WorkspaceServicePresetStore.get(context) }
    val stHost = remember(context) { StRuntimeHost.get(context) }
    val ombreHost = remember(context) { OmbreRuntimeHost.get(context) }

    val sessionRev by sessionHost.changes.collectAsStateWithLifecycle()
    val presetRev by presetStore.changes.collectAsStateWithLifecycle()
    val stStates by stHost.states.collectAsStateWithLifecycle()
    val ombreStates by ombreHost.states.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var sessionsEnabled by remember(workspace.root) { mutableStateOf(sessionHost.enabled(workspace.root)) }
    var sessions by remember(workspace.root) { mutableStateOf(emptyList<WorkspaceSessionState>()) }
    var presets by remember(workspace.root) { mutableStateOf(emptyList<WorkspaceServicePreset>()) }
    var expandedLogId by remember(workspace.root) { mutableStateOf<String?>(null) }
    var logText by remember(workspace.root) { mutableStateOf("") }
    var notice by remember(workspace.root) { mutableStateOf<String?>(null) }
    var editingPreset by remember(workspace.root) { mutableStateOf<WorkspaceServicePreset?>(null) }
    var addingPreset by remember(workspace.root) { mutableStateOf(false) }

    LaunchedEffect(workspace.root, sessionRev) {
        sessionsEnabled = withContext(Dispatchers.IO) { sessionHost.enabled(workspace.root) }
        sessions = runCatching {
            withContext(Dispatchers.IO) { sessionHost.sessions.humanList(workspace.root) }
        }.getOrDefault(emptyList())
    }
    LaunchedEffect(workspace.root, presetRev) {
        presets = runCatching {
            withContext(Dispatchers.IO) { presetStore.list(workspace.root) }
        }.getOrDefault(emptyList())
    }
    LaunchedEffect(expandedLogId, sessionRev) {
        val id = expandedLogId ?: return@LaunchedEffect
        logText = runCatching {
            withContext(Dispatchers.IO) { sessionHost.sessions.humanReadTail(workspace.root, id, 6144) }
        }.getOrElse { "（暂无可读取输出）" }
    }

    val stState = stStates[workspace.root] ?: StRuntimeState()
    val stEnabled = remember(workspace.root, stStates) { stHost.enabled(workspace.root) }
    val stSaved = remember(workspace.root, stStates) { stHost.saved(workspace.root) }

    val ombreState = ombreStates[workspace.root] ?: OmbreRuntimeState()
    val ombreEnabled = remember(workspace.root, ombreStates) { ombreHost.enabled(workspace.root) }
    val ombreSaved = remember(workspace.root, ombreStates) { ombreHost.saved(workspace.root) }
    val rootfsReady = workspace.shellStatus == WorkspaceShellStatus.READY.name

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("工作区后台服务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${workspace.name.ifBlank { "当前工作区" }} · " +
                            if (rootfsReady) "Linux 环境就绪" else "请先在工作区安装 Rootfs",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (onOpenWorkspaceDetail != null) {
                    TextButton(onClick = onOpenWorkspaceDetail) { Text("工作区详情") }
                }
            }

            notice?.let {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                }
            }

            // 1. Hosted ST & OmbreBrain services (shown if enabled or configured or active)
            if (stSaved.spec != null || stState.active || stEnabled) {
                ServiceStatusRow(
                    title = "ST 持续运行",
                    subtitle = when (stState.phase) {
                        "ready" -> "运行中 · 本地健康检查通过"
                        "starting" -> "启动中…"
                        "unhealthy" -> "进程仍在 · 健康检查未通过"
                        "stopping" -> "正在停止…"
                        "failed" -> "异常退出 · ${stState.code.orEmpty()}"
                        else -> if (stSaved.spec != null) "已配置 · 未运行" else "等待 AI 首次登记实例"
                    },
                    active = stState.active,
                    canStart = stEnabled && !stState.active && stSaved.spec != null && rootfsReady,
                    onStart = {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { stHost.restartSaved(workspace.root) } }
                                .onFailure { notice = "ST 启动失败，请确认 Rootfs 和实例文件仍在。" }
                        }
                    },
                    onStop = { stHost.stop(workspace.root) },
                )
            }
            if (OMBRE_RUNTIME_ENTRY_ENABLED && (ombreSaved.spec != null || ombreState.active || ombreEnabled)) {
                ServiceStatusRow(
                    title = "OmbreBrain 持续运行",
                    subtitle = when (ombreState.phase) {
                        "ready" -> "运行中 · 本地健康检查通过"
                        "starting" -> "启动中…"
                        "stopping" -> "正在停止…"
                        "failed" -> "异常退出 · ${ombreState.code.orEmpty()}"
                        else -> if (ombreSaved.spec != null) "已配置 · 未运行" else "等待 AI 首次登记实例"
                    },
                    active = ombreState.active,
                    canStart = ombreEnabled && !ombreState.active && ombreSaved.spec != null && rootfsReady,
                    onStart = {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { ombreHost.restartSaved(workspace.root) } }
                                .onFailure { notice = "OmbreBrain 启动失败，请检查工作区实例。" }
                        }
                    },
                    onStop = { ombreHost.stop(workspace.root) },
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // 2. Persistent sessions master switch & active list
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("工作区持续会话（最多 4 个）", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "支持自建小后端/脚本在离开聊天页后继续运行（需允许 Orbis 通知）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = sessionsEnabled,
                    onCheckedChange = { value ->
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { sessionHost.setEnabled(workspace.root, value) } }
                                .onSuccess { sessionsEnabled = value; notice = null }
                                .onFailure { notice = "保存开关失败，请重试。" }
                        }
                    },
                )
            }

            val activeList = sessions.filter { it.active }
            if (activeList.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("运行中（${activeList.size}）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    TextButton(onClick = { scope.launch(Dispatchers.IO) { sessionHost.sessions.stopRoot(workspace.root) } }) {
                        Text("全部停止")
                    }
                }
                activeList.forEach { session ->
                    val label = sessionHost.labelForSession(session.id) ?: "持续会话 ${session.id.take(8)}"
                    val isExpanded = expandedLogId == session.id
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF2E9E5B)))
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        when (session.phase) {
                                            "pending", "starting" -> "正在启动…"
                                            "stopping" -> "正在停止…"
                                            else -> "运行中 · ${session.id.take(8)}"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { expandedLogId = if (isExpanded) null else session.id }) {
                                    Text(if (isExpanded) "收起日志" else "日志")
                                }
                                TextButton(onClick = { scope.launch(Dispatchers.IO) { sessionHost.sessions.humanStop(workspace.root, session.id) } }) {
                                    Text("停止", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            if (isExpanded) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp, max = 180.dp),
                                ) {
                                    Text(
                                        text = logText.ifBlank { "（暂无输出）" },
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        modifier = Modifier.verticalScroll(rememberScrollState()).padding(8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Saved custom background service presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("自定义后台服务预设", style = MaterialTheme.typography.titleSmall)
                FilledTonalButton(
                    onClick = { addingPreset = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) { Text("＋ 新建预设", fontSize = 12.sp) }
            }

            if (presets.isEmpty()) {
                Text(
                    "把常用的启动命令（如本地脚本、Python/Node 小后端）存成预设，以后在聊天页点一下就能启停，不用每次让 AI 现敲命令。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                presets.forEach { preset ->
                    val runningSessionId = sessionHost.activeSessionForPreset(workspace.root, preset.id)
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(preset.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${preset.cwd}  $ ${preset.command}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (runningSessionId != null) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                sessionHost.sessions.humanStop(workspace.root, runningSessionId)
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) { Text("停止", color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                                } else {
                                    Button(
                                        enabled = sessionsEnabled && rootfsReady,
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    withContext(Dispatchers.IO) {
                                                        sessionHost.startPreset(
                                                            WorkspaceSessionScope(assistant.id.toString(), workspace.id, workspace.root),
                                                            preset,
                                                        )
                                                    }
                                                }.onSuccess {
                                                    notice = "已发起启动「${preset.name}」，可展开日志查看输出。"
                                                }.onFailure { err ->
                                                    notice = when (err.message) {
                                                        "workspace_session_limit" -> "已达单工作区 4 个持续会话上限，请先停止不需要的会话。"
                                                        "workspace_session_disabled_or_unbound" -> "请先打开上方「工作区持续会话」开关。"
                                                        else -> "启动「${preset.name}」失败，请检查 Rootfs 与命令。"
                                                    }
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    ) { Text("启动", fontSize = 12.sp) }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    "编辑",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.clickable(role = Role.Button) { editingPreset = preset }.padding(vertical = 2.dp),
                                )
                                Text(
                                    "删除",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.clickable(role = Role.Button) {
                                        scope.launch(Dispatchers.IO) { presetStore.delete(workspace.root, preset.id) }
                                    }.padding(vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }

    if (addingPreset || editingPreset != null) {
        WorkspaceServicePresetDialog(
            initial = editingPreset,
            onDismiss = { addingPreset = false; editingPreset = null },
            onSave = { name, command, cwd ->
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            presetStore.save(workspace.root, name, command, cwd, editingPreset?.id)
                        }
                    }.onSuccess {
                        addingPreset = false
                        editingPreset = null
                        notice = "已保存预设「${it.name}」。"
                    }.onFailure {
                        notice = "预设保存失败：请填写名称、命令和以 / 开头的工作目录。"
                    }
                }
            },
        )
    }
}

@Composable
private fun ServiceStatusRow(
    title: String,
    subtitle: String,
    active: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(if (active) Color(0xFF2E9E5B) else MaterialTheme.colorScheme.outlineVariant),
            )
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (active) {
                OutlinedButton(onClick = onStop, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    Text("停止", fontSize = 12.sp)
                }
            } else {
                Button(enabled = canStart, onClick = onStart, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    Text("启动", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceServicePresetDialog(
    initial: WorkspaceServicePreset?,
    onDismiss: () -> Unit,
    onSave: (name: String, command: String, cwd: String) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var command by remember(initial) { mutableStateOf(initial?.command.orEmpty()) }
    var cwd by remember(initial) { mutableStateOf(initial?.cwd ?: "/workspace") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "新建后台服务预设" else "编辑后台服务预设") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 60) name = it },
                    label = { Text("名称") },
                    placeholder = { Text("例如：本地文档小服务") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cwd,
                    onValueChange = { cwd = it },
                    label = { Text("工作目录") },
                    placeholder = { Text("/workspace") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = { Text("启动命令") },
                    placeholder = { Text("例如：python3 -m http.server 8080") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && command.isNotBlank() && cwd.trim().startsWith("/"),
                onClick = { onSave(name.trim(), command.trim(), cwd.trim()) },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
