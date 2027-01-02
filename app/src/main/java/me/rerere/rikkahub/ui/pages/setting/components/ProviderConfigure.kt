package me.rerere.rikkahub.ui.pages.setting.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.ApiKeyPoolMode
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.OpenAiPromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.Collator
import java.util.Locale
import kotlin.reflect.KClass
import kotlin.uuid.Uuid

internal enum class ModelConnectionSortOrder(val label: String) {
    ENABLED_FIRST("已启用优先"),
    NAME_ASC("按名称 A → Z"),
    NAME_DESC("按名称 Z → A"),
    MODEL_COUNT_DESC("按模型数多 → 少"),
    REVERSE("翻转当前顺序"),
}

/** Presentation filter only: never delete or rewrite the saved provider list.
 * Every custom/unknown connection and every persistent change to a preset remains reachable.
 * @Transient descriptions and builtIn flags are deliberately excluded from the comparison.
 */
fun orbisVisibleModelConnections(providers: List<ProviderSetting>): List<ProviderSetting> =
    providers.filter { provider ->
        val preset = DEFAULT_PROVIDERS.firstOrNull { it.id == provider.id }
        preset == null || Json.encodeToJsonElement(ProviderSetting.serializer(), provider) !=
            Json.encodeToJsonElement(ProviderSetting.serializer(), preset)
    }

/**
 * Reorder visible model connections in [Settings.providers] while keeping every hidden preset
 * untouched in its original slot and preserving all provider objects without dropping concurrent
 * additions or reviving deleted entries.
 */
internal fun Settings.reorderVisibleModelConnections(orderedVisibleIds: List<Uuid>): Settings {
    check(!init) { "Settings are not loaded" }
    val visible = orbisVisibleModelConnections(providers)
    if (visible.size <= 1) return this
    val visibleById = visible.associateBy { it.id }
    val visibleIdSet = visibleById.keys
    val reorderedVisible = ArrayList<ProviderSetting>(visible.size)
    val placed = HashSet<Uuid>(visible.size)
    for (id in orderedVisibleIds) {
        val provider = visibleById[id] ?: continue
        if (placed.add(id)) {
            reorderedVisible.add(provider)
        }
    }
    for (provider in visible) {
        if (placed.add(provider.id)) {
            reorderedVisible.add(provider)
        }
    }
    if (reorderedVisible.map { it.id } == visible.map { it.id }) return this
    var nextVisibleIndex = 0
    val updatedProviders = providers.map { provider ->
        if (provider.id in visibleIdSet) {
            reorderedVisible[nextVisibleIndex++]
        } else {
            provider
        }
    }
    return copy(providers = updatedProviders)
}

internal fun Settings.moveVisibleModelConnectionToTop(providerId: Uuid): Settings {
    check(!init) { "Settings are not loaded" }
    val visibleIds = orbisVisibleModelConnections(providers).map { it.id }
    val index = visibleIds.indexOf(providerId)
    if (index <= 0) return this
    val next = visibleIds.toMutableList().apply {
        add(0, removeAt(index))
    }
    return reorderVisibleModelConnections(next)
}

internal fun Settings.moveVisibleModelConnectionToBottom(providerId: Uuid): Settings {
    check(!init) { "Settings are not loaded" }
    val visibleIds = orbisVisibleModelConnections(providers).map { it.id }
    val index = visibleIds.indexOf(providerId)
    if (index < 0 || index == visibleIds.lastIndex) return this
    val next = visibleIds.toMutableList().apply {
        add(removeAt(index))
    }
    return reorderVisibleModelConnections(next)
}

internal fun Settings.moveVisibleModelConnectionBy(providerId: Uuid, delta: Int): Settings {
    check(!init) { "Settings are not loaded" }
    if (delta == 0) return this
    val visibleIds = orbisVisibleModelConnections(providers).map { it.id }
    val index = visibleIds.indexOf(providerId)
    if (index < 0) return this
    val target = (index + delta).coerceIn(0, visibleIds.lastIndex)
    if (target == index) return this
    val next = visibleIds.toMutableList().apply {
        add(target, removeAt(index))
    }
    return reorderVisibleModelConnections(next)
}

