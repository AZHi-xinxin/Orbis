package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.io.InputStream
import java.util.Base64

internal const val PLUGIN_FILE_BYTES=2*1024*1024
internal const val PLUGIN_FILES_BYTES=20*1024*1024
internal const val PLUGIN_FILE_COUNT=300
internal const val PLUGIN_BINARY_BYTES=512*1024*1024
internal const val PLUGIN_STORAGE_BYTES=2L*1024*1024*1024

/** Only this plugin's bounded private directory is exposed, never app settings, chats or rootfs. */
internal class PluginFiles(private val root: File) {
    private fun file(name: String): File {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) && !name.contains("..")) { "plugin_file_name_invalid" }
        return File(root,name).also { check(root.canonicalFile==root.absoluteFile && it.canonicalFile==it.absoluteFile) { "plugin_file_path_invalid" } }
    }
    fun read(name: String): String? {
        val f=file(name); if(!f.exists()) return null
        check(f.isFile && f.length()<=PLUGIN_FILE_BYTES) { "plugin_file_size" }
        return f.inputStream().use { stream ->
            val bytes=stream.readBytes(); check(bytes.size<=PLUGIN_FILE_BYTES) { "plugin_file_size" }; bytes.toString(Charsets.UTF_8)
        }
    }
    fun list(): List<String> {
        file("check")
        return root.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith("pending-") }.map { it.name }.sorted().take(PLUGIN_FILE_COUNT)
    }
    fun binary(name: String): File = file(name).also {
        check(it.isFile && it.length()<=PLUGIN_BINARY_BYTES) { "plugin_file_missing" }
    }
    fun readBase64(name: String, offset: Long=0, limit: Int=48*1024): Pair<String,Long> {
        require(offset>=0 && limit in 1..48*1024) { "plugin_host_arguments_invalid" }
        val f=binary(name)
        java.io.RandomAccessFile(f,"r").use { input ->
            require(offset<=input.length()) { "plugin_host_arguments_invalid" }
            input.seek(offset)
            val bytes=ByteArray(minOf(limit.toLong(),input.length()-offset).toInt())
            input.readFully(bytes)
            return Base64.getEncoder().encodeToString(bytes) to (offset+bytes.size)
        }
    }
    /** Stream large artifacts to disk; partial downloads never replace an existing file. */
    fun writeStream(name: String, input: InputStream, maxBytes: Long=PLUGIN_BINARY_BYTES.toLong(),
        stillAllowed: () -> Unit): File = synchronized(locks.getOrPut(root.absolutePath) { Any() }) {
        require(maxBytes in 1..PLUGIN_BINARY_BYTES.toLong()) { "plugin_file_size" }
        val target=file(name)
        check(root.isDirectory || root.mkdirs()) { "plugin_file_path_invalid" }
        val others=root.listFiles().orEmpty().filter {it!=target && !it.name.startsWith("pending-")}
        check(others.size<PLUGIN_FILE_COUNT) { "plugin_files_full" }
        val remaining=PLUGIN_STORAGE_BYTES-others.sumOf {it.length()}
        val temp=file("pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                val buffer=ByteArray(64*1024); var size=0L
                while(true) {
                    stillAllowed()
                    val n=input.read(buffer); if(n<0) break
                    size+=n
                    check(size<=maxBytes) { "plugin_file_size" }
                    check(size<=remaining) { "plugin_files_full" }
                    out.write(buffer,0,n)
                }
                out.fd.sync()
            }
            stillAllowed()
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            target
        } finally {temp.delete()}
    }
    fun remove(name: String, stillAllowed: () -> Unit): Boolean = synchronized(locks.getOrPut(root.absolutePath) { Any() }) {
        val f=file(name); stillAllowed()
        if(!f.exists()) false else { check(f.isFile && f.delete()) { "plugin_file_delete_failed" }; true }
    }
    fun append(name: String, text: String, stillAllowed: () -> Unit) = synchronized(locks.getOrPut(root.absolutePath) { Any() }) {
        write(name,(read(name) ?: "")+text,stillAllowed)
    }
    fun deleteAll() = synchronized(locks.getOrPut(root.absolutePath) { Any() }) {
        file("check")
        val files=root.listFiles().orEmpty()
        check(files.size<=PLUGIN_FILE_COUNT && files.all { it.isFile && it.canonicalFile==it.absoluteFile }) { "plugin_file_path_invalid" }
        files.forEach { check(it.delete()) { "plugin_file_delete_failed" } }
        if(root.exists()) check(root.delete()) { "plugin_file_delete_failed" }
    }
    fun write(name: String, text: String, stillAllowed: () -> Unit) = synchronized(locks.getOrPut(root.absolutePath) { Any() }) {
        val bytes=text.toByteArray(); require(bytes.size<=PLUGIN_FILE_BYTES) { "plugin_file_size" }
        val f=file(name); check(root.isDirectory || root.mkdirs()) { "plugin_file_path_invalid" }
        val others=root.listFiles().orEmpty().filter { it!=f }
        check(others.size<PLUGIN_FILE_COUNT && others.sumOf { it.length() }+bytes.size<=PLUGIN_STORAGE_BYTES) { "plugin_files_full" }
        val temp=file("pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            stillAllowed()
            Files.move(temp.toPath(),f.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }
    companion object { private val locks=ConcurrentHashMap<String,Any>() }
}

/**
 * Read-only static assets scoped to a single plugin:
 * - `v<version>/...`: immutable assets bundled inside a ZIP plugin package for that version (rollback-safe)
 * - `shared/...`: human-confirmed static assets imported from the assistant workspace across versions
 */
internal class PluginAssets(private val root: File) {
    private val lock = locks.getOrPut(root.absolutePath) { Any() }

    private fun canonicalRoot(): File {
        if (!root.exists()) check(root.mkdirs()) { "plugin_file_path_invalid" }
        return root.canonicalFile
    }

    private fun resolveInside(bucket: String, relPath: String, createParents: Boolean = false): File {
        val safeRel = validatePluginAssetPath(relPath)
        val base = canonicalRoot()
        val bucketDir = File(base, bucket)
        val target = File(bucketDir, safeRel)
        if (createParents) {
            val parent = target.parentFile ?: error("plugin_file_path_invalid")
            if (!parent.exists()) check(parent.mkdirs()) { "plugin_file_path_invalid" }
        }
        val canonicalTarget = target.canonicalFile
        val prefix = base.path + File.separator
        check(canonicalTarget.path.startsWith(prefix)) { "plugin_file_path_invalid" }
        return target
    }

    private fun collectRelativePaths(dir: File): List<String> {
        if (!dir.isDirectory) return emptyList()
        val base = dir.canonicalFile
        val prefix = base.path + File.separator
        val result = mutableListOf<String>()
        fun walk(current: File, depth: Int) {
            if (depth > 5 || result.size >= PLUGIN_ASSETS_MAX_FILES) return
            current.listFiles().orEmpty().sortedBy { it.name }.forEach { child ->
                if (result.size >= PLUGIN_ASSETS_MAX_FILES) return@forEach
                val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return@forEach
                if (!canonical.path.startsWith(prefix)) return@forEach
                if (child.isDirectory) {
                    walk(child, depth + 1)
                } else if (child.isFile && !child.name.startsWith("pending-")) {
                    val rel = canonical.path.removePrefix(prefix).replace(File.separatorChar, '/')
                    if (runCatching { validatePluginAssetPath(rel) }.isSuccess) {
                        result += rel
                    }
                }
            }
        }
        walk(base, 0)
        return result.sorted()
    }

    private fun deleteTree(dir: File) {
        if (!dir.exists()) return
        val base = root.canonicalFile
        val target = dir.canonicalFile
        check(target == base || target.path.startsWith(base.path + File.separator)) { "plugin_file_path_invalid" }
        if (dir.isDirectory) {
            dir.listFiles().orEmpty().forEach { deleteTree(it) }
        }
        check(dir.delete()) { "plugin_file_delete_failed" }
    }

    fun writeVersionAssets(versionNumber: Int, assets: Map<String, ByteArray>) = synchronized(lock) {
        require(versionNumber > 0) { "plugin_version_missing" }
        require(assets.size <= PLUGIN_ASSETS_MAX_FILES) { "plugin_files_full" }
        val bucket = "v$versionNumber"
        val bucketDir = File(canonicalRoot(), bucket)
        if (bucketDir.exists()) deleteTree(bucketDir)
        if (assets.isEmpty()) return@synchronized
        var total = 0L
        assets.forEach { (relPath, bytes) ->
            require(bytes.size <= PLUGIN_ASSET_FILE_BYTES) { "plugin_file_size" }
            total += bytes.size
            require(total <= PLUGIN_ASSETS_TOTAL_BYTES) { "plugin_files_full" }
            val dest = resolveInside(bucket, relPath, createParents = true)
            val tmp = File(dest.parentFile, "pending-${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }

    fun writeSharedAsset(relPath: String, bytes: ByteArray) = synchronized(lock) {
        require(bytes.size <= PLUGIN_ASSET_FILE_BYTES) { "plugin_file_size" }
        val safeRel = validatePluginAssetPath(relPath)
        val existing = listShared()
        check(safeRel in existing || existing.size < PLUGIN_ASSETS_MAX_FILES) { "plugin_files_full" }
        val sharedDir = File(canonicalRoot(), "shared")
        val existingOtherBytes = existing.filter { it != safeRel }.sumOf {
            runCatching { File(sharedDir, it).length() }.getOrDefault(0L)
        }
        check(existingOtherBytes + bytes.size <= PLUGIN_ASSETS_TOTAL_BYTES) { "plugin_files_full" }
        val dest = resolveInside("shared", safeRel, createParents = true)
        val tmp = File(dest.parentFile, "pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    fun removeSharedAsset(relPath: String): Boolean = synchronized(lock) {
        if (!root.exists()) return@synchronized false
        val target = resolveInside("shared", relPath, createParents = false)
        if (!target.exists()) false else {
            check(target.isFile && target.delete()) { "plugin_file_delete_failed" }
            true
        }
    }

    fun resolveForVersion(versionNumber: Int, relPath: String): File? = synchronized(lock) {
        if (versionNumber <= 0 || !root.exists()) return@synchronized null
        val safeRel = validatePluginAssetPath(relPath)
        for (bucket in listOf("v$versionNumber", "shared")) {
            val candidate = runCatching { resolveInside(bucket, safeRel, createParents = false) }.getOrNull()
            if (candidate != null && candidate.isFile && candidate.length() <= PLUGIN_ASSET_FILE_BYTES) {
                return@synchronized candidate
            }
        }
        null
    }

    fun listVersionAssets(versionNumber: Int): List<String> = synchronized(lock) {
        if (versionNumber <= 0 || !root.exists()) emptyList()
        else collectRelativePaths(File(root, "v$versionNumber"))
    }

    fun listShared(): List<String> = synchronized(lock) {
        if (!root.exists()) emptyList()
        else collectRelativePaths(File(root, "shared"))
    }

    fun listForVersion(versionNumber: Int): List<String> = synchronized(lock) {
        (listVersionAssets(versionNumber) + listShared()).distinct().sorted().take(PLUGIN_ASSETS_MAX_FILES)
    }

    fun exportForVersion(versionNumber: Int): Map<String, ByteArray> = synchronized(lock) {
        val result = linkedMapOf<String, ByteArray>()
        var total = 0L
        for (rel in listForVersion(versionNumber)) {
            val file = resolveForVersion(versionNumber, rel) ?: continue
            val len = file.length()
            if (len > PLUGIN_ASSET_FILE_BYTES || total + len > PLUGIN_ASSETS_TOTAL_BYTES) continue
            result[rel] = file.readBytes()
            total += len
        }
        result
    }

    fun deleteAll() = synchronized(lock) {
        if (!root.exists()) return@synchronized
        deleteTree(root)
    }

    companion object { private val locks = ConcurrentHashMap<String, Any>() }
}

/** Human grants are device-local; normal exports/restores never grant code execution on another device. */
internal class PluginGrantStore(private val directory: File) {
    private val lock=locks.getOrPut(directory.absolutePath) { Any() }
    private fun file(id: String, version: Int): File {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && version>0)
        return File(directory,"$id-$version.json").also {
            check(directory.canonicalFile==directory.absoluteFile && it.canonicalFile==it.absoluteFile) { "plugin_grant_invalid" }
        }
    }
    fun read(id: String, version: Int): PluginGrant? = synchronized(lock) {
        val f=file(id,version); if(!f.exists()) return@synchronized null
        check(f.isFile && f.length() in 1..8192) { "plugin_grant_invalid" }
        pluginJson.decodeFromString<PluginGrant>(f.readText())
    }
    fun approve(id: String, version: PluginVersion, permissions: Set<String>, workspaceId: String?) = synchronized(lock) {
        require(permissions.all { it in version.body.permissions }) { "plugin_permission_denied" }
        val f=file(id,version.number); check(directory.isDirectory || directory.mkdirs())
        val grant=PluginGrant(version.hash,permissions,workspaceId.takeIf { "shell" in permissions || "all" in permissions })
        val tmp=File(directory,"pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { it.write(pluginJson.encodeToString(grant).toByteArray()); it.fd.sync() }
            Files.move(tmp.toPath(),f.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
    fun revoke(id: String) = synchronized(lock) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        directory.listFiles().orEmpty().filter { it.name.startsWith("$id-") && it.name.endsWith(".json") }.forEach {
            check(it.canonicalFile==it.absoluteFile && it.isFile && it.delete()) { "plugin_grant_invalid" }
        }
    }
    companion object { private val locks=ConcurrentHashMap<String,Any>() }
}
