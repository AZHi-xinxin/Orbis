package me.rerere.rikkahub.ui.pages.orbis

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.chatgpt.ChatGptPlanAccount
import me.rerere.ai.provider.chatgpt.ChatGptPlanAccounts
import me.rerere.ai.provider.chatgpt.ChatGptPlanProtocol
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.orbis.boundary.BoundaryHost
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

internal data class ChatGptPlanRegistrationUsage(
    val accountId: String,
    val providerNames: List<String> = emptyList(),
    val assistantNames: List<String> = emptyList(),
    val globalSlotLabels: List<String> = emptyList(),
) {
    val hasReferences: Boolean
        get() = providerNames.isNotEmpty() || assistantNames.isNotEmpty() || globalSlotLabels.isNotEmpty()
}

internal sealed interface ChatGptPlanRemovalDecision {
    data class BlockedNotReady(val message: String) : ChatGptPlanRemovalDecision
    data class BlockedActive(val account: ChatGptPlanAccount, val message: String) : ChatGptPlanRemovalDecision
    data class BlockedInUse(
        val account: ChatGptPlanAccount,
        val usage: ChatGptPlanRegistrationUsage,
        val message: String,
    ) : ChatGptPlanRemovalDecision
    data class ReadyToConfirm(
        val account: ChatGptPlanAccount,
        val title: String,
        val message: String,
    ) : ChatGptPlanRemovalDecision
}

internal class ChatGptPlanRegistrationInUseException(
    val usage: ChatGptPlanRegistrationUsage,
) : IllegalStateException("siwc_registration_in_use")

internal sealed interface ChatGptPlanRemovalCommitOutcome {
    data class Removed(
        val accounts: List<ChatGptPlanAccount>,
        val notice: String,
    ) : ChatGptPlanRemovalCommitOutcome

    data class BlockedInUse(
        val accounts: List<ChatGptPlanAccount>,
        val decision: ChatGptPlanRemovalDecision.BlockedInUse,
    ) : ChatGptPlanRemovalCommitOutcome

    data class Failed(
        val accounts: List<ChatGptPlanAccount>,
        val notice: String,
    ) : ChatGptPlanRemovalCommitOutcome

    /** Vault readback failed after commit attempt; caller MUST keep last trusted list and block mutations until refresh succeeds. */
    data class ReadbackUnavailable(
        val notice: String,
    ) : ChatGptPlanRemovalCommitOutcome
}

internal const val CHATGPT_PLAN_PROVIDER_SETTINGS_PATH = "系统设置 → 模型与连接 → 自定义连接与模型"

/**
 * Inspects [settings] strictly by full [accountId] (never email or 8-char prefix) to find:
 * - [ChatGptPlanRegistrationUsage.providerNames]: every structural reference (parent OpenAI provider
 *   and any model-level `providerOverwrite`), all of which block removal.
 * - [ChatGptPlanRegistrationUsage.assistantNames] and [ChatGptPlanRegistrationUsage.globalSlotLabels]:
 *   attributed strictly by each model's effective provider ([Model.findProvider], respecting
 *   `providerOverwrite`) and optional active boundary [assistantModelOverrides] so shadowed parent
 *   connections are not falsely listed while active model overrides are surfaced accurately.
 */
