package me.rerere.rikkahub.data.orbis.integration

import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.cloudtools.cloudReadBounded
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal const val ATLAS_RESPONSE_LIMIT = 1024 * 1024
internal const val ATLAS_SUMMARY_ROUTE = "/v1/st/atlas/summary"
internal const val ATLAS_ORBIT_ROUTE = "/v1/st/atlas/orbit"
internal const val ATLAS_SUMMARY_SCHEMA = "orbis.st.atlas-summary/1"
internal const val ATLAS_SUMMARY_RESULT_SCHEMA = "orbis.st.atlas-summary-result/1"
internal const val ATLAS_SUMMARY_PROBE_ID = "0000000000000000000000000000000000000000000000000000000000000000"
internal const val ATLAS_SUMMARY_RESPONSE_LIMIT = 4096
internal const val ATLAS_SUMMARY_MAX_CODE_POINTS = 58
internal val ATLAS_HEX64_REGEX = Regex("[0-9a-f]{64}")
internal val ATLAS_DEVICE_TOKEN_REGEX = Regex("orb_atlas_[A-Za-z0-9_-]{43}")
private val ATLAS_GATEWAY_KEY_REGEX = Regex("[!-~]{32,4089}")

internal class OrbisAtlasException(val reason: String) : IOException(reason)

internal class OrbisAtlasSummaryException(val reason: String) : IOException(when (reason) {
    "invalid_key" -> "请填写 ST 连接里的单个网关密钥，并与地址分开。"
    "invalid_token" -> "当前星图连接未持有可验证的 ST 设备授权，请先使用 ST 便捷授权连接。"
    "unauthorized" -> "摘要授权未通过，请检查网关密钥和 ST 摘要开关。"
    "unsupported" -> "当前 ST 版本暂未提供一句话摘要，请先更新 ST。"
    "rate_limited" -> "摘要请求过于频繁，请稍后再试。"
    "invalid_response" -> "ST 返回的摘要数据格式异常，请核对网关和版本。"
    "storage" -> "本机摘要授权暂时无法安全读写，请解锁手机后重试。"
    "grant_changed" -> "星图绑定已变化，请刷新后重试。"
    else -> "暂时无法连接 ST 读取摘要；星盘、时间与关联不受影响。"
})

internal interface AtlasSummaryTransport {
    suspend fun authorizeSummary(baseUrl: String, token: String, gatewayKey: String): String
    suspend fun loadSummary(baseUrl: String, token: String, proof: String, starId: String): String?
    suspend fun loadOrbit(baseUrl: String, token: String, proof: String, starIds: List<String>): String? = null
}

internal fun isAtlasDeviceToken(token: String?): Boolean =
    token != null && ATLAS_DEVICE_TOKEN_REGEX.matches(token)

internal fun isAtlasSummaryGatewayKey(baseUrl: String, gatewayKey: String?): Boolean {
    val trimmed = gatewayKey?.trim() ?: return false
    if (!ATLAS_GATEWAY_KEY_REGEX.matches(trimmed)) return false
    if (trimmed.startsWith("orb_atlas_") || ',' in trimmed) return false
    val normalized = runCatching { normalizeOrbisIntegrationUrl(baseUrl) }.getOrNull() ?: return false
    return !normalized.contains(trimmed) && !baseUrl.contains(trimmed)
}

internal fun computeAtlasSummaryProof(baseUrl: String, token: String, gatewayKey: String): String {
    if (!isAtlasDeviceToken(token)) throw OrbisAtlasSummaryException("invalid_token")
    val trimmed = gatewayKey.trim()
    if (!isAtlasSummaryGatewayKey(baseUrl, trimmed)) throw OrbisAtlasSummaryException("invalid_key")
    val tokenHash = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.US_ASCII))
        .joinToString("") { "%02x".format(it) }
    val keyBytes = trimmed.toByteArray(Charsets.US_ASCII)
    return try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val payload = "$ATLAS_SUMMARY_SCHEMA\n$tokenHash".toByteArray(Charsets.US_ASCII)
        mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        throw OrbisAtlasSummaryException("storage")
    } finally {
        keyBytes.fill(0)
    }
}

internal fun isValidAtlasSummaryLine(line: String): Boolean {
    if (line.codePointCount(0, line.length) > ATLAS_SUMMARY_MAX_CODE_POINTS) return false
    var i = 0
    while (i < line.length) {
        val cp = line.codePointAt(i)
        val kind = Character.getType(cp)
        if (cp == '<'.code || cp == '>'.code ||
            kind == Character.CONTROL.toInt() ||
            kind == Character.FORMAT.toInt() ||
            kind == Character.SURROGATE.toInt() ||
            kind == Character.LINE_SEPARATOR.toInt() ||
            kind == Character.PARAGRAPH_SEPARATOR.toInt()
        ) return false
        i += Character.charCount(cp)
    }
    return true
}

