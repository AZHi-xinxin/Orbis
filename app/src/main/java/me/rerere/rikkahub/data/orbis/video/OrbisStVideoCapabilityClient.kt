package me.rerere.rikkahub.data.orbis.video

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.StVideoCapability
import me.rerere.ai.provider.providers.openai.parseStAudioEnabledFromModelsJson
import me.rerere.ai.provider.providers.openai.parseStVideoCapabilitiesFromModelsJson
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.ui.pages.orbis.orbisGatewayModelsUrl
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

private const val ST_VIDEO_MODELS_MAX_BYTES = 1024 * 1024
private const val ST_VIDEO_CACHE_TTL_MS = 30_000L

/**
 * Discovers live `st-video/1` (`responses_video_read` / `google_inline_video`) capabilities strictly
 * from the current ST OpenAI-compatible connection's authenticated `GET /v1/models` response.
 *
 * - Never guesses by model name.
 * - Never enables on Responses API (`useResponsesApi == true`), non-OpenAI providers, or direct
 *   `api.openai.com`.
 * - Fails closed to `null` (falling back to local keyframes) on any HTTP, timeout, or schema mismatch.
 */
internal object OrbisStVideoCapabilityClient {

    private data class DirectoryCapabilities(
        val videoByModelId: Map<String, StVideoCapability>,
        val audioEnabledByModelId: Map<String, Boolean>,
    )

    private data class CacheEntry(
        val fetchedAtMs: Long,
        val capabilities: DirectoryCapabilities,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun isEligibleStOpenAiRoute(
        provider: ProviderSetting?,
        model: Model?,
        effectiveModelIdOverride: String? = null,
    ): Boolean {
        if (provider !is ProviderSetting.OpenAI || !provider.enabled || provider.useResponseApi) return false
        val targetModelId = effectiveModelIdOverride?.trim() ?: model?.modelId?.trim().orEmpty()
        if (model == null || model.type != ModelType.CHAT || targetModelId.isBlank()) return false
        val rawUrl = provider.baseUrl.trim()
        if (rawUrl.isEmpty()) return false
        val host = runCatching { URI(rawUrl).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return false
        if (host == "api.openai.com") return false
        return runCatching { orbisGatewayModelsUrl(rawUrl) }.isSuccess
    }

    suspend fun resolveCapability(
        client: OkHttpClient,
        provider: ProviderSetting?,
        model: Model?,
        effectiveModelIdOverride: String? = null,
        forceRefresh: Boolean = false,
        nowMs: () -> Long = System::currentTimeMillis,
    ): StVideoCapability? {
        val targetModelId = effectiveModelIdOverride?.trim()?.takeIf { it.isNotEmpty() } ?: model?.modelId ?: return null
        val directory = resolveDirectory(
            client = client,
            provider = provider,
            model = model,
            effectiveModelIdOverride = targetModelId,
            forceRefresh = forceRefresh,
            nowMs = nowMs,
        ) ?: return null
        return directory.videoByModelId[targetModelId]
    }

    /**
     * Resolves read-only `st_audio.enabled` from the same authenticated `GET /v1/models` cache.
     * Returns `true` when ST permits `input_audio`, `false` when ST explicitly disables it, or
     * `null` when unavailable/missing (preserving legacy behavior).
     */
    suspend fun resolveAudioEnabled(
        client: OkHttpClient,
        provider: ProviderSetting?,
        model: Model?,
        effectiveModelIdOverride: String? = null,
        forceRefresh: Boolean = false,
        nowMs: () -> Long = System::currentTimeMillis,
    ): Boolean? {
        val targetModelId = effectiveModelIdOverride?.trim()?.takeIf { it.isNotEmpty() } ?: model?.modelId ?: return null
        val directory = resolveDirectory(
            client = client,
            provider = provider,
            model = model,
            effectiveModelIdOverride = targetModelId,
            forceRefresh = forceRefresh,
            nowMs = nowMs,
        ) ?: return null
        return directory.audioEnabledByModelId[targetModelId]
    }

    private suspend fun resolveDirectory(
        client: OkHttpClient,
        provider: ProviderSetting?,
        model: Model?,
        effectiveModelIdOverride: String?,
        forceRefresh: Boolean,
        nowMs: () -> Long,
    ): DirectoryCapabilities? {
        if (!isEligibleStOpenAiRoute(provider, model, effectiveModelIdOverride)) return null
        val openAi = provider as ProviderSetting.OpenAI
        val key = KeyRoulette.default().next(openAi.apiKey, openAi.id.toString())
        val cacheKey = "${openAi.id}|${openAi.baseUrl.trim()}|${fingerprint(key)}"
        val now = nowMs()
        if (!forceRefresh) {
            cache[cacheKey]?.let { entry ->
                if (now - entry.fetchedAtMs in 0L..ST_VIDEO_CACHE_TTL_MS) {
                    return entry.capabilities
                }
            }
        }
        val fetched = fetchDirectoryCapabilities(client, openAi, key) ?: return null
        cache[cacheKey] = CacheEntry(fetchedAtMs = nowMs(), capabilities = fetched)
        return fetched
    }

    internal fun clearCacheForTesting() {
        cache.clear()
    }

    private suspend fun fetchDirectoryCapabilities(
        client: OkHttpClient,
        provider: ProviderSetting.OpenAI,
        apiKey: String,
    ): DirectoryCapabilities? = withContext(Dispatchers.IO) {
        val readClient = client.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
        }.cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .callTimeout(12, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        try {
            val url = orbisGatewayModelsUrl(provider.baseUrl)
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .get()
            if (apiKey.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
            val call = readClient.newCall(reqBuilder.build())
            val response = suspendCancellableCoroutine<Response> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        continuation.resume(response) { _, value, _ -> value.close() }
                    }
                })
            }
            response.use { res ->
                if (!res.isSuccessful) return@withContext null
                val body = res.body
                if (body.contentLength() > ST_VIDEO_MODELS_MAX_BYTES) return@withContext null
                val source = body.source()
                if (source.request(ST_VIDEO_MODELS_MAX_BYTES.toLong() + 1L)) return@withContext null
                val raw = source.buffer.readUtf8()
                if (apiKey.isNotEmpty() && raw.contains(apiKey)) return@withContext null
                DirectoryCapabilities(
                    videoByModelId = parseStVideoCapabilitiesFromModelsJson(raw),
                    audioEnabledByModelId = parseStAudioEnabledFromModelsJson(raw),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun fingerprint(secret: String): String {
        if (secret.isEmpty()) return "none"
        return MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
    }
}