internal fun findChatGptPlanRegistrationUsage(
    settings: Settings,
    accountId: String,
    assistantModelOverrides: Map<Uuid, Uuid> = emptyMap(),
): ChatGptPlanRegistrationUsage {
    if (accountId.isBlank()) return ChatGptPlanRegistrationUsage(accountId)
    val providerNames = linkedSetOf<String>()
    val effectiveModelIds = linkedSetOf<Uuid>()

    for (provider in settings.providers) {
        val providerLabel = provider.name.trim().ifBlank { "未命名模型连接" }
        val directMatch = provider is ProviderSetting.OpenAI && provider.chatGptAccountId == accountId
        if (directMatch) {
            providerNames.add(providerLabel)
        }
        for (model in provider.models) {
            val overwrite = model.providerOverwrite as? ProviderSetting.OpenAI
            if (overwrite?.chatGptAccountId == accountId) {
                val modelLabel = model.displayName.trim().ifBlank { model.modelId.trim().ifBlank { "未命名模型" } }
                providerNames.add("$providerLabel / $modelLabel")
            }
            val effectiveProvider = model.findProvider(settings.providers) as? ProviderSetting.OpenAI
            if (effectiveProvider?.chatGptAccountId == accountId) {
                effectiveModelIds.add(model.id)
            }
        }
    }

    val assistantNames = linkedSetOf<String>()
    if (effectiveModelIds.isNotEmpty()) {
        for (assistant in settings.assistants) {
            val baseName = assistant.name.trim().ifBlank { "未命名助手" }
            val overrideModelId = assistantModelOverrides[assistant.id]
            val effectivePrimaryModelId = overrideModelId ?: assistant.chatModelId ?: settings.chatModelId
            val overrideActive = overrideModelId != null && overrideModelId in effectiveModelIds
            val explicitPrimary = overrideModelId == null && assistant.chatModelId != null && assistant.chatModelId in effectiveModelIds
            val inheritedPrimary = overrideModelId == null && assistant.chatModelId == null && effectivePrimaryModelId in effectiveModelIds
            val bgWake = assistant.orbisBackgroundWakeModelId != null && assistant.orbisBackgroundWakeModelId in effectiveModelIds
            when {
                overrideActive && bgWake -> assistantNames.add("$baseName（当前模型覆盖与后台唤醒）")
                overrideActive -> assistantNames.add("$baseName（当前模型覆盖）")
                explicitPrimary && bgWake -> assistantNames.add("$baseName（聊天与后台唤醒）")
                explicitPrimary -> assistantNames.add(baseName)
                inheritedPrimary && bgWake -> assistantNames.add("$baseName（跟随全局默认与后台唤醒）")
                inheritedPrimary -> assistantNames.add("$baseName（跟随全局默认）")
                bgWake -> assistantNames.add("$baseName（后台唤醒模型）")
            }
        }
    }

    val globalSlotLabels = buildList {
        if (effectiveModelIds.isEmpty()) return@buildList
        if (settings.chatModelId in effectiveModelIds) add("全局默认聊天模型")
        if (settings.fastModelId in effectiveModelIds) add("快速/辅助模型")
        if (settings.translateModeId in effectiveModelIds) add("翻译模型")
        if (settings.compressModelId in effectiveModelIds) add("上下文压缩模型")
        if (settings.imageGenerationModelId in effectiveModelIds) add("生图模型")
        if (settings.ocrModelId in effectiveModelIds) add("OCR 模型")
        if (settings.orbisAudioAnalysisModelId != null && settings.orbisAudioAnalysisModelId in effectiveModelIds) add("音频解析模型")
        if (settings.orbisVoiceArchiveModelId != null && settings.orbisVoiceArchiveModelId in effectiveModelIds) add("通话归档模型")
        if (settings.orbisVoiceArchiveFallbackModelId != null && settings.orbisVoiceArchiveFallbackModelId in effectiveModelIds) add("通话归档备用模型")
    }

    return ChatGptPlanRegistrationUsage(
        accountId = accountId,
        providerNames = providerNames.toList(),
        assistantNames = assistantNames.toList(),
        globalSlotLabels = globalSlotLabels,
    )
}

internal fun buildChatGptPlanBlockedInUseDecision(
    account: ChatGptPlanAccount,
    usage: ChatGptPlanRegistrationUsage,
): ChatGptPlanRemovalDecision.BlockedInUse {
    val message = buildString {
        appendLine("这条本机登记（${account.label}）仍有关联，暂不能移除：")
        if (usage.providerNames.isNotEmpty()) {
            appendLine("• 关联模型连接：${usage.providerNames.joinToString("、")}")
        }
        if (usage.assistantNames.isNotEmpty()) {
            appendLine("• 正在使用的助手：${usage.assistantNames.joinToString("、")}")
        }
        if (usage.globalSlotLabels.isNotEmpty()) {
            appendLine("• 全局模型配置：${usage.globalSlotLabels.joinToString("、")}")
        }
        appendLine()
        append("请先将正在使用的助手切换到其他模型，再前往「${CHATGPT_PLAN_PROVIDER_SETTINGS_PATH}」处理或删除旧连接，完成后即可移除这条本机登记。")
    }
    return ChatGptPlanRemovalDecision.BlockedInUse(account, usage, message)
}

