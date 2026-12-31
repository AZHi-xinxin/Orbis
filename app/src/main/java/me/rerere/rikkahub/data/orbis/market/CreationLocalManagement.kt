package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.plugins.pluginJson
import me.rerere.rikkahub.data.orbis.theme.ThemeAvatarFrame
import me.rerere.rikkahub.data.orbis.theme.ThemeSticker
import me.rerere.rikkahub.data.orbis.theme.parseAvatarFrame
import me.rerere.rikkahub.data.orbis.theme.themeJson
import me.rerere.rikkahub.ui.floating.LoadedPopupSkin
import me.rerere.rikkahub.ui.floating.POPUP_SKIN_JSON_MAX_BYTES
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Offline summaries. Listing does not inflate image payloads or decode bitmaps. */
internal data class CreationLocalDownload(
    val id: String, val title: String, val kind: String, val metadata: CreationMetadata?,
    val source: CreationSourceRef?, val completed: Boolean, val itemCount: Int, val bytes: Long,
    val available: Boolean, val error: String?, val expectedSnapshot: String,
)
internal data class CreationLocalInstallation(
    val installation: CreationInstallation, val currentFingerprint: String?, val localChanged: Boolean,
    val present: Boolean, val references: List<String>, val deleteAction: String,
    val canDelete: Boolean, val deleteReason: String?, val expectedSnapshot: String,
    val sharedRecordCount: Int = 0,
)
internal data class CreationLocalDeleteResult(
    val id: String, val status: String, val fileDeleted: Boolean,
    val importedContentDeleted: Boolean = false,
)

/**
 * Local download archives and imported items are separate lifetimes. No method contacts the market,
 * switches a theme, activates a plugin or grants capabilities. Theme/plugin removal stays in their
 * existing human management UI, which owns confirmation, permissions and scoped-file cleanup.
 */
internal class CreationLocalManagement(private val library: CreationLocalLibrary) {
    fun downloads(): List<CreationLocalDownload> = library.locked {
        val observations = mutableMapOf<String, LocalFileObservation>()
        library.state().prepared.filter { it.purpose == "download" }.map { record ->
            download(record, observations.getOrPut(record.sha256) { observe(library.file("${record.sha256}.zip"), CREATION_PACKAGE_BYTES) })
        }
    }

    fun openDownload(id: String, expectedSnapshot: String): CreationPreparedPackage = library.locked {
        val record = downloadRecord(id)
        val row = download(record)
        check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        check(row.available) { row.error ?: "creation_prepared_missing" }
        library.readPrepared(id)
    }

