package me.rerere.rikkahub.data.orbis.integration

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Normalizes a TechHub service URL while stripping common web UI suffixes users often paste
 * from a browser (such as `/ui`, `/ui/login`, `/rooms`, `/board`, or `/health`).
 *
 * Still enforces every [normalizeOrbisIntegrationUrl] boundary: HTTPS for public hosts,
 * private/LAN/Tailscale/loopback allowed for HTTP, and no embedded credentials, queries,
 * fragments, control characters, or encoded path separators.
 */
internal fun normalizeTechHubBaseUrl(raw: String): String {
    val trimmed = raw.trim()
    val normalized = normalizeOrbisIntegrationUrl(trimmed)
    val parsed = normalized.toHttpUrlOrNull() ?: throw OrbisConnectionInputException("invalid_address")
    val segments = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()
    if (segments.size >= 2 &&
        segments[segments.lastIndex - 1].equals("ui", ignoreCase = true) &&
        segments.last().equals("login", ignoreCase = true)
    ) {
        segments.removeAt(segments.lastIndex)
        segments.removeAt(segments.lastIndex)
    } else if (segments.isNotEmpty() && segments.last().lowercase() in TECH_HUB_STRIPPED_TAIL_SEGMENTS) {
        segments.removeAt(segments.lastIndex)
    }
    val builder = HttpUrl.Builder()
        .scheme(parsed.scheme)
        .host(parsed.host)
        .port(parsed.port)
    segments.forEach { builder.addPathSegment(it) }
    return normalizeOrbisIntegrationUrl(builder.build().toString())
}

private val TECH_HUB_STRIPPED_TAIL_SEGMENTS = setOf("ui", "rooms", "board", "health")

internal class OrbisTechHubWebException(
    val code: String,
    val httpStatus: Int? = null,
    override val message: String = code,
) : IOException(message)

/**
 * Pure-JVM security boundaries shared by the embedded TechHub WebView, cookie login,
 * 150 MiB attachment downloader, and `TechHubVoice` native audio upload bridge.
 */
internal object OrbisTechHubWebPolicy {
    const val USER_AGENT_SUFFIX = "OrbisTechHub/1 TechHubAndroid/0.2.4 TechHubDownload/1 TechHubVoice/1"
    const val MAX_DOWNLOAD_MIB = 150L
    const val MAX_DOWNLOAD_BYTES = MAX_DOWNLOAD_MIB * 1024L * 1024L
    const val MAX_VOICE_BYTES = 15L * 1024L * 1024L

    private val attachmentPathRe = Regex("^/attachments/[0-9a-fA-F]{32}$")
    private val roomRe = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val identRe = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val replyRe = Regex("^[0-9a-fA-F-]{1,64}$")
    private val safeMimeRe = Regex("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$")

