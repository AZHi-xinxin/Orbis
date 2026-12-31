package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.floating.PopupSkinStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable internal data class CreationSourceRef(
    val creationId: String, val version: Int, val itemId: String, val packageSha256: String,
    val displayNumber: String? = null, val authorRef: String? = null,
) {
    fun validate() {
        require(runCatching { UUID.fromString(creationId).toString() == creationId }.getOrDefault(false) && version > 0 &&
            (itemId in setOf("*", "theme", "plugin", "avatar_frame", "font", "popup_skin", "character_pet") || itemId.matches(Regex("P0(?:0[1-9]|[1-8][0-9]|9[0-6])"))) && packageSha256.matches(Regex("[a-f0-9]{64}"))) { "creation_source_invalid" }
        require(displayNumber == null || displayNumber.matches(Regex("CM[0-9]{6,}"))) { "creation_source_invalid" }
        require(authorRef == null || authorRef.matches(Regex("(?:human|ai):[a-f0-9-]{36}"))) { "creation_source_invalid" }
    }
}
internal data class CreationLocalCandidate(
    val id: String, val kind: String, val title: String, val revision: Int? = null,
    val assetName: String? = null, val version: Int? = null,
)
internal data class CreationLocalPublishDraft(
    val id: String,
    val sha256: String,
    val kind: String,
    val title: String,
    val summary: String,
    val metadata: CreationMetadata?,
    val bytes: Long,
    val available: Boolean,
)
@Serializable internal data class CreationInstallation(
    val id: String, val kind: String, val localId: String, val fingerprint: String,
    val packageSha256: String, val itemId: String, val metadata: CreationMetadata,
    val source: CreationSourceRef? = null, val assetCredits: Map<String, CreationMetadata> = emptyMap(),
)
@Serializable internal data class CreationImportIntent(
    val key: String, val kind: String, val beforeIds: Set<String>, val targetFingerprint: String,
    val targetId: String? = null, val beforeFingerprint: String? = null, val localName: String? = null,
)
@Serializable internal data class CreationPreparedRecord(
    val id: String, val sha256: String, val purpose: String, val source: CreationSourceRef? = null, val completed: Boolean = false,
    val metadata: CreationMetadata? = null, val kind: String? = null, val itemCount: Int = 0,
)
@Serializable internal data class CreationLibraryState(
    val schema: Int = 1, val installations: List<CreationInstallation> = emptyList(),
    val pending: List<CreationImportIntent> = emptyList(), val prepared: List<CreationPreparedRecord> = emptyList(),
)
/** Owner-scoped provenance only. This index is never exported into a public creation ZIP. */
internal class CreationLocalLibrary(
    internal val root: File, internal val themes: ThemeRepository, internal val plugins: PluginRepository,
    internal val imageInspector: (ByteArray) -> CreationImageInfo = ::inspectCreationImage,
    internal val fontPreviewRenderer: (File, String) -> ByteArray? = ::renderFontPreviewPng,
    internal val popupSkins: PopupSkinStore = PopupSkinStore(File(root.parentFile, "orbis-popup-skins")),
) {
    constructor(context: Context, owner: String) : this(
        File(context.filesDir.canonicalFile, "orbis-creations/$owner"),
        openThemes(context, owner),
        openPlugins(context, owner),
        popupSkins = PopupSkinStore(context),
    )
    private val lock = locks.getOrPut(root.absolutePath) { Any() }
    init { require(root.parentFile?.name == "orbis-creations" && root.name.matches(Regex("[A-Za-z0-9_-]{1,80}"))) }
    internal fun <T> locked(block: () -> T): T = synchronized(lock, block)
    internal fun file(name: String): File {
        require(name.matches(Regex("[A-Za-z0-9_.-]{1,100}")))
        return File(root, name).also { check(root.canonicalFile == root.absoluteFile && it.canonicalFile == it.absoluteFile) { "creation_path_changed" } }
    }
    internal fun writeFile(name: String, bytes: ByteArray) {
        val target = file(name); check(root.isDirectory || root.mkdirs()) { "creation_storage_unavailable" }
        val temporary = file("pending-${UUID.randomUUID()}.tmp")
        try { FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }; Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        finally { temporary.delete() }
    }
    internal fun state(): CreationLibraryState = locked {
        val target = file("library.json")
        if (!target.exists()) return@locked CreationLibraryState()
        require(target.isFile && target.length() in 1..(4 * 1024 * 1024)) { "creation_store_invalid" }
        creationJson.decodeFromString<CreationLibraryState>(target.readText()).also {
            require(it.schema == 1 && it.installations.size <= 2000 && it.prepared.size <= 1000 && it.pending.size <= 96 &&
                it.installations.map { x -> x.id }.distinct().size == it.installations.size && it.prepared.map { x -> x.id }.distinct().size == it.prepared.size) { "creation_store_invalid" }
            it.installations.forEach { x -> x.source?.validate(); require(x.fingerprint.matches(Regex("[a-f0-9]{64}"))) }
            it.prepared.forEach { x ->
                x.source?.validate(); x.metadata?.validate()
                require(x.sha256.matches(Regex("[a-f0-9]{64}")) && x.purpose in setOf("publish", "local", "download") &&
                    (x.kind == null || x.kind in setOf("sticker", "asset_pack", "avatar_frame", "theme", "plugin", "font", "popup_skin", "character_pet")) && x.itemCount in 0..96)
            }
        }
    }
    internal fun save(next: CreationLibraryState) {
        val bytes = creationJson.encodeToString(next).toByteArray(); require(bytes.size <= 4 * 1024 * 1024 && next.installations.size <= 2000 && next.prepared.size <= 1000) { "creation_store_full" }
        writeFile("library.json", bytes)
    }
    fun installations(): List<CreationInstallation> = state().installations
    fun candidates(): List<CreationLocalCandidate> = locked {
        buildList {
            themes.snapshot().entries.forEach { e -> (e.draft ?: e.versions.lastOrNull()?.body)?.let {
                add(CreationLocalCandidate(e.id, "theme", it.name, e.revision, version = if (e.draft == null) e.versions.last().revision else null))
            } }
            themes.assets().forEach { add(CreationLocalCandidate(it, "image", "图片 ${it.take(10)}", assetName = it)) }
            plugins.snapshot().entries.forEach { e -> add(CreationLocalCandidate(e.id, "plugin", e.latest().body.title, e.revision, version = e.latest().number)) }
            state().installations.filter { it.kind == "vector" }.distinctBy { it.localId }.forEach {
                add(CreationLocalCandidate(it.localId, "vector", it.metadata.title))
            }
            state().installations.filter { it.kind == "avatar_frame" }.distinctBy { it.localId }.forEach {
                add(CreationLocalCandidate(it.localId, "avatar_frame", it.metadata.title))
            }
            themes.snapshot().standaloneAvatarFrames?.let { frames ->
                if (frames.assistant != null) add(CreationLocalCandidate("standalone:assistant", "avatar_frame", "当前 AI 头像框"))
                if (frames.user != null && frames.user != frames.assistant) add(CreationLocalCandidate("standalone:user", "avatar_frame", "当前我的头像框"))
            }
            val activeFont = themes.snapshot().customFont
            val installedFonts = state().installations.filter { it.kind == "font" }.associateBy { it.localId }
            themes.fonts().forEach { asset ->
                val label = activeFont?.takeIf { it.asset == asset && it.name.isNotBlank() }?.name
                    ?: installedFonts[asset]?.metadata?.title?.takeIf { it.isNotBlank() }
                    ?: "字体 ${asset.take(10)}.${asset.substringAfterLast('.')}"
                add(CreationLocalCandidate(asset, "font", label, assetName = asset))
            }
        }
    }
    fun prepareCandidate(candidate: CreationLocalCandidate, metadata: CreationMetadata): CreationPreparedPackage = locked {
        metadata.validate()
        when (candidate.kind) {
            "theme" -> themes.withLock {
                val entry = themes.snapshot().entries.firstOrNull { it.id == candidate.id } ?: error("theme_not_found")
                require(entry.revision == candidate.revision) { "theme_revision_or_owner_conflict" }
                val body = if (candidate.version == null) entry.draft ?: error("theme_draft_missing") else entry.versions.firstOrNull { it.revision == candidate.version }?.body ?: error("theme_version_missing")
                // Only actually referenced images leave the device; never unrelated declarations.
                val share = body.copy(assets = body.assetReferences().values.distinct())
                val files = linkedMapOf("theme.json" to themeJson.encodeToString(share).toByteArray())
                val previous = state().installations.lastOrNull { it.kind == "theme" && it.localId == entry.id }
                val items = mutableListOf(credited(item("theme", metadata.title, "theme", "theme.json", files.getValue("theme.json"), "application/json"), previous?.metadata))
                share.assets.forEachIndexed { index, name ->
                    val bytes = themes.asset(name).readBounded(CREATION_IMAGE_BYTES); require(creationSha(bytes) == name.substringBefore('.')) { "creation_item_hash_mismatch" }
                    val path = "assets/$name"; files[path] = bytes
                    items += credited(item("P%03d".format(index + 1), "图片 ${index + 1}", "image", path, bytes, imageType(name)), previous?.assetCredits?.get(name) ?: credits("image", name))
                }
                prepare(CreationArchive(manifest("theme", metadata, items), files), "publish")
            }
            "plugin" -> plugins.locked {
                val entry = plugins.snapshot().entries.firstOrNull { it.id == candidate.id } ?: error("plugin_not_found")
                require(entry.revision == candidate.revision) { "plugin_revision_conflict" }
                val body = entry.versions.firstOrNull { it.number == candidate.version }?.body ?: error("plugin_version_missing")
                val bytes = encodePluginPackage(body).toByteArray()
                prepare(CreationArchive(manifest("plugin", metadata, listOf(credited(item("plugin", body.title, "plugin", "plugin.json", bytes, "application/json"), credits("plugin", entry.id)))), mapOf("plugin.json" to bytes)), "publish")
            }
            "image" -> prepareAssets(listOf(candidate.assetName ?: candidate.id), metadata)
            "vector" -> {
                val bytes = file(candidate.id).readBounded(32 * 1024)
                prepare(CreationArchive(manifest("sticker", metadata, listOf(credited(item("P001", metadata.title, "vector", "vectors/P001.json", bytes, "application/json"), credits("vector", candidate.id)))), mapOf("vectors/P001.json" to bytes)), "publish")
            }
            "avatar_frame" -> themes.withLock {
                val (frame, previous) = when (candidate.id) {
                    "standalone:assistant" -> (themes.snapshot().standaloneAvatarFrames?.assistant ?: error("avatar_frame_not_found")) to null
                    "standalone:user" -> (themes.snapshot().standaloneAvatarFrames?.user ?: error("avatar_frame_not_found")) to null
                    else -> {
                        val raw = file(candidate.id).readBounded(32 * 1024)
                        parseAvatarFrame(raw.toString(Charsets.UTF_8)) to state().installations.lastOrNull { it.kind == "avatar_frame" && it.localId == candidate.id }
                    }
                }
                val frameBytes = themeJson.encodeToString(frame).toByteArray()
                val files = linkedMapOf("avatar_frame.json" to frameBytes)
                val items = mutableListOf(credited(item("avatar_frame", metadata.title, "avatar_frame", "avatar_frame.json", frameBytes, "application/json"), previous?.metadata))
                frame.asset?.let { name ->
                    val bytes = themes.asset(name).readBounded(CREATION_IMAGE_BYTES)
                    require(creationSha(bytes) == name.substringBefore('.')) { "creation_item_hash_mismatch" }
                    val path = "assets/$name"; files[path] = bytes
                    items += credited(item("P001", "头像框图素", "image", path, bytes, imageType(name)), previous?.assetCredits?.get(name) ?: credits("image", name))
                }
                prepare(CreationArchive(manifest("avatar_frame", metadata, items), files), "publish")
            }
            "font" -> themes.withLock {
                val assetName = candidate.assetName ?: candidate.id
                val fontFile = themes.fontAsset(assetName)
                val bytes = fontFile.readBounded(CREATION_FONT_BYTES)
                require(creationSha(bytes) == assetName.substringBefore('.')) { "creation_item_hash_mismatch" }
                val ext = assetName.substringAfterLast('.')
                val mediaType = if (ext == "ttf") "font/ttf" else "font/otf"
                strictMarketFontCheck(bytes, expectedExtension = ext, expectedMediaType = mediaType)
                val fontPath = "font.$ext"
                val files = linkedMapOf(fontPath to bytes)
                val preview = fontPreviewRenderer(fontFile, metadata.title)?.takeIf { png ->
                    runCatching { validateCreationImage(png, "image/png", imageInspector); true }.getOrDefault(false)
                }?.let { png ->
                    files["preview.png"] = png
                    CreationPreview("preview.png", creationSha(png), png.size, "image/png")
                }
                val entryItem = credited(
                    item("font", metadata.title, "font", fontPath, bytes, mediaType),
                    credits("font", assetName),
                )
                prepare(CreationArchive(manifest("font", metadata, listOf(entryItem), preview), files), "publish")
            }
            else -> error("creation_candidate_invalid")
        }
    }
    fun prepareAssets(names: List<String>, metadata: CreationMetadata): CreationPreparedPackage = locked {
        require(names.size in 1..96 && names.distinct().size == names.size) { "creation_items_invalid" }
        val files = linkedMapOf<String, ByteArray>()
        val items = names.mapIndexed { index, name ->
            val bytes = themes.asset(name).readBounded(CREATION_IMAGE_BYTES)
            require(creationSha(bytes) == name.substringBefore('.')) { "creation_item_hash_mismatch" }
            val path = "assets/$name"; files[path] = bytes
            credited(item("P%03d".format(index + 1), "素材 ${index + 1}", "image", path, bytes, imageType(name)), credits("image", name))
        }
        prepare(CreationArchive(manifest(if (items.size == 1) "sticker" else "asset_pack", metadata, items), files), "publish")
    }
    /** ZIP, existing plugin JSON, native theme/sticker JSON, or one raster image. */
    fun prepareFile(bytes: ByteArray, metadata: CreationMetadata? = null): CreationPreparedPackage = locked {
        require(bytes.size in 1..CREATION_PACKAGE_BYTES) { "creation_package_size" }
        if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
            val archive = decodeCreationPackage(bytes, imageInspector)
            if (metadata == null) return@locked persist(archive, bytes, "local")
            require(metadata.license == archive.manifest.license && metadata.attribution == archive.manifest.attribution && metadata.provenance == archive.manifest.provenance) { "creation_relicense_requires_new_design" }
            return@locked prepare(archive.copy(manifest = archive.manifest.copy(title = metadata.title, summary = metadata.summary, tags = metadata.tags)), "publish")
        }
        val meta = metadata ?: error("creation_metadata_required")
        val isSfntFont = bytes.size in 12..CREATION_FONT_BYTES && (
            (bytes[0] == 0x00.toByte() && bytes[1] == 0x01.toByte() && bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()) ||
                (bytes[0] == 0x4F.toByte() && bytes[1] == 0x54.toByte() && bytes[2] == 0x54.toByte() && bytes[3] == 0x4F.toByte())
            )
        if (isSfntFont) {
            val inspected = inspectFontBytes(bytes, strictMarket = true)
            val fontPath = "font.${inspected.extension}"
            val files = linkedMapOf(fontPath to bytes)
            val preview = runCatching {
                check(root.isDirectory || root.mkdirs())
                val temp = File(root, "preview-${UUID.randomUUID()}.${inspected.extension}")
                try {
                    temp.writeBytes(bytes)
                    fontPreviewRenderer(temp, meta.title)
                } finally {
                    temp.delete()
                }
            }.getOrNull()?.takeIf { png ->
                runCatching { validateCreationImage(png, "image/png", imageInspector); true }.getOrDefault(false)
            }?.let { png ->
                files["preview.png"] = png
                CreationPreview("preview.png", creationSha(png), png.size, "image/png")
            }
            val fontItem = item("font", meta.title, "font", fontPath, bytes, inspected.mediaType)
            return@locked prepare(CreationArchive(manifest("font", meta, listOf(fontItem), preview), files), "local")
        }
        val obj = runCatching { creationObject(bytes, PLUGIN_PACKAGE_BYTES) }.getOrNull()
        val (kind, id, path, type) = if (obj != null) when {
            obj["format"]?.jsonPrimitive?.contentOrNull == "orbis-plugin" -> listOf("plugin", "plugin", "plugin.json", "application/json")
            "schemaVersion" in obj -> listOf("theme", "theme", "theme.json", "application/json")
            obj.keys.any { it in setOf("shape", "offsetX", "offsetY", "motion") } -> listOf("avatar_frame", "avatar_frame", "avatar_frame.json", "application/json")
            else -> listOf("vector", "P001", "vectors/P001.json", "application/json")
        } else {
            val type = imageInspector(bytes).mediaType; listOf("image", "P001", "assets/${creationSha(bytes)}.${creationImageExtension(type)}", type)
        }
        val publicKind = if (kind in setOf("image", "vector")) "sticker" else kind
        prepare(CreationArchive(manifest(publicKind, meta, listOf(item(id, meta.title, kind, path, bytes, type))), mapOf(path to bytes)), "local")
    }
    fun prepareDownloaded(manifest: JsonObject, files: Map<String, ByteArray>, selectedIds: Set<String>? = null, source: CreationSourceRef? = null): CreationPreparedPackage = locked {
        val original = parseCreationManifest(manifest)
        val requested = selectedIds ?: original.items.map { it.id }.toSet()
        val selected = if ((original.kind == "theme" && requested == setOf("theme")) ||
            (original.kind == "avatar_frame" && requested == setOf("avatar_frame")) ||
            (original.kind == "popup_skin" && requested == setOf("popup_skin")) ||
            (original.kind == "character_pet" && requested == setOf("character_pet"))) original.items.map { it.id }.toSet() else requested
        require(selected.isNotEmpty() && selected.all { id -> original.items.any { it.id == id } }) { "creation_item_missing" }
        if (original.kind in setOf("theme", "plugin", "avatar_frame", "font", "popup_skin", "character_pet")) require(selected == original.items.map { it.id }.toSet()) { "creation_dependencies_required" }
        val items = original.items.filter { it.id in selected }
        val kind = if (original.kind == "asset_pack" && items.size == 1) "sticker" else original.kind
        val reduced = original.copy(kind = kind, items = items, preview = original.preview?.takeIf { it.path in files })
        require(files.keys == items.map { it.path }.toSet() + listOfNotNull(reduced.preview?.path)) { "creation_files_mismatch" }
        source?.validate(); prepare(CreationArchive(reduced, files), "download", source)
    }
    fun rememberDownloaded(prepared: CreationPreparedPackage, source: CreationSourceRef? = prepared.source): CreationPreparedPackage = locked {
        source?.validate(); verifyPrepared(prepared)
        val state = state(); val record = state.prepared.first { it.id == prepared.localDraftId }
        require(record.source == null || record.source == source) { "creation_source_conflict" }
        val existing = state.prepared.firstOrNull {
            it.id != record.id && it.purpose == "download" && it.sha256 == record.sha256 && it.source == source
        }
        if (existing != null) {
            val merged = existing.copy(completed = existing.completed || record.completed,
                metadata = existing.metadata ?: record.metadata, kind = existing.kind ?: record.kind,
                itemCount = existing.itemCount.takeIf { it > 0 } ?: record.itemCount)
            save(state.copy(prepared = state.prepared.filterNot { it.id == record.id }.map { if (it.id == existing.id) merged else it }))
            return@locked prepared.copy(source = source, purpose = "download", localDraftId = existing.id)
        }
        val next = record.copy(purpose = "download", source = source)
        save(state.copy(prepared = state.prepared.map { if (it.id == record.id) next else it }))
        prepared.copy(source = source, purpose = "download")
    }
    fun listPrepared(): List<CreationPreparedPackage> = locked {
        state().prepared.filter { it.purpose == "download" && !it.completed }.map { readPrepared(it.id) }
    }
    /** Lists lightweight summaries of durable publish drafts without inflating ZIP packages. */
    fun listPublishDraftSummaries(kind: String? = null): List<CreationLocalPublishDraft> = locked {
        state().prepared
            .filter { it.purpose == "publish" && !it.completed && (kind == null || it.kind == kind) }
            .map { record ->
                val target = file("${record.sha256}.zip")
                val available = target.isFile && target.length() in 1..CREATION_PACKAGE_BYTES.toLong()
                CreationLocalPublishDraft(
                    id = record.id,
                    sha256 = record.sha256,
                    kind = record.kind ?: "unknown",
                    title = record.metadata?.title ?: "待确认投稿草稿",
                    summary = record.metadata?.summary.orEmpty(),
                    metadata = record.metadata,
                    bytes = if (available) target.length() else 0L,
                    available = available,
                )
            }
    }
    /** Lazily verifies and loads a single publish draft ZIP when the human selects it. */
    fun openPublishDraft(id: String): CreationPreparedPackage = locked {
        val record = state().prepared.firstOrNull { it.id == id && it.purpose == "publish" }
            ?: error("creation_prepared_missing")
        readPrepared(record.id)
    }
    /** Rebuilds a publish draft with edited human metadata while keeping its verified payload intact and cleaning up the superseded draft. */
    fun repackageDraftWithMetadata(
        draft: CreationPreparedPackage,
        metadata: CreationMetadata,
        replacePreviousDraft: Boolean = true,
    ): CreationPreparedPackage = locked {
        verifyPrepared(draft)
        metadata.validate()
        val archive = decodeCreationPackage(draft.packageFile.readBounded(CREATION_PACKAGE_BYTES), imageInspector)
        val updatedItems = if (archive.manifest.kind == "font" && archive.manifest.items.size == 1) {
            listOf(archive.manifest.items.single().copy(name = metadata.title))
        } else {
            archive.manifest.items
        }
        val updatedManifest = archive.manifest.copy(
            title = metadata.title,
            summary = metadata.summary,
            license = metadata.license,
            attribution = metadata.attribution,
            provenance = metadata.provenance,
            tags = metadata.tags,
            items = updatedItems,
        )
        val next = prepare(CreationArchive(updatedManifest, archive.files), "publish", draft.source)
        if (replacePreviousDraft && draft.purpose == "publish" && next.localDraftId != draft.localDraftId) {
            deletePublishDraft(draft.localDraftId)
        }
        next
    }
    /** Marks publish drafts matching a confirmed submission package SHA-256 as completed. */
    fun completePublishDraftByHash(sha256: String): Boolean = locked {
        if (!sha256.matches(Regex("[a-f0-9]{64}"))) return@locked false
        val state = state()
        val matched = state.prepared.any { it.purpose == "publish" && !it.completed && it.sha256 == sha256 }
        if (!matched) return@locked false
        save(state.copy(prepared = state.prepared.map {
            if (it.purpose == "publish" && it.sha256 == sha256) it.copy(completed = true) else it
        }))
        true
    }
    fun listPublishDrafts(kind: String? = null): List<CreationPreparedPackage> = locked {
        state().prepared
            .filter { it.purpose == "publish" && !it.completed && (kind == null || it.kind == kind) }
            .mapNotNull { record -> runCatching { readPrepared(record.id) }.getOrNull() }
    }
    fun deletePublishDraft(id: String): Boolean = locked {
        val state = state()
        val record = state.prepared.firstOrNull { it.id == id && it.purpose == "publish" } ?: return@locked false
        val shared = state.prepared.any { it.id != id && it.sha256 == record.sha256 }
        if (!shared) {
            val target = file("${record.sha256}.zip")
            if (target.exists()) target.delete()
        }
        save(state.copy(prepared = state.prepared.filterNot { it.id == id }))
        true
    }
    /** Read a single durable package, including a completed download selected from the local library. */
    internal fun readPrepared(id: String): CreationPreparedPackage = locked {
        val record = state().prepared.firstOrNull { it.id == id } ?: error("creation_prepared_missing")
        val target = file("${record.sha256}.zip"); val bytes = target.readBounded(CREATION_PACKAGE_BYTES)
        require(creationSha(bytes) == record.sha256) { "creation_prepared_changed" }
        CreationPreparedPackage(target, record.sha256, decodeCreationPackage(bytes, imageInspector), record.source, record.purpose, record.id)
    }
    internal fun verifyPrepared(prepared: CreationPreparedPackage) {
        val record = state().prepared.firstOrNull { it.id == prepared.localDraftId } ?: error("creation_prepared_missing")
        require(record.sha256 == prepared.sha256 && record.source == prepared.source && prepared.packageFile == file("${prepared.sha256}.zip") &&
            creationSha(prepared.packageFile.readBounded(CREATION_PACKAGE_BYTES)) == prepared.sha256) { "creation_prepared_changed" }
    }
    internal fun complete(prepared: CreationPreparedPackage) {
        val state = state(); save(state.copy(prepared = state.prepared.map { if (it.id == prepared.localDraftId) it.copy(completed = true) else it }))
    }
    private fun prepare(archive: CreationArchive, purpose: String, source: CreationSourceRef? = null) = persist(archive, encodeCreationPackage(archive, imageInspector), purpose, source)
    private fun persist(archive: CreationArchive, bytes: ByteArray, purpose: String, source: CreationSourceRef? = null): CreationPreparedPackage {
        val hash = creationSha(bytes); val target = file("$hash.zip")
        if (!target.exists()) writeFile(target.name, bytes) else require(creationSha(target.readBounded(CREATION_PACKAGE_BYTES)) == hash) { "creation_prepared_changed" }
        val state = state(); val old = state.prepared.firstOrNull { it.sha256 == hash && it.purpose == purpose && it.source == source }
        val meta = archive.manifest.metadata()
        val record = if (old == null) {
            CreationPreparedRecord(
                UUID.randomUUID().toString(), hash, purpose, source,
                metadata = meta, kind = archive.manifest.kind, itemCount = archive.manifest.items.size,
            ).also { created ->
                save(state.copy(prepared = state.prepared + created))
            }
        } else if ((purpose == "publish" && old.completed) || old.metadata == null || old.kind == null || old.itemCount == 0) {
            old.copy(
                completed = if (purpose == "publish") false else old.completed,
                metadata = meta,
                kind = archive.manifest.kind,
                itemCount = archive.manifest.items.size,
            ).also { updated ->
                save(state.copy(prepared = state.prepared.map { if (it.id == old.id) updated else it }))
            }
        } else old
        return CreationPreparedPackage(target, hash, archive, source, purpose, record.id)
    }
    private fun manifest(kind: String, metadata: CreationMetadata, items: List<CreationItem>, preview: CreationPreview? = null) = CreationManifest(kind = kind, title = metadata.title, summary = metadata.summary, license = metadata.license, attribution = metadata.attribution, provenance = metadata.provenance, tags = metadata.tags, items = items, preview = preview)
    private fun credits(kind: String, localId: String): CreationMetadata? = state().installations.lastOrNull { it.kind == kind && it.localId == localId }?.metadata
        ?: if (kind in setOf("image", "font")) state().installations.lastNotNullOfOrNullCompat { it.assetCredits[localId] } else null
    private fun credited(item: CreationItem, metadata: CreationMetadata?): CreationItem = metadata?.let { item.copy(license = it.license, attribution = it.attribution, provenance = it.provenance) } ?: item
    private fun item(id: String, name: String, kind: String, path: String, bytes: ByteArray, type: String) = CreationItem(id, name, kind, path, creationSha(bytes), bytes.size, type)
    private fun imageType(name: String) = when (name.substringAfterLast('.')) { "png" -> "image/png"; "jpg" -> "image/jpeg"; "webp" -> "image/webp"; else -> error("creation_image_type_invalid") }
    companion object { private val locks = ConcurrentHashMap<String, Any>() }
}
private fun <T, R : Any> List<T>.lastNotNullOfOrNullCompat(transform: (T) -> R?): R? = asReversed().firstNotNullOfOrNull(transform)
internal fun File.readBounded(limit: Int): ByteArray {
    require(isFile && length() in 1..limit.toLong()) { "creation_file_size" }
    return inputStream().use { input ->
        val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while (true) { val n = input.read(buffer); if (n < 0) break; require(output.size().toLong() + n <= limit) { "creation_file_size" }; output.write(buffer, 0, n) }
        output.toByteArray()
    }
}