internal fun parseOrbisAtlasSummary(bytes: ByteArray, expectedId: String): String? {
    try {
        require(ATLAS_HEX64_REGEX.matches(expectedId))
        require(bytes.size <= ATLAS_SUMMARY_RESPONSE_LIMIT)
        val root = atlasBootstrapObject(bytes)
        require(root.keys == setOf("schema", "id", "line"))
        require(root.bootstrapString("schema") == ATLAS_SUMMARY_RESULT_SCHEMA)
        require(root.bootstrapString("id") == expectedId)
        val rawLine = root.getValue("line")
        if (rawLine == JsonNull) return null
        val primitive = rawLine.jsonPrimitive
        require(primitive.isString)
        val line = primitive.content
        require(expectedId != ATLAS_SUMMARY_PROBE_ID)
        require(isValidAtlasSummaryLine(line))
        return line.takeIf { it.trim().isNotEmpty() }
    } catch (_: Exception) {
        throw OrbisAtlasSummaryException("invalid_response")
    }
}

/** Bound nesting before the recursive JSON parser; duplicate object keys are never last-wins. */
private fun checkAtlasJsonStructure(text: String, maxStringChars: Int = 512) {
    val stack = ArrayList<MutableSet<String>?>()
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '{', '[' -> {
                require(stack.size < 16)
                stack.add(if (text[i] == '{') HashSet() else null)
            }
            '}', ']' -> { require(stack.isNotEmpty()); stack.removeAt(stack.lastIndex) }
            '"' -> {
                val start = i++
                while (i < text.length && text[i] != '"') {
                    if (text[i] == '\\') i++
                    i++
                }
                require(i < text.length && i - start <= maxStringChars)
                var next = i + 1
                while (next < text.length && text[next].isWhitespace()) next++
                if (next < text.length && text[next] == ':') {
                    val keys = stack.lastOrNull() ?: error("invalid_object")
                    val key = Json.parseToJsonElement(text.substring(start, i + 1)).jsonPrimitive.content
                    require(keys.add(key))
                }
            }
        }
        i++
    }
    require(stack.isEmpty())
}

private val ATLAS_EXACT_INT_REGEX = Regex("(?:0|[1-9][0-9]{0,18})")

/**
 * Projects optional `/v1/st/atlas/orbit` response against the active snapshot's original star index order.
 * Returns a JS-safe JSON string suitable for `window.orbisOrbit(...)`.
 */
internal fun parseOrbisAtlasOrbit(bytes: ByteArray, starIds: List<String>): String {
    try {
        require(bytes.size <= ATLAS_RESPONSE_LIMIT)
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        checkAtlasJsonStructure(text, maxStringChars = 32768)
        val root = Json.parseToJsonElement(text).jsonObject
        val identity = root.getValue("identity").jsonArray
        val merges = root.getValue("merges").jsonArray
        val transient = root.getValue("transient").jsonArray
        val identityMore = root.getValue("identityMore").jsonPrimitive.let {
            require(!it.isString)
            it.boolean
        }
        fun exactLong(el: JsonElement, min: Long, max: Long): Long {
            val p = el.jsonPrimitive
            require(!p.isString && ATLAS_EXACT_INT_REGEX.matches(p.content))
            val n = p.content.toLong()
            require(n in min..max)
            return n
        }
        fun stringValue(el: JsonElement): String = el.jsonPrimitive.let { require(it.isString); it.content }

        val indexes = HashMap<String, Int>(starIds.size * 2)
        starIds.forEachIndexed { idx, id -> indexes[id] = idx }

        val out = buildJsonObject {
            putJsonArray("identity") {
                val limit = minOf(identity.size, 5)
                for (i in 0 until limit) add(stringValue(identity[i]))
            }
            put("identityMore", identity.size > 5 || identityMore)
            putJsonArray("merges") {
                for (entry in merges) {
                    val obj = entry.jsonObject
                    val into = indexes[stringValue(obj.getValue("id"))] ?: continue
                    val stampEl = obj.getValue("t")
                    val count = exactLong(obj.getValue("count"), 1L, 9007199254740991L)
                    addJsonObject {
                        put("into", into)
                        if (stampEl == JsonNull) put("t", JsonNull)
                        else put("t", exactLong(stampEl, 0L, 253402271999998L))
                        put("count", count)
                    }
                }
            }
            putJsonArray("transient") {
                for (entry in transient) {
                    val obj = entry.jsonObject
                    val t = exactLong(obj.getValue("t"), 0L, 253402271999998L)
                    val expires = exactLong(obj.getValue("expires"), 0L, 253402271999998L)
                    val line = stringValue(obj.getValue("line"))
                    addJsonObject {
                        put("t", t)
                        put("expires", expires)
                        put("line", line)
                    }
                }
            }
        }
        return out.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    } catch (_: Exception) {
        throw OrbisAtlasSummaryException("invalid_response")
    }
}