    /** Removes just this download record; a ZIP shared with another local/publish record is kept. */
    fun deleteDownload(id: String, expectedSnapshot: String): CreationLocalDeleteResult = library.locked {
        val record = downloadRecord(id)
        check(download(record).expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        val state = library.state()
        check(state.pending.isEmpty()) { "creation_import_pending" }
        val otherReferences = state.prepared.any { it.id != id && it.sha256 == record.sha256 }
        val target = library.file("${record.sha256}.zip")
        val removed = if (!otherReferences && target.exists()) {
            check(target.isFile && target.delete()) { "creation_download_delete_failed" }; true
        } else false
        // If persisting fails after unlink, the old missing-file record remains and can be retried.
        library.save(state.copy(prepared = state.prepared.filterNot { it.id == id }))
        CreationLocalDeleteResult(id, "download_removed", removed)
    }

    fun installed(): List<CreationLocalInstallation> = library.locked {
        library.state().installations.map(::installation)
    }

    fun vectorDefinition(id: String, expectedSnapshot: String): ThemeSticker = library.locked {
        val record = installationRecord(id)
        val row = installation(record)
        check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        check(record.kind == "vector" && row.present) { "creation_vector_missing" }
        creationJson.decodeFromString<ThemeSticker>(vectorFile(record.localId).readBounded(32 * 1024).toString(Charsets.UTF_8)).also {
            it.validate(); require(it.asset == null && it.drawing != null) { "creation_vector_not_self_contained" }
        }
    }

    fun avatarFrameDefinition(id: String, expectedSnapshot: String): ThemeAvatarFrame = library.locked {
        val record = installationRecord(id)
        val row = installation(record)
        check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        check(record.kind == "avatar_frame" && row.present) { "creation_avatar_frame_missing" }
        parseAvatarFrame(avatarFrameFile(record.localId).readBounded(32 * 1024).toString(Charsets.UTF_8))
    }

    fun popupSkinDefinition(id: String, expectedSnapshot: String): LoadedPopupSkin = library.locked {
        val record = installationRecord(id)
        val row = installation(record)
        check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        check(record.kind == "popup_skin" && row.present) { "creation_popup_skin_missing" }
        library.popupSkins.find(record.localId) ?: error("creation_popup_skin_missing")
    }

    fun characterPetBytes(id: String, expectedSnapshot: String): ByteArray = library.locked {
        val record = installationRecord(id)
        val row = installation(record)
        check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
        check(record.kind == "character_pet" && row.present) { "creation_character_pet_missing" }
        characterPetFile(record.localId).readBounded(CREATION_PET_BYTES).also { bytes ->
            require(creationSha(bytes) == record.fingerprint) { "creation_local_changed" }
        }
    }

    /** Human confirmed, exact-item deletion. A fresh snapshot also acknowledges any local edit. */
    fun deleteInstallation(id: String, expectedSnapshot: String): CreationLocalDeleteResult = library.locked {
        val record = installationRecord(id)
        val remove = {
            val row = installation(record)
            check(row.expectedSnapshot == expectedSnapshot) { "creation_local_changed" }
            check(library.state().pending.isEmpty()) { "creation_import_pending" }
            check(row.canDelete) { row.deleteReason ?: "creation_manage_existing_library" }
            val sameOwnerShared = library.state().installations.any {
                it.id != id && it.kind == record.kind && it.localId == record.localId
            }
            val shared = row.sharedRecordCount > 0
            val deleted = when (record.kind) {
                "popup_skin" -> if (sameOwnerShared) false else library.popupSkins.removeForOwner(record.localId, library.root.name)
                else -> if (shared) false else when (record.kind) {
                    "image" -> library.themes.deleteAsset(record.localId)
                    "vector" -> vectorFile(record.localId).let { target ->
                        if (!target.exists()) false else { check(target.isFile && target.delete()) { "creation_vector_delete_failed" }; true }
                    }
                    "avatar_frame" -> avatarFrameFile(record.localId).let { target ->
                        if (!target.exists()) false else { check(target.isFile && target.delete()) { "creation_avatar_frame_delete_failed" }; true }
                    }
                    "character_pet" -> characterPetFile(record.localId).let { target ->
                        if (!target.exists()) false else { check(target.isFile && target.delete()) { "creation_character_pet_delete_failed" }; true }
                    }
                    "font" -> library.themes.deleteFont(record.localId)
                    else -> false // Only a stale, already removed theme/plugin record can be forgotten here.
                }
            }
            val state = library.state()
            library.save(state.copy(installations = state.installations.filterNot { it.id == id }))
            CreationLocalDeleteResult(id, when { shared -> "local_record_removed_shared"; deleted -> "local_item_removed"; else -> "missing_record_removed" }, deleted, deleted)
        }
        // Keep reference lookup, current bytes and the repository's final guard in one lock.
        if (record.kind == "image" || record.kind == "theme" || record.kind == "font") library.themes.withLock(remove)
        else if (record.kind == "plugin") library.plugins.locked(remove) else remove()
    }

    private fun downloadRecord(id: String) = library.state().prepared.firstOrNull { it.id == id && it.purpose == "download" }
        ?: error("creation_download_missing")
    private fun installationRecord(id: String) = library.state().installations.firstOrNull { it.id == id }
        ?: error("creation_installation_missing")
    private fun vectorFile(name: String): File {
        require(name.matches(Regex("[a-f0-9]{64}\\.sticker\\.json"))) { "creation_vector_invalid" }
        return library.file(name)
    }
    private fun avatarFrameFile(name: String): File {
        require(name.matches(Regex("[a-f0-9]{64}\\.avatar_frame\\.json"))) { "creation_avatar_frame_invalid" }
        return library.file(name)
    }
    private fun characterPetFile(name: String): File {
        require(name.matches(Regex("[a-f0-9]{64}\\.character_pet\\.zip"))) { "creation_character_pet_invalid" }
        return library.file(name)
    }

    private fun download(record: CreationPreparedRecord, observed: LocalFileObservation = observe(library.file("${record.sha256}.zip"), CREATION_PACKAGE_BYTES)): CreationLocalDownload {
        val valid = observed.hash == record.sha256
        // Older library records did not cache public metadata. Read only their bounded manifest.
        val legacy = if (valid && (record.metadata == null || record.kind == null || record.itemCount == 0)) runCatching {
            ZipFile(library.file("${record.sha256}.zip")).use { zip ->
                val entry = zip.getEntry("manifest.json") ?: error("creation_manifest_missing")
                require(!entry.isDirectory && entry.size in 1..262144) { "creation_manifest_invalid" }
                val bytes = zip.getInputStream(entry).use { it.readBytesAtMost(262144) }
                parseCreationManifest(creationObject(bytes, 262144))
            }
        }.getOrNull() else null
        val metadata = record.metadata ?: legacy?.metadata()
        val error = when { !observed.exists -> "creation_prepared_missing"; !valid -> "creation_prepared_changed"; metadata == null -> "creation_manifest_invalid"; else -> null }
        return CreationLocalDownload(record.id, metadata?.title ?: "本机下载", record.kind ?: legacy?.kind ?: "unknown",
            metadata, record.source, record.completed, record.itemCount.takeIf { it > 0 } ?: legacy?.items?.size ?: 0,
            observed.bytes, error == null, error, token("download", creationJson.encodeToString(record), observed.toString()))
    }

    private fun installation(record: CreationInstallation): CreationLocalInstallation {
        val sharedIds = if (record.kind in setOf("image", "vector", "avatar_frame", "font", "popup_skin", "character_pet")) library.state().installations
            .filter { it.id != record.id && it.kind == record.kind && it.localId == record.localId }.map { it.id }.sorted() else emptyList()
        val crossOwnerPopupRefs = if (record.kind == "popup_skin") {
            library.popupSkins.otherOwners(record.localId, library.root.name)
        } else {
            emptyList()
        }
        var refs = emptyList<String>()
        var stateSignature = ""
        var exists = false
        val fingerprint = when (record.kind) {
            "image" -> library.themes.withLock {
                val themes = library.themes.snapshot()
                val themeRefs = themes.entries.flatMap { entry -> buildList {
                    if (record.localId in entry.draft?.assets.orEmpty()) add("${entry.id}:draft")
                    entry.versions.filter { record.localId in it.body.assets }.forEach { add("${entry.id}:${it.revision}") }
                } }
                val standaloneRefs = buildList {
                    if (record.localId in themes.standaloneAvatarFrames?.assetList().orEmpty()) add("standalone_avatar_frame")
                    if (record.localId in themes.pendingAvatarFrames?.assetList().orEmpty()) add("pending_avatar_frame")
                    themes.messageNotes.filterValues { it.asset == record.localId }.keys.sorted().forEach { add("bubble_note:$it") }
                    library.state().installations.filter { it.kind == "avatar_frame" && record.localId in it.assetCredits }.forEach { add("avatar_frame:${it.id}") }
                }
                refs = (themeRefs + standaloneRefs).sorted()
                observe(library.themes.asset(record.localId), CREATION_IMAGE_BYTES).also {
                    exists = it.exists; stateSignature = it.toString()
                }.hash
            }
            "vector" -> observe(vectorFile(record.localId), 32 * 1024).also { exists = it.exists; stateSignature = it.toString() }.hash
            "avatar_frame" -> observe(avatarFrameFile(record.localId), 32 * 1024).also { exists = it.exists; stateSignature = it.toString() }.hash
            "character_pet" -> observe(characterPetFile(record.localId), CREATION_PET_BYTES).also { exists = it.exists; stateSignature = it.toString() }.hash
            "popup_skin" -> {
                val loaded = library.popupSkins.find(record.localId)
                val target = File(library.popupSkins.root, "${record.localId}.popup_skin.json")
                observe(target, POPUP_SKIN_JSON_MAX_BYTES).also {
                    exists = it.exists && loaded != null
                    stateSignature = "${it}:${loaded?.frameFile?.length() ?: 0L}"
                }.hash.takeIf { loaded != null }
            }
            "font" -> library.themes.withLock {
                val themes = library.themes.snapshot()
                refs = buildList {
                    if (themes.customFont?.asset == record.localId) add("active_custom_font")
                    themes.messageNotes.filterValues { it.fontAsset == record.localId }.keys.sorted().forEach { add("bubble_note:$it") }
                }
                observe(library.themes.fontAsset(record.localId), CREATION_FONT_BYTES).also {
                    exists = it.exists; stateSignature = it.toString()
                }.hash
            }
            "theme" -> library.themes.withLock {
                library.themes.snapshot().entries.firstOrNull { it.id == record.localId }?.let { entry ->
                    exists = true; stateSignature = themeJson.encodeToString(entry)
                    (entry.draft ?: entry.versions.lastOrNull()?.body)?.let { creationSha(themeJson.encodeToString(it).toByteArray()) }
                }
            }
            "plugin" -> library.plugins.locked {
                library.plugins.snapshot().entries.firstOrNull { it.id == record.localId }?.let { entry ->
                    exists = true; stateSignature = pluginJson.encodeToString(entry); entry.latest().body.hash()
                }
            }
            else -> error("creation_item_kind_invalid")
        }
        val action = if (!exists) "delete_local" else when (record.kind) { "theme" -> "manage_theme"; "plugin" -> "manage_plugin"; else -> "delete_local" }
        val reason = when {
            refs.isNotEmpty() && sharedIds.isEmpty() -> if (record.kind == "font") "该字体正被当前 AI 使用，请先恢复默认字体或切换其他字体后再删除。" else "素材仍被主题草稿或保留版本引用，请先在主题工作室移除引用；不会强制删除。"
            action == "manage_theme" -> "请在主题工作室确认删除，当前主题及后续本地修改不会在这里直接移除。"
            action == "manage_plugin" -> "请在插件库卸载，以一并撤销授权并清理插件专属文件。"
            else -> null
        }
        val allSharedRefs = sharedIds + crossOwnerPopupRefs.map { "owner:$it" }
        return CreationLocalInstallation(record, fingerprint, fingerprint != record.fingerprint, exists, refs, action,
            reason == null, reason, token("installed", creationJson.encodeToString(record), stateSignature, refs.joinToString("\n"), allSharedRefs.joinToString("\n")),
            sharedRecordCount = allSharedRefs.size)
    }

    private fun token(vararg values: String) = creationSha((library.root.absolutePath + "\n" + values.joinToString("\u0000")).toByteArray())
}

private data class LocalFileObservation(val exists: Boolean, val bytes: Long, val hash: String?, val error: String? = null)
private fun observe(file: File, maximum: Int): LocalFileObservation {
    if (!file.exists()) return LocalFileObservation(false, 0, null)
    if (!file.isFile || file.length() !in 1..maximum.toLong()) return LocalFileObservation(true, file.length(), null, "creation_file_size")
    return try {
        val digest = MessageDigest.getInstance("SHA-256"); var total = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) { val n = input.read(buffer); if (n < 0) break; total += n; require(total <= maximum) { "creation_file_size" }; digest.update(buffer, 0, n) }
        }
        LocalFileObservation(true, total, digest.digest().joinToString("") { "%02x".format(it) })
    } catch (_: java.io.IOException) { LocalFileObservation(true, file.length(), null, "creation_file_unreadable") }
}
private fun java.io.InputStream.readBytesAtMost(maximum: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
    while (true) { val n = read(buffer); if (n < 0) break; require(output.size() + n <= maximum) { "creation_json_size" }; output.write(buffer, 0, n) }
    return output.toByteArray()
}
