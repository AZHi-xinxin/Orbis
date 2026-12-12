package me.rerere.rikkahub.data.update

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

const val ST_RELEASES_PAGE = "https://github.com/AZHi-xinxin/StillerBrain/releases"
internal const val ST_LATEST_RELEASE_API = "https://api.github.com/repos/AZHi-xinxin/StillerBrain/releases/latest"
internal const val ST_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
private const val ST_PREFS_NAME = "orbis_st_updates_v1"
private const val ST_KEY_LAST_ATTEMPT = "last_attempt_at"
private const val ST_KEY_DISMISSED_TAG = "dismissed_tag"
private const val ST_MAX_RESPONSE_BYTES = 512 * 1024
private const val ST_LEGACY_BASELINE_VERSION = "1.0.2"

private val ST_IGNORED_COMMERCIAL_HOSTS = setOf(
    "api.openai.com",
    "api.anthropic.com",
    "generativelanguage.googleapis.com",
    "api.deepseek.com",
    "openrouter.ai",
    "api.groq.com",
    "api.x.ai",
    "dashscope.aliyuncs.com",
    "ark.cn-beijing.volces.com",
    "api.moonshot.cn",
    "api.siliconflow.cn",
    "api.minimax.chat",
    "api.zhipuai.cn",
    "open.bigmodel.cn",
    "api.mistral.ai",
    "api.together.xyz",
    "api.fireworks.ai",
    "api.perplexity.ai",
    "api.cohere.com",
)

private val stJson = Json { ignoreUnknownKeys = true }
private val stSemverRegex = Regex("v?(\\d{1,8})\\.(\\d{1,8})\\.(\\d{1,8})")

@Serializable
data class StPublishedRelease(
    val id: Long = 0,
    @SerialName("tag_name") val tag: String,
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val pageUrl: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

@Serializable
private data class StHealthPayload(
    val ok: Boolean = false,
    val service: String? = null,
    val version: String? = null,
)

internal data class StHealthProbeResult(
    val version: String?,
    val legacyPre103: Boolean,
)

data class StGatewayInstance(
    val providerName: String,
    val healthUrl: String,
    val version: String?,
    val legacyPre103: Boolean = false,
) {
    val displayVersion: String
        get() = version?.takeIf { it.isNotBlank() } ?: "1.0.2 或更早"
}

data class StUpdateCheck(
    val instances: List<StGatewayInstance> = emptyList(),
    val outdatedInstances: List<StGatewayInstance> = emptyList(),
    val latest: StPublishedRelease? = null,
    val updateAvailable: Boolean = false,
    val checked: Boolean = false,
) {
    val hasLegacyOutdated: Boolean
        get() = outdatedInstances.any { it.legacyPre103 }
}

internal fun stAutomaticCheckDue(now: Long, lastAttempt: Long): Boolean =
    lastAttempt == 0L || (now >= lastAttempt && now - lastAttempt >= ST_CHECK_INTERVAL_MS)

internal fun stVersionIsNewer(latestTag: String, installedVersion: String?): Boolean {
    fun parse(value: String): List<Long>? = stSemverRegex
        .matchEntire(value.trim())?.groupValues?.drop(1)?.map(String::toLong)

    val candidate = parse(latestTag) ?: return false
    val baseline = installedVersion?.trim()?.takeIf { it.isNotEmpty() } ?: ST_LEGACY_BASELINE_VERSION
    val current = parse(baseline) ?: return false
    return candidate.zip(current).firstOrNull { it.first != it.second }?.let { it.first > it.second } ?: false
}

internal fun stHealthUrlFromProviderBaseUrl(baseUrl: String): String? = runCatching {
    val raw = baseUrl.trim()
    if (raw.isEmpty()) return null
    val uri = URI(raw)
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.userInfo != null) return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    if (host in ST_IGNORED_COMMERCIAL_HOSTS) return null

    var path = (uri.rawPath ?: "").trimEnd('/')
    for (suffix in listOf("/chat/completions", "/responses", "/v1")) {
        if (path.endsWith(suffix, ignoreCase = true)) {
            path = path.dropLast(suffix.length).trimEnd('/')
        }
    }
    val healthPath = "$path/health"
    val authority = if (uri.port != -1) "$host:${uri.port}" else host
    "$scheme://$authority$healthPath"
}.getOrNull()

internal fun stCandidateEndpoints(
    providers: List<ProviderSetting>,
    extraEndpoints: List<Pair<String, String>> = emptyList(),
): List<Pair<String, String>> {
    val seen = linkedSetOf<String>()
    val result = mutableListOf<Pair<String, String>>()
    providers.filterIsInstance<ProviderSetting.OpenAI>()
        .filter { it.enabled }
        .forEach { provider ->
            val healthUrl = stHealthUrlFromProviderBaseUrl(provider.baseUrl) ?: return@forEach
            if (seen.add(healthUrl)) {
                result += (provider.name.ifBlank { "ST 网关" } to healthUrl)
            }
        }
    extraEndpoints.forEach { (label, rawUrl) ->
        val healthUrl = stHealthUrlFromProviderBaseUrl(rawUrl) ?: return@forEach
        if (seen.add(healthUrl)) {
            result += (label.ifBlank { "本机 ST" } to healthUrl)
        }
    }
    return result
}

