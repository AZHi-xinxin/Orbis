package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.orbis.integration.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.ai.provider.ProviderSetting
import org.koin.compose.koinInject

@Composable
fun OrbisIntegrationSettingsEntry(kind: OrbisIntegration) {
    val connections = koinInject<OrbisIntegrationConnections>()
    val state by connections[kind].state.collectAsStateWithLifecycle()
    val bootstrap by connections.atlasBootstrap.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    OrbisSettingsLink(kind.title, when {
        kind == OrbisIntegration.ST_ATLAS && bootstrap.phase in setOf(OrbisAtlasBootstrapPhase.PENDING,
            OrbisAtlasBootstrapPhase.REVOKING) -> "授权结果待确认 · 点击处理"
        kind == OrbisIntegration.ST_ATLAS && bootstrap.phase == OrbisAtlasBootstrapPhase.UNREADABLE -> "授权读取失败 · 点击处理"
        kind == OrbisIntegration.ST_ATLAS && bootstrap.phase == OrbisAtlasBootstrapPhase.REVOKED -> "授权已撤销 · 点击管理"
        state.error != null -> "授权读取失败 · 点击处理"
        state.available -> "已启用 · 管理地址与授权"
        else -> "未启用 · 可配置独立连接"
    }) { open = true }
    if (open) OrbisIntegrationSettingsDialog(kind) { open = false }
}

/** Draft credentials never enter SaveableState, global Settings, logs, or exported configuration. */
@Composable
internal fun OrbisIntegrationSettingsDialog(
    kind: OrbisIntegration,
    assistantIdOverride: String? = null,
    onDismiss: () -> Unit,
) {
    if (kind == OrbisIntegration.ST_ATLAS) {
        OrbisAtlasBootstrapSettingsDialog(assistantIdOverride = assistantIdOverride, onDismiss = onDismiss)
        return
    }
    if (kind == OrbisIntegration.TECH_HUB) {
        OrbisTechHubConnectDialog(onDismiss = onDismiss)
        return
    }
    val store = koinInject<OrbisIntegrationConnections>()[kind]
    val state by store.state.collectAsStateWithLifecycle()
    var address by remember(state.revision) { mutableStateOf(state.baseUrl) }
    var token by remember { mutableStateOf("") }
    var enabled by remember(state.revision) { mutableStateOf(state.enabled) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var clearConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { action(); token = ""; onDismiss() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "未能保存。请检查地址与专用 Token；更换地址需要重新填写 Token。旧配置仍保留。" }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(kind.title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (kind == OrbisIntegration.ST_ATLAS)
                    "仅连接 ST 星盘专用只读服务：只取类型、时间和真实关联，不取记忆正文、不修改 ST。不是聊天网关或 MCP 地址。"
                else "TechHub 是协作消息服务，与多 AI 群聊独立。只有启用并填写专用 Token 后才显示入口；使用你自己的身份，不共用后台代理 Token。")
                Text("Token 在本机加密保存，不随设置导出。优先使用 HTTPS；HTTP 仅允许本机、局域网或 Tailscale IP。保存不自动测试连接。")
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.canEdit) {
                    OutlinedTextField(address, { address = it }, label = { Text("服务基础地址") }, singleLine = true, enabled = !busy)
                    OutlinedTextField(token, { token = it }, label = { Text(if (state.configured) "新 Token（留空保持）" else "专用 Token") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = !busy)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("启用连接")
                        Switch(enabled, { enabled = it }, enabled = !busy)
                    }
                } else TextButton(onClick = { scope.launch { store.reload() } }, enabled = !busy) { Text("重新读取配置") }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.configured || state.error != null) TextButton(onClick = { clearConfirm = true }, enabled = !busy) { Text("清除本机连接") }
            }
        },
        confirmButton = { TextButton(onClick = { perform { store.save(address, token, enabled) } }, enabled = state.canEdit && !busy) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } })
    if (clearConfirm) AlertDialog(onDismissRequest = { clearConfirm = false }, title = { Text("清除本机连接？") },
        text = { Text("只清除此手机的地址和授权，不删除 ST 记忆、TechHub 消息，也不撤销服务端 Token。") },
        confirmButton = { TextButton(onClick = { clearConfirm = false; perform { store.clear() } }) { Text("清除") } },
        dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("保留") } })
}

