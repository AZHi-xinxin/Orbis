package me.rerere.rikkahub.data.orbis.workspace

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.ByteArrayOutputStream

internal data class SafEntryInfo(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val mimeType: String,
    val lastModified: Long?,
)

internal data class SafReadChunk(
    val relativePath: String,
    val text: String,
    val offsetBytes: Long,
    val bytesRead: Int,
    val nextOffsetBytes: Long,
    val totalBytes: Long,
    val eof: Boolean,
)

internal data class SafWriteReceipt(
    val relativePath: String,
    val sizeBytes: Long,
    val created: Boolean,
)

internal interface SafTreeAccess {
    fun verifyPermission(treeUri: String, requireWrite: Boolean): Boolean
    fun list(treeUri: String, segments: List<String>): Pair<List<SafEntryInfo>, Boolean>
    fun readTextChunk(treeUri: String, segments: List<String>, offsetBytes: Long, maxBytes: Int): SafReadChunk
    fun writeText(
        treeUri: String,
        segments: List<String>,
        text: String,
        overwrite: Boolean,
        executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt = { it() },
    ): SafWriteReceipt
    fun editText(
        treeUri: String,
        segments: List<String>,
        oldText: String,
        newText: String,
        replaceAll: Boolean,
        executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt = { it() },
        replacer: (original: String, oldText: String, newText: String, replaceAll: Boolean) -> Pair<String, Int>,
    ): Pair<SafWriteReceipt, Int>
}

/**
 * Private in-process SAF bridge backed strictly by Android [DocumentsContract] and the app's
 * persisted URI grants. Never mounts onto Rootfs, never opens any localhost port, and never
 * leaks raw `content://` URIs back to the model.
 */
internal class AndroidSafTreeAccess(context: Context) : SafTreeAccess {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    private data class DocNode(
        val docId: String,
        val uri: Uri,
        val name: String,
        val mimeType: String,
        val isDirectory: Boolean,
        val sizeBytes: Long?,
        val lastModified: Long?,
    )

    override fun verifyPermission(treeUri: String, requireWrite: Boolean): Boolean {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return false
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return false
        val held = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return false
        if (!held.isReadPermission) return false
        if (requireWrite && !held.isWritePermission) return false
        return true
    }

    private fun openValidatedTree(treeUri: String, requireWrite: Boolean): Pair<Uri, String> {
        check(verifyPermission(treeUri, requireWrite)) {
            if (requireWrite) "saf_write_permission_missing" else "saf_permission_revoked"
        }
        val uri = Uri.parse(treeUri)
        val rootDocId = DocumentsContract.getTreeDocumentId(uri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, rootDocId)
        resolver.query(rootUri, arrayOf(Document.COLUMN_MIME_TYPE), null, null, null).use { cursor ->
            check(cursor != null && cursor.moveToFirst() && cursor.getString(0) == Document.MIME_TYPE_DIR) {
                "saf_permission_revoked"
            }
        }
        return uri to rootDocId
    }