internal fun evaluateChatGptPlanRegistrationRemoval(
    settings: Settings,
    account: ChatGptPlanAccount,
    assistantModelOverrides: Map<Uuid, Uuid> = emptyMap(),
): ChatGptPlanRemovalDecision {
    if (settings.init) {
        return ChatGptPlanRemovalDecision.BlockedNotReady(
            "设置尚未加载完成，暂不能移除本机登记，请稍后再试。",
        )
    }
    if (!account.removable || account.signedIn || account.verificationPending) {
        return ChatGptPlanRemovalDecision.BlockedActive(
            account = account,
            message = "${account.label} 当前已授权或仍有待验证凭证，请先退出该授权后再移除本机登记。",
        )
    }
    val usage = findChatGptPlanRegistrationUsage(settings, account.id, assistantModelOverrides)
    if (usage.hasReferences) {
        return buildChatGptPlanBlockedInUseDecision(account, usage)
    }
    return ChatGptPlanRemovalDecision.ReadyToConfirm(
        account = account,
        title = "移除本机登记 · ${account.label}？",
        message = "确认仅移除本机保存的这条已退出登记吗？\n\n" +
            "卡片编号：${account.label}\n" +
            "完整登记 ID：${account.id}\n\n" +
            "仅移除这条本机登记；其他授权登记、模型连接、角色和聊天记录都会完整保留。",
    )
}

/**
 * Adds or refreshes the ChatGPT Plan OpenAI provider for [account] inside a serialized settings
 * write, verifying [hasRegistration] so a concurrent removal cannot leave a dangling provider.
 */
internal fun upsertChatGptPlanProvider(
    current: Settings,
    account: ChatGptPlanAccount,
    models: List<Model>,
    hasRegistration: (String) -> Boolean,
): Settings {
    val exists = try {
        hasRegistration(account.id)
    } catch (io: java.io.IOException) {
        throw IllegalStateException("siwc_vault_invalid", io)
    }
    check(exists) { "siwc_registration_missing" }
    val existing = current.providers.filterIsInstance<ProviderSetting.OpenAI>()
        .singleOrNull { it.chatGptAccountId == account.id }
    val provider = (existing ?: ProviderSetting.OpenAI(
        name = "ChatGPT 套餐 · ${account.label}",
        chatGptAccountId = account.id,
    )).copy(
        apiKey = "",
        baseUrl = ChatGptPlanProtocol.RESOURCE,
        responsesPath = "/responses",
        useResponseApi = true,
        models = models.map { item ->
            existing?.models?.firstOrNull { it.modelId == item.modelId }?.let { item.copy(id = it.id) } ?: item
        },
    )
    return current.copy(providers = current.providers.filterNot { it.id == provider.id } + provider)
}

/**
 * Executes a confirmed local registration removal non-cancellably and ALWAYS reconciles the
 * outcome against a fresh vault readback so UI state never drifts from disk or misreports a
 * completed deletion as cancelled.
 */
internal suspend fun executeChatGptPlanRemovalCommit(
    target: ChatGptPlanAccount,
    commitRemoval: suspend () -> Unit,
    readAccounts: suspend () -> List<ChatGptPlanAccount>,
    formatError: (Throwable) -> String = { ChatGptPlanProtocol.safeMessage(it) },
): ChatGptPlanRemovalCommitOutcome = withContext(NonCancellable) {
    var failure: Throwable? = null
    try {
        commitRemoval()
    } catch (error: Throwable) {
        failure = error
    }
    val refreshed = runCatching { readAccounts() }.getOrNull()
    if (refreshed == null) {
        val reasonSuffix = failure?.let { "（${formatError(it)}）" }.orEmpty()
        return@withContext ChatGptPlanRemovalCommitOutcome.ReadbackUnavailable(
            notice = "暂时无法回读本机登记列表，本次移除结果尚未确认$reasonSuffix。已保留上次可信列表，请先点击「重新读取登记列表」确认后再新增或移除登记。",
        )
    }
    if (refreshed.none { it.id == target.id }) {
        return@withContext ChatGptPlanRemovalCommitOutcome.Removed(
            accounts = refreshed,
            notice = "已移除本机登记：${target.label}。其他授权、模型连接、角色与聊天记录均已保留。",
        )
    }
    val err = failure
    when {
        err is ChatGptPlanRegistrationInUseException -> {
            val freshAccount = refreshed.firstOrNull { it.id == target.id } ?: target
            ChatGptPlanRemovalCommitOutcome.BlockedInUse(
                accounts = refreshed,
                decision = buildChatGptPlanBlockedInUseDecision(freshAccount, err.usage),
            )
        }
        err != null -> ChatGptPlanRemovalCommitOutcome.Failed(
            accounts = refreshed,
            notice = formatError(err),
        )
        else -> ChatGptPlanRemovalCommitOutcome.Failed(
            accounts = refreshed,
            notice = "未能确认移除结果，已按本机记录刷新列表。",
        )
    }
}