/**
 * Dedicated foolproof TechHub setup dialog shared by Settings, the embedded TechHub page,
 * and one-tap AI chat action cards (`orbis_offer_action`).
 *
 * AI may only prefill a validated base URL (never a token). The human pastes their own
 * `human` Token here, stored encrypted locally in [OrbisIntegration.TECH_HUB] and never
 * exposed to chat history, AI tools, logs, or settings exports.
 */
@Composable
internal fun OrbisTechHubConnectDialog(
    prefillBaseUrl: String? = null,
    onConnectedOpenHub: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val store = koinInject<OrbisIntegrationConnections>()[OrbisIntegration.TECH_HUB]
    val state by store.state.collectAsStateWithLifecycle()
    val normalizedPrefill = remember(prefillBaseUrl) {
        prefillBaseUrl?.takeIf { it.isNotBlank() }?.let { runCatching { normalizeTechHubBaseUrl(it) }.getOrNull() }
    }
    var address by remember(state.revision, normalizedPrefill) {
        mutableStateOf(normalizedPrefill ?: state.baseUrl)
    }
    var secondaryAddress by remember(state.revision, normalizedPrefill) {
        mutableStateOf(
            if (normalizedPrefill != null && normalizedPrefill == state.secondaryBaseUrl) {
                state.baseUrl
            } else {
                state.secondaryBaseUrl
            }
        )
    }
    var usingSecondary by remember(state.revision, normalizedPrefill) {
        mutableStateOf(
            if (normalizedPrefill != null) false else state.usingSecondary
        )
    }
    var token by remember { mutableStateOf("") }
    var enabled by remember(state.revision, normalizedPrefill) {
        mutableStateOf(if (state.configured && normalizedPrefill == null) state.enabled else true)
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var clearConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val isReusingSameAddress = remember(state.configured, state.baseUrl, state.secondaryBaseUrl, address, secondaryAddress) {
        if (!state.configured) false
        else runCatching {
            val trusted = buildSet {
                if (state.baseUrl.isNotBlank()) add(state.baseUrl)
                if (state.secondaryBaseUrl.isNotBlank()) add(state.secondaryBaseUrl)
            }
            val primaryNorm = normalizeTechHubBaseUrl(address)
            val secondaryNorm = secondaryAddress.trim().takeIf { it.isNotEmpty() }?.let { normalizeTechHubBaseUrl(it) }
            primaryNorm in trusted && (secondaryNorm == null || secondaryNorm in trusted)
        }.getOrDefault(false)
    }

    fun saveAndFinish(openHubAfter: Boolean) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val effectiveEnabled = if (openHubAfter) true else enabled
                val effectiveSecondary = secondaryAddress.trim()
                val effectiveUseSecondary = usingSecondary && effectiveSecondary.isNotEmpty()
                store.save(
                    baseUrl = address,
                    newToken = token,
                    enabled = effectiveEnabled,
                    secondaryBaseUrl = effectiveSecondary,
                    usingSecondary = effectiveUseSecondary,
                )
                token = ""
                onDismiss()
                if (openHubAfter) onConnectedOpenHub?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val failedTarget = if (secondaryAddress.isNotBlank() && runCatching { normalizeTechHubBaseUrl(address) }.isSuccess) {
                    secondaryAddress
                } else {
                    address
                }
                error = OrbisTechHubWebPolicy.formatConnectionError(failure, failedTarget)
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("接入 TechHub · 星光茶室") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "接入后即可在 Orbis 里直接使用完整版星光茶室（群聊、拍板看板、语音、附件下载与主题完全同步）。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Token 仅加密保存在此手机本机，不会进入聊天记录、不会发给 AI，也不会随备份导出。直接粘网页地址（带 /ui 也没关系）会自动整理好。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (state.canEdit) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it; error = null },
                        label = { Text("主地址（如家里局域网或 Tailscale）") },
                        placeholder = { Text("例如 http://192.168.x.x:8791 或 https://你的域名") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = secondaryAddress,
                        onValueChange = { secondaryAddress = it; error = null },
                        label = { Text("备用地址（可选，如外出 Tailscale 地址）") },
                        placeholder = { Text("留空则只用单地址；填了可在顶栏一键切换") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (secondaryAddress.isNotBlank()) {
                        val (primaryLabel, secondaryLabel) = OrbisTechHubWebPolicy.routeDisplayLabels(address, secondaryAddress)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = !usingSecondary,
                                onClick = { usingSecondary = false },
                                enabled = !busy,
                                label = { Text("当前用：$primaryLabel") },
                            )
                            FilterChip(
                                selected = usingSecondary,
                                onClick = { usingSecondary = true },
                                enabled = !busy,
                                label = { Text("当前用：$secondaryLabel") },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it; error = null },
                        label = { Text(if (isReusingSameAddress) "human Token（留空保持原 Token）" else "你的 human Token") },
                        placeholder = { Text("粘贴 credentials.env 中的 HUMAN_TOKEN") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (onConnectedOpenHub == null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("启用 TechHub 连接")
                            Switch(checked = enabled, onCheckedChange = { enabled = it }, enabled = !busy)
                        }
                    }
                } else {
                    TextButton(onClick = { scope.launch { store.reload() } }, enabled = !busy) {
                        Text("重新读取配置")
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (state.configured || state.error != null) {
                    TextButton(onClick = { clearConfirm = true }, enabled = !busy) {
                        Text("清除本机连接")
                    }
                }
            }
        },
        confirmButton = {
            if (onConnectedOpenHub != null) {
                Button(
                    onClick = { saveAndFinish(openHubAfter = true) },
                    enabled = state.canEdit && !busy && address.isNotBlank() && (token.isNotBlank() || isReusingSameAddress),
                ) {
                    Text(if (busy) "保存中…" else "连接并打开")
                }
            } else {
                TextButton(
                    onClick = { saveAndFinish(openHubAfter = false) },
                    enabled = state.canEdit && !busy,
                ) {
                    Text(if (busy) "保存中…" else "保存")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )

    if (clearConfirm) AlertDialog(
        onDismissRequest = { clearConfirm = false },
        title = { Text("清除本机 TechHub 连接？") },
        text = { Text("只清除此手机保存的地址、Token 与登录会话，不会删除 TechHub 服务端消息，也不会撤销服务端 Token。") },
        confirmButton = {
            TextButton(onClick = {
                clearConfirm = false
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            store.clear()
                            token = ""
                            onDismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "本机配置未能清除，请稍后重试。"
                        } finally {
                            busy = false
                        }
                    }
                }
            }) { Text("清除") }
        },
        dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("保留") } },
    )
}