internal fun Settings.sortVisibleModelConnections(order: ModelConnectionSortOrder): Settings {
    check(!init) { "Settings are not loaded" }
    val visible = orbisVisibleModelConnections(providers)
    if (visible.size <= 1) return this
    val sorted = when (order) {
        ModelConnectionSortOrder.ENABLED_FIRST -> visible.sortedByDescending { it.enabled }
        ModelConnectionSortOrder.NAME_ASC -> {
            val collator = Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
            visible.sortedWith(compareBy<ProviderSetting> { it.name.isBlank() }
                .thenComparator { a, b ->
                    val primary = collator.compare(a.name.trim(), b.name.trim())
                    if (primary != 0) primary else a.name.trim().lowercase(Locale.ROOT)
                        .compareTo(b.name.trim().lowercase(Locale.ROOT))
                })
        }
        ModelConnectionSortOrder.NAME_DESC -> {
            val collator = Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
            visible.sortedWith(compareBy<ProviderSetting> { it.name.isBlank() }
                .thenComparator { a, b ->
                    val primary = collator.compare(b.name.trim(), a.name.trim())
                    if (primary != 0) primary else b.name.trim().lowercase(Locale.ROOT)
                        .compareTo(a.name.trim().lowercase(Locale.ROOT))
                })
        }
        ModelConnectionSortOrder.MODEL_COUNT_DESC -> visible.sortedByDescending { it.models.size }
        ModelConnectionSortOrder.REVERSE -> visible.reversed()
    }
    return reorderVisibleModelConnections(sorted.map { it.id })
}

internal fun filterVisibleModelConnections(
    visible: List<ProviderSetting>,
    query: String,
): List<ProviderSetting> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return visible
    val needle = trimmed.lowercase(Locale.ROOT)
    return visible.filter { provider ->
        if (provider.name.lowercase(Locale.ROOT).contains(needle)) return@filter true
        val protocol = provider::class.simpleName.orEmpty().lowercase(Locale.ROOT)
        if (protocol.contains(needle)) return@filter true
        val address = when (provider) {
            is ProviderSetting.OpenAI -> provider.baseUrl
            is ProviderSetting.Claude -> provider.baseUrl
            is ProviderSetting.Google -> if (provider.vertexAI) "${provider.projectId} ${provider.location}" else provider.baseUrl
        }
        if (address.lowercase(Locale.ROOT).contains(needle)) return@filter true
        provider.models.any { model ->
            model.displayName.lowercase(Locale.ROOT).contains(needle) ||
                model.modelId.lowercase(Locale.ROOT).contains(needle)
        }
    }
}

/** Transform the latest store value; never restore unrelated fields from a screen snapshot. */
internal fun Settings.replaceModelConnection(edited: ProviderSetting): Settings {
    check(!init) { "Settings are not loaded" }
    check(providers.any { it.id == edited.id }) { "The edited connection no longer exists" }
    return copy(providers = providers.map { if (it.id == edited.id) edited else it })
}

internal fun ProviderSetting.isValidModelConnectionDraft(): Boolean = name.isNotBlank() && when (this) {
    is ProviderSetting.OpenAI -> baseUrl.toHttpUrlOrNull() != null
    is ProviderSetting.Claude -> baseUrl.toHttpUrlOrNull() != null
    is ProviderSetting.Google -> if (vertexAI) projectId.isNotBlank() && location.isNotBlank()
        else baseUrl.toHttpUrlOrNull() != null
}