private fun activeBoundaryModelOverrides(
    boundaryHost: BoundaryHost,
    settings: Settings,
): Map<Uuid, Uuid> = buildMap {
    for (assistant in settings.assistants) {
        val state = runCatching { boundaryHost.state(assistant.id.toString()) }.getOrNull() ?: continue
        val overrideId = state.takeIf { "model" in it.grants }?.modelOverride
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (overrideId != null) {
            put(assistant.id, overrideId)
        }
    }
}

/**
 * Reconciles the local ChatGPT Plan registration list non-cancellably when an operation that may
 * have written to the vault (OAuth sign-in, sign-out, model sync) is cancelled mid-flight.
 * When [refreshOnCancel] is false (cancelling an explicit refresh itself), marks the list
 * unverified so add/remove stay gated until the user re-reads the vault cleanly.
 */
internal data class ChatGptPlanCancelReconcileResult(
    val accounts: List<ChatGptPlanAccount>?,
    val syncFailed: Boolean,
    val notice: String,
)

internal suspend fun reconcileChatGptPlanAccountsAfterCancel(
    refreshOnCancel: Boolean,
    readAccounts: suspend () -> List<ChatGptPlanAccount>,
): ChatGptPlanCancelReconcileResult {
    if (!refreshOnCancel) {
        return ChatGptPlanCancelReconcileResult(
            accounts = null,
            syncFailed = true,
            notice = "已取消本次读取；请点击「重新读取登记列表」确认本机登记。",
        )
    }
    return withContext(NonCancellable) {
        runCatching { readAccounts() }.fold(
            onSuccess = { latest ->
                ChatGptPlanCancelReconcileResult(
                    accounts = latest,
                    syncFailed = false,
                    notice = "已取消本次操作；没有自动重发。已同步当前本机登记列表。",
                )
            },
            onFailure = {
                ChatGptPlanCancelReconcileResult(
                    accounts = null,
                    syncFailed = true,
                    notice = "已取消本次操作；没有自动重发。本机登记列表暂未同步，请点击「重新读取登记列表」。",
                )
            },
        )
    }
}

