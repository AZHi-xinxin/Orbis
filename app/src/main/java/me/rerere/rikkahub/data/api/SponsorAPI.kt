package me.rerere.rikkahub.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.model.Sponsor
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

internal const val ORBIS_AFDIAN_URL = "https://afdian.com/a/azhi1"
internal const val ORBIS_AFDIAN_CREATOR_USER_ID = "37f9a678c6e511edbce352540025c377"
private const val AFDIAN_PUBLIC_SPONSORS_ENDPOINT = "https://afdian.com/api/creator/get-sponsors"
private const val MAX_SPONSOR_PAGES = 5
private const val CACHE_TTL_MS = 10 * 60_000L

internal data class AfdianSponsorsPage(
    val sponsors: List<Sponsor>,
    val hasMore: Boolean,
)

private val sponsorJson = Json { ignoreUnknownKeys = true }

internal fun parseAfdianSponsorsPage(body: String): AfdianSponsorsPage {
    val root = sponsorJson.parseToJsonElement(body).jsonObject
    val ec = root["ec"]?.jsonPrimitive?.intOrNull ?: -1
    if (ec != 200) {
        val em = root["em"]?.jsonPrimitive?.content.orEmpty().ifBlank { "爱发电接口返回异常（$ec）" }
        throw IOException(em)
    }
    val data = root["data"] as? JsonObject ?: return AfdianSponsorsPage(emptyList(), hasMore = false)
    val hasMore = (data["has_more"]?.jsonPrimitive?.intOrNull ?: 0) != 0
    val rawList = data["list"]?.jsonArray.orEmpty()
    val sponsors = rawList.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val userId = item["user_id"]?.jsonPrimitive?.content?.trim().orEmpty()
        val name = item["name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val avatar = item["avatar"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (name.isEmpty() && avatar.isEmpty()) return@mapNotNull null
        Sponsor(
            userName = name.ifEmpty { "爱发电用户" },
            avatar = avatar,
            userId = userId,
        )
    }
    return AfdianSponsorsPage(sponsors = sponsors, hasMore = hasMore)
}

internal fun mergeAfdianSponsorPages(pages: List<AfdianSponsorsPage>): List<Sponsor> {
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<Sponsor>()
    for (page in pages) {
        for (sponsor in page.sponsors) {
            val dedupKey = sponsor.userId.ifBlank { "${sponsor.userName}|${sponsor.avatar}" }
            if (seen.add(dedupKey)) {
                result += sponsor
            }
        }
    }
    return result
}

interface SponsorAPI {
    suspend fun getSponsors(forceRefresh: Boolean = false): List<Sponsor>

    companion object {
        fun create(httpClient: OkHttpClient): SponsorAPI = OrbisAfdianSponsorAPI(httpClient)
    }
}

private class OrbisAfdianSponsorAPI(
    private val httpClient: OkHttpClient,
    private val creatorUserId: String = ORBIS_AFDIAN_CREATOR_USER_ID,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : SponsorAPI {
    private val cacheLock = Any()
    private var cachedSponsors: List<Sponsor>? = null
    private var cachedAtMs: Long = 0L

    override suspend fun getSponsors(forceRefresh: Boolean): List<Sponsor> {
        val now = clockMs()
        if (!forceRefresh) {
            synchronized(cacheLock) {
                val cached = cachedSponsors
                if (cached != null && now - cachedAtMs in 0L until CACHE_TTL_MS) {
                    return cached
                }
            }
        }
        val fetched = withContext(Dispatchers.IO) { fetchAllPages() }
        synchronized(cacheLock) {
            cachedSponsors = fetched
            cachedAtMs = clockMs()
        }
        return fetched
    }

    private fun fetchAllPages(): List<Sponsor> {
        val pages = mutableListOf<AfdianSponsorsPage>()
        for (page in 1..MAX_SPONSOR_PAGES) {
            val url = AFDIAN_PUBLIC_SPONSORS_ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("user_id", creatorUserId)
                .addQueryParameter("type", "new")
                .addQueryParameter("page", page.toString())
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Orbis-Android/3.0")
                .get()
                .build()
            val parsed = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("获取赞助用户列表失败（HTTP ${response.code}）")
                }
                val text = response.body.string()
                parseAfdianSponsorsPage(text)
            }
            pages += parsed
            if (!parsed.hasMore || parsed.sponsors.isEmpty()) break
        }
        return mergeAfdianSponsorPages(pages)
    }
}