@Composable
fun ProviderConfigure(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    onEdit: (provider: ProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
    ) {
        if (!provider.builtIn) {
            Text("接口协议", style = MaterialTheme.typography.labelMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth().testTag("model-connection-protocol")) {
                ProviderSetting.Types.forEachIndexed { index, type ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = ProviderSetting.Types.size
                        ),
                        label = { Text(type.simpleName ?: "") },
                        selected = provider::class == type,
                        modifier = Modifier.testTag("model-connection-protocol-${type.simpleName}"),
                        onClick = { onEdit(provider.convertTo(type)) }
                    )
                }
            }
        }

        when (provider) {
            is ProviderSetting.OpenAI -> ProviderConfigureOpenAI(provider, onEdit)
            is ProviderSetting.Google -> ProviderConfigureGoogle(provider, onEdit)
            is ProviderSetting.Claude -> ProviderConfigureClaude(provider, onEdit)
        }
    }
}

fun ProviderSetting.convertTo(type: KClass<out ProviderSetting>): ProviderSetting {
    if (this::class == type) return this

    val apiKey = when (this) {
        is ProviderSetting.OpenAI -> this.apiKey
        is ProviderSetting.Google -> this.apiKey
        is ProviderSetting.Claude -> this.apiKey
    }
    val keyPoolMode = when (this) {
        is ProviderSetting.OpenAI -> this.keyPoolMode
        is ProviderSetting.Google -> this.keyPoolMode
        is ProviderSetting.Claude -> this.keyPoolMode
    }
    val sourceBaseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
    }
    val targetDefaultBaseUrl = when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI().baseUrl
        ProviderSetting.Google::class -> ProviderSetting.Google().baseUrl
        ProviderSetting.Claude::class -> ProviderSetting.Claude().baseUrl
        else -> error("Unsupported provider type: $type")
    }
    val convertedBaseUrl = sourceBaseUrl.convertToTargetBaseUrl(targetDefaultBaseUrl)

    return when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl, keyPoolMode = keyPoolMode
        )
        ProviderSetting.Google::class -> ProviderSetting.Google(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl, keyPoolMode = keyPoolMode
        )
        ProviderSetting.Claude::class -> ProviderSetting.Claude(
            id = this.id, enabled = this.enabled, name = this.name, models = this.models,
            balanceOption = this.balanceOption, builtIn = this.builtIn,
            description = this.description, shortDescription = this.shortDescription,
            apiKey = apiKey, baseUrl = convertedBaseUrl, keyPoolMode = keyPoolMode
        )
        else -> error("Unsupported provider type: $type")
    }
}

internal fun ProviderSetting.defaultBaseUrlForReset(): String {
    val defaultProvider = DEFAULT_PROVIDERS.find { it.id == id }
    if (defaultProvider != null) {
        when (this) {
            is ProviderSetting.OpenAI -> if (defaultProvider is ProviderSetting.OpenAI) return defaultProvider.baseUrl
            is ProviderSetting.Google -> if (defaultProvider is ProviderSetting.Google) return defaultProvider.baseUrl
            is ProviderSetting.Claude -> if (defaultProvider is ProviderSetting.Claude) return defaultProvider.baseUrl
        }
    }
    return when (this) {
        is ProviderSetting.OpenAI -> ProviderSetting.OpenAI().baseUrl
        is ProviderSetting.Google -> ProviderSetting.Google().baseUrl
        is ProviderSetting.Claude -> ProviderSetting.Claude().baseUrl
    }
}

internal fun ProviderSetting.resetBaseUrlToDefault(): ProviderSetting {
    val defaultBaseUrl = defaultBaseUrlForReset()
    return when (this) {
        is ProviderSetting.OpenAI -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Google -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Claude -> this.copy(baseUrl = defaultBaseUrl)
    }
}

internal fun ProviderSetting.isUsingDefaultBaseUrl(): Boolean {
    val baseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
    }
    return baseUrl == defaultBaseUrlForReset()
}

private fun String.convertToTargetBaseUrl(targetDefaultBaseUrl: String): String {
    val sourceUrl = this.toHttpUrlOrNull() ?: return this
    val sourceHost = sourceUrl.host.lowercase()
    if (sourceHost in OFFICIAL_PROVIDER_HOSTS) return targetDefaultBaseUrl
    val targetUrl = targetDefaultBaseUrl.toHttpUrlOrNull() ?: return this
    val convertedPath = sourceUrl.encodedPath.convertToTargetPath(targetUrl.encodedPath)
    return sourceUrl.newBuilder().encodedPath(convertedPath).build().toString()
}

