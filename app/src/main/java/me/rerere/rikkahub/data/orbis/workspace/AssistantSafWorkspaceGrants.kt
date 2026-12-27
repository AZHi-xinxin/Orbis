package me.rerere.rikkahub.data.orbis.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@Serializable
enum class SafGrantLevel {
    L1_READ_ONLY,
    L2_READ_WRITE,
}

@Serializable
data class SafFolderGrant(
    val id: String,
    val treeUri: String,
    val displayName: String,
    val level: SafGrantLevel = SafGrantLevel.L1_READ_ONLY,
    val grantedAt: Long,
    val updatedAt: Long = grantedAt,
)

internal data class SafRevokeResult(
    val revoked: Boolean,
    val releasedOsRead: Boolean,
    val releasedOsWrite: Boolean,
    val retainedForOtherUsage: Boolean,
)

@Serializable
private data class SafGrantStorePayload(
    val version: Int = 1,
    val revision: Long = 0L,
    val grants: List<SafFolderGrant> = emptyList(),
)

internal object SafWorkspacePolicy {
    const val MAX_GRANTS_PER_ASSISTANT = 16
    const val MAX_LIST_ENTRIES = 200
    const val MAX_READ_BYTES = 262_144
    const val DEFAULT_READ_BYTES = 65_536
    const val MAX_WRITE_BYTES = 2 * 1024 * 1024
    const val MAX_PATH_DEPTH = 16
    const val MAX_SEGMENT_CHARS = 160
    const val MAX_PATH_CHARS = 512

    private val OWNER_REGEX = Regex("[A-Za-z0-9_-]{1,80}")
    private val GRANT_ID_REGEX = Regex("saf_[a-f0-9]{12}")
    private val DANGEROUS_ROOT_DOC_IDS = setOf(
        "primary:",
        "home:",
        "primary",
        "home",
        "raw:/storage/emulated/0",
        "raw:/sdcard",
    )

    fun requireValidOwner(owner: String): String {
        require(OWNER_REGEX.matches(owner)) { "saf_invalid_owner" }
        return owner
    }

    fun requireValidGrantId(grantId: String): String {
        val clean = grantId.trim()
        require(GRANT_ID_REGEX.matches(clean)) { "saf_invalid_grant_id" }
        return clean
    }

    /**
     * Validates a relative path inside a human-granted SAF tree.
     * Never accepts absolute paths, backslashes, NUL/control characters, `.` or `..` traversal.
     */
    fun normalizeRelativePath(raw: String?, allowRoot: Boolean): List<String> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            require(allowRoot) { "saf_path_required" }
            return emptyList()
        }
        require(trimmed.length <= MAX_PATH_CHARS) { "saf_path_invalid" }
        require(!trimmed.startsWith("/") && !trimmed.contains('\\') && !trimmed.contains('\u0000')) {
            "saf_path_invalid"
        }
        require(trimmed.none { it.isISOControl() }) { "saf_path_invalid" }
        val rawSegments = trimmed.trimEnd('/').split('/')
        require(rawSegments.size <= MAX_PATH_DEPTH) { "saf_path_invalid" }
        val result = ArrayList<String>(rawSegments.size)
        for (segment in rawSegments) {
            require(segment.isNotEmpty() && segment != "." && segment != "..") { "saf_path_invalid" }
            require(segment.length <= MAX_SEGMENT_CHARS) { "saf_path_invalid" }
            require(segment.trim() == segment) { "saf_path_invalid" }
            result += segment
        }
        return result
    }

    /**
     * Rejects non-SAF URIs, Orbis's own internal DocumentsProvider, and whole-storage root folders.
     */
    fun validateTreeUriForGrant(
        treeUri: String,
        hostPackageName: String,
        treeDocumentId: String?,
        authority: String? = null,
    ) {
        val clean = treeUri.trim()
        require(clean.startsWith("content://") && clean.length <= 2048) { "saf_invalid_tree_uri" }
        val resolvedAuthority = authority ?: clean.removePrefix("content://").substringBefore('/')
        require(resolvedAuthority.isNotBlank()) { "saf_invalid_tree_uri" }
        val selfProviderAuthority = "$hostPackageName.documents"
        require(!resolvedAuthority.equals(selfProviderAuthority, ignoreCase = true)) {
            "saf_self_provider_forbidden"
        }
        val docId = treeDocumentId?.trim().orEmpty()
        if (docId.isNotEmpty()) {
            val normalizedDocId = docId.trimEnd('/')
            require(normalizedDocId.lowercase() !in DANGEROUS_ROOT_DOC_IDS) {
                "saf_volume_root_forbidden"
            }
            // Reject empty secondary volume roots like "1A2B-3C4D:" as well.
            if (normalizedDocId.endsWith(":") && !normalizedDocId.contains('/')) {
                error("saf_volume_root_forbidden")
            }
        }
    }

    fun deriveFolderDisplayName(treeDocumentId: String?, fallback: String = "外部目录"): String {
        val raw = treeDocumentId?.trim().orEmpty()
        if (raw.isEmpty()) return fallback
        val afterColon = raw.substringAfter(':', raw).trim('/')
        val clean = afterColon
            .ifBlank { raw }
            .filter { !it.isISOControl() }
            .take(80)
            .trim()
        return clean.ifBlank { fallback }
    }

    fun sanitizeDisplayName(raw: String): String =
        raw.filter { !it.isISOControl() }.trim().take(80).ifBlank { "外部目录" }
}