/** Local account management only; sign-in never silently changes an assistant's chosen model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbisChatGptPlanEntry() {
    val context = LocalContext.current
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val vault = remember(context.applicationContext) { ChatGptPlanAccounts(context.applicationContext) }
    val boundaryHost = remember(context.applicationContext) { BoundaryHost.get(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var accounts by remember { mutableStateOf(emptyList<ChatGptPlanAccount>()) }
    var accountsLoadedOnce by remember { mutableStateOf(false) }
    var accountsSyncFailed by remember { mutableStateOf(false) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var removingAccount by remember { mutableStateOf<ChatGptPlanAccount?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var welcome by remember { mutableStateOf<String?>(null) }
    var signOut by remember { mutableStateOf<ChatGptPlanAccount?>(null) }
    var removeDecision by remember { mutableStateOf<ChatGptPlanRemovalDecision?>(null) }
    var addRegistration by remember { mutableStateOf(false) }
    val actionBusy = busy || removingAccount != null
    suspend fun refresh() {
        accounts = withContext(Dispatchers.IO) { vault.accounts() }
        accountsLoadedOnce = true
        accountsSyncFailed = false
    }
    fun work(refreshOnCancel: Boolean = true, block: suspend () -> Unit) {
        if (actionBusy) return
        busy = true; notice = null
        operation = scope.launch {
            try { block(); refresh() }
            catch (cancelled: CancellationException) {
                val reconciled = reconcileChatGptPlanAccountsAfterCancel(
                    refreshOnCancel = refreshOnCancel,
                    readAccounts = { withContext(Dispatchers.IO) { vault.accounts() } },
                )
                reconciled.accounts?.let { latest ->
                    accounts = latest
                    accountsLoadedOnce = true
                }
                accountsSyncFailed = reconciled.syncFailed
                notice = reconciled.notice
                throw cancelled
            }
            catch (error: Exception) {
                notice = ChatGptPlanProtocol.safeMessage(error)
                if (runCatching { refresh() }.isFailure) {
                    accountsSyncFailed = true
                }
            }
            finally { busy = false; operation = null }
        }
    }
    fun commitRegistrationRemoval(target: ChatGptPlanAccount) {
        if (actionBusy || accountsSyncFailed) return
        removingAccount = target
        notice = null
        scope.launch {
            try {
                val outcome = executeChatGptPlanRemovalCommit(
                    target = target,
                    commitRemoval = {
                        store.withSettingsWriteLock { latestSettings ->
                            val overrides = activeBoundaryModelOverrides(boundaryHost, latestSettings)
                            vault.removeRegistration(target.id) {
                                check(!latestSettings.init) { "siwc_settings_not_ready" }
                                val liveUsage = findChatGptPlanRegistrationUsage(latestSettings, target.id, overrides)
                                if (liveUsage.hasReferences) {
                                    throw ChatGptPlanRegistrationInUseException(liveUsage)
                                }
                            }
                        }
                    },
                    readAccounts = { withContext(Dispatchers.IO) { vault.accounts() } },
                )
                when (outcome) {
                    is ChatGptPlanRemovalCommitOutcome.Removed -> {
                        accounts = outcome.accounts
                        accountsSyncFailed = false
                        notice = outcome.notice
                    }
                    is ChatGptPlanRemovalCommitOutcome.BlockedInUse -> {
                        accounts = outcome.accounts
                        accountsSyncFailed = false
                        removeDecision = outcome.decision
                    }
                    is ChatGptPlanRemovalCommitOutcome.Failed -> {
                        accounts = outcome.accounts
                        accountsSyncFailed = false
                        notice = outcome.notice
                    }
                    is ChatGptPlanRemovalCommitOutcome.ReadbackUnavailable -> {
                        // Preserve last trusted accounts list and block add/remove until a fresh refresh succeeds.
                        accountsSyncFailed = true
                        notice = outcome.notice
                    }
                }
            } finally {
                removingAccount = null
            }
        }
    }
    fun login(account: ChatGptPlanAccount?) = work {
        val state = ChatGptPlanProtocol.randomSecret()
        val nonce = ChatGptPlanProtocol.randomSecret()
        val verifier = ChatGptPlanProtocol.randomSecret()
        val listener = OAuthLoopbackCallbackServer(callbackPath = "/auth/callback", appName = "Orbis", callbackReceiptOnly = true)
        val session = listener.openSession(context, state)
        try {
            val url = withContext(Dispatchers.IO) { vault.authorizationUrl(account?.id, session.redirectUri, state, nonce, verifier) }
            CustomTabsOAuthAuthorizationLauncher.launch(context, url)
            val callback = session.awaitCallback(5.minutes) ?: error("siwc_timeout")
            val connected = vault.finishSignIn(account?.id, session.redirectUri, state, callback.state,
                nonce, verifier, callback.clientId, callback.code, callback.error)
            notice = if (connected.planEnabled) "授权已保存。请读取可用模型，再从模型选择器选择；没有自动切换现有聊天。"
                else "账号已登录，但未获得 ChatGPT 套餐使用权限。"
            if (connected.planEnabled && !connected.welcomeSeen) welcome = connected.id
        } finally { withContext(NonCancellable) { session.close() } }
    }
    OrbisSettingsLink("ChatGPT 套餐", "官方授权 · 账号与用量管理 · 不需要填 API Key",
        { open = true; work(refreshOnCancel = false) { refresh() } })
    if (open) AlertDialog(
        onDismissRequest = { if (!actionBusy) { removeDecision = null; open = false } },
        title = { Text("使用 ChatGPT 套餐") },
        text = { Column(Modifier.fillMaxWidth().heightIn(max = 510.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("适用于开源、本机运行的 Orbis。是否可用、可选模型及用量以账号实际授权为准；这不是无限额度，也不会读取 ChatGPT 的历史聊天。")
            Text("角色、记忆及工具权限仍由 Orbis 管理。生图、朗读和语音识别仍用各自的独立配置。登录凭证不进入普通备份或分享。", style = MaterialTheme.typography.bodySmall)
            val currentAssistant = settings.getCurrentAssistant()
            val liveBoundaryOverrides = activeBoundaryModelOverrides(boundaryHost, settings)
            // Respect deleted boundary modelOverride without falling back to the un-overridden model.
            val activeModel = if (currentAssistant.id in liveBoundaryOverrides) {
                settings.findModelById(liveBoundaryOverrides[currentAssistant.id])
            } else {
                settings.getCurrentChatModel()
            }
            val activeProvider = (activeModel?.findProvider(settings.providers) as? ProviderSetting.OpenAI)
                ?.takeIf { it.chatGptAccountId != null }
            Text(activeProvider?.let { "当前聊天：${it.name} / ${activeModel?.displayName}" }
                ?: "当前聊天未选择 ChatGPT 套餐连接。", style = MaterialTheme.typography.bodySmall)
            if (accountsSyncFailed || !accountsLoadedOnce) {
                OutlinedButton(
                    enabled = !actionBusy,
                    onClick = { work(refreshOnCancel = false) { refresh() } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("重新读取登记列表") }
            }
            if (accounts.isNotEmpty()) Text("已有账号请在对应卡片重新授权，不会新建登记。同一邮箱也可能有不同工作区或授权登记，编号不同的连接相互独立。",
                style = MaterialTheme.typography.bodySmall)
            accounts.forEach { account -> OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(account.label, style = MaterialTheme.typography.titleSmall)
                    Text(when { account.verificationPending -> "凭证已加密暂存，身份验证待完成；尚不可用于聊天"
                        !account.signedIn -> "未完成授权或已退出，可重新授权"
                        account.planEnabled -> "授权已验证；读取模型不等于生成测试通过"
                        else -> "已登录，套餐权限未开启" })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = !actionBusy, onClick = { removeDecision = null; login(account) }) { Text("重新授权") }
                        TextButton(enabled = !actionBusy && (account.signedIn || account.verificationPending), onClick = { removeDecision = null; signOut = account }) { Text("退出") }
                        if (account.removable) {
                            TextButton(
                                enabled = !actionBusy && !accountsSyncFailed,
                                modifier = Modifier.testTag("orbis-chatgpt-plan-remove-${account.id}"),
                                onClick = {
                                    val liveSettings = store.settingsFlow.value
                                    removeDecision = evaluateChatGptPlanRegistrationRemoval(
                                        settings = liveSettings,
                                        account = account,
                                        assistantModelOverrides = activeBoundaryModelOverrides(boundaryHost, liveSettings),
                                    )
                                },
                            ) { Text("移除本机登记") }
                        }
                    }
                    Button(enabled = !actionBusy && (account.planEnabled || account.verificationPending) && !settings.init, onClick = { work {
                        val models = vault.models(account.id)
                        require(models.isNotEmpty()) { "siwc_models_unavailable" }
                        check(store.update { current ->
                            upsertChatGptPlanProvider(current, account, models) { vault.hasRegistration(it) }
                        })
                        notice = "${account.label}：已读取 ${models.size} 个模型选项，尚未证明能生成回复。请打开此编号的连接，选择模型并测试；现有角色和聊天没有改变。"
                    } }) { Text(if (account.verificationPending) "继续验证并读取模型" else "读取模型并加入连接") }
                }
            } }
            Button(enabled = !actionBusy && accountsLoadedOnce && !accountsSyncFailed, onClick = { if (accounts.isEmpty()) login(null) else addRegistration = true }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = androidx.compose.ui.graphics.Color.Black, contentColor = androidx.compose.ui.graphics.Color.White)) {
                Text("Continue with ChatGPT")
            }
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, "https://chatgpt.com/settings/usage".toUri())) }) { Text("Manage usage · 管理套餐用量") }
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            val currentRemoving = removingAccount
            if (currentRemoving != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在移除本机登记：${currentRemoving.label}…", style = MaterialTheme.typography.bodySmall)
            } else if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("授权时请在系统浏览器操作，完成后返回此页。", style = MaterialTheme.typography.bodySmall)
            }
        } },
        confirmButton = {
            if (removingAccount != null) {
                TextButton(enabled = false, onClick = {}) { Text("正在移除…") }
            } else {
                TextButton(onClick = { if (busy) operation?.cancel() else { removeDecision = null; open = false } }) {
                    Text(if (busy) "取消当前操作" else "完成")
                }
            }
        },
    )
    if (addRegistration) AlertDialog(onDismissRequest = { addRegistration = false }, title = { Text("新增独立授权登记？") },
        text = { Text("如果只是重新登录已有账号，请取消并点击对应卡片的「重新授权」。继续将创建独立登记，即使邮箱相同也不会合并或覆盖已有连接。") },
        confirmButton = { TextButton(onClick = { addRegistration = false; login(null) }) { Text("新增登记") } },
        dismissButton = { TextButton(onClick = { addRegistration = false }) { Text("使用已有登记") } })
    welcome?.let { id -> AlertDialog(onDismissRequest = { }, title = { Text("ChatGPT 授权已验证") },
        text = { Text("你主动选择这个连接后，符合条件的 AI 请求将使用 ChatGPT 套餐。可随时到 ChatGPT 设置管理用量和授权；Orbis 不会在额度耗尽时自动改走付费 API。") },
        confirmButton = { TextButton(onClick = { scope.launch { withContext(Dispatchers.IO) { vault.acknowledgeWelcome(id) }; welcome = null; refresh() } }) { Text("知道了") } }) }
    signOut?.let { account -> AlertDialog(onDismissRequest = { signOut = null }, title = { Text("退出 ${account.label}？") },
        text = { Text("将停止该账号正在进行的请求，清除本机令牌并尝试撤销远端会话。聊天记录与角色不删除，其他账号不受影响。") },
        confirmButton = { TextButton(onClick = { signOut = null; work {
            val revoked = vault.signOut(account.id)
            notice = if (revoked) "已退出并撤销会话。" else "本机已退出；远端撤销未确认，请在 ChatGPT 设置中断开 Orbis 授权。"
        } }) { Text("退出") } }, dismissButton = { TextButton(onClick = { signOut = null }) { Text("取消") } }) }
    removeDecision?.let { decision ->
        when (decision) {
            is ChatGptPlanRemovalDecision.BlockedNotReady -> AlertDialog(
                onDismissRequest = { removeDecision = null },
                title = { Text("暂不能移除本机登记") },
                text = { Text(decision.message) },
                confirmButton = { TextButton(onClick = { removeDecision = null }) { Text("知道了") } },
            )
            is ChatGptPlanRemovalDecision.BlockedActive -> AlertDialog(
                onDismissRequest = { removeDecision = null },
                title = { Text("暂不能移除 · ${decision.account.label}") },
                text = { Text(decision.message) },
                confirmButton = { TextButton(onClick = { removeDecision = null }) { Text("知道了") } },
            )
            is ChatGptPlanRemovalDecision.BlockedInUse -> AlertDialog(
                onDismissRequest = { removeDecision = null },
                title = { Text("仍有关联 · ${decision.account.label}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("这条本机登记（${decision.account.label}）仍有关联，暂不能移除：")
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (decision.usage.providerNames.isNotEmpty()) {
                                Text("• 关联模型连接：${decision.usage.providerNames.joinToString("、")}")
                            }
                            if (decision.usage.assistantNames.isNotEmpty()) {
                                Text("• 正在使用的助手：${decision.usage.assistantNames.joinToString("、")}")
                            }
                            if (decision.usage.globalSlotLabels.isNotEmpty()) {
                                Text("• 全局模型配置：${decision.usage.globalSlotLabels.joinToString("、")}")
                            }
                        }
                        Text(
                            "请先将正在使用的助手切换到其他模型，再前往「${CHATGPT_PLAN_PROVIDER_SETTINGS_PATH}」处理或删除旧连接，完成后即可移除这条本机登记。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = { TextButton(onClick = { removeDecision = null }) { Text("知道了") } },
            )
            is ChatGptPlanRemovalDecision.ReadyToConfirm -> AlertDialog(
                onDismissRequest = { removeDecision = null },
                title = { Text(decision.title) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(decision.message)
                    }
                },
                confirmButton = {
                    TextButton(
                        modifier = Modifier.testTag("orbis-chatgpt-plan-remove-confirm"),
                        onClick = {
                            val target = decision.account
                            removeDecision = null
                            commitRegistrationRemoval(target)
                        },
                    ) { Text("确认移除") }
                },
                dismissButton = {
                    TextButton(
                        modifier = Modifier.testTag("orbis-chatgpt-plan-remove-cancel"),
                        onClick = { removeDecision = null },
                    ) { Text("取消") }
                },
            )
        }
    }
}