private fun String.convertToTargetPath(targetPath: String): String {
    val source = this.normalizePath()
    val target = targetPath.normalizePath()
    val replaced = when {
        source.lowercase().endsWith(V1_BETA_SUFFIX) -> source.dropLast(V1_BETA_SUFFIX.length) + target
        source.lowercase().endsWith(V1_SUFFIX) -> source.dropLast(V1_SUFFIX.length) + target
        source.isBlank() -> target
        else -> source + target
    }
    return replaced.normalizePath()
}

private fun String.normalizePath(): String {
    val value = this.trim()
    if (value.isEmpty() || value == "/") return ""
    val path = if (value.startsWith("/")) value else "/$value"
    return path.trimEnd('/')
}

private fun String.isValidBaseUrl(): Boolean = this.toHttpUrlOrNull() != null

private const val OPENAI_OFFICIAL_HOST = "api.openai.com"
private const val GOOGLE_OFFICIAL_HOST = "generativelanguage.googleapis.com"
private const val CLAUDE_OFFICIAL_HOST = "api.anthropic.com"
private const val V1_SUFFIX = "/v1"
private const val V1_BETA_SUFFIX = "/v1beta"
private val OFFICIAL_PROVIDER_HOSTS = setOf(
    OPENAI_OFFICIAL_HOST,
    GOOGLE_OFFICIAL_HOST,
    CLAUDE_OFFICIAL_HOST
)

