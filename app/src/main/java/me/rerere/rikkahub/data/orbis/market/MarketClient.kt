package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import me.rerere.rikkahub.data.orbis.community.CommunityScreenCache
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun JsonObject.ms(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.mi(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
internal fun JsonObject.mb(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
internal fun JsonObject.ma(key: String) = (get(key) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
internal fun marketObject(vararg values: Pair<String, String>) = buildJsonObject { values.forEach { put(it.first, it.second) } }
internal fun buildMarketAuthBody(
    mode: String,
    login: String,
    password: String,
    display: String,
    invite: String,
    recoveryCode: String,
    recoverByInvite: Boolean,
    device: String? = null,
): JsonObject = buildJsonObject {
    put("login", login)
    put("password", password)
    put("display", display)
    put("invite", invite)
    // Plan A: invite recovery does not require recovery_code; login recovery still sends it.
    put("recovery_code", if (mode == "recover" && recoverByInvite) "" else recoveryCode)
    put("recover_by", if (recoverByInvite) "invite" else "login")
    if (device != null) put("device", device)
}
internal fun marketLogoutShouldClearSession(before: JsonObject?, current: JsonObject?): Boolean =
    current == before ||
        (before != null && current != null &&
            current.ms("owner") == before.ms("owner") &&
            current.ms("token").isBlank())
internal fun marketAtomic(file: File, bytes: ByteArray) {
    file.parentFile!!.mkdirs()
    val target = AtomicFile(file); val stream = target.startWrite()
    try { stream.write(bytes); target.finishWrite(stream) }
    catch (failure: Throwable) { target.failWrite(stream); throw failure }
}

/** Credentials are Keystore-encrypted and excluded from all ordinary app backups. */
internal class MarketClient(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val root: File by lazy { File(appContext.noBackupFilesDir, "orbis-market") }
    private val stickerCacheDir: File by lazy { File(appContext.cacheDir, "orbis-market-stickers") }
    private val session: File by lazy { File(root, "session.enc") }
    private val pending: File by lazy { File(root, "pending.json") }
    private val creationDownloadRoots: List<File> by lazy {
        listOf(appContext.cacheDir, appContext.noBackupFilesDir).map { it.canonicalFile }
    }
    private val uiSnapshotKey: String = runCatching { appContext.packageName }.getOrDefault("")
    private fun publishUiSnapshot(creds: JsonObject?) {
        uiSnapshots[uiSnapshotKey] = MarketSessionUiState.fromCredentials(creds)
    }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey("orbis-market-session-v1", null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("orbis-market-session-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()); generateKey()
        }
    }
    private fun decryptSessionFile(file: File): JsonObject? {
        if (!file.exists()) return null
        val bytes = AtomicFile(file).readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return Json.parseToJsonElement(cipher.doFinal(bytes.copyOfRange(12, bytes.size)).decodeToString()).jsonObject
    }
    private fun credentials(forceRefresh: Boolean = false): JsonObject? = synchronized(lock) {
        sessionCache.getOrLoad(session, forceRefresh = forceRefresh, loader = ::decryptSessionFile)
            .also(::publishUiSnapshot)
    }
    /** Pure lock-free, filesystem-free in-memory snapshot for first-frame UI preview. */
    fun peekSessionUiState(): MarketSessionUiState? = uiSnapshots[uiSnapshotKey]
    suspend fun loadSessionUiState(): MarketSessionUiState = withContext(Dispatchers.IO) {
        runCatching { MarketSessionUiState.fromCredentials(credentials()) }.getOrDefault(MarketSessionUiState.SIGNED_OUT)
    }
    suspend fun loadCommunityOwner(): String? = withContext(Dispatchers.IO) {
        runCatching { communityOwner() }.getOrNull()
    }
    fun hasSession(): Boolean = runCatching { credentials()?.ms("token")?.isNotBlank() == true }.getOrDefault(false)
    internal fun communityOwner(): String? = credentials()?.takeIf { it.ms("token").isNotBlank() }?.ms("owner")

    /** Creation-market transports share the account, never expose its token to packages or previews. */
    internal suspend fun creationJson(owner: String, method: String, path: String,
        body: JsonObject? = null, requestId: String? = null): JsonObject {
        creationPath(path)
        require(method == "GET" || method == "POST" && requestId != null)
        val identity = creationIdentity(owner)
        val result = request(method, path, body, requestId, tokenOverride = identity.ms("token"))
        creationIdentity(owner)
        return result
    }

    internal suspend fun creationUpload(owner: String, packageFile: File, requestId: String,
        packageSha256: String, authorRef: String, creationId: String? = null,
        expectedVersion: Int? = null): JsonObject = withContext(Dispatchers.IO) {
        val path = "/creation-submissions"
        require(runCatching { UUID.fromString(requestId).toString() == requestId }.getOrDefault(false))
        require(packageSha256.matches(Regex("[a-f0-9]{64}")) && authorRef.matches(Regex("(?:human|ai):[a-f0-9-]{36}")))
        require(creationId == null && expectedVersion == null || creationId?.matches(Regex("[a-f0-9-]{36}")) == true && (expectedVersion ?: 0) > 0)
        require(packageFile.isFile && packageFile.canonicalFile == packageFile.absoluteFile &&
            packageFile.length() in 1..67108864L) { "作品包文件无效或超过64MiB" }
        val identity = creationIdentity(owner)
        val request = Request.Builder().url("https://consult.azhi-xinxin.cn/v1/market$path")
            .header("Authorization", "Bearer ${identity.ms("token")}")
            .header("Idempotency-Key", requestId)
            .header("X-Package-SHA256", packageSha256)
            .header("X-Creation-Consent", "orbis-creations-public-v1")
            .header("X-Author-Ref", authorRef)
            .apply { if (creationId != null) {
                header("X-Creation-Id", creationId); header("X-Expected-Version", expectedVersion.toString())
            } }
            .post(object : okhttp3.RequestBody() {
                override fun contentType() = "application/zip".toMediaType()
                override fun contentLength() = packageFile.length()
                override fun writeTo(sink: okio.BufferedSink) {
                    packageFile.inputStream().use { source ->
                        val buffer = ByteArray(65536)
                        while (true) { val count = source.read(buffer); if (count < 0) break; sink.write(buffer, 0, count) }
                    }
                }
            }).build()
        val call = sharedWriteHttp.newCall(request).also { it.timeout().timeout(180, TimeUnit.SECONDS) }
        call.execute().use { response ->
            val source = response.body?.source() ?: error("服务未返回内容")
            source.request(512 * 1024L + 1)
            val bytes = source.readByteArray(minOf(source.buffer.size, 512 * 1024L + 1))
            check(bytes.size <= 512 * 1024) { "服务返回内容过大；请核对原请求回执" }
            val result = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }
                .getOrElse { error("上传结果格式异常，请保留原请求编号并核对") }
            if (!response.isSuccessful) throw MarketProblem(response.code, result)
            creationIdentity(owner)
            result
        }
    }

    /** Download one explicitly selected immutable resource to a caller-owned staging file. */
    internal suspend fun creationDownload(owner: String, path: String, destination: File,
        maximumBytes: Long): MarketBinaryReceipt = withContext(Dispatchers.IO) {
        creationPath(path)
        require(maximumBytes in 1..134217728L)
        val target = destination.absoluteFile
        require(target.canonicalFile == target && creationDownloadRoots.any { target.toPath().startsWith(it.toPath()) })
        require(target.parentFile.isDirectory || target.parentFile.mkdirs())
        val identity = creationIdentity(owner)
        val request = Request.Builder().url("https://consult.azhi-xinxin.cn/v1/market$path")
            .header("Authorization", "Bearer ${identity.ms("token")}").get().build()
        val temporary = File.createTempFile("creation-download-", ".tmp", target.parentFile)
        try {
            sharedReadHttp.newCall(request).also { it.timeout().timeout(120, TimeUnit.SECONDS) }.execute().use { response ->
                val body = response.body ?: error("服务未返回内容")
                if (!response.isSuccessful) {
                    val source = body.source(); source.request(32769)
                    val raw = source.readByteArray(minOf(source.buffer.size, 32769))
                    val detail = runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull()
                    throw MarketProblem(response.code, detail ?: buildJsonObject { put("message", "作品资源暂不可用") })
                }
                check(response.code == 200 && (body.contentLength() == -1L || body.contentLength() in 1..maximumBytes)) {
                    "作品资源大小或响应无效"
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var length = 0L
                FileOutputStream(temporary).use { output -> body.byteStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer); if (count < 0) break
                        length += count; check(length <= maximumBytes) { "作品资源超过大小限制" }
                        digest.update(buffer, 0, count); output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                } }
                check(length > 0 && (body.contentLength() == -1L || body.contentLength() == length)) { "作品下载不完整" }
                creationIdentity(owner)
                check(target.canonicalFile == target) { "下载目录已变化" }
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                MarketBinaryReceipt(response.header("Content-Type")?.substringBefore(';').orEmpty(), length,
                    digest.digest().joinToString("") { "%02x".format(it) })
            }
        } finally { temporary.delete() }
    }

    private fun creationIdentity(owner: String): JsonObject = checkNotNull(credentials()?.takeIf {
        it.ms("owner") == owner && it.ms("token").isNotBlank()
    }) { "市场账号已切换或退出，请重新打开作品市场" }

    private fun creationPath(path: String) {
        require(path.matches(Regex("/(?:creations|creation-submissions)(?:/[A-Za-z0-9_.-]+)*(?:\\?[A-Za-z0-9_=&%+.,-]*)?")) &&
            path.substringBefore('?').split('/').none { it == "." || it == ".." } ||
            path.matches(Regex("/receipts/[a-f0-9-]{36}"))) { "作品市场路径无效" }
    }
    /** Fixed first-party destination. Account credentials never enter the game WebView. */
    internal suspend fun tabletopRequest(owner: String, method: String, path: String, body: JsonObject? = null,
        ticket: String? = null, upload: File? = null, actor: String? = null, requestId: String? = null,
        quickEnding: Boolean = false): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
        require(path.startsWith("/api/") && !path.contains("..") && path.none { it == '\r' || it == '\n' || it == '#' || it == '\\' })
        require(!quickEnding || upload == null &&
            ((method == "GET" && path.substringBefore('?').endsWith("/script_read") &&
                path.substringAfter('?', "").split('&').contains("kind=events")) ||
                (method == "POST" && path.endsWith("/script_pass") && body?.ms("action") == "ack_ending")))
        val identity = credentials()
        check(identity?.ms("owner") == owner && identity.ms("token").isNotBlank()) { "社区账号已切换，请重新打开圆桌。" }
        val builder = Request.Builder().url("https://consult.azhi-xinxin.cn/v1/tabletop$path")
            .header("Authorization", "Bearer " + (ticket ?: identity!!.ms("token")))
        if (upload != null) {
            require(path == "/api/submissions/upload" && method == "POST" && upload.length() in 1..134217728L)
            builder.header("X-Actor-Id", actor ?: error("缺少投稿身份"))
                .header("X-Request-Id", requestId ?: error("缺少请求编号"))
            builder.post(object : okhttp3.RequestBody() {
                override fun contentType() = "application/zip".toMediaType()
                override fun contentLength() = upload.length()
                override fun writeTo(sink: okio.BufferedSink) { upload.inputStream().use { input ->
                    val buffer=ByteArray(65536);var count=input.read(buffer)
                    while(count>=0) { if(count>0)sink.write(buffer,0,count);count=input.read(buffer) }
                } }
            })
        } else if (method == "POST") builder.post((body ?: buildJsonObject {}).toString().toRequestBody("application/json".toMediaType()))
        else require(method == "GET")
        // Ten drawing seats may queue behind the isolated single-browser renderer.
        val drawingRequest=path=="/api/drawguess/script_pass" && body?.ms("action")=="canvas"
        val baseHttp=httpClientFor(method)
        val requestHttp=if(drawingRequest)
            baseHttp.newBuilder().readTimeout(48,TimeUnit.SECONDS).build() else baseHttp
        // The optional ending recap/receipt must not inherit the normal 40-second blocking call.
        val call=requestHttp.newCall(builder.build());call.timeout().timeout(if(quickEnding) 2 else if(upload!=null) 120 else if(drawingRequest) 50 else 40,TimeUnit.SECONDS)
        call.execute().use { response ->
            val source=response.body?.source() ?: error("服务未返回内容")
            val limit=if(path.startsWith("/api/drawguess/") || path.startsWith("/api/asset?") || path.startsWith("/api/source?") || path.startsWith("/api/werewolf/script_read?") || path.startsWith("/api/werewolf/observe?")) 24*1024*1024L else 1024*1024L
            source.request(limit+1);val bytes=source.readByteArray(minOf(source.buffer.size,limit+1))
            check(bytes.size<=limit) { "资料过大，请在主持端拆分后重试。" }
            if(!response.isSuccessful) {
                val result=runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
                throw MarketProblem(response.code,result ?: buildJsonObject { put("message","圆桌暂不可用，请保留待核对操作。") })
            }
            (response.header("Content-Type")?.substringBefore(';') ?: "application/octet-stream") to bytes
        }
    }
    internal suspend fun communityRequest(owner: String, method: String, path: String, body: JsonObject? = null,
        id: String? = null, quick: Boolean = false): JsonObject {
        require(path.startsWith("/community/") || path.startsWith("/receipts/"))
        val identity = credentials()
        check(identity?.ms("owner") == owner && identity.ms("token").isNotBlank()) { "社区账号已切换，请重新打开。" }
        return request(method, path, body, id, tokenOverride = identity.ms("token"), quick = quick)
    }
    fun recoveryCode(): String = credentials()?.ms("recovery_code").orEmpty()
    fun savedLogin(): String = credentials()?.ms("login").orEmpty()
    fun acknowledgeRecovery() = synchronized(lock) {
        credentials()?.let { seal(JsonObject(it - "recovery_code")) }
    }
    fun saveEditor(value: JsonObject) = synchronized(lock) {
        val owner = credentials()?.ms("owner") ?: return@synchronized
        marketAtomic(File(root, "editor-$owner.json"), value.toString().toByteArray())
    }
    fun readEditor(): JsonObject? = synchronized(lock) {
        val owner = credentials()?.ms("owner") ?: return@synchronized null
        val file = File(root, "editor-$owner.json")
        if (file.exists()) Json.parseToJsonElement(AtomicFile(file).readFully().decodeToString()).jsonObject else null
    }
    fun pendingRequest(): JsonObject? = synchronized(lock) {
        if (pending.exists()) Json.parseToJsonElement(AtomicFile(pending).readFully().decodeToString()).jsonObject else null
    }
    private fun storeSession(value: JsonObject) = synchronized(lock) {
        val previousOwner = runCatching { credentials()?.ms("owner") }.getOrNull()
        val user = value["user"]!!.jsonObject
        val nextOwner = user.ms("id")
        val saved = buildJsonObject {
            put("token", value.ms("token"))
            put("owner", nextOwner)
            user.ms("login").takeIf { it.isNotBlank() }?.let { put("login", it) }
            value["recovery_code"]?.let { put("recovery_code", it) }
        }
        seal(saved)
        if (!previousOwner.isNullOrBlank() && previousOwner != nextOwner) {
            CommunityScreenCache.clear(previousOwner)
        }
    }
    private fun seal(saved: JsonObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        marketAtomic(session, cipher.iv + cipher.doFinal(saved.toString().toByteArray()))
        sessionCache.recordWrite(session, saved)
        publishUiSnapshot(saved)
    }
    suspend fun get(path: String): JsonObject = request("GET", path)
    internal suspend fun authorGet(owner: String, path: String): JsonObject {
        require(path.startsWith("/authors/"))
        val identity = credentials()
        check(identity?.ms("owner") == owner && identity.ms("token").isNotBlank()) { "账号已切换，请重新打开市场。" }
        return request("GET", path, tokenOverride = identity.ms("token"))
    }
    internal suspend fun recordShare(share: MarketShare): JsonObject {
        val identity = credentials()
        check(identity?.ms("owner") == share.account && identity.ms("token").isNotBlank())
        return request("POST", "/shares", buildJsonObject {
            put("kind", share.kind); put("item", share.item); put("event", share.event)
        }, share.event, tokenOverride = identity!!.ms("token"))
    }
    suspend fun auth(action: String, body: JsonObject): JsonObject {
        check(action in setOf("login", "register", "recover"))
        val result = request("POST", "/auth/$action", body, authenticated = false)
        withContext(Dispatchers.IO) { storeSession(result) }; return result
    }
    /** The durable request survives navigation/process loss. Never invent another key on a timeout. */
    suspend fun post(path: String, body: JsonObject, expectedOwner: String? = null): JsonObject = withContext(Dispatchers.IO) {
        val operation = synchronized(lock) {
            check(expectedOwner == null || credentials()?.ms("owner") == expectedOwner) { "账号已切换，请重新打开市场。" }
            check(!pending.exists()) { "有一笔操作结果待核对，请先在消息页查询回执。" }
            buildJsonObject { put("id", UUID.randomUUID().toString()); put("owner", credentials()?.ms("owner") ?: error("请先登录")); put("path", path); put("body", body) }
                .also { marketAtomic(pending, it.toString().toByteArray()) }
        }
        submit(operation)
    }
    private suspend fun submit(operation: JsonObject): JsonObject {
        val identity = credentials()
        check(identity?.ms("owner") == operation.ms("owner")) { "待核对操作属于另一个账号，请登录原账号。" }
        return try {
            val result = request("POST", operation.ms("path"), operation["body"]!!.jsonObject, operation.ms("id"), tokenOverride = identity!!.ms("token"))
            finish(operation, result); result
        } catch (failure: MarketProblem) {
            if (failure.status in 400..499 && failure.status !in setOf(401, 408)) synchronized(lock) {
                if(pendingRequest()?.ms("id") == operation.ms("id")) AtomicFile(pending).delete()
            }
            throw failure
        }
    }
    private fun finish(operation: JsonObject, result: JsonObject) = synchronized(lock) {
        if(pendingRequest()?.ms("id") != operation.ms("id")) return@synchronized
        if(operation.ms("path") == "/items" && result.ms("id").isNotBlank() && result["prompt"] != null)
            marketAtomic(File(root, "editor-${operation.ms("owner")}.json"), result.toString().toByteArray())
        AtomicFile(pending).delete()
    }
    suspend fun reconcile(): JsonObject? {
        val operation = pendingRequest() ?: return null
        val identity = credentials()
        check(identity?.ms("owner") == operation.ms("owner")) { "请登录原账号后核对。" }
        val receipt = request("GET", "/receipts/${operation.ms("id")}", tokenOverride = identity!!.ms("token"))
        if (receipt.mb("found")) { val result = receipt["result"]!!.jsonObject; finish(operation, result); return result }
        return null
    }
    suspend fun retryPending(): JsonObject = submit(pendingRequest() ?: error("没有待核对操作"))
    /** Shared Sticker Market endpoints: bounded static images, public likes, zero nginx query issues. */
    internal suspend fun stickerList(
        sort: String = "latest",
        query: String = "",
        offset: Int = 0,
        limit: Int = 30,
    ): JsonObject {
        val safeSort = if (sort == "popular") "popular" else "latest"
        val safeOffset = offset.coerceIn(0, 100000)
        val safeLimit = limit.coerceIn(1, 50)
        val trimmed = query.trim().take(60)
        return if (trimmed.isEmpty()) {
            request("GET", "/stickers?sort=$safeSort&offset=$safeOffset&limit=$safeLimit")
        } else {
            request(
                "POST",
                "/stickers/search",
                buildJsonObject {
                    put("q", trimmed)
                    put("sort", safeSort)
                    put("offset", safeOffset)
                    put("limit", safeLimit)
                },
            )
        }
    }

    internal suspend fun stickerUpload(
        imageBase64: String,
        tags: List<String>,
        requestId: String = UUID.randomUUID().toString(),
    ): JsonObject = request(
        "POST",
        "/stickers",
        buildJsonObject {
            put("image_base64", imageBase64)
            put("tags", buildJsonArray { tags.forEach { add(JsonPrimitive(it)) } })
        },
        id = requestId,
    )

    internal suspend fun stickerLike(
        id: String,
        liked: Boolean,
        requestId: String = UUID.randomUUID().toString(),
    ): JsonObject {
        require(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) { "表情编号无效" }
        return request(
            "POST",
            "/stickers/$id/like",
            buildJsonObject { put("liked", liked) },
            id = requestId,
        )
    }

    internal suspend fun stickerImageFile(id: String, sha256: String, fmt: String): File = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) { "表情编号无效" }
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "表情摘要无效" }
        val safeFmt = when (fmt) {
            "png", "jpeg", "webp", "gif" -> fmt
            else -> error("表情格式无效")
        }
        val maxAllowedBytes = MarketStickerLimits.maxBytesForFormat(safeFmt)
        stickerCacheDir.mkdirs()
        val target = File(stickerCacheDir, "$sha256.$safeFmt")
        if (target.isFile && target.length() in 1..maxAllowedBytes.toLong()) {
            val existingHash = MessageDigest.getInstance("SHA-256").digest(target.readBytes())
                .joinToString("") { "%02x".format(it) }
            if (existingHash == sha256) return@withContext target
        }
        val token = credentials()?.ms("token").orEmpty()
        check(token.isNotBlank()) { "请先登录市场账号" }
        val req = Request.Builder()
            .url("https://consult.azhi-xinxin.cn/v1/market/stickers/$id/image")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        sharedReadHttp.newCall(req).execute().use { response ->
            val body = response.body ?: error("表情图片加载失败")
            if (!response.isSuccessful) {
                val raw = body.source().let { s -> s.request(16385); s.readByteArray(minOf(s.buffer.size, 16385)) }
                val detail = runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrNull()
                throw MarketProblem(response.code, detail ?: buildJsonObject { put("message", "表情图片暂不可用") })
            }
            val source = body.source()
            val maxRead = maxAllowedBytes.toLong() + 1L
            source.request(maxRead)
            val bytes = source.readByteArray(minOf(source.buffer.size, maxRead))
            check(bytes.isNotEmpty() && bytes.size <= maxAllowedBytes) {
                "表情图片超出大小限制（最大不得超过 ${maxAllowedBytes / 1024} KB）"
            }
            val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            check(actualHash == sha256) { "表情图片完整性校验失败" }
            marketAtomic(target, bytes)
            pruneStickerCache()
            target
        }
    }

    private fun pruneStickerCache() {
        val files = stickerCacheDir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= 160) return
        files.sortedBy { it.lastModified() }.take(files.size - 120).forEach { runCatching { it.delete() } }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        val before = credentials()
        val token = before?.ms("token").orEmpty()
        if (token.isNotBlank()) {
            try {
                request("POST", "/auth/logout", buildJsonObject {}, UUID.randomUUID().toString(), tokenOverride = token)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort server revoke: never trap the user signed in if offline or server returns 5xx/401.
            }
        }
        synchronized(lock) {
            if (marketLogoutShouldClearSession(before, credentials(forceRefresh = true))) {
                AtomicFile(session).delete()
                sessionCache.recordWrite(session, null)
                publishUiSnapshot(null)
                before?.ms("owner")?.takeIf { it.isNotBlank() }?.let(CommunityScreenCache::clear)
            }
        }
    }
    private suspend fun request(method: String, path: String, body: JsonObject? = null, id: String? = null, authenticated: Boolean = true, tokenOverride: String? = null, quick: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        require(path.startsWith("/") && !path.contains("..") && path.none { it == '\r' || it == '\n' })
        val builder = Request.Builder().url("https://consult.azhi-xinxin.cn/v1/market$path")
            .header("Accept", "application/json")
        val sentToken = if(authenticated) tokenOverride ?: credentials()?.ms("token") else null
        sentToken?.let { builder.header("Authorization", "Bearer $it") }
        id?.let { builder.header("Idempotency-Key", it) }
        if (method == "POST") builder.post((body ?: buildJsonObject {}).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        val call = httpClientFor(method).newCall(builder.build())
        if (quick) call.timeout().timeout(1200, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            val raw = response.body?.source()?.let { source -> source.request(512 * 1024L + 1); source.readByteArray(minOf(source.buffer.size, 512 * 1024L + 1)) } ?: error("服务未返回内容")
            check(raw.size <= 512 * 1024) { "服务返回内容过大" }
            val result = runCatching { Json.parseToJsonElement(raw.decodeToString()).jsonObject }.getOrElse { error("服务返回格式异常，请保留待核对请求。") }
            if (response.code == 401 && authenticated) synchronized(lock) {
                credentials(forceRefresh = true)?.takeIf { it.ms("token") == sentToken }?.let {
                    seal(JsonObject(it - "token"))
                    it.ms("owner").takeIf { owner -> owner.isNotBlank() }?.let(CommunityScreenCache::clear)
                }
            }
            if (!response.isSuccessful) throw MarketProblem(response.code, result)
            result
        }
    }
    companion object {
        private val lock = Any()
        private val sessionCache = MarketSessionCache()
        private val uiSnapshots = java.util.concurrent.ConcurrentHashMap<String, MarketSessionUiState>()
        /**
         * Process-wide shared OkHttp pool for consult.azhi-xinxin.cn (community, market, tabletop).
         * Read (GET) and write (POST) clients share the exact same ConnectionPool and Dispatcher:
         * - Idle keep-alive is bounded to 12s (safely below the server's 15s keep-alive timeout) so
         *   single-attempt POSTs never pick up an already FIN-closed socket while active 7s polling
         *   and burst UI navigations still enjoy full TCP/TLS reuse.
         * - GET enables retryOnConnectionFailure(true) to recover transparently from idle resets.
         * - POST keeps retryOnConnectionFailure(false) so side-effecting requests strictly remain single-attempt.
         */
        internal const val SHARED_KEEP_ALIVE_SECONDS = 12L
        internal val sharedWriteHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(8, SHARED_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS))
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
        }
        internal val sharedReadHttp: OkHttpClient by lazy {
            sharedWriteHttp.newBuilder()
                .retryOnConnectionFailure(true)
                .build()
        }
        internal fun httpClientFor(method: String): OkHttpClient =
            if (method.equals("GET", ignoreCase = true)) sharedReadHttp else sharedWriteHttp
    }
}
internal class MarketProblem(val status: Int, val details: JsonObject) : Exception(details.ms("message"))
internal data class MarketBinaryReceipt(val mediaType: String, val bytes: Long, val sha256: String)