/** Strict allowlist: an endpoint returning text/summary/body instead of metadata is rejected. */
internal fun parseOrbisAtlas(bytes: ByteArray): Atlas.Snapshot {
    try {
        require(bytes.size <= ATLAS_RESPONSE_LIMIT)
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        checkAtlasJsonStructure(text)
        val root = Json.parseToJsonElement(text).jsonObject
        require(root.keys == setOf("schema", "generatedAt", "truncated", "stars", "edges"))
        fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.let { require(it.isString); it.content }
        fun time(value: String): String {
            require(value.length in 1..80)
            val instant = Instant.parse(value)
            // Match the Python metadata adapter's date range. Instant.MAX/MIN
            // parse successfully but cannot safely be formatted by the UI.
            require(instant >= Instant.parse("0001-01-01T00:00:00Z") &&
                instant <= Instant.parse("9999-12-31T23:59:59.999999999Z"))
            return instant.toString()
        }
        require(root.string("schema") == "orbis.st.atlas/1")
        val generatedAt = time(root.string("generatedAt"))
        val truncated = root.getValue("truncated").jsonPrimitive.let { require(!it.isString); it.boolean }
        val rawStars = root.getValue("stars").jsonArray
        val rawEdges = root.getValue("edges").jsonArray
        require(rawStars.size <= 2000 && rawEdges.size <= 5000)
        val seen = HashSet<String>()
        val stars = rawStars.map { element ->
            val star = element.jsonObject
            require(star.keys == setOf("id", "type", "storedAt"))
            val id = star.string("id")
            require(Regex("[0-9a-f]{64}").matches(id) && seen.add(id))
            val type = star.string("type")
            require(type in Atlas.SUPPORTED_TYPES)
            Atlas.Star(id, type, time(star.string("storedAt")))
        }
        val index = stars.mapIndexed { i, star -> star.id to i }.toMap()
        val edges = rawEdges.map { element ->
            val edge = element.jsonObject
            require(edge.keys == setOf("a", "b"))
            val a = index[edge.string("a")] ?: error("invalid_endpoint")
            val b = index[edge.string("b")] ?: error("invalid_endpoint")
            require(a != b)
            Atlas.Edge(minOf(a, b), maxOf(a, b))
        }.distinct()
        return Atlas.Snapshot(stars, edges, generatedAt, truncated)
    } catch (_: Exception) { throw OrbisAtlasException("invalid_metadata") }
}

