package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.os.Build
import android.os.StatFs
import kotlinx.serialization.encodeToString
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal data class OrbisSettingsDiagEvent(
    val timestampUtc: String,
    val action: String,
    val outcome: String,
    val elapsedMs: Long,
    val revBefore: Long? = null,
    val revAfter: Long? = null,
    val unavailable: Boolean? = null,
    val errorCode: String = "",
    val detail: String = "",
)

internal data class OrbisSettingsDiagEnvironment(
    val appVersion: String,
    val versionCode: Int,
    val sdkInt: Int,
    val deviceSummary: String,
    val dataStoreFileExists: Boolean,
    val dataStoreFileBytes: Long,
    val freeStorageMiB: Long,
)

/**
 * Zero-PII diagnostic ring buffer and plain-TXT exporter for settings persistence and model
 * connection issues. Never records API keys, URLs, hostnames, passwords, provider names, model
 * names, custom headers, or chat content.
 */
object OrbisSettingsDiagnostics {
    internal const val MAX_EVENTS = 30
    private val UTC_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    private val URL_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val SECRET_REGEX = Regex("(Bearer\\s+[A-Za-z0-9._~+/-]+=*|sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,})", RegexOption.IGNORE_CASE)
    private val HTTP_CODE_REGEX = Regex("\\b([45][0-9]{2})\\b")

    private val lock = Any()
    private val events = ArrayDeque<OrbisSettingsDiagEvent>(MAX_EVENTS)

    fun record(
        action: String,
        outcome: String,
        elapsedMs: Long = 0L,
        revBefore: Long? = null,
        revAfter: Long? = null,
        unavailable: Boolean? = null,
        errorCode: String = "",
        detail: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val entry = OrbisSettingsDiagEvent(
            timestampUtc = UTC_FMT.format(Instant.ofEpochMilli(nowMillis)),
            action = sanitizeToken(action, 32),
            outcome = sanitizeToken(outcome, 24),
            elapsedMs = elapsedMs.coerceAtLeast(0L),
            revBefore = revBefore,
            revAfter = revAfter,
            unavailable = unavailable,
            errorCode = sanitizeToken(errorCode, 48),
            detail = sanitizeDetail(detail),
        )
        synchronized(lock) {
            if (events.size >= MAX_EVENTS) {
                events.removeFirst()
            }
            events.addLast(entry)
        }
    }

    internal fun recentEvents(): List<OrbisSettingsDiagEvent> = synchronized(lock) { events.toList() }

    internal fun clearForTests() {
        synchronized(lock) { events.clear() }
    }

    fun sanitizeError(error: Throwable): String {
        val type = error.javaClass.simpleName.ifBlank { "Exception" }
        val raw = error.message.orEmpty()
        val httpCode = HTTP_CODE_REGEX.find(raw)?.groupValues?.getOrNull(1)
        val knownCode = when {
            raw.contains("settings_not_ready_or_read_failed") -> "settings_not_ready_or_read_failed"
            raw.contains("settings_snapshot_stale") -> "settings_snapshot_stale"
            raw.contains("settings_revision_not_advanced") -> "settings_revision_not_advanced"
            raw.contains("settings_source_not_ready") -> "settings_source_not_ready"
            raw.contains("siwc_vault_invalid") -> "siwc_vault_invalid"
            raw.contains("siwc_registration_missing") -> "siwc_registration_missing"
            error is kotlinx.coroutines.TimeoutCancellationException -> "timeout_15s"
            httpCode != null -> "http_$httpCode"
            else -> ""
        }
        return if (knownCode.isNotEmpty()) "$type:$knownCode" else type
    }

    fun userFriendlyFetchError(error: Throwable): String = when {
        error is kotlinx.coroutines.TimeoutCancellationException ->
            "拉取模型目录超时（15 秒），请检查接口地址、网络或代理；也可点右下角「＋」手动填写模型 ID。"
        error is java.net.UnknownHostException ->
            "无法解析服务器域名，请检查接口地址和网络/代理。"
        error is java.net.ConnectException ->
            "无法连接到接口服务器，请检查地址端口与代理设置。"
        error is javax.net.ssl.SSLException ->
            "TLS/证书握手失败，请检查代理或系统时间。"
        else -> {
            val raw = error.message.orEmpty()
            val httpCode = HTTP_CODE_REGEX.find(raw)?.groupValues?.getOrNull(1)
            when (httpCode) {
                "401" -> "接口鉴权失败（HTTP 401），请检查 API Key 是否正确或已过期。"
                "403" -> "接口拒绝访问（HTTP 403），请检查账号权限或代理地区。"
                "404" -> "未找到模型目录接口（HTTP 404），部分中转站不支持自动拉取，请点右下角「＋」手动填写模型 ID。"
                "429" -> "请求过于频繁或额度受限（HTTP 429），请稍后重试。"
                else -> {
                    val codePart = httpCode?.let { "（HTTP $it）" } ?: "（${error.javaClass.simpleName}）"
                    "拉取模型目录失败$codePart，请检查配置或点右下角「＋」手动添加模型 ID。"
                }
            }
        }
    }

    internal fun sanitizeDetail(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(URL_REGEX, "<url-redacted>")
            .replace(SECRET_REGEX, "<secret-redacted>")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(96)
    }

    private fun sanitizeToken(raw: String, maxLen: Int): String =
        raw.replace(Regex("[^A-Za-z0-9_.:/-]"), "_").take(maxLen)