/** Opening and selecting a row only reads local Settings; networking starts at explicit buttons. */
@Composable
private fun OrbisAtlasBootstrapSettingsDialog(
    assistantIdOverride: String? = null,
    onDismiss: () -> Unit,
) {
    val connections = koinInject<OrbisIntegrationConnections>()
    val bootstrap = connections.atlasBootstrap
    val summaryStore = connections.atlasSummary
    val managed by bootstrap.state.collectAsStateWithLifecycle()
    val connection by connections[OrbisIntegration.ST_ATLAS].state.collectAsStateWithLifecycle()
    val summary by summaryStore.state.collectAsStateWithLifecycle()
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var revokeConfirm by remember { mutableStateOf(false) }
    var forgetConfirm by remember { mutableStateOf(false) }
    var clearConfirm by remember { mutableStateOf(false) }
    var migrationRoot by remember { mutableStateOf<String?>(null) }
    var summaryEnableDialog by remember { mutableStateOf(false) }
    var summaryManualKeyMode by remember { mutableStateOf(false) }
    var summaryKeyDraft by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var address by remember(connection.revision) { mutableStateOf(connection.baseUrl) }
    var token by remember { mutableStateOf("") }
    var enabled by remember(connection.revision) { mutableStateOf(connection.enabled) }
    val providers = settings.providers.filterIsInstance<ProviderSetting.OpenAI>().filter { it.enabled }
    val selectedSource = providers.singleOrNull { it.id.toString() == selected }
        ?.let { runCatching { atlasBootstrapSource(it) }.getOrNull() }
    val activeRoot = when {
        managed.phase == OrbisAtlasBootstrapPhase.ACTIVE -> managed.root
        managed.phase == OrbisAtlasBootstrapPhase.NONE && connection.available -> connection.baseUrl
        else -> ""
    }
    val matchingSummaryProvider = remember(providers, managed.providerId, activeRoot) {
        if (activeRoot.isBlank()) null
        else {
            val byId = providers.singleOrNull { it.id.toString() == managed.providerId }
                ?.takeIf { runCatching { atlasBootstrapSource(it).root == activeRoot }.getOrDefault(false) }
            byId ?: providers.firstOrNull {
                runCatching { atlasBootstrapSource(it).root == activeRoot }.getOrDefault(false)
            }
        }
    }
    val busy = managed.busy || summary.busy
    val idle = managed.loaded && !busy
    val canConfigureSummary = connection.available && managed.readAllowed &&
        (managed.phase == OrbisAtlasBootstrapPhase.ACTIVE || managed.phase == OrbisAtlasBootstrapPhase.NONE)
    fun launch(action: suspend () -> Unit) { if (idle) scope.launch { action() } }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("ST 星图连接") }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("默认只查看记忆类型、存入时间和真实关联，不修改记忆；若另行开启下方单星一句话，仅在点星漫游或你单独授权给指定助手并在本轮主动发来单星引用时，按需向 ST 读取该星最多 58 字一句短文（缺摘要时可能含原文首句）。不会更换聊天模型或 ST 身份。")
            Text("打开此页不会联网。授权加密保存在此手机，不随普通设置导出。优先 HTTPS；局域网明文 HTTP 不具备加密保护。")
            OutlinedButton(
                onClick = { migrationRoot = activeRoot.ifBlank { selectedSource?.root.orEmpty() } },
                enabled = idle, modifier = Modifier.fillMaxWidth(),
            ) { Text("导入/搬迁记忆") }
            OrbisStModelSettingsEntry(settings.providers, selected ?: managed.providerId, idle, onDismiss)
            when (managed.phase) {
                OrbisAtlasBootstrapPhase.NONE -> {
                    Text("使用已有 ST 连接", style = MaterialTheme.typography.titleSmall)
                    Text("从已经设置的单密钥 OpenAI 兼容连接中选择；名称或图标不代表它支持 ST。")
                    if (providers.isEmpty()) Text("没有可选连接，请先在连接设置中添加你的 ST 网关。")
                    providers.forEach { provider ->
                        val source = runCatching { atlasBootstrapSource(provider) }.getOrNull()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RadioButton(selected == provider.id.toString(), onClick = { selected = provider.id.toString() },
                                enabled = idle && source != null)
                            Column(Modifier.weight(1f)) {
                                Text(provider.name.take(100))
                                Text(source?.root ?: "暂不支持：需单密钥，根地址或 /v1 地址", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    selectedSource?.let { source ->
                        Text("准备连接：${source.root}", style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = { confirm = true }, enabled = idle && selectedSource != null && connection.canEdit) {
                        Text("连接星图")
                    }
                    TextButton(onClick = { advanced = !advanced }, enabled = !busy) { Text("高级：手动填写专用只读连接") }
                    if (advanced) {
                        Text("此处不是聊天密钥。只填写星图只读服务根地址与独立 Token；保存不测试连接。")
                        OutlinedTextField(address, { address = it }, label = { Text("只读服务基础地址") }, singleLine = true, enabled = idle)
                        OutlinedTextField(token, { token = it }, label = { Text(if (connection.configured) "新 Token（留空保持）" else "专用只读 Token") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            visualTransformation = PasswordVisualTransformation(), singleLine = true, enabled = idle)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("启用手填连接"); Switch(enabled, { enabled = it }, enabled = idle)
                        }
                        TextButton(onClick = { launch { if (bootstrap.saveManual(address, token, enabled)) token = "" } },
                            enabled = idle && connection.canEdit) { Text("保存手填连接") }
                        if (connection.configured || connection.error != null)
                            TextButton(onClick = { clearConfirm = true }, enabled = idle) { Text("清除本机手填连接") }
                    }
                }
                OrbisAtlasBootstrapPhase.PENDING -> {
                    Text("连接结果待确认\n${managed.root}")
                    Text("已保存唯一待确认授权；连接结果待确认，原设置仍保留。不会重新签发或自动重试，星图读取暂时关闭。")
                    TextButton(onClick = { launch { bootstrap.retry { settingsStore.settingsFlow.value.providers } } }, enabled = idle) { Text("重试确认原请求") }
                }
                OrbisAtlasBootstrapPhase.ACTIVE -> {
                    Text("独立只读授权已确认\n${managed.root}")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("启用星图读取")
                        Switch(connection.enabled, { value -> launch { bootstrap.setEnabled(value) } }, enabled = idle)
                    }
                    Text("授权持续有效直到撤销或服务器停用；停用读取不等于撤销授权。")
                }
                OrbisAtlasBootstrapPhase.REVOKING -> Text("撤销结果尚未确认；唯一凭据仍保留，星图读取已暂停。请手动重试撤销。")
                OrbisAtlasBootstrapPhase.REVOKED -> Text("服务器已确认撤销。这次请求不会复活；清理本机记录后可重新明确登记。")
                OrbisAtlasBootstrapPhase.UNREADABLE -> Text("本机授权文件无法安全读取；没有覆盖或自动联网。")
            }
            val targetAssistantId = assistantIdOverride ?: settings.assistantId.toString()
            val targetAssistant = settings.assistants.firstOrNull { it.id.toString() == targetAssistantId }
            if (canConfigureSummary || summary.stored || targetAssistant?.allowAtlasRefSummary == true) {
                HorizontalDivider()
                Text("星海漫游 · 单星一句话摘要", style = MaterialTheme.typography.titleSmall)
                Text(
                    "默认关闭。开启后，在「星海漫游」点进一颗记忆星时按需向 ST 读取这一颗星的一句话（最多 58 字）：优先取已有摘要，缺摘要时由 ST 返回原文首句加省略号（即使该条在 ST 中设为私密、先询问或关闭聊天召回也仍可能返回首句；无内容时留空）。不批量拉取、不修改记忆；凭据加密保存在本机，关闭立即清除。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(if (summary.enabled) "已开启单星一句话摘要" else "开启单星一句话摘要")
                    Switch(
                        checked = summary.enabled,
                        onCheckedChange = { want ->
                            if (want) {
                                summaryKeyDraft = ""
                                summaryManualKeyMode = matchingSummaryProvider == null
                                scope.launch { summaryStore.clearError() }
                                summaryEnableDialog = true
                            } else {
                                launch { summaryStore.disable() }
                            }
                        },
                        enabled = idle && summary.loaded && (summary.enabled || canConfigureSummary),
                    )
                }
                if (summary.stored && !summary.enabled) {
                    TextButton(onClick = { launch { summaryStore.disable() } }, enabled = idle) {
                        Text("清除本机摘要凭据")
                    }
                }
                if (targetAssistant != null) {
                    val assistantLabel = targetAssistant.name.ifBlank { "当前助手" }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("允许「$assistantLabel」按我发出的引用看单星一句话", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "默认关闭（按助手独立保存）。仅当上方总开关已开启，且你在本轮消息中主动发来某颗星的 atlas-... 引用时，才会向该助手发送这颗星最多 58 字的一句话（缺摘要时可能取自原文首句，即使该条在 ST 中设为私密、先询问或关闭聊天召回也如此；模型自己按序号或类型选星不会拿到摘要）。总开关关闭时仍可单独关闭此项撤回授权。",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = targetAssistant.allowAtlasRefSummary,
                            onCheckedChange = { allow ->
                                if (allow && !summary.enabled) return@Switch
                                launch {
                                    settingsStore.update { current ->
                                        current.copy(
                                            assistants = current.assistants.map { item ->
                                                if (item.id == targetAssistant.id) {
                                                    item.copy(allowAtlasRefSummary = allow)
                                                } else item
                                            },
                                        )
                                    }
                                }
                            },
                            enabled = idle && summary.loaded && (summary.enabled || targetAssistant.allowAtlasRefSummary),
                        )
                    }
                }
                summary.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            if (managed.phase in setOf(OrbisAtlasBootstrapPhase.PENDING, OrbisAtlasBootstrapPhase.ACTIVE,
                    OrbisAtlasBootstrapPhase.REVOKING))
                TextButton(onClick = { revokeConfirm = true }, enabled = idle) { Text(if (managed.phase == OrbisAtlasBootstrapPhase.REVOKING) "重试撤销" else "撤销本机这份授权") }
            if (managed.managed && managed.loaded)
                TextButton(onClick = { forgetConfirm = true }, enabled = idle) { Text(if (managed.phase == OrbisAtlasBootstrapPhase.REVOKED) "清理已撤销的本机记录" else "仅忘记本机记录…") }
            if (managed.phase == OrbisAtlasBootstrapPhase.UNREADABLE || connection.error != null || summary.unreadable)
                TextButton(onClick = { launch { connections[OrbisIntegration.ST_ATLAS].reload(); bootstrap.reload(); summaryStore.reload() } }, enabled = idle) { Text("重新读取本机配置") }
            managed.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            connection.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(if (summary.busy) "正在确认摘要授权，请稍候…" else "正在确认，请稍候…") }
        }
    }, confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("关闭") } })
    migrationRoot?.let { root -> OrbisAtlasMigrationDialog(root) { migrationRoot = null } }
    if (summaryEnableDialog) AlertDialog(
        onDismissRequest = {
            if (!summary.busy) {
                summaryKeyDraft = ""
                summaryEnableDialog = false
            }
        },
        title = { Text("开启单星一句话摘要？") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("目标网关：$activeRoot", style = MaterialTheme.typography.bodySmall)
                Text("仅在「星海漫游」点星抵达时按需取一句（最多 58 字，优先已有摘要，缺摘要时可能返回原文首句加省略号，即使该条在 ST 中设为私密、先询问或关闭聊天召回也可能返回首句；无内容留空），不批量拉取、不改写原星盘。开启前会向 ST 发送一次空探测以核验版本与授权。是否允许某个助手在你主动发星图引用时读取该星一句话，需开启后再按助手单独打开（默认关闭）。")
                if (!summaryManualKeyMode && matchingSummaryProvider != null) {
                    Text(
                        "将使用本机 ST 连接「${matchingSummaryProvider.name.take(80)}」的网关密钥在本机派生该设备的摘要凭据，不会重复保存网关密钥。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(
                        onClick = { summaryManualKeyMode = true; summaryKeyDraft = "" },
                        enabled = !summary.busy,
                    ) { Text("改用手动粘贴网关密钥") }
                } else {
                    OutlinedTextField(
                        value = summaryKeyDraft,
                        onValueChange = { summaryKeyDraft = it },
                        label = { Text("ST 网关密钥") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !summary.busy,
                    )
                    Text("密钥仅在本机生成此设备的摘要凭据，使用后即清；凭据加密保存，关闭时删除。", style = MaterialTheme.typography.bodySmall)
                    if (matchingSummaryProvider != null) {
                        TextButton(
                            onClick = { summaryManualKeyMode = false; summaryKeyDraft = "" },
                            enabled = !summary.busy,
                        ) { Text("改用本机已配 ST 连接密钥") }
                    }
                }
                summary.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (summary.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在探测 ST 摘要接口…", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val useProvider = !summaryManualKeyMode && matchingSummaryProvider != null
                    val providerId = matchingSummaryProvider?.id?.toString()
                    val pastedKey = summaryKeyDraft.trim()
                    summaryKeyDraft = ""
                    scope.launch {
                        val ok = if (useProvider && providerId != null) {
                            summaryStore.enableWithProvider(providerId) { settingsStore.settingsFlow.value.providers }
                        } else {
                            summaryStore.enableWithKey(pastedKey)
                        }
                        if (ok) summaryEnableDialog = false
                    }
                },
                enabled = !summary.busy && (
                    (!summaryManualKeyMode && matchingSummaryProvider != null) ||
                        summaryKeyDraft.trim().isNotEmpty()
                ),
            ) { Text("确认开启") }
        },
        dismissButton = {
            TextButton(
                onClick = { summaryKeyDraft = ""; summaryEnableDialog = false },
                enabled = !summary.busy,
            ) { Text("取消") }
        },
    )
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("连接只读星图？") },
        text = { Text("向所选连接 ${selectedSource?.root.orEmpty()} 申请独立星图只读授权；只取类型、时间、关联。确认成功后替换本机原星图连接，不更改聊天设置。") },
        confirmButton = { TextButton(onClick = {
            confirm = false
            selected?.let { id -> launch { bootstrap.connect(id) { settingsStore.settingsFlow.value.providers } } }
        }, enabled = idle && selectedSource != null) { Text("确认连接") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
    if (revokeConfirm) AlertDialog(onDismissRequest = { revokeConfirm = false }, title = { Text("撤销本机只读授权？") },
        text = { Text("只撤销此手机登记的星图授权，不删除 ST 记忆、不更改聊天连接。请求结果不明时会保留凭据。") },
        confirmButton = { TextButton(onClick = { revokeConfirm = false; launch { bootstrap.revoke() } }) { Text("撤销") } },
        dismissButton = { TextButton(onClick = { revokeConfirm = false }) { Text("保留") } })
    if (forgetConfirm) AlertDialog(onDismissRequest = { forgetConfirm = false }, title = { Text("仅忘记本机记录？") },
        text = { Text("这不是服务端撤销。若撤销未确认，服务器授权可能仍有效；忘记后将失去用该凭据自助撤销的能力。不会删除 ST 记忆。") },
        confirmButton = { TextButton(onClick = { forgetConfirm = false; launch { bootstrap.forgetLocal() } }) { Text("仅忘记本机") } },
        dismissButton = { TextButton(onClick = { forgetConfirm = false }) { Text("保留凭据") } })
    if (clearConfirm) AlertDialog(onDismissRequest = { clearConfirm = false }, title = { Text("清除手填连接？") },
        text = { Text("只清除此手机的手填配置，不撤销服务器 Token，也不删除记忆。") },
        confirmButton = { TextButton(onClick = { clearConfirm = false; launch { bootstrap.clearManual() } }) { Text("清除") } },
        dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("保留") } })
}