internal class OrbisAtlasClient : AtlasSummaryTransport {
    // Never borrow the model HTTP client: no logging, provider proxy, cookies or credential redirects.
    internal val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).proxy(Proxy.NO_PROXY).authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE).cookieJar(CookieJar.NO_COOKIES).cache(null)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun load(credential: OrbisConnectionCredential): Atlas.Snapshot = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(normalizeOrbisIntegrationUrl(credential.baseUrl) + "/v1/atlas")
            .header("Authorization", "Bearer ${credential.token}").header("Accept", "application/json").get().build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(OrbisAtlasException("unavailable"))
            }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use {
                    if (!it.isSuccessful) throw OrbisAtlasException(when(it.code) {
                        401, 403 -> "unauthorized"; 404 -> "endpoint_missing"; else -> "unavailable"
                    })
                    if (it.body.contentType()?.subtype != "json") throw OrbisAtlasException("invalid_metadata")
                    if (it.body.contentLength() > ATLAS_RESPONSE_LIMIT) throw OrbisAtlasException("invalid_metadata")
                    parseOrbisAtlas(it.body.byteStream().use { stream -> stream.cloudReadBounded(ATLAS_RESPONSE_LIMIT) })
                } }
                if (!continuation.isActive) return
                result.fold(onSuccess = { continuation.resume(it) }, onFailure = {
                    continuation.resumeWithException(it as? OrbisAtlasException ?: OrbisAtlasException("invalid_metadata"))
                })
            }
        })
    }

    override suspend fun authorizeSummary(baseUrl: String, token: String, gatewayKey: String): String {
        val proof = computeAtlasSummaryProof(baseUrl, token, gatewayKey)
        val probe = loadSummary(baseUrl, token, proof, ATLAS_SUMMARY_PROBE_ID)
        if (probe != null) throw OrbisAtlasSummaryException("invalid_response")
        return proof
    }

    override suspend fun loadSummary(baseUrl: String, token: String, proof: String, starId: String): String? {
        if (!isAtlasDeviceToken(token)) throw OrbisAtlasSummaryException("invalid_token")
        if (!ATLAS_HEX64_REGEX.matches(proof) || !ATLAS_HEX64_REGEX.matches(starId)) {
            throw OrbisAtlasSummaryException("invalid_response")
        }
        val tokenVerifier = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        if (starId == proof || starId == tokenVerifier) throw OrbisAtlasSummaryException("invalid_response")
        val normalizedBase = try {
            normalizeOrbisIntegrationUrl(baseUrl)
        } catch (_: Exception) {
            throw OrbisAtlasSummaryException("unavailable")
        }
        if (normalizedBase.contains(token) || normalizedBase.contains(proof)) {
            throw OrbisAtlasSummaryException("unavailable")
        }
        val url = normalizedBase + ATLAS_SUMMARY_ROUTE
        val payloadBytes = buildJsonObject {
            put("schema", ATLAS_SUMMARY_SCHEMA)
            put("id", starId)
        }.toString().toByteArray(Charsets.UTF_8)
        check(payloadBytes.size in 1..2048)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("X-Atlas-Summary-Proof", proof)
            .header("Accept", "application/json")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .post(payloadBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(OrbisAtlasSummaryException("unavailable"))
                    }
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { res ->
                            if (res.code != 200) {
                                throw OrbisAtlasSummaryException(when (res.code) {
                                    401, 403 -> "unauthorized"
                                    404, 405 -> "unsupported"
                                    429 -> "rate_limited"
                                    else -> "unavailable"
                                })
                            }
                            if (res.request.url.toString() != url) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            if (res.body.contentType()?.subtype != "json") {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val encoding = res.header("Content-Encoding")?.trim()
                            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val declaredLength = res.body.contentLength()
                            if (declaredLength > ATLAS_SUMMARY_RESPONSE_LIMIT) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val raw = res.body.byteStream().use { stream ->
                                stream.cloudReadBounded(ATLAS_SUMMARY_RESPONSE_LIMIT)
                            }
                            if (declaredLength >= 0 && raw.size.toLong() != declaredLength) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            parseOrbisAtlasSummary(raw, starId)
                        }
                    }
                    if (!continuation.isActive) return
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = {
                            continuation.resumeWithException(
                                it as? OrbisAtlasSummaryException ?: OrbisAtlasSummaryException("invalid_response")
                            )
                        }
                    )
                }
            })
        }
    }

    override suspend fun loadOrbit(
        baseUrl: String,
        token: String,
        proof: String,
        starIds: List<String>,
    ): String? {
        if (!isAtlasDeviceToken(token)) throw OrbisAtlasSummaryException("invalid_token")
        if (!ATLAS_HEX64_REGEX.matches(proof)) throw OrbisAtlasSummaryException("invalid_response")
        val normalizedBase = try {
            normalizeOrbisIntegrationUrl(baseUrl)
        } catch (_: Exception) {
            throw OrbisAtlasSummaryException("unavailable")
        }
        if (normalizedBase.contains(token) || normalizedBase.contains(proof)) {
            throw OrbisAtlasSummaryException("unavailable")
        }
        val url = normalizedBase + ATLAS_ORBIT_ROUTE
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("X-Atlas-Summary-Proof", proof)
            .header("Accept", "application/json")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(OrbisAtlasSummaryException("unavailable"))
                    }
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { res ->
                            if (res.code == 404 || res.code == 405) return@use null
                            if (res.code != 200) {
                                throw OrbisAtlasSummaryException(when (res.code) {
                                    401, 403 -> "unauthorized"
                                    429 -> "rate_limited"
                                    else -> "unavailable"
                                })
                            }
                            if (res.request.url.toString() != url) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            if (res.body.contentType()?.subtype != "json") {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val encoding = res.header("Content-Encoding")?.trim()
                            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val declaredLength = res.body.contentLength()
                            if (declaredLength > ATLAS_RESPONSE_LIMIT) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            val raw = res.body.byteStream().use { stream ->
                                stream.cloudReadBounded(ATLAS_RESPONSE_LIMIT)
                            }
                            if (declaredLength >= 0 && raw.size.toLong() != declaredLength) {
                                throw OrbisAtlasSummaryException("invalid_response")
                            }
                            parseOrbisAtlasOrbit(raw, starIds)
                        }
                    }
                    if (!continuation.isActive) return
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = {
                            continuation.resumeWithException(
                                it as? OrbisAtlasSummaryException ?: OrbisAtlasSummaryException("invalid_response")
                            )
                        }
                    )
                }
            })
        }
    }
}
