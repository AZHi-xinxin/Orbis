package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.StSelfModelAuthException
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectLease
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectMode
import me.rerere.rikkahub.data.ai.mcp.StSelfModelDirectProtocol
import me.rerere.rikkahub.data.ai.mcp.StSelfModelLeaseKey
import me.rerere.rikkahub.data.model.Assistant
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Displays pending chat-originated ST Module 1 authorization requests ONLY in the originating
 * `(assistantId, conversationId)` chat. Never steals focus from another assistant or conversation.
 */
@Composable
fun StSelfModelAuthHost(
    mcpManager: McpManager,
    assistantId: Uuid,
    conversationId: String,
) {
    val prompts by mcpManager.stSelfModelAuth.pending.collectAsStateWithLifecycle()
    val currentOwner by rememberUpdatedState(assistantId to conversationId)
    val prompt = prompts.firstOrNull {
        it.assistantId == assistantId && it.conversationId == conversationId
    } ?: return

    androidx.compose.runtime.key(prompt.id) {
        StSelfModelAuthDialog(
            assistantName = prompt.assistantName,
            serverDisplayTitle = prompt.serverDisplayTitle,
            endpointLabel = prompt.endpointLabel,
            mode = prompt.mode,
            reason = prompt.reason,
            showSuccessSummary = false,
            onSubmitPassword = { password ->
                val lease = mcpManager.authorizeStSelfModelDirect(
                    assistantId = prompt.assistantId,
                    serverId = prompt.serverId,
                    password = password,
                )
                val (ownerId, chatId) = currentOwner
                val accepted = mcpManager.stSelfModelAuth.completeAuthorized(
                    promptId = prompt.id,
                    assistantId = ownerId,
                    conversationId = chatId,
                    lease = lease,
                )
                if (!accepted) {
                    throw StSelfModelAuthException("prompt_no_longer_active", "本次授权请求已过期或切换了窗口，请重新发起。")
                }
                lease
            },
            onDismiss = {
                val (ownerId, chatId) = currentOwner
                mcpManager.stSelfModelAuth.cancelPrompt(prompt.id, ownerId, chatId)
            },
        )
    }
}

/**
 * Native password dialog shared by MCP connection detail settings and chat-initiated Module 1 authorization.
 * Deliberately uses non-saveable local `remember` state so password text never enters saved instance state,
 * backups, chat history, tool outputs, or logs.
 */