    fun buildReport(
        context: Context,
        settings: Settings,
        protection: SettingsReadProtectionSnapshot,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val dsFile = File(context.applicationContext.filesDir, "datastore/settings.preferences_pb")
        val freeMiB = runCatching {
            StatFs(context.applicationContext.filesDir.absolutePath).availableBytes / (1024L * 1024L)
        }.getOrDefault(-1L)
        val env = OrbisSettingsDiagEnvironment(
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toString().toIntOrNull() ?: 0,
            sdkInt = Build.VERSION.SDK_INT,
            deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            dataStoreFileExists = dsFile.isFile,
            dataStoreFileBytes = if (dsFile.isFile) dsFile.length() else -1L,
            freeStorageMiB = freeMiB,
        )
        return formatReport(
            env = env,
            settings = settings,
            protection = protection,
            events = recentEvents(),
            nowMillis = nowMillis,
        )
    }

    internal fun formatReport(
        env: OrbisSettingsDiagEnvironment,
        settings: Settings,
        protection: SettingsReadProtectionSnapshot,
        events: List<OrbisSettingsDiagEvent>,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val providers = settings.providers
        val openAiCount = providers.count { it is ProviderSetting.OpenAI }
        val googleCount = providers.count { it is ProviderSetting.Google }
        val claudeCount = providers.count { it is ProviderSetting.Claude }
        val enabledProviders = providers.count { it.enabled }
        val allModels = providers.flatMap { it.models }
        val maxModelsPerProvider = providers.maxOfOrNull { it.models.size } ?: 0
        val dupProviderIds = providers.size - providers.map { it.id }.distinct().size
        val dupModelIds = allModels.size - allModels.map { it.id }.distinct().size
        val providersJsonBytes = runCatching { JsonInstant.encodeToString(providers).toByteArray(Charsets.UTF_8).size }.getOrDefault(-1)
        val assistantsJsonBytes = runCatching { JsonInstant.encodeToString(settings.assistants).toByteArray(Charsets.UTF_8).size }.getOrDefault(-1)
        val customThemesJsonBytes = runCatching { JsonInstant.encodeToString(settings.customThemes).toByteArray(Charsets.UTF_8).size }.getOrDefault(-1)
        val displaySettingJsonBytes = runCatching { JsonInstant.encodeToString(settings.displaySetting).toByteArray(Charsets.UTF_8).size }.getOrDefault(-1)
        val currentAssistant = settings.assistants.firstOrNull { it.id == settings.assistantId }
        val activeChatModelBound = (currentAssistant?.chatModelId ?: settings.chatModelId)?.let { id ->
            allModels.any { it.id == id }
        } ?: false

        return buildString {
            appendLine("Orbis 模型与设置写入诊断（零隐私纯文本）")
            appendLine("========================================")
            appendLine("说明：本报告不包含任何 API Key、中转站地址、账号密码、连接名、模型名或聊天内容。")
            appendLine("导出时间(UTC)：${UTC_FMT.format(Instant.ofEpochMilli(nowMillis))}")
            appendLine()
            appendLine("[1. 环境与存储]")
            appendLine("app_version=${env.appVersion} (code=${env.versionCode})")
            appendLine("android_sdk=${env.sdkInt}")
            appendLine("device=${env.deviceSummary}")
            appendLine("datastore_file_exists=${env.dataStoreFileExists}")
            appendLine("datastore_file_bytes=${env.dataStoreFileBytes}")
            appendLine("internal_free_mib=${env.freeStorageMiB}")
            appendLine()
            appendLine("[2. SettingsStore 读写保护状态]")
            appendLine("protection_unavailable=${protection.unavailable}")
            appendLine("protection_has_snapshot=${protection.hasSnapshot}")
            appendLine("protection_last_revision=${protection.lastRevision}")
            appendLine("ui_settings_init=${settings.init}")
            appendLine("ui_settings_read_revision=${settings.readRevision}")
            appendLine()
            appendLine("[3. 结构规模与一致性（仅计数与字节）]")
            appendLine("providers_total=${providers.size} (enabled=$enabledProviders, openai=$openAiCount, google=$googleCount, claude=$claudeCount)")
            appendLine("models_total=${allModels.size} (max_in_single_provider=$maxModelsPerProvider)")
            appendLine("duplicate_provider_ids=$dupProviderIds")
            appendLine("duplicate_model_ids=$dupModelIds")
            appendLine("assistants_total=${settings.assistants.size}")
            appendLine("active_chat_model_resolvable=$activeChatModelBound")
            appendLine("custom_themes_total=${settings.customThemes.size}")
            appendLine("lorebooks_total=${settings.lorebooks.size}")
            appendLine("mcp_servers_total=${settings.mcpServers.size}")
            appendLine("json_bytes.providers=$providersJsonBytes")
            appendLine("json_bytes.assistants=$assistantsJsonBytes")
            appendLine("json_bytes.custom_themes=$customThemesJsonBytes")
            appendLine("json_bytes.display_setting=$displaySettingJsonBytes")
            appendLine()
            appendLine("[4. 最近 ${events.size} 次写入与拉取记录（最多保留 $MAX_EVENTS 条）]")
            if (events.isEmpty()) {
                appendLine("(本次启动后尚未发生模型连接或设置写入/拉取事件)")
            } else {
                events.forEachIndexed { idx, ev ->
                    val revPart = if (ev.revBefore != null || ev.revAfter != null) {
                        " rev=${ev.revBefore ?: "-"}->${ev.revAfter ?: "-"}"
                    } else ""
                    val unavailPart = ev.unavailable?.let { " unavail=$it" }.orEmpty()
                    val errPart = if (ev.errorCode.isNotEmpty()) " err=${ev.errorCode}" else ""
                    val detailPart = if (ev.detail.isNotEmpty()) " detail=${ev.detail}" else ""
                    appendLine("${idx + 1}. ${ev.timestampUtc} | ${ev.action} | ${ev.outcome} | ${ev.elapsedMs}ms$revPart$unavailPart$errPart$detailPart")
                }
            }
        }
    }
}