internal fun parseStHealthResponse(jsonBody: String): StHealthProbeResult? = runCatching {
    val payload = stJson.decodeFromString<StHealthPayload>(jsonBody)
    if (!payload.ok || payload.service != "stillerbrain-gateway") return null
    val cleaned = payload.version?.trim()?.takeIf { stSemverRegex.matches(it) }
    StHealthProbeResult(version = cleaned, legacyPre103 = cleaned == null)
}.getOrNull()

internal fun parseStLatestRelease(jsonBody: String): StPublishedRelease? = runCatching {
    val release = stJson.decodeFromString<StPublishedRelease>(jsonBody)
    if (release.draft || release.prerelease) return null
    if (!stSemverRegex.matches(release.tag.trim())) return null
    if (!release.pageUrl.startsWith("$ST_RELEASES_PAGE/")) return null
    if ((release.body?.length ?: 0) > 300_000) return null
    release
}.getOrNull()

internal interface StUpdateStore {
    var lastAttemptAt: Long
    var dismissedTag: String?
}

private class SharedPrefsStUpdateStore(context: Context) : StUpdateStore {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(ST_PREFS_NAME, Context.MODE_PRIVATE) }

    override var lastAttemptAt: Long
        get() = prefs.getLong(ST_KEY_LAST_ATTEMPT, 0L)
        set(value) { prefs.edit { putLong(ST_KEY_LAST_ATTEMPT, value) } }

    override var dismissedTag: String?
        get() = prefs.getString(ST_KEY_DISMISSED_TAG, null)
        set(value) { prefs.edit { putString(ST_KEY_DISMISSED_TAG, value) } }
}

internal class StUpdateService(
    private val store: StUpdateStore,
    private val probeClient: OkHttpClient = defaultProbeClient(),
    private val releaseClient: OkHttpClient = defaultReleaseClient(),
    private val releaseApiUrl: String = ST_LATEST_RELEASE_API,
    private val clock: () -> Long = System::currentTimeMillis,
    private val userAgent: String = "Orbis-ST-Check/${BuildConfig.VERSION_NAME}",
) {
    constructor(context: Context) : this(store = SharedPrefsStUpdateStore(context))

    fun isDismissed(tag: String): Boolean = store.dismissedTag == tag

    fun dismissReminder(tag: String) {
        store.dismissedTag = tag
    }

    suspend fun check(
        providers: List<ProviderSetting>,
        force: Boolean = false,
        extraEndpoints: List<Pair<String, String>> = emptyList(),
    ): StUpdateCheck = withContext(Dispatchers.IO) {
        val candidates = stCandidateEndpoints(providers, extraEndpoints)
        if (candidates.isEmpty()) return@withContext StUpdateCheck()

        val now = clock()
        if (!force && !stAutomaticCheckDue(now, store.lastAttemptAt)) {
            return@withContext StUpdateCheck()
        }

        // Probe configured endpoints strictly via unauthenticated GET /health; never send API keys.
        val detected = candidates.mapNotNull { (name, healthUrl) ->
            probeGatewayHealth(name, healthUrl)
        }
        store.lastAttemptAt = now
        if (detected.isEmpty()) {
            return@withContext StUpdateCheck(checked = force)
        }

        val latest = fetchLatestRelease()
            ?: return@withContext StUpdateCheck(instances = detected, checked = true)

        val outdated = detected.filter { stVersionIsNewer(latest.tag, it.version) }
        StUpdateCheck(
            instances = detected,
            outdatedInstances = outdated,
            latest = latest,
            updateAvailable = outdated.isNotEmpty(),
            checked = true,
        )
    }

    private fun probeGatewayHealth(providerName: String, healthUrl: String): StGatewayInstance? = runCatching {
        val request = Request.Builder()
            .url(healthUrl)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)
            .build()
        probeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string()?.take(ST_MAX_RESPONSE_BYTES) ?: return null
            val parsed = parseStHealthResponse(body) ?: return null
            StGatewayInstance(
                providerName = providerName,
                healthUrl = healthUrl,
                version = parsed.version,
                legacyPre103 = parsed.legacyPre103,
            )
        }
    }.getOrNull()

    private fun fetchLatestRelease(): StPublishedRelease? = runCatching {
        val request = Request.Builder()
            .url(releaseApiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", userAgent)
            .build()
        releaseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string()?.take(ST_MAX_RESPONSE_BYTES) ?: return null
            parseStLatestRelease(body)
        }
    }.getOrNull()

    companion object {
        private fun defaultProbeClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()

        private fun defaultReleaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }
}