@Composable
private fun ProviderConfigureOpenAI(
    provider: ProviderSetting.OpenAI,
    onEdit: (provider: ProviderSetting.OpenAI) -> Unit
) {
    val toaster = LocalToaster.current

    if (provider.chatGptAccountId != null) {
        Text("ChatGPT 套餐连接 · 凭证仅保存在此设备的加密存储，不随配置导出。请在系统设置 → ChatGPT 套餐管理登录和授权。")
        OutlinedTextField(value = provider.name, onValueChange = { onEdit(provider.copy(name = it.trim())) },
            label = { Text("连接名称") }, modifier = Modifier.fillMaxWidth())
        Text("官方 Responses 接口；不支持的采样、输出长度和自定义请求参数不发送。不会回退到付费 API。")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("启用连接")
            Switch(checked = provider.enabled, onCheckedChange = { onEdit(provider.copy(enabled = it)) })
        }
        if (BuildConfig.ORBIS_ENABLED) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("GPT-6 系列 · 固定窗口会话标识（实验）")
                    Text("用于此套餐中 GPT-6、6.1、6.2 和 6.3 的已适配型号。手动对话按账户、连接、窗口和模型分别生成会话标识。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = provider.plan62Session,
                    onCheckedChange = { onEdit(provider.copy(plan62Session = it)) })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("6.2 与 6.3 · 主指令放入开头（实验）")
                    Text("仅用于此套餐中的 6.2 Sol、6.2 Astra 和 6.3 Astra 手动聊天。主指令前置可能影响回答风格。6 和 6.1 保留原布局。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = provider.plan62Prefix,
                    onCheckedChange = { onEdit(provider.copy(plan62Prefix = it)) })
            }
            CacheDiagnosticsControls(provider.cacheDiagnostics) { onEdit(provider.copy(cacheDiagnostics = it)) }
        }
        return
    }

    if (!BuildConfig.ORBIS_ENABLED) provider.description()

    OutlinedTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
    )

    var keyVisible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = provider.apiKey,
        onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { keyVisible = !keyVisible }) {
                Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
            }
        },
    )

    ApiKeyPoolModeSelector(
        apiKey = provider.apiKey,
        mode = provider.keyPoolMode,
        onModeChange = { onEdit(provider.copy(keyPoolMode = it)) },
    )

    OutlinedTextField(
        value = provider.baseUrl,
        onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        modifier = Modifier.fillMaxWidth(),
        isError = provider.baseUrl.isNotBlank() && !provider.baseUrl.isValidBaseUrl(),
    )

    OutlinedTextField(
        value = if (provider.useResponseApi) provider.responsesPath else provider.chatCompletionsPath,
        onValueChange = {
            onEdit(
                if (provider.useResponseApi) {
                    provider.copy(responsesPath = it.trim())
                } else {
                    provider.copy(chatCompletionsPath = it.trim())
                }
            )
        },
        label = { Text(stringResource(R.string.setting_provider_page_api_path)) },
        modifier = Modifier.fillMaxWidth(),
        enabled = !provider.builtIn,
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_enable))
        Switch(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) }
        )
    }

    val responseAPIWarning = stringResource(R.string.setting_provider_page_response_api_warning)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_response_api))
        Switch(
            checked = provider.useResponseApi,
            onCheckedChange = {
                onEdit(provider.copy(useResponseApi = it))
                if (it && provider.baseUrl.toHttpUrlOrNull()?.host != "api.openai.com") {
                    toaster.show(message = responseAPIWarning, type = ToastType.Warning)
                }
            }
        )
    }

    val isOfficialOpenAiApiKey = BuildConfig.ORBIS_ENABLED &&
        provider.chatGptAccountId == null &&
        provider.baseUrl.toHttpUrlOrNull()?.host.equals("api.openai.com", ignoreCase = true)
    if (isOfficialOpenAiApiKey && provider.useResponseApi) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.setting_provider_page_responses56_history))
                Text(
                    stringResource(R.string.setting_provider_page_responses56_history_detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = provider.responses56HistoryBreakpoints,
                onCheckedChange = { onEdit(provider.copy(responses56HistoryBreakpoints = it)) },
            )
        }
    }
    if (isOfficialOpenAiApiKey) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.setting_provider_page_openai_56_cache_ttl))
            Text(
                stringResource(R.string.setting_provider_page_openai_56_cache_ttl_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val visibleTtls = if (provider.useResponseApi || provider.openAi56CacheTtl == OpenAiPromptCacheTtl.HYBRID_12H_30M) {
                OpenAiPromptCacheTtl.entries
            } else {
                listOf(OpenAiPromptCacheTtl.DEFAULT_30M, OpenAiPromptCacheTtl.TWELVE_HOURS)
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                visibleTtls.forEachIndexed { index, ttl ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = visibleTtls.size,
                        ),
                        label = {
                            Text(
                                text = when (ttl) {
                                    OpenAiPromptCacheTtl.DEFAULT_30M ->
                                        stringResource(R.string.setting_provider_page_openai_56_cache_ttl_30m)
                                    OpenAiPromptCacheTtl.HYBRID_12H_30M ->
                                        stringResource(R.string.setting_provider_page_openai_56_cache_ttl_hybrid)
                                    OpenAiPromptCacheTtl.TWELVE_HOURS ->
                                        stringResource(R.string.setting_provider_page_openai_56_cache_ttl_12h)
                                },
                                maxLines = 1,
                            )
                        },
                        selected = provider.openAi56CacheTtl == ttl,
                        onClick = { onEdit(provider.copy(openAi56CacheTtl = ttl)) },
                    )
                }
            }
            if (provider.openAi56CacheTtl == OpenAiPromptCacheTtl.HYBRID_12H_30M &&
                (!provider.useResponseApi || !provider.responses56HistoryBreakpoints)
            ) {
                Text(
                    stringResource(R.string.setting_provider_page_openai_56_cache_ttl_hybrid_requires_breakpoints),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_include_history_reasoning))
        Switch(
            checked = provider.includeHistoryReasoning,
            onCheckedChange = { onEdit(provider.copy(includeHistoryReasoning = it)) }
        )
    }
    if (BuildConfig.ORBIS_ENABLED) {
        CacheDiagnosticsControls(provider.cacheDiagnostics) { onEdit(provider.copy(cacheDiagnostics = it)) }
    }
}

