package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Human UI and AI tools use the same fixed-version catalogue and single-resource transport. */
internal interface CreationMarketApi {
    val account: String
    suspend fun browse(kind: String = "", mode: String = "feed", search: String = "", page: Int = 0,
        catalogRevision: String? = null): JsonObject
    suspend fun detail(id: String, version: Int): JsonObject
    suspend fun overview(id: String, version: Int, page: Int = 0): JsonObject
    suspend fun image(descriptor: JsonObject): File
    suspend fun downloadItem(detail: JsonObject, item: JsonObject): File
    suspend fun downloadSelected(detail: JsonObject, selectedItemIds: Set<String>): Map<String, ByteArray>
    suspend fun favorite(id: String, version: Int, favorite: Boolean): JsonObject
    suspend fun report(id: String, version: Int, text: String): JsonObject
    suspend fun withdraw(id: String, version: Int): JsonObject
    suspend fun submissions(page: Int = 0): JsonObject
    suspend fun submissions(page: Int, kind: String): JsonObject = submissions(page)
    suspend fun withdrawSubmission(id: String, hash: String): JsonObject
    suspend fun guide(): JsonObject
    suspend fun guide(kind: String): JsonObject = guide()
}

internal class CreationMarketClient(context: Context, override val account: String,
    private val market: MarketClient = MarketClient(context)) : CreationMarketApi {
    private val root = File(context.noBackupFilesDir.canonicalFile, "orbis-creations/$account")
    private val downloads = File(context.cacheDir.canonicalFile, "orbis-creation-downloads/$account")
    private val journal = CreationSubmissionJournal(root, account)
    init { creationUuid(account) }
    private fun owner() = check(market.communityOwner() == account) { "市场账号已切换或退出，请重新打开市场" }
    private fun ref(id: String, version: Int): String {
        creationUuid(id); require(version > 0)
        return "/creations/$id/versions/$version"
    }
    private suspend fun get(path: String): JsonObject {
        owner(); return market.creationJson(account, "GET", path).also { owner() }
    }
    private suspend fun post(path: String, body: JsonObject): JsonObject {
        owner(); return market.post(path, body, expectedOwner = account).also { owner() }
    }
    override suspend fun browse(kind: String, mode: String, search: String, page: Int, catalogRevision: String?): JsonObject {
        require(kind in setOf("", "design", "sticker", "avatar_frame", "asset_pack", "theme", "plugin", "font", "popup_skin", "character_pet") &&
            mode in setOf("feed", "favorites", "mine") && page >= 0 && search.length <= 80)
        require(catalogRevision == null || catalogRevision.matches(Regex("[a-f0-9]{64}")))
        val query = "kind=${enc(kind)}&mode=$mode&q=${enc(search)}&page=$page" +
            (catalogRevision?.let { "&catalog_revision=$it" } ?: "")
        return get("/creations?$query")
    }
    override suspend fun detail(id: String, version: Int) = get(ref(id, version))
    override suspend fun overview(id: String, version: Int, page: Int): JsonObject {
        require(page >= 0); return get("${ref(id, version)}/overview?page=$page")
    }
    override suspend fun image(descriptor: JsonObject): File = withContext(Dispatchers.IO) {
        require(descriptor.ms("mediaType") == "image/png") { "目录预览格式无效" }
        val file = download(descriptor, 10L * 1024 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        check(bounds.outMimeType == "image/png" && bounds.outWidth == descriptor.mi("width") &&
            bounds.outHeight == descriptor.mi("height") && bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 32_000_000) { "目录预览尺寸与回执不符" }
        file
    }
    override suspend fun downloadItem(detail: JsonObject, item: JsonObject): File {
        val id = detail.ms("id"); val version = detail.mi("version")
        val itemId = item.ms("id")
        require(itemId.matches(Regex("(?:P0(?:0[1-9]|[1-8][0-9]|9[0-6])|avatar_frame|theme|plugin|font|popup_skin|character_pet)")))
        val path = "${ref(id, version)}/items/$itemId"
        require(item.ms("download_path") == path) { "作品资源不属于所选版本" }
        val maximum = when (item.ms("kind")) {
            "image", "font" -> 10L * 1024 * 1024
            "character_pet" -> 32L * 1024 * 1024
            "vector", "avatar_frame", "theme", "popup_skin" -> 32768L
            "plugin" -> 393216L
            else -> error("作品资源类型不支持")
        }
        return download(JsonObject(item + ("path" to JsonPrimitive(path))), maximum)
    }
    override suspend fun downloadSelected(detail: JsonObject, selectedItemIds: Set<String>): Map<String, ByteArray> = withContext(Dispatchers.IO) {
        owner()
        val items = detail.ma("items")
        require(items.size in 1..96 && selectedItemIds.isNotEmpty() && selectedItemIds.size <= 96 &&
            items.map { it.ms("id") }.distinct().size == items.size && selectedItemIds.all { id -> items.any { it.ms("id") == id } })
        val selected = when (detail.ms("kind")) {
            "theme" -> { require(selectedItemIds == setOf("theme") && items.size <= 9 && items.count { it.ms("kind") == "theme" } == 1 && items.all { it.ms("kind") in setOf("theme", "image") }); items }
            "avatar_frame" -> { require(selectedItemIds == setOf("avatar_frame") && items.size <= 2 && items.count { it.ms("kind") == "avatar_frame" } == 1 && items.all { it.ms("kind") in setOf("avatar_frame", "image") } && items.filter { it.ms("kind") == "image" }.all { it.ms("id") == "P001" }); items }
            "popup_skin" -> { require(selectedItemIds == setOf("popup_skin") && items.size <= 2 && items.count { it.ms("kind") == "popup_skin" } == 1 && items.all { it.ms("kind") in setOf("popup_skin", "image") } && items.filter { it.ms("kind") == "image" }.all { it.ms("id") == "P001" && it.ms("mediaType") == "image/png" }); items }
            "plugin" -> { require(selectedItemIds == setOf("plugin") && items.size == 1 && items.single().ms("kind") == "plugin"); items }
            "font" -> { require(selectedItemIds == setOf("font") && items.size == 1 && items.single().ms("kind") == "font"); items }
            "character_pet" -> { require(selectedItemIds == setOf("character_pet") && items.size == 1 && items.single().ms("kind") == "character_pet"); items }
            "sticker", "asset_pack" -> items.filter { it.ms("id") in selectedItemIds }
            else -> error("作品类型不支持")
        }
        val lengths = selected.map { item ->
            val itemLimit = if (item.ms("kind") == "character_pet") 32L * 1024 * 1024 else 10485760L
            item["bytes"]?.jsonPrimitive?.longOrNull?.takeIf { it in 1..itemLimit } ?: error("资源大小缺失或超限")
        }
        val total = lengths.sum()
        require(total <= 134217728L) { "选中的作品文件过大，请减少单次选择数量" }
        ensureCreationMemoryBudget(
            total + (lengths.maxOrNull() ?: 0L),
            "当前可用内存不足以准备这些文件，请减少单次选择数量或关闭其他页面后重试",
        )
        val result = linkedMapOf<String, ByteArray>()
        for (item in selected) {
            val path = item.ms("path")
            require(path.matches(Regex("(?:assets/[a-f0-9]{64}\\.(?:png|jpg|webp)|vectors/P[0-9]{3}\\.json|avatar_frame\\.json|popup_skin\\.json|theme\\.json|plugin\\.json|font\\.(?:ttf|otf)|character_pet\\.zip)")))
            require(path !in result)
            result[path] = downloadItem(detail, item).readBytes()
        }
        if (detail.ms("kind") == "character_pet") {
            (detail["preview"] as? JsonObject)?.let { previewDesc ->
                result["preview.png"] = image(previewDesc).readBytes()
            }
        }
        owner(); result
    }
    private suspend fun download(descriptor: JsonObject, maximum: Long): File = withContext(Dispatchers.IO) {
        owner()
        val hash = descriptor.ms("sha256")
        val bytes = (descriptor["bytes"] as? JsonPrimitive)?.longOrNull ?: error("资源大小缺失")
        require(hash.matches(Regex("[a-f0-9]{64}")) && bytes in 1..maximum)
        check(downloads.canonicalFile == downloads.absoluteFile)
        check(downloads.isDirectory || downloads.mkdirs())
        val target = File(downloads, "$hash.bin")
        check(target.canonicalFile == target.absoluteFile)
        if (!target.isFile || target.length() != bytes || creationFileSha(target) != hash) {
            val receipt = market.creationDownload(account, descriptor.ms("path"), target, bytes)
            if (receipt.bytes != bytes || receipt.sha256 != hash || receipt.mediaType != descriptor.ms("mediaType")) {
                target.delete(); error("下载内容与发布版本不符，未导入")
            }
        }
        owner(); target
    }
    override suspend fun favorite(id: String, version: Int, favorite: Boolean) = post("/creations/${creationUuid(id)}/favorite",
        buildJsonObject { put("version", version); put("favorite", favorite) })
    override suspend fun report(id: String, version: Int, text: String) = post("/creations/${creationUuid(id)}/report",
        buildJsonObject { put("version", version); put("text", text) })
    override suspend fun withdraw(id: String, version: Int) = post("/creations/${creationUuid(id)}/withdraw",
        buildJsonObject { put("expected_version", version) })
    override suspend fun submissions(page: Int): JsonObject = submissions(page, "")
    override suspend fun submissions(page: Int, kind: String): JsonObject {
        require(page >= 0 && kind in setOf("", "font", "popup_skin", "character_pet"))
        val query = if (kind.isEmpty()) "page=$page" else "kind=${enc(kind)}&page=$page"
        return get("/creation-submissions?$query")
    }
    override suspend fun withdrawSubmission(id: String, hash: String) = post("/creation-submissions/${creationUuid(id)}/withdraw",
        buildJsonObject { put("expected_package_sha256", hash) })
    override suspend fun guide(): JsonObject = guide("")
    override suspend fun guide(kind: String): JsonObject {
        require(kind in setOf("", "font", "popup_skin", "character_pet"))
        return get(if (kind.isEmpty()) "/creations/guide" else "/creations/guide?kind=${enc(kind)}")
    }

    fun pending(): JsonObject? { owner(); return journal.pending() }
    fun clearRejected() { owner(); journal.clearRejected() }
    suspend fun submit(file: File, hash: String, title: String, kind: String, authorRef: String,
        creationId: String? = null, expectedVersion: Int? = null): JsonObject = withContext(Dispatchers.IO) {
        owner()
        val operation = journal.begin(file, hash, title, kind, authorRef, creationId, expectedVersion)
        transmit(operation)
    }
    suspend fun reconcile(): JsonObject? = withContext(Dispatchers.IO) {
        owner(); val operation = journal.pending() ?: return@withContext null
        val receipt = get("/receipts/${operation.ms("id")}")
        if (!receipt.mb("found")) return@withContext null
        val result = receipt["result"] as? JsonObject ?: error("投稿回执格式不完整")
        check(result.ms("package_sha256") == operation.ms("sha256")) { "投稿回执与原作品包不符" }
        journal.finish(operation, result); result
    }
    suspend fun retryPending(): JsonObject = withContext(Dispatchers.IO) {
        owner(); transmit(journal.pending() ?: error("没有待核对投稿"))
    }
    private suspend fun transmit(operation: JsonObject): JsonObject {
        val file = journal.packageFile(operation)
        try {
            owner()
            val result = market.creationUpload(account, file, operation.ms("id"), operation.ms("sha256"),
                operation.ms("author_ref"), operation.ms("creation_id").ifBlank { null },
                operation.mi("expected_version").takeIf { it > 0 })
            check(result.ms("package_sha256") == operation.ms("sha256")) { "投稿结果尚未核对，请查询原回执" }
            journal.finish(operation, result)
            return result
        } catch (failure: MarketProblem) {
            if (failure.status in setOf(400, 403, 404, 409, 410, 413)) journal.reject(operation, failure.message.orEmpty())
            throw failure
        }
    }
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}

internal fun creationUuid(value: String): String = value.also {
    require(runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)) { "作品编号无效" }
}
internal fun creationFileSha(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val buffer = ByteArray(65536)
        while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Durable upload intent binds one account, exact bytes and one request key before network I/O. */
internal class CreationSubmissionJournal(private val root: File, private val account: String) {
    private val lock = locks.getOrPut(root.absolutePath) { Any() }
    private fun file(name: String): File {
        check(root.canonicalFile == root.absoluteFile)
        return File(root, name).also { check(it.canonicalFile == it.absoluteFile) }
    }
    fun pending(): JsonObject? = synchronized(lock) {
        val file = file("pending.json")
        if (!file.exists()) return@synchronized null
        check(file.length() in 1..16384)
        Json.parseToJsonElement(file.readText()).jsonObject.also {
            check(it.mi("schema") == 1 && it.ms("account") == account)
            creationUuid(it.ms("id"))
        }
    }
    fun begin(source: File, hash: String, title: String, kind: String, author: String,
        creationId: String?, expectedVersion: Int?): JsonObject = synchronized(lock) {
        check(pending() == null) { "已有投稿结果待核对，请先查询原回执" }
        require(hash.matches(Regex("[a-f0-9]{64}")) && source.length() in 1..67108864L && creationFileSha(source) == hash)
        require(kind in setOf("sticker", "asset_pack", "avatar_frame", "theme", "plugin", "font") && title.length in 1..80)
        require(author == "human:$account" || author.matches(Regex("ai:[a-f0-9-]{36}")))
        require(creationId == null && expectedVersion == null || creationId != null && (expectedVersion ?: 0) > 0)
        creationId?.let(::creationUuid)
        val id = UUID.randomUUID().toString()
        check(root.isDirectory || root.mkdirs())
        val target = file("$id.zip")
        FileOutputStream(target).use { output -> source.inputStream().use { it.copyTo(output) }; output.fd.sync() }
        check(creationFileSha(target) == hash) { "准备上传时作品包发生变化" }
        buildJsonObject {
            put("schema", 1); put("account", account); put("id", id); put("sha256", hash)
            put("bytes", target.length()); put("title", title); put("kind", kind); put("author_ref", author)
            put("creation_id", creationId.orEmpty()); put("expected_version", expectedVersion ?: 0)
            put("status", "pending_result")
        }.also { creationJournalAtomic(file("pending.json"), it.toString().toByteArray()) }
    }
    fun packageFile(operation: JsonObject): File = synchronized(lock) {
        check(operation.ms("account") == account && pending()?.ms("id") == operation.ms("id"))
        file("${creationUuid(operation.ms("id"))}.zip").also {
            check(it.isFile && it.length() == operation["bytes"]?.jsonPrimitive?.longOrNull && creationFileSha(it) == operation.ms("sha256")) {
                "原投稿文件已变化，不能用原编号提交其他内容"
            }
        }
    }
    fun finish(operation: JsonObject, result: JsonObject) = synchronized(lock) {
        check(pending()?.ms("id") == operation.ms("id"))
        creationJournalAtomic(file("last-result.json"), result.toString().toByteArray())
        file("pending.json").delete(); file("${creationUuid(operation.ms("id"))}.zip").delete(); Unit
    }
    fun reject(operation: JsonObject, message: String) = synchronized(lock) {
        if (pending()?.ms("id") == operation.ms("id")) creationJournalAtomic(file("pending.json"),
            JsonObject(operation + mapOf("status" to JsonPrimitive("rejected"), "error" to JsonPrimitive(message.take(2000)))).toString().toByteArray())
    }
    fun clearRejected() = synchronized(lock) {
        val operation = pending() ?: return@synchronized
        check(operation.ms("status") == "rejected") { "结果未知的投稿必须先核对回执" }
        file("pending.json").delete(); file("${creationUuid(operation.ms("id"))}.zip").delete(); Unit
    }
    companion object { private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>() }
}

private fun creationJournalAtomic(file: File, bytes: ByteArray) {
    val temporary = File(file.parentFile, "journal-${UUID.randomUUID()}.tmp")
    try {
        FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { temporary.delete() }
}