    private fun listChildren(treeUri: Uri, parentDocId: String, limit: Int): Pair<List<DocNode>, Boolean> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
        val nodes = mutableListOf<DocNode>()
        var truncated = false
        val cursor = resolver.query(childrenUri, projection, null, null, null)
            ?: error("saf_directory_unreadable")
        cursor.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                val size = if (c.isNull(3)) null else c.getLong(3)
                val modified = if (c.isNull(4)) null else c.getLong(4)
                if (nodes.size >= limit) {
                    truncated = true
                    break
                }
                nodes += DocNode(
                    docId = docId,
                    uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                    name = name,
                    mimeType = mime,
                    isDirectory = mime == Document.MIME_TYPE_DIR,
                    sizeBytes = size,
                    lastModified = modified,
                )
            }
        }
        return nodes to truncated
    }

    private fun findUniqueChild(treeUri: Uri, parentDocId: String, name: String): DocNode? {
        val (children, _) = listChildren(treeUri, parentDocId, 10_000)
        val matches = children.filter { it.name == name }
        require(matches.size <= 1) { "saf_ambiguous_name" }
        return matches.singleOrNull()
    }

    private fun resolveExisting(treeUri: Uri, rootDocId: String, segments: List<String>): DocNode? {
        if (segments.isEmpty()) {
            return DocNode(
                docId = rootDocId,
                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId),
                name = "",
                mimeType = Document.MIME_TYPE_DIR,
                isDirectory = true,
                sizeBytes = null,
                lastModified = null,
            )
        }
        var currentDocId = rootDocId
        var current: DocNode? = null
        for ((index, segment) in segments.withIndex()) {
            val child = findUniqueChild(treeUri, currentDocId, segment) ?: return null
            if (index < segments.lastIndex && !child.isDirectory) {
                error("saf_not_a_directory")
            }
            current = child
            currentDocId = child.docId
        }
        return current
    }

    private fun ensureParentDirs(treeUri: Uri, rootDocId: String, dirSegments: List<String>): String {
        var currentDocId = rootDocId
        for (segment in dirSegments) {
            val existing = findUniqueChild(treeUri, currentDocId, segment)
            if (existing != null) {
                check(existing.isDirectory) { "saf_not_a_directory" }
                currentDocId = existing.docId
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId)
                val created = DocumentsContract.createDocument(resolver, parentUri, Document.MIME_TYPE_DIR, segment)
                    ?: error("saf_write_failed")
                currentDocId = DocumentsContract.getDocumentId(created)
            }
        }
        return currentDocId
    }

    override fun list(treeUri: String, segments: List<String>): Pair<List<SafEntryInfo>, Boolean> {
        val (uri, rootDocId) = openValidatedTree(treeUri, requireWrite = false)
        val target = resolveExisting(uri, rootDocId, segments) ?: error("saf_not_found")
        check(target.isDirectory) { "saf_not_a_directory" }
        val (children, truncated) = listChildren(uri, target.docId, SafWorkspacePolicy.MAX_LIST_ENTRIES)
        val prefix = if (segments.isEmpty()) "" else segments.joinToString("/") + "/"
        val entries = children
            .sortedWith(compareByDescending<DocNode> { it.isDirectory }.thenBy { it.name.lowercase() })
            .map { child ->
                SafEntryInfo(
                    name = child.name,
                    relativePath = prefix + child.name,
                    isDirectory = child.isDirectory,
                    sizeBytes = child.sizeBytes,
                    mimeType = child.mimeType,
                    lastModified = child.lastModified,
                )
            }
        return entries to truncated
    }

    override fun readTextChunk(
        treeUri: String,
        segments: List<String>,
        offsetBytes: Long,
        maxBytes: Int,
    ): SafReadChunk {
        require(segments.isNotEmpty()) { "saf_path_required" }
        require(offsetBytes >= 0L) { "saf_invalid_byte_range" }
        val boundedMax = maxBytes.coerceIn(4, SafWorkspacePolicy.MAX_READ_BYTES)
        val (uri, rootDocId) = openValidatedTree(treeUri, requireWrite = false)
        val target = resolveExisting(uri, rootDocId, segments) ?: error("saf_not_found")
        check(!target.isDirectory) { "saf_is_directory" }
        val allBytes = readAllBounded(target.uri, SafWorkspacePolicy.MAX_WRITE_BYTES.toLong())
        val total = allBytes.size.toLong()
        require(offsetBytes <= total) { "saf_invalid_byte_range" }
        val start = offsetBytes.toInt()
        val endExclusive = minOf(allBytes.size, start + boundedMax)
        val safeEnd = trimUtf8ContinuationEnd(allBytes, start, endExclusive)
        val slice = allBytes.copyOfRange(start, safeEnd)
        val text = slice.toString(Charsets.UTF_8)
        return SafReadChunk(
            relativePath = segments.joinToString("/"),
            text = text,
            offsetBytes = offsetBytes,
            bytesRead = slice.size,
            nextOffsetBytes = safeEnd.toLong(),
            totalBytes = total,
            eof = safeEnd >= allBytes.size,
        )
    }

    override fun writeText(
        treeUri: String,
        segments: List<String>,
        text: String,
        overwrite: Boolean,
        executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt,
    ): SafWriteReceipt {
        require(segments.isNotEmpty()) { "saf_path_required" }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= SafWorkspacePolicy.MAX_WRITE_BYTES) { "saf_file_too_large" }
        val (uri, rootDocId) = openValidatedTree(treeUri, requireWrite = true)
        return executeMutation {
            val parentDocId = ensureParentDirs(uri, rootDocId, segments.dropLast(1))
            val fileName = segments.last()
            val existing = findUniqueChild(uri, parentDocId, fileName)
            val targetUri: Uri
            val created: Boolean
            if (existing != null) {
                check(!existing.isDirectory) { "saf_is_directory" }
                check(overwrite) { "saf_file_exists" }
                targetUri = existing.uri
                created = false
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(uri, parentDocId)
                val mime = guessTextMime(fileName)
                targetUri = DocumentsContract.createDocument(resolver, parentUri, mime, fileName)
                    ?: error("saf_write_failed")
                created = true
            }
            resolver.openOutputStream(targetUri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("saf_write_failed")
            SafWriteReceipt(
                relativePath = segments.joinToString("/"),
                sizeBytes = bytes.size.toLong(),
                created = created,
            )
        }
    }

    override fun editText(
        treeUri: String,
        segments: List<String>,
        oldText: String,
        newText: String,
        replaceAll: Boolean,
        executeMutation: (() -> SafWriteReceipt) -> SafWriteReceipt,
        replacer: (original: String, oldText: String, newText: String, replaceAll: Boolean) -> Pair<String, Int>,
    ): Pair<SafWriteReceipt, Int> {
        require(segments.isNotEmpty()) { "saf_path_required" }
        require(oldText.isNotEmpty()) { "saf_edit_old_text_required" }
        val (uri, rootDocId) = openValidatedTree(treeUri, requireWrite = true)
        val target = resolveExisting(uri, rootDocId, segments) ?: error("saf_not_found")
        check(!target.isDirectory) { "saf_is_directory" }
        val original = readAllBounded(target.uri, SafWorkspacePolicy.MAX_WRITE_BYTES.toLong()).toString(Charsets.UTF_8)
        val (updated, replacements) = replacer(original, oldText, newText, replaceAll)
        val outBytes = updated.toByteArray(Charsets.UTF_8)
        require(outBytes.size <= SafWorkspacePolicy.MAX_WRITE_BYTES) { "saf_file_too_large" }
        val receipt = executeMutation {
            resolver.openOutputStream(target.uri, "wt")?.use { out ->
                out.write(outBytes)
                out.flush()
            } ?: error("saf_write_failed")
            SafWriteReceipt(
                relativePath = segments.joinToString("/"),
                sizeBytes = outBytes.size.toLong(),
                created = false,
            )
        }
        return receipt to replacements
    }

    private fun readAllBounded(uri: Uri, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        resolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                require(total <= maxBytes) { "saf_file_too_large" }
                out.write(buf, 0, n)
            }
        } ?: error("saf_file_unreadable")
        return out.toByteArray()
    }

    private fun guessTextMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "md", "markdown" -> "text/markdown"
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        "csv" -> "text/csv"
        "xml" -> "application/xml"
        else -> "text/plain"
    }
}

internal fun trimUtf8ContinuationEnd(bytes: ByteArray, start: Int, endExclusive: Int): Int {
    if (endExclusive >= bytes.size || endExclusive <= start) return endExclusive
    var pos = endExclusive
    // Back up across any trailing UTF-8 continuation bytes (10xxxxxx) and their lead byte if incomplete.
    var backed = 0
    while (pos > start && backed < 4 && (bytes[pos - 1].toInt() and 0xC0) == 0x80) {
        pos--
        backed++
    }
    if (pos > start) {
        val lead = bytes[pos - 1].toInt() and 0xFF
        val expectedLen = when {
            lead and 0x80 == 0 -> 1
            lead and 0xE0 == 0xC0 -> 2
            lead and 0xF0 == 0xE0 -> 3
            lead and 0xF8 == 0xF0 -> 4
            else -> 1
        }
        val actualLen = endExclusive - (pos - 1)
        if (actualLen < expectedLen) {
            return (pos - 1).coerceAtLeast(start)
        }
    }
    return endExclusive
}