    private fun effectivePort(uri: URI): Int = when {
        uri.port >= 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    private fun normalizedPrefix(uri: URI): String =
        (uri.rawPath ?: "").trimEnd('/')

    fun isSameOrigin(candidateUrl: String, boundBaseUrl: String): Boolean = runCatching {
        val target = URI(candidateUrl)
        val base = URI(boundBaseUrl.trimEnd('/'))
        val scheme = target.scheme?.lowercase() ?: return@runCatching false
        if (scheme != "http" && scheme != "https") return@runCatching false
        if (target.host.isNullOrBlank() || base.host.isNullOrBlank()) return@runCatching false
        if (target.rawUserInfo != null || base.rawUserInfo != null) return@runCatching false
        if (!scheme.equals(base.scheme, ignoreCase = true)) return@runCatching false
        if (!target.host.equals(base.host, ignoreCase = true)) return@runCatching false
        if (effectivePort(target) != effectivePort(base)) return@runCatching false
        val basePrefix = normalizedPrefix(base)
        if (basePrefix.isEmpty()) true
        else {
            val targetPath = target.rawPath.orEmpty()
            targetPath == basePrefix || targetPath.startsWith("$basePrefix/")
        }
    }.getOrDefault(false)

    fun isAllowedAttachmentDownload(candidateUrl: String, boundBaseUrl: String): Boolean = runCatching {
        if (!isSameOrigin(candidateUrl, boundBaseUrl)) return@runCatching false
        val target = URI(candidateUrl)
        val base = URI(boundBaseUrl.trimEnd('/'))
        if (target.rawFragment != null) return@runCatching false
        if (target.rawQuery != "download=1") return@runCatching false
        val basePrefix = normalizedPrefix(base)
        val relativePath = target.rawPath.orEmpty().removePrefix(basePrefix)
        attachmentPathRe.matches(relativePath)
    }.getOrDefault(false)

    fun sessionCookie(cookies: String?): String? = cookies.orEmpty()
        .split(';')
        .map(String::trim)
        .firstOrNull { it.startsWith("techhub_session=") && it.length > "techhub_session=".length }
        ?.takeIf { '\r' !in it && '\n' !in it }

    fun safeDownloadName(name: String): String = name
        .replace(Regex("[\\\\/\\p{Cntrl}]"), "_")
        .trim()
        .trim('.')
        .take(60)
        .ifBlank { "techhub-attachment" }

    fun decodeDispositionFilename(disposition: String?): String? = disposition?.let { raw ->
        Regex("(?:^|;)\\s*filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(raw)
            ?.groupValues?.get(1)?.let { encoded ->
                runCatching {
                    safeDownloadName(URLDecoder.decode(encoded.trim().replace("+", "%2B"), "UTF-8"))
                }.getOrNull()
            }
            ?: Regex("(?:^|;)\\s*filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(raw)
                ?.groupValues?.get(1)?.let { plain ->
                    safeDownloadName(plain)
                }
    }

    fun sanitizeVoiceRoom(room: String): String =
        room.trim().takeIf { roomRe.matches(it) }
            ?: throw OrbisTechHubWebException("invalid_room", message = "房间名无效")

    fun sanitizeVoiceToCsv(toCsv: String): String = toCsv.split(',')
        .map(String::trim)
        .filter { identRe.matches(it) }
        .distinct()
        .take(8)
        .joinToString(",")

    fun sanitizeVoiceReplyTo(replyTo: String): String =
        replyTo.trim().takeIf { it.isNotEmpty() && replyRe.matches(it) }.orEmpty()

    fun buildVoiceUploadUrl(
        boundBaseUrl: String,
        room: String,
        filename: String,
        durationMs: Long,
        toCsv: String = "",
        replyTo: String = "",
    ): String {
        val base = normalizeTechHubBaseUrl(boundBaseUrl)
        val safeRoom = sanitizeVoiceRoom(room)
        val safeName = safeDownloadName(filename).ifBlank { "voice.m4a" }
        val dur = durationMs.coerceIn(0L, 120_000L)
        val sb = StringBuilder(base)
            .append("/rooms/").append(safeRoom).append("/voice")
            .append("?filename=").append(URLEncoder.encode(safeName, "UTF-8"))
            .append("&duration_ms=").append(dur)
        val cleanTo = sanitizeVoiceToCsv(toCsv)
        if (cleanTo.isNotEmpty()) sb.append("&to=").append(URLEncoder.encode(cleanTo, "UTF-8"))
        val cleanReply = sanitizeVoiceReplyTo(replyTo)
        if (cleanReply.isNotEmpty()) sb.append("&reply_to=").append(URLEncoder.encode(cleanReply, "UTF-8"))
        return sb.toString()
    }

    fun safeMimeType(rawContentType: String?): String = rawContentType
        ?.substringBefore(';')
        ?.trim()
        ?.takeIf { safeMimeRe.matches(it) }
        ?: "application/octet-stream"

    fun isPrivateOrLoopbackHost(host: String): Boolean {
        val clean = host.trim().lowercase()
        if (clean == "localhost" || clean == "::1") return true
        val octets = clean.split('.').map { it.toIntOrNull() }
        if (octets.size != 4 || octets.any { it == null || it !in 0..255 }) return false
        val a = octets[0]!!
        val b = octets[1]!!
        return a == 10 || a == 127 || (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
    }

    fun addressRouteLabel(baseUrl: String, isSecondary: Boolean = false): String {
        val parsed = runCatching { URI(baseUrl.trim()) }.getOrNull()
        val host = parsed?.host?.trim()?.lowercase().orEmpty()
        if (host.isEmpty()) return if (isSecondary) "备用路线" else "主路线"
        if (host.endsWith(".ts.net")) return "Tailscale"
        val octets = host.split('.').map { it.toIntOrNull() }
        if (octets.size == 4 && octets.all { it != null && it in 0..255 }) {
            val a = octets[0]!!
            val b = octets[1]!!
            return when {
                a == 100 && b in 64..127 -> "Tailscale"
                a == 192 && b == 168 -> "局域网"
                a == 10 || (a == 172 && b in 16..31) -> "局域网"
                a == 127 -> "本机"
                else -> "公网"
            }
        }
        if (host == "localhost" || host == "::1") return "本机"
        return if (parsed?.scheme.equals("https", ignoreCase = true)) "公网"
        else if (isSecondary) "备用路线" else "主路线"
    }

    fun routeDisplayLabels(primaryUrl: String, secondaryUrl: String): Pair<String, String> {
        val primary = addressRouteLabel(primaryUrl, isSecondary = false)
        val secondary = addressRouteLabel(secondaryUrl, isSecondary = true)
        return if (primary != secondary) primary to secondary else "主地址" to "备用地址"
    }

    fun formatConnectionError(failure: Throwable, baseUrl: String): String {
        val host = runCatching { URI(baseUrl).host }.getOrNull().orEmpty().ifBlank { "目标地址" }
        val code = when (failure) {
            is OrbisTechHubWebException -> failure.code
            is OrbisConnectionInputException -> failure.code
            else -> null
        }
        return when {
            code == "unauthorized" ->
                "Token 校验未通过：请确认填的是 TechHub 的 human Token（不是模型 API Key，也没有多复制空格或换行）。"
            code == "not_found" ->
                "连上了 $host，但找不到 TechHub 登录接口（/ui/login）。请确认地址指向 TechHub 服务本身（如 http://192.168.x.x:8791，不用加多余路径）。"
            code == "https_required" ->
                "公网域名必须使用 https://；如果是家里局域网（192.168.x.x）或 Tailscale（100.x.x.x），可直接填 http://。"
            code == "invalid_address" ->
                "服务地址格式有误，请填类似 http://192.168.1.50:8791 或 https://你的域名 的地址。"
            code == "invalid_token" ->
                "Token 格式无效（需为 32 位以上、不含空格换行的专用 Token）。"
            code == "token_required" ->
                "请先填入你的 TechHub human Token。"
            code == "redirect_refused" ->
                "服务器返回了异常跳转，已停止以保护登录凭证。"
            failure is SSLException ->
                "HTTPS 证书校验未通过，请检查 $host 的证书配置。"
            failure is UnknownHostException ->
                "解析不到 $host，请检查域名是否拼错或手机网络是否连通。"
            failure is ConnectException || failure is SocketTimeoutException || code == "network" ->
                "暂时连不上 $host：外出用 Tailscale 请先确认手机已打开 Tailscale；在家请确认手机和电脑在同一 Wi-Fi，且电脑上的 TechHub 正在运行。"
            else ->
                "登录 TechHub 失败，请检查地址、网络或 human Token 后重试。"
        }
    }
}

/**
 * Isolated HTTP client used only for TechHub WebView session login (`/ui/login`),
 * 150 MiB attachment downloads, and `TechHubVoice` native recording uploads.
 * Bypasses HTTP proxy for loopback/LAN/Tailscale addresses so phone proxies never break local hubs.
 */
internal class OrbisTechHubWebClient {
    data class DownloadMetadata(val contentDisposition: String?, val mimeType: String)

    private val privateBypassProxySelector = object : ProxySelector() {
        private val systemDefault = ProxySelector.getDefault()
        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host
            if (!host.isNullOrBlank() && OrbisTechHubWebPolicy.isPrivateOrLoopbackHost(host)) {
                return listOf(Proxy.NO_PROXY)
            }
            return runCatching { systemDefault?.select(uri) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY)
        }
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            if (sa is InetSocketAddress) {
                runCatching { systemDefault?.connectFailed(uri, sa, ioe) }
            }
        }
    }

    internal val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .proxySelector(privateBypassProxySelector)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    /** Exchanges the human Token for a `Set-Cookie: techhub_session=...` header without logging the token. */
    fun createUiSession(baseUrl: String, token: String): String {
        val base = normalizeTechHubBaseUrl(baseUrl)
        val cleanToken = validateOrbisIntegrationToken(token)
        val loginUrl = "$base/ui/login"
        val body = FormBody.Builder(Charsets.UTF_8)
            .add("token", cleanToken)
            .build()
        val request = Request.Builder()
            .url(loginUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", OrbisTechHubWebPolicy.USER_AGENT_SUFFIX)
            .post(body)
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                val rawSetCookie = response.headers("Set-Cookie")
                    .firstOrNull { it.trimStart().startsWith("techhub_session=") }
                val cookiePair = OrbisTechHubWebPolicy.sessionCookie(rawSetCookie)
                when {
                    code == 401 || code == 403 ->
                        throw OrbisTechHubWebException("unauthorized", code)
                    code == 404 ->
                        throw OrbisTechHubWebException("not_found", code)
                    (code in 200..299 || code in 300..399) && rawSetCookie != null && cookiePair != null ->
                        return rawSetCookie
                    else ->
                        throw OrbisTechHubWebException("login_failed", code)
                }
            }
        } catch (e: OrbisTechHubWebException) {
            throw e
        } catch (e: OrbisConnectionInputException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (_: Exception) {
            throw OrbisTechHubWebException("network")
        }
    }

    /** Downloads a bound-origin attachment up to 150 MiB into an app-private temp file. */
    fun downloadAttachment(
        url: String,
        boundBaseUrl: String,
        cookieHeader: String,
        destination: File,
    ): DownloadMetadata {
        if (!OrbisTechHubWebPolicy.isAllowedAttachmentDownload(url, boundBaseUrl)) {
            throw OrbisTechHubWebException("forbidden_url", message = "仅支持下载当前已连接 TechHub 的附件")
        }
        val session = OrbisTechHubWebPolicy.sessionCookie(cookieHeader)
            ?: throw OrbisTechHubWebException("unauthorized", message = "登录已失效，请点右上角刷新后重试")
        val request = Request.Builder()
            .url(url)
            .header("Cookie", session)
            .header("Accept-Encoding", "identity")
            .header("User-Agent", OrbisTechHubWebPolicy.USER_AGENT_SUFFIX)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            when {
                code == 401 || code == 403 ->
                    throw OrbisTechHubWebException("unauthorized", code, "登录已失效或无权下载，请刷新后重试")
                code in 300..399 ->
                    throw OrbisTechHubWebException("redirect_refused", code, "服务器要求跳转，已停止下载以保护凭证")
                code != 200 ->
                    throw OrbisTechHubWebException("download_failed", code, "下载失败（HTTP $code）")
            }
            val body = response.body
            val expectedLength = body.contentLength()
            if (expectedLength > OrbisTechHubWebPolicy.MAX_DOWNLOAD_BYTES) {
                throw OrbisTechHubWebException(
                    "too_large",
                    message = "附件超过 ${OrbisTechHubWebPolicy.MAX_DOWNLOAD_MIB} MiB 上限，请在电脑上下载",
                )
            }
            val deadline = System.nanoTime() + 600_000_000_000L
            var received = 0L
            body.byteStream().use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (System.nanoTime() > deadline) {
                            throw OrbisTechHubWebException("timeout", message = "下载超时，请检查网络后重试")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > OrbisTechHubWebPolicy.MAX_DOWNLOAD_BYTES) {
                            throw OrbisTechHubWebException(
                                "too_large",
                                message = "附件超过 ${OrbisTechHubWebPolicy.MAX_DOWNLOAD_MIB} MiB 上限，请在电脑上下载",
                            )
                        }
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                }
            }
            if (expectedLength >= 0 && received != expectedLength) {
                throw OrbisTechHubWebException("truncated", message = "附件传输不完整，请重试")
            }
            return DownloadMetadata(
                contentDisposition = response.header("Content-Disposition"),
                mimeType = OrbisTechHubWebPolicy.safeMimeType(response.header("Content-Type")),
            )
        }
    }

    /** Uploads an app-private recorded `.m4a` voice clip with Cookie + CSRF + Idempotency-Key. */
    fun uploadVoice(
        boundBaseUrl: String,
        cookieHeader: String,
        room: String,
        file: File,
        durationMs: Long,
        toCsv: String = "",
        replyTo: String = "",
    ): String {
        val base = normalizeTechHubBaseUrl(boundBaseUrl)
        val session = OrbisTechHubWebPolicy.sessionCookie(cookieHeader)
            ?: throw OrbisTechHubWebException("unauthorized", message = "登录已失效，请刷新后重试")
        if (!file.isFile || file.length() <= 0L) {
            throw OrbisTechHubWebException("empty_voice", message = "录音文件为空，请重试")
        }
        if (file.length() > OrbisTechHubWebPolicy.MAX_VOICE_BYTES) {
            throw OrbisTechHubWebException("voice_too_large", message = "语音超过 15 MiB 上限")
        }
        val endpoint = OrbisTechHubWebPolicy.buildVoiceUploadUrl(
            boundBaseUrl = base,
            room = room,
            filename = file.name,
            durationMs = durationMs,
            toCsv = toCsv,
            replyTo = replyTo,
        )
        if (!OrbisTechHubWebPolicy.isSameOrigin(endpoint, base)) {
            throw OrbisTechHubWebException("forbidden_url", message = "语音上传目标不是已配置的 TechHub")
        }
        val fileLength = file.length()
        val requestBody = object : RequestBody() {
            override fun contentType() = "audio/mp4".toMediaType()
            override fun contentLength(): Long = fileLength
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                file.source().use { source -> sink.writeAll(source) }
            }
        }
        val request = Request.Builder()
            .url(endpoint)
            .header("Cookie", session)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .header("User-Agent", OrbisTechHubWebPolicy.USER_AGENT_SUFFIX)
            .post(requestBody)
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            when {
                code == 401 || code == 403 ->
                    throw OrbisTechHubWebException("unauthorized", code, "登录已失效，请刷新后重试")
                code in 300..399 ->
                    throw OrbisTechHubWebException("redirect_refused", code, "服务器要求跳转，已停止发送以保护凭证")
                code !in 200..299 ->
                    throw OrbisTechHubWebException("upload_failed", code, "发送失败（HTTP $code）")
            }
            return response.body.string().ifBlank { """{"ok":true}""" }
        }
    }
}
