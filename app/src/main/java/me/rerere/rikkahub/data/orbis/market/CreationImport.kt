package me.rerere.rikkahub.data.orbis.market

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.floating.POPUP_SKIN_JSON_MAX_BYTES
import java.io.File
import java.util.UUID

internal data class CreationImportPlan(
    val prepared: CreationPreparedPackage, val source: CreationSourceRef?, val permissions: List<String>,
    val compatibility: String, val conflict: String?, val localChanged: Boolean, val canUpdate: Boolean,
    val expectedLocalFingerprint: String, val summary: String, val alreadyImported: Boolean,
)
internal data class CreationImportResult(
    val status: String, val installations: List<CreationInstallation>, val themeId: String? = null,
    val pluginId: String? = null, val assetNames: List<String> = emptyList(), val stickers: List<ThemeSticker> = emptyList(),
    val avatarFrame: ThemeAvatarFrame? = null,
    val popupSkinId: String? = null,
    val fontAsset: String? = null,
    val characterPetFile: String? = null,
    val applied: Boolean = false, val enabled: Boolean = false,
)
/** Native local import only. No activation, grant, public upload, body rule or theme-selection call. */
internal class CreationImporter(private val library: CreationLocalLibrary) {
    fun inspect(prepared: CreationPreparedPackage, source: CreationSourceRef? = prepared.source): CreationImportPlan = library.locked {
        library.verifyPrepared(prepared); source?.validate()
        require(prepared.source == null || source == prepared.source) { "creation_source_conflict" }
        val units = units(prepared); val records = library.state().installations
        var changed = false; var upgrade = false; var allImported = true; var conflict: String? = null
        val fingerprint = units.joinToString("\n") { unit ->
            val ref = source?.copy(itemId = unit.id)
            val previous = previous(records, ref, prepared.sha256, unit.id)
            val current = previous?.let { fingerprint(it.kind, it.localId) }
            val pending = library.state().pending.firstOrNull { it.key == importKey(prepared, ref, unit) }
            val resumedUpdate = pending?.targetId != null && pending.targetId == previous?.localId && pending.targetFingerprint == current
            val exact = previous?.let { exact(it, ref, prepared.sha256, unit.id) } == true
            if (previous != null && !resumedUpdate && (current == null || current != previous.fingerprint)) changed = true
            if (!exact || current == null) allImported = false
            if (ref != null && previous?.source != null && ref.version > previous.source.version) upgrade = true
            if (exact && ref != null && previous?.source?.packageSha256 != ref.packageSha256) conflict = "creation_source_conflict"
            if (previous != null && previous.kind != unit.kind) conflict = "creation_update_kind_changed"
            if (prepared.kind == "plugin") {
                val body = prepared.archive.plugin!!
                val name = pending?.localName ?: body.name
                val collision = library.plugins.snapshot().entries.firstOrNull { it.latest().body.name == name }
                val recoverable = pending != null && collision != null && collision.id !in pending.beforeIds && collision.latest().body.hash() == pending.targetFingerprint
                if (collision != null && collision.id != previous?.localId && !recoverable) conflict = "plugin_name_exists"
            }
            "${unit.id}:${previous?.id}:${current}:${revision(previous)}"
        }
        CreationImportPlan(prepared, source, prepared.permissions, prepared.compatibility, conflict, changed,
            upgrade && !changed && conflict == null, creationSha(fingerprint.toByteArray()),
            when { allImported -> "已导入此版本；不会覆盖本地修改"; changed -> "本地内容已有修改或被删除，请另存，保留当前内容"; conflict == "plugin_name_exists" -> "存在同名插件，请选择不同的本地插件名，或明确更新对应来源"; upgrade -> "可显式导入更新；当前主题和已启用插件版本保持原样"; else -> "导入为本地素材、可编辑主题草稿或待确认插件版本" }, allImported)
    }
    fun importNew(plan: CreationImportPlan, pluginNameOverride: String? = null): CreationImportResult = library.locked {
        execute(plan, update = false, pluginNameOverride = pluginNameOverride)
    }
    fun update(plan: CreationImportPlan, expectedLocalFingerprint: String): CreationImportResult = library.locked {
        val current = inspect(plan.prepared, plan.source)
        require(expectedLocalFingerprint == plan.expectedLocalFingerprint && expectedLocalFingerprint == current.expectedLocalFingerprint) { "creation_local_changed" }
        require(current.canUpdate && !current.localChanged && current.conflict == null) { "creation_update_not_available" }
        execute(current, update = true, pluginNameOverride = null)
    }
    private fun execute(plan: CreationImportPlan, update: Boolean, pluginNameOverride: String?): CreationImportResult {
        library.verifyPrepared(plan.prepared)
        // Reparse durable bytes: never trust mutable ByteArrays retained by a preview caller.
        val archive = decodeCreationPackage(plan.prepared.packageFile.readBounded(CREATION_PACKAGE_BYTES), library.imageInspector)
        val prepared = plan.prepared.copy(archive = archive)
        val current = inspect(prepared, plan.source)
        require(current.conflict == null || current.conflict == "plugin_name_exists" && pluginNameOverride != null) { current.conflict ?: "creation_import_conflict" }
        val imported = mutableListOf<CreationInstallation>(); var wrote = false
        for (unit in units(prepared)) {
            val source = plan.source?.copy(itemId = unit.id)
            val previous = previous(library.state().installations, source, prepared.sha256, unit.id)
            if (previous != null && exact(previous, source, prepared.sha256, unit.id) && fingerprint(previous.kind, previous.localId) != null) {
                imported += previous; continue
            }
            val target = if (update) previous else null
            val raw = archive.files.getValue(unit.path)
            val key = importKey(prepared, source, unit)
            val oldIntent = library.state().pending.firstOrNull { it.key == key }
            val plugin = archive.plugin?.let { body ->
                val name = if (target != null) library.plugins.snapshot().entries.first { it.id == target.localId }.latest().body.name else pluginNameOverride ?: oldIntent?.localName ?: body.name
                body.copy(name = name).also { it.validate() }
            }
            val targetHash = when (unit.kind) {
                "theme" -> creationSha(themeJson.encodeToString(archive.theme!!).toByteArray())
                "plugin" -> plugin!!.hash()
                else -> unit.sha256
            }
            require(oldIntent == null || oldIntent.kind == unit.kind && oldIntent.targetId == target?.localId && oldIntent.targetFingerprint == targetHash) { "creation_import_pending_conflict" }
            if (unit.kind == "plugin" && target == null) {
                val collision = library.plugins.snapshot().entries.firstOrNull { it.latest().body.name == plugin!!.name }
                require(collision == null || oldIntent != null && collision.id !in oldIntent.beforeIds && collision.latest().body.hash() == targetHash) { "plugin_name_exists" }
            }
            if (target != null) require(fingerprint(target.kind, target.localId).let { it == target.fingerprint || oldIntent != null && it == oldIntent.targetFingerprint }) { "creation_local_changed" }
            val intent = oldIntent ?: CreationImportIntent(key, unit.kind, ids(unit.kind), targetHash, target?.localId, target?.fingerprint, plugin?.name).also {
                val state = library.state(); library.save(state.copy(pending = state.pending + it))
            }
            val localId = when (unit.kind) {
                "theme" -> library.themes.withLock {
                    recover(intent, oldIntent != null)?.let { return@withLock it }
                    if (target != null) require(fingerprint("theme", target.localId) == target.fingerprint) { "creation_local_changed" }
                    // All dependency images were verified before the first repository write.
                    archive.manifest.items.filter { it.kind == "image" }.forEach { image ->
                        val name = library.themes.importAsset(archive.files.getValue(image.path), creationImageExtension(image.mediaType))
                        require(name == image.path.removePrefix("assets/")) { "creation_item_hash_mismatch" }
                    }
                    val revision = target?.let { library.themes.snapshot().entries.first { e -> e.id == it.localId }.revision } ?: 0
                    library.themes.write(themeJson.encodeToString(archive.theme!!), target?.localId, revision).id
                }
                "plugin" -> library.plugins.locked {
                    recover(intent, oldIntent != null)?.let { return@locked it }
                    if (target != null) require(fingerprint("plugin", target.localId) == target.fingerprint) { "creation_local_changed" }
                    val revision = target?.let { library.plugins.snapshot().entries.first { e -> e.id == it.localId }.revision } ?: 0
                    library.plugins.propose(plugin!!, target?.localId, revision).id
                }
                "image" -> library.themes.importAsset(raw, creationImageExtension(unit.mediaType))
                "vector" -> "${unit.sha256}.sticker.json".also { name ->
                    val file = library.file(name)
                    if (file.exists()) require(creationSha(file.readBounded(32 * 1024)) == unit.sha256) { "creation_local_changed" }
                    else library.writeFile(name, raw)
                }
                "avatar_frame" -> library.themes.withLock {
                    archive.manifest.items.filter { it.kind == "image" }.forEach { image ->
                        val name = library.themes.importAsset(archive.files.getValue(image.path), creationImageExtension(image.mediaType))
                        require(name == image.path.removePrefix("assets/")) { "creation_item_hash_mismatch" }
                    }
                    "${unit.sha256}.avatar_frame.json".also { name ->
                        val file = library.file(name)
                        if (file.exists()) require(creationSha(file.readBounded(32 * 1024)) == unit.sha256) { "creation_local_changed" }
                        else library.writeFile(name, raw)
                    }
                }
                "font" -> library.themes.withLock {
                    val ext = if (unit.path == "font.ttf") "ttf" else "otf"
                    val name = library.themes.importFont(raw, ext)
                    require(name == "${unit.sha256}.$ext") { "creation_item_hash_mismatch" }
                    name
                }
                "popup_skin" -> {
                    val frameBytes = archive.popupSkin?.frame?.let { archive.files.getValue("assets/$it") }
                    val sourceLabel = plan.source?.displayNumber ?: archive.manifest.title
                    library.popupSkins.install(raw, frameBytes, sourceLabel, ownerId = library.root.name).id
                }
                "character_pet" -> "${unit.sha256}.character_pet.zip".also { name ->
                    val file = library.file(name)
                    if (file.exists()) require(creationSha(file.readBounded(CREATION_PET_BYTES)) == unit.sha256) { "creation_local_changed" }
                    else library.writeFile(name, raw)
                }
                else -> error("creation_item_kind_invalid")
            }
            require(fingerprint(unit.kind, localId) == targetHash) { "creation_import_verification_failed" }
            val metadata = archive.manifest.metadata().copy(license = unit.license ?: archive.manifest.license,
                attribution = unit.attribution ?: archive.manifest.attribution, provenance = unit.provenance ?: archive.manifest.provenance)
            val record = CreationInstallation(target?.id ?: previous?.takeIf { exact(it, source, prepared.sha256, unit.id) }?.id ?: UUID.randomUUID().toString(),
                unit.kind, localId, targetHash, prepared.sha256, unit.id, metadata, source,
                assetCredits = when (unit.kind) {
                    "theme", "avatar_frame" -> archive.manifest.items.filter { it.kind == "image" }.associate { image ->
                        image.path.removePrefix("assets/") to archive.manifest.metadata().copy(license = image.license ?: archive.manifest.license,
                            attribution = image.attribution ?: archive.manifest.attribution, provenance = image.provenance ?: archive.manifest.provenance)
                    }
                    "font" -> buildMap {
                        previous?.assetCredits?.let(::putAll)
                        previous?.let { prev -> put(prev.localId, prev.metadata) }
                        put(localId, metadata)
                    }
                    else -> emptyMap()
                })
            val state = library.state()
            library.save(state.copy(installations = state.installations.filterNot { it.id == record.id } + record, pending = state.pending.filterNot { it.key == key }))
            imported += record; wrote = true
        }
        library.complete(prepared)
        return CreationImportResult(if (wrote) if (update) "update_pending_confirmation" else "imported_pending_confirmation" else "already_imported", imported,
            themeId = imported.firstOrNull { it.kind == "theme" }?.localId,
            pluginId = imported.firstOrNull { it.kind == "plugin" }?.localId,
            assetNames = (imported.filter { it.kind == "image" }.map { it.localId } + imported.filter { it.kind == "avatar_frame" }.flatMap { it.assetCredits.keys }).distinct(),
            stickers = imported.filter { it.kind == "vector" }.map { creationJson.decodeFromString<ThemeSticker>(library.file(it.localId).readBounded(32 * 1024).toString(Charsets.UTF_8)) },
            avatarFrame = imported.firstOrNull { it.kind == "avatar_frame" }?.let { parseAvatarFrame(library.file(it.localId).readBounded(32 * 1024).toString(Charsets.UTF_8)) },
            popupSkinId = imported.firstOrNull { it.kind == "popup_skin" }?.localId,
            fontAsset = imported.firstOrNull { it.kind == "font" }?.localId,
            characterPetFile = imported.firstOrNull { it.kind == "character_pet" }?.localId)
    }
    /** A persisted intent can only resume an unambiguous matching write; never repeat an unknown one. */
    private fun recover(intent: CreationImportIntent, resuming: Boolean): String? {
        if (!resuming) return null
        if (intent.targetId != null) {
            val hash = fingerprint(intent.kind, intent.targetId)
            if (hash == intent.targetFingerprint) return intent.targetId
            require(hash == intent.beforeFingerprint) { "creation_import_recovery_required" }; return null
        }
        val created = ids(intent.kind) - intent.beforeIds
        val exact = created.filter { fingerprint(intent.kind, it) == intent.targetFingerprint }
        if (exact.size == 1 && created.size == 1) return exact.single()
        require(created.isEmpty()) { "creation_import_recovery_required" }; return null
    }
    private fun units(prepared: CreationPreparedPackage) = prepared.items.filter { prepared.kind !in setOf("theme", "plugin", "avatar_frame", "font", "popup_skin", "character_pet") || it.kind == prepared.kind }
    private fun previous(records: List<CreationInstallation>, source: CreationSourceRef?, packageHash: String, itemId: String): CreationInstallation? =
        if (source == null) records.lastOrNull { it.source == null && it.packageSha256 == packageHash && it.itemId == itemId }
        else records.firstOrNull { exact(it, source, packageHash, itemId) }
            ?: records.filter { it.source?.creationId == source.creationId && it.source.itemId == source.itemId }.maxByOrNull { it.source!!.version }
    private fun exact(record: CreationInstallation, source: CreationSourceRef?, packageHash: String, itemId: String) =
        if (source == null) record.source == null && record.packageSha256 == packageHash && record.itemId == itemId
        else record.source?.creationId == source.creationId && record.source.version == source.version && record.source.itemId == source.itemId
    private fun importKey(prepared: CreationPreparedPackage, source: CreationSourceRef?, unit: CreationItem): String = creationSha(
        (source?.let { "${it.creationId}@${it.version}/${unit.id}:${it.packageSha256}" } ?: "${prepared.sha256}/${unit.id}").toByteArray())
    private fun ids(kind: String): Set<String> = when (kind) {
        "theme" -> library.themes.snapshot().entries.map { it.id }.toSet()
        "plugin" -> library.plugins.snapshot().entries.map { it.id }.toSet()
        else -> emptySet()
    }
    private fun revision(record: CreationInstallation?): Int? = when (record?.kind) {
        "theme" -> library.themes.snapshot().entries.firstOrNull { it.id == record.localId }?.revision
        "plugin" -> library.plugins.snapshot().entries.firstOrNull { it.id == record.localId }?.revision
        else -> null
    }
    private fun fingerprint(kind: String, id: String): String? = when (kind) {
        "theme" -> library.themes.snapshot().entries.firstOrNull { it.id == id }?.let { it.draft ?: it.versions.lastOrNull()?.body }?.let { creationSha(themeJson.encodeToString(it).toByteArray()) }
        "plugin" -> library.plugins.snapshot().entries.firstOrNull { it.id == id }?.latest()?.body?.hash()
        "image" -> library.themes.asset(id).takeIf { it.isFile }?.readBounded(CREATION_IMAGE_BYTES)?.let(::creationSha)
        "vector" -> library.file(id).takeIf { it.isFile }?.readBounded(32 * 1024)?.let(::creationSha)
        "avatar_frame" -> library.file(id).takeIf { it.isFile }?.readBounded(32 * 1024)?.let(::creationSha)
        "font" -> library.themes.fontAsset(id).takeIf { it.isFile }?.readBounded(CREATION_FONT_BYTES)?.let(::creationSha)
        "popup_skin" -> library.popupSkins.find(id)?.let {
            File(library.popupSkins.root, "$id.popup_skin.json").takeIf { it.isFile }?.readBounded(POPUP_SKIN_JSON_MAX_BYTES)?.let(::creationSha)
        }
        "character_pet" -> library.file(id).takeIf { it.isFile }?.readBounded(CREATION_PET_BYTES)?.let(::creationSha)
        else -> null
    }
}