@Composable
private fun ProviderConfigureClaude(
    provider: ProviderSetting.Claude,
    onEdit: (provider: ProviderSetting.Claude) -> Unit
) {
    if (!BuildConfig.ORBIS_ENABLED) provider.description()

    OutlinedTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
    )

    var keyVisible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = provider.apiKey,
        onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { keyVisible = !keyVisible }) {
                Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
            }
        },
    )

    ApiKeyPoolModeSelector(
        apiKey = provider.apiKey,
        mode = provider.keyPoolMode,
        onModeChange = { onEdit(provider.copy(keyPoolMode = it)) },
    )

    OutlinedTextField(
        value = provider.baseUrl,
        onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        modifier = Modifier.fillMaxWidth(),
        isError = provider.baseUrl.isNotBlank() && !provider.baseUrl.isValidBaseUrl(),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_enable))
        Switch(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) }
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_claude_prompt_caching))
        Switch(
            checked = provider.promptCaching,
            onCheckedChange = { onEdit(provider.copy(promptCaching = it)) }
        )
    }

    if (provider.promptCaching) {
        Text(stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            ClaudePromptCacheTtl.entries.forEachIndexed { index, ttl ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = ClaudePromptCacheTtl.entries.size
                    ),
                    label = {
                        Text(
                            when (ttl) {
                                ClaudePromptCacheTtl.FIVE_MINUTES -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_5m)
                                ClaudePromptCacheTtl.ONE_HOUR -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_1h)
                            }
                        )
                    },
                    selected = provider.promptCacheTtl == ttl,
                    onClick = { onEdit(provider.copy(promptCacheTtl = ttl)) }
                )
            }
        }
    }
    if (BuildConfig.ORBIS_ENABLED) {
        CacheDiagnosticsControls(provider.cacheDiagnostics) { onEdit(provider.copy(cacheDiagnostics = it)) }
    }

}