@Composable
internal fun StSelfModelAuthDialog(
    assistantName: String,
    serverDisplayTitle: String,
    endpointLabel: String,
    mode: StSelfModelDirectMode,
    reason: String? = null,
    showSuccessSummary: Boolean = true,
    onSubmitPassword: suspend (String) -> StSelfModelDirectLease,
    onDismiss: () -> Unit,
) {
    // Deliberately `remember`, NOT `rememberSaveable`: passwords must never persist across state saves.
    var password by remember { mutableStateOf("") }
    var revealPassword by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var authorizedLease by remember { mutableStateOf<StSelfModelDirectLease?>(null) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose {
            password = ""
            revealPassword = false
        }
    }

    fun closeSafely() {
        if (submitting) return
        password = ""
        revealPassword = false
        onDismiss()
    }

    fun submit() {
        if (submitting) return
        val candidate = password
        if (candidate.isEmpty()) {
            errorMessage = "请输入该 ST 实例的模块一密码。"
            return
        }
        if (candidate.length > StSelfModelDirectProtocol.MAX_PASSWORD_LENGTH) {
            errorMessage = "密码长度超过限制（最多 1024 字符）。"
            return
        }
        submitting = true
        errorMessage = null
        scope.launch {
            try {
                val lease = onSubmitPassword(candidate)
                password = ""
                revealPassword = false
                if (showSuccessSummary) {
                    authorizedLease = lease
                } else {
                    onDismiss()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (authError: StSelfModelAuthException) {
                errorMessage = authError.userMessage
            } catch (_: Exception) {
                errorMessage = "授权未确认，请检查 ST 网络、连接状态及模块一密码配置后重试。"
            } finally {
                submitting = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::closeSafely,
        properties = DialogProperties(
            dismissOnBackPress = !submitting,
            dismissOnClickOutside = !submitting,
        ),
        title = {
            Text(
                text = "模块一 · 本人授权",
                modifier = Modifier.testTag("st-self-model-auth-title"),
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "目标助手：${assistantName.ifBlank { "当前助手" }}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("st-self-model-auth-assistant"),
                        )
                        Text(
                            text = "ST 实例：${serverDisplayTitle.ifBlank { "ST MCP" }}（${mode.label}）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("st-self-model-auth-server"),
                        )
                        Text(
                            text = "连接摘要：$endpointLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (!reason.isNullOrBlank()) {
                    Text(
                        text = "助手说明：$reason",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val lease = authorizedLease
                if (lease != null) {
                    val contextTtlLabel = StSelfModelDirectProtocol.formatDurationLabel(lease.remainingSeconds())
                    val passwordTtlLabel = lease.passwordExpiresInSeconds?.let {
                        StSelfModelDirectProtocol.formatDurationLabel(it.toLong())
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "已为「${assistantName.ifBlank { "当前助手" }}」开启模块一直连写入上下文",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Text(
                                text = buildString {
                                    append("本次直连写入上下文预计约 $contextTtlLabel 有效")
                                    if (passwordTtlLabel != null) {
                                        append("（密码授权回执 $passwordTtlLabel，一次性凭证已即时兑换）")
                                    }
                                    append("。")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            lease.stage?.let { stage ->
                                Text(
                                    text = "当前模块一阶段：$stage" + (lease.rowVersion?.let { " · 版本 v$it" } ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                            Text(
                                text = "回到与该助手的聊天即可继续原有提交、复核与激活流程，无需再跑终端脚本。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            if (errorMessage != null) errorMessage = null
                        },
                        enabled = !submitting,
                        singleLine = true,
                        label = { Text("模块一密码") },
                        placeholder = { Text("输入该 ST 实例配置的模块一密码") },
                        visualTransformation = if (revealPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        trailingIcon = {
                            TextButton(
                                enabled = !submitting,
                                onClick = { revealPassword = !revealPassword },
                            ) {
                                Text(if (revealPassword) "隐藏" else "显示")
                            }
                        },
                        isError = errorMessage != null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("st-self-model-auth-password"),
                    )

                    if (errorMessage != null) {
                        Text(
                            text = errorMessage!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("st-self-model-auth-error"),
                        )
                    }

                    Text(
                        text = "沿用当前 ST MCP 连接直接校验并即时兑换一次性凭证；密码、Token 与一次性 grant_ref 均不进入聊天记录、工具记录或日志。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (authorizedLease != null) {
                Button(
                    onClick = ::closeSafely,
                    modifier = Modifier.testTag("st-self-model-auth-done"),
                ) {
                    Text("完成")
                }
            } else {
                Button(
                    enabled = !submitting && password.isNotEmpty(),
                    onClick = ::submit,
                    modifier = Modifier.testTag("st-self-model-auth-submit"),
                ) {
                    if (submitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("校验中…")
                    } else {
                        Text("验证并授权")
                    }
                }
            }
        },
        dismissButton = {
            if (authorizedLease == null) {
                TextButton(
                    enabled = !submitting,
                    onClick = ::closeSafely,
                    modifier = Modifier.testTag("st-self-model-auth-cancel"),
                ) {
                    Text("取消")
                }
            }
        },
    )
}

/**
 * Reusable settings card for ST Module 1 direct human authorization.
 * Works both in global MCP connection detail (`lockedAssistant == null`) and in an assistant's MCP page
 * (`lockedAssistant != null`).
 */
@Composable
internal fun StSelfModelSettingsCard(
    servers: List<McpServerConfig>,
    assistants: List<Assistant>,
    lockedAssistant: Assistant? = null,
    modifier: Modifier = Modifier,
) {
    val mcpManager = koinInject<McpManager>()
    val eligibleServers = remember(servers, lockedAssistant) {
        servers.mapNotNull { server ->
            if (mcpManager.isPluginOwned(server)) return@mapNotNull null
            if (lockedAssistant != null && server.id !in lockedAssistant.mcpServers) return@mapNotNull null
            val mode = StSelfModelDirectProtocol.detectMode(server) ?: return@mapNotNull null
            server to mode
        }
    }
    if (eligibleServers.isEmpty()) return

    val leases by mcpManager.stSelfModelAuth.leases.collectAsStateWithLifecycle()
    var selectedServerId by remember(eligibleServers) { mutableStateOf(eligibleServers.first().first.id) }
    val selectedPair = eligibleServers.firstOrNull { it.first.id == selectedServerId } ?: eligibleServers.first()
    val server = selectedPair.first
    val mode = selectedPair.second

    val candidateAssistants = remember(assistants, server.id, lockedAssistant) {
        if (lockedAssistant != null) listOf(lockedAssistant)
        else assistants.filter { server.id in it.mcpServers }
    }
    var selectedAssistantId by remember(candidateAssistants) {
        mutableStateOf(candidateAssistants.firstOrNull()?.id)
    }
    val targetAssistant = candidateAssistants.firstOrNull { it.id == selectedAssistantId }
        ?: candidateAssistants.firstOrNull()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val activeLease = targetAssistant?.let { owner ->
        leases[StSelfModelLeaseKey(owner.id, server.id)]?.takeIf { !it.isExpired(nowMs) }
    }
    LaunchedEffect(activeLease?.expiresAtMs) {
        if (activeLease != null) {
            while (System.currentTimeMillis() < activeLease.expiresAtMs) {
                nowMs = System.currentTimeMillis()
                delay(5_000L)
            }
            nowMs = System.currentTimeMillis()
        }
    }

    var dialogOpen by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "ST 模块一 · 本人授权",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "官端直连聊天并通过 MCP 使用 ST 时，可在此亲手输入模块一密码并即时开启本轮直连写入上下文，无需终端或脚本。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (eligibleServers.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    eligibleServers.forEach { (candidate, candidateMode) ->
                        FilterChip(
                            selected = candidate.id == server.id,
                            onClick = { selectedServerId = candidate.id },
                            label = { Text("${candidate.commonOptions.displayTitle}（${candidateMode.label}）") },
                        )
                    }
                }
            } else {
                Text(
                    text = "ST 实例：${server.commonOptions.displayTitle}（${mode.label} · ${StSelfModelDirectProtocol.sanitizeEndpointLabel(server)}）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (candidateAssistants.isEmpty()) {
                Text(
                    text = "尚未绑定任何助手。请先在对应助手的「MCP 工具」中勾选此 ST 连接，再进行本人授权。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                if (lockedAssistant == null && candidateAssistants.size > 1) {
                    Text(
                        text = "选择接收本次写入上下文的目标助手：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        candidateAssistants.forEach { candidate ->
                            FilterChip(
                                selected = candidate.id == targetAssistant?.id,
                                onClick = { selectedAssistantId = candidate.id },
                                label = { Text(candidate.name.ifBlank { "未命名助手" }) },
                            )
                        }
                    }
                } else if (targetAssistant != null) {
                    Text(
                        text = "目标助手：${targetAssistant.name.ifBlank { "当前助手" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (activeLease != null) {
                    val remainingLabel = StSelfModelDirectProtocol.formatDurationLabel(activeLease.remainingSeconds(nowMs))
                    Text(
                        text = "当前有效授权：剩余约 $remainingLabel" + (activeLease.stage?.let { " · 阶段 $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        enabled = targetAssistant != null,
                        onClick = { dialogOpen = true },
                        modifier = Modifier.testTag("st-self-model-open-auth-btn"),
                    ) {
                        Text(if (activeLease != null) "重新授权" else "模块一 · 本人授权")
                    }
                    if (activeLease != null && targetAssistant != null) {
                        OutlinedButton(
                            onClick = {
                                mcpManager.stSelfModelAuth.clearLease(targetAssistant.id, server.id)
                            },
                        ) {
                            Text("清除本机状态")
                        }
                    }
                }
            }
        }
    }

    if (dialogOpen && targetAssistant != null) {
        StSelfModelAuthDialog(
            assistantName = targetAssistant.name.ifBlank { "当前助手" },
            serverDisplayTitle = server.commonOptions.displayTitle,
            endpointLabel = StSelfModelDirectProtocol.sanitizeEndpointLabel(server),
            mode = mode,
            showSuccessSummary = true,
            onSubmitPassword = { password ->
                mcpManager.authorizeStSelfModelDirect(
                    assistantId = targetAssistant.id,
                    serverId = server.id,
                    password = password,
                )
            },
            onDismiss = { dialogOpen = false },
        )
    }
}