/**
 * Per-assistant L1 (read-only) + L2 (read-write) SAF folder grant & revoke store (#9).
 *
 * Stored in `noBackupFilesDir` so device-local folder grants are never restored onto another device
 * or leaked across assistants.
 */
internal class AssistantSafWorkspaceGrants(
    private val rootDir: File,
    owner: String,
    private val externalUriNeedsPermission: (uri: String) -> Pair<Boolean, Boolean> = { false to false },
    private val releaseUriPermission: (uri: String, releaseRead: Boolean, releaseWrite: Boolean) -> Unit = { _, _, _ -> },
) {
    private val ownerId = SafWorkspacePolicy.requireValidOwner(owner)
    private val file = File(rootDir, "$ownerId.json")

    fun list(): List<SafFolderGrant> = synchronized(storeLock) {
        readPayload(file).grants
    }

    fun find(grantId: String): SafFolderGrant? = synchronized(storeLock) {
        val cleanId = runCatching { SafWorkspacePolicy.requireValidGrantId(grantId) }.getOrNull() ?: return null
        readPayload(file).grants.firstOrNull { it.id == cleanId }
    }

    fun revisionToken(): String = synchronized(storeLock) {
        val payload = readPayload(file)
        buildString {
            append(payload.revision)
            for (g in payload.grants.sortedBy { it.id }) {
                append('|').append(g.id).append(':').append(g.level.name)
            }
        }
    }

    fun grant(
        treeUri: String,
        displayName: String,
        hostPackageName: String,
        treeDocumentId: String? = null,
        authority: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SafFolderGrant = synchronized(storeLock) {
        SafWorkspacePolicy.validateTreeUriForGrant(treeUri, hostPackageName, treeDocumentId, authority)
        val cleanUri = treeUri.trim()
        val label = SafWorkspacePolicy.sanitizeDisplayName(displayName)
        val payload = readPayload(file)
        val existing = payload.grants.firstOrNull { it.treeUri == cleanUri }
        if (existing != null) {
            val updated = existing.copy(displayName = label, updatedAt = nowMs)
            val next = payload.copy(
                revision = payload.revision + 1L,
                grants = payload.grants.map { if (it.id == existing.id) updated else it },
            )
            writePayload(file, next)
            return updated
        }
        require(payload.grants.size < SafWorkspacePolicy.MAX_GRANTS_PER_ASSISTANT) { "saf_grant_limit_reached" }
        val newGrant = SafFolderGrant(
            id = "saf_" + UUID.randomUUID().toString().replace("-", "").take(12),
            treeUri = cleanUri,
            displayName = label,
            level = SafGrantLevel.L1_READ_ONLY,
            grantedAt = nowMs,
            updatedAt = nowMs,
        )
        writePayload(
            file,
            payload.copy(
                revision = payload.revision + 1L,
                grants = payload.grants + newGrant,
            ),
        )
        newGrant
    }

    fun setLevel(
        grantId: String,
        level: SafGrantLevel,
        nowMs: Long = System.currentTimeMillis(),
    ): SafFolderGrant {
        val (updated, releaseWriteUri) = synchronized(storeLock) {
            val cleanId = SafWorkspacePolicy.requireValidGrantId(grantId)
            val payload = readPayload(file)
            val existing = payload.grants.firstOrNull { it.id == cleanId } ?: error("saf_grant_not_found")
            if (existing.level == level) return existing
            val nextGrant = existing.copy(level = level, updatedAt = nowMs)
            writePayload(
                file,
                payload.copy(
                    revision = payload.revision + 1L,
                    grants = payload.grants.map { if (it.id == cleanId) nextGrant else it },
                ),
            )
            val (_, externalNeedsWrite) = runCatching { externalUriNeedsPermission(existing.treeUri) }.getOrDefault(true to true)
            val shouldReleaseWrite = existing.level == SafGrantLevel.L2_READ_WRITE &&
                level == SafGrantLevel.L1_READ_ONLY &&
                !externalNeedsWrite &&
                !anyOtherAssistantHoldsWrite(existing.treeUri)
            nextGrant to (if (shouldReleaseWrite) existing.treeUri else null)
        }
        if (releaseWriteUri != null) {
            runCatching { releaseUriPermission(releaseWriteUri, false, true) }
        }
        return updated
    }

    fun <T> withWriteMutationGuard(verifyStillAllowed: () -> Unit, block: () -> T): T = synchronized(storeLock) {
        verifyStillAllowed()
        block()
    }

    fun revokeWithReceipt(grantId: String): SafRevokeResult {
        val plan = synchronized(storeLock) {
            val cleanId = runCatching { SafWorkspacePolicy.requireValidGrantId(grantId) }.getOrNull()
                ?: return SafRevokeResult(false, releasedOsRead = false, releasedOsWrite = false, retainedForOtherUsage = false)
            val payload = readPayload(file)
            val target = payload.grants.firstOrNull { it.id == cleanId }
                ?: return SafRevokeResult(false, releasedOsRead = false, releasedOsWrite = false, retainedForOtherUsage = false)
            val remaining = payload.grants.filterNot { it.id == cleanId }
            writePayload(
                file,
                payload.copy(
                    revision = payload.revision + 1L,
                    grants = remaining,
                ),
            )
            val (externalNeedsRead, externalNeedsWrite) = runCatching { externalUriNeedsPermission(target.treeUri) }.getOrDefault(true to true)
            val stillReadElsewhere = externalNeedsRead ||
                remaining.any { it.treeUri == target.treeUri } ||
                anyOtherAssistantHoldsRead(target.treeUri)
            val stillWriteElsewhere = externalNeedsWrite ||
                remaining.any { it.treeUri == target.treeUri && it.level == SafGrantLevel.L2_READ_WRITE } ||
                anyOtherAssistantHoldsWrite(target.treeUri)
            Pair(
                Triple(target.treeUri, !stillReadElsewhere, !stillWriteElsewhere),
                stillReadElsewhere || stillWriteElsewhere,
            )
        }
        val (triple, retained) = plan
        val (uri, releaseRead, releaseWrite) = triple
        var osReleaseSucceeded = false
        if (releaseRead || releaseWrite) {
            osReleaseSucceeded = runCatching { releaseUriPermission(uri, releaseRead, releaseWrite); true }.getOrDefault(false)
        }
        return SafRevokeResult(
            revoked = true,
            releasedOsRead = releaseRead && osReleaseSucceeded,
            releasedOsWrite = releaseWrite && osReleaseSucceeded,
            retainedForOtherUsage = retained,
        )
    }

    fun revoke(grantId: String): Boolean = revokeWithReceipt(grantId).revoked

    private fun otherStoreFiles(): List<File> =
        rootDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") && it.name != file.name }
            .orEmpty()

    private fun anyOtherAssistantHoldsRead(treeUri: String): Boolean =
        otherStoreFiles().any { sibling ->
            runCatching { readPayload(sibling).grants.any { it.treeUri == treeUri } }.getOrDefault(false)
        }

    private fun anyOtherAssistantHoldsWrite(treeUri: String): Boolean =
        otherStoreFiles().any { sibling ->
            runCatching {
                readPayload(sibling).grants.any { it.treeUri == treeUri && it.level == SafGrantLevel.L2_READ_WRITE }
            }.getOrDefault(false)
        }

    private fun readPayload(target: File): SafGrantStorePayload {
        if (!target.exists()) return SafGrantStorePayload()
        return json.decodeFromString(target.readText(Charsets.UTF_8))
    }

    private fun writePayload(target: File, payload: SafGrantStorePayload) {
        val parent = target.parentFile ?: error("saf_storage_unavailable")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists() && target.delete() && tmp.renameTo(target)) return
            tmp.delete()
            error("saf_storage_write_failed")
        }
    }

    companion object {
        private val storeLock = Any()
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun forContext(
            context: Context,
            owner: String,
            externalUriNeedsPermission: ((uri: String) -> Pair<Boolean, Boolean>)? = null,
        ): AssistantSafWorkspaceGrants {
            val app = context.applicationContext
            val dir = File(app.noBackupFilesDir.canonicalFile, "orbis-workspace-saf-grants")
            val externalUsage: (String) -> Pair<Boolean, Boolean> = externalUriNeedsPermission ?: { uriString ->
                // Protect non-SAF-workspace URI consumers such as AutoBackup's archiveDirectoryUri.
                // Fail closed (keep OS permission) if SettingsStore cannot be read cleanly.
                val store = runCatching {
                    org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<me.rerere.rikkahub.data.datastore.SettingsStore>()
                }.getOrNull()
                if (store == null) {
                    true to true
                } else {
                    val settings = store.settingsFlow.value
                    if (settings.init) {
                        true to true
                    } else {
                        val inAutoBackup = settings.autoBackup.archiveDirectoryUri == uriString
                        inAutoBackup to inAutoBackup
                    }
                }
            }
            return AssistantSafWorkspaceGrants(dir, owner, externalUsage) { uriString, releaseRead, releaseWrite ->
                val uri = Uri.parse(uriString)
                var flags = 0
                if (releaseRead) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
                if (releaseWrite) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                if (flags != 0) {
                    app.contentResolver.releasePersistableUriPermission(uri, flags)
                }
            }
        }

        fun takePersistablePermission(context: Context, treeUri: Uri): Pair<Boolean, Boolean> {
            val resolver = context.applicationContext.contentResolver
            val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val tookBoth = runCatching {
                resolver.takePersistableUriPermission(treeUri, rwFlags)
                true
            }.getOrDefault(false)
            if (tookBoth) return true to true
            val tookRead = runCatching {
                resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }.getOrDefault(false)
            return tookRead to false
        }

        fun extractTreeDocumentId(treeUri: Uri): String? =
            runCatching {
                if (DocumentsContract.isTreeUri(treeUri)) DocumentsContract.getTreeDocumentId(treeUri) else null
            }.getOrNull()
    }
}