@Composable
private fun ProviderConfigureGoogle(
    provider: ProviderSetting.Google,
    onEdit: (provider: ProviderSetting.Google) -> Unit
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val serviceAccountJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        try {
            val content = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()
                ?.readText()
                ?: return@rememberLauncherForActivityResult
            val json = Json.parseToJsonElement(content).jsonObject
            onEdit(
                provider.copy(
                    projectId = json["project_id"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.projectId,
                    serviceAccountEmail = json["client_email"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.serviceAccountEmail,
                    privateKey = json["private_key"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null } ?: provider.privateKey,
                )
            )
            toaster.show("Service account imported", type = ToastType.Success)
        } catch (e: Exception) {
            toaster.show("Failed to import: ${e.message}", type = ToastType.Error)
        }
    }

    if (!BuildConfig.ORBIS_ENABLED) provider.description()

    OutlinedTextField(
        value = provider.name,
        onValueChange = { onEdit(provider.copy(name = it.trim())) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
    )

    if (!(provider.vertexAI && provider.useServiceAccount)) {
        var keyVisible by remember { mutableStateOf(false) }
        OutlinedTextField(
            value = provider.apiKey,
            onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 3,
            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { keyVisible = !keyVisible }) {
                    Icon(if (keyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
                }
            },
        )

        ApiKeyPoolModeSelector(
            apiKey = provider.apiKey,
            mode = provider.keyPoolMode,
            onModeChange = { onEdit(provider.copy(keyPoolMode = it)) },
        )
    }

    if (!provider.vertexAI) {
        OutlinedTextField(
            value = provider.baseUrl,
            onValueChange = { onEdit(provider.copy(baseUrl = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
            modifier = Modifier.fillMaxWidth(),
            isError = provider.baseUrl.isNotBlank() && (
                !provider.baseUrl.isValidBaseUrl() || !provider.baseUrl.endsWith("/v1beta")
                ),
            supportingText = if (!provider.baseUrl.endsWith("/v1beta")) {
                { Text("The base URL usually ends with `/v1beta`") }
            } else null,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_enable))
        Switch(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) }
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.setting_provider_page_vertex_ai))
        Switch(
            checked = provider.vertexAI,
            onCheckedChange = { onEdit(provider.copy(vertexAI = it)) }
        )
    }

    if (provider.vertexAI) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.setting_provider_page_use_service_account))
            Switch(
                checked = provider.useServiceAccount,
                onCheckedChange = { onEdit(provider.copy(useServiceAccount = it)) }
            )
        }
    }

    if (provider.vertexAI && provider.useServiceAccount) {
        OutlinedButton(
            onClick = { serviceAccountJsonLauncher.launch(arrayOf("application/json", "*/*")) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.setting_provider_page_import_service_account_json))
        }

        OutlinedTextField(
            value = provider.serviceAccountEmail,
            onValueChange = { onEdit(provider.copy(serviceAccountEmail = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_service_account_email)) },
            modifier = Modifier.fillMaxWidth(),
        )

        var privateKeyVisible by remember { mutableStateOf(false) }
        OutlinedTextField(
            value = provider.privateKey,
            onValueChange = { onEdit(provider.copy(privateKey = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_private_key)) },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 6,
            minLines = 3,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
            visualTransformation = if (privateKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { privateKeyVisible = !privateKeyVisible }) {
                    Icon(if (privateKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
                }
            },
        )

        OutlinedTextField(
            value = provider.location,
            onValueChange = { onEdit(provider.copy(location = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_location)) },
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = provider.projectId,
            onValueChange = { onEdit(provider.copy(projectId = it.trim())) },
            label = { Text(stringResource(R.string.setting_provider_page_project_id)) },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (BuildConfig.ORBIS_ENABLED) {
        CacheDiagnosticsControls(provider.cacheDiagnostics) { onEdit(provider.copy(cacheDiagnostics = it)) }
    }
}

@Composable
private fun ApiKeyPoolModeSelector(
    apiKey: String,
    mode: ApiKeyPoolMode,
    onModeChange: (ApiKeyPoolMode) -> Unit,
) {
    val keyCount = remember(apiKey) { KeyRoulette.splitKeys(apiKey).size }
    if (keyCount <= 1 && mode == ApiKeyPoolMode.ROUND_ROBIN) {
        Text(
            text = "支持填多把密钥（用换行、空格或逗号分隔），填满 2 把后可选择轮换或顺位主备。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = if (keyCount > 1) "多密钥策略（已识别 $keyCount 把，按填写顺序编号）" else "多密钥策略",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth().testTag("provider-key-pool-mode")) {
            val options = listOf(
                ApiKeyPoolMode.ROUND_ROBIN to "轮换（默认）",
                ApiKeyPoolMode.ORDERED_FAILOVER to "顺位主备",
            )
            options.forEachIndexed { index, (option, label) ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    selected = mode == option,
                    onClick = { onModeChange(option) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("provider-key-pool-${option.name.lowercase()}"),
                )
            }
        }
        Text(
            text = if (mode == ApiKeyPoolMode.ORDERED_FAILOVER) {
                "优先使用第 1 把密钥；仅在触发限流 (429) 或额度耗尽 (402) 时自动切到下一把并冷却 1–5 分钟，认证失败或参数错误不会盲切。"
            } else {
                "每次请求按最久未使用轮换分发；若只想额度用尽再切备用，可改为「顺位主备」。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CacheDiagnosticsControls(enabled: Boolean, onEnabledChange: (Boolean) -> Unit) {
    val toaster = LocalToaster.current
        val context = LocalContext.current
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("记录缓存排查信息")
                Text("仅保存在本机：请求长度、共同前缀、缓存用量及请求变化。不记录对话、密钥或地址，不自动上传。", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = onEnabledChange)
        }
        Row {
            OutlinedButton(onClick = {
                val value = me.rerere.rikkahub.data.ai.LocalPrefixDiagnostics.export(context)
                context.getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Orbis缓存诊断", value))
                toaster.show("缓存诊断已复制")
            }) { Text("复制诊断") }
            OutlinedButton(onClick = { me.rerere.rikkahub.data.ai.LocalPrefixDiagnostics.clear(context); toaster.show("本机诊断已清空") }) { Text("清空诊断") }
        }
}
