package me.rerere.rikkahub.data.orbis.market

import android.graphics.BitmapFactory
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.character.CharacterArchive
import me.rerere.rikkahub.data.orbis.character.isWidgetGallery
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.data.sync.importer.DeepSeekStrictJson
import me.rerere.rikkahub.ui.floating.POPUP_SKIN_JSON_MAX_BYTES
import me.rerere.rikkahub.ui.floating.PopupSkinDefinition
import me.rerere.rikkahub.ui.floating.parsePopupSkin
import me.rerere.rikkahub.ui.floating.validatePopupSkinFrameDimensions
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal val creationJson = Json { encodeDefaults = true; ignoreUnknownKeys = false; explicitNulls = false }
internal const val CREATION_PACKAGE_BYTES = 64 * 1024 * 1024
internal const val CREATION_EXPANDED_BYTES = 128 * 1024 * 1024
internal const val CREATION_IMAGE_BYTES = 10 * 1024 * 1024
internal const val CREATION_PET_BYTES = 32 * 1024 * 1024
internal const val CREATION_FONT_BYTES = THEME_FONT_MAX_BYTES
internal fun creationSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

@Serializable internal data class CreationProvenance(val type: String = "original", val source: String = "作者原创", val licenseText: String? = null)
@Serializable internal data class CreationMetadata(
    val title: String, val summary: String, val license: String = "CC0-1.0", val attribution: String = "",
    val provenance: CreationProvenance = CreationProvenance(), val tags: List<String> = emptyList(),
)
@Serializable internal data class CreationItem(
    val id: String, val name: String, val kind: String, val path: String,
    val sha256: String, val bytes: Int, val mediaType: String,
    val license: String? = null, val attribution: String? = null, val provenance: CreationProvenance? = null,
)
@Serializable internal data class CreationPreview(val path: String, val sha256: String, val bytes: Int, val mediaType: String)
@Serializable internal data class CreationManifest(
    val format: String = "orbis-creation", val schemaVersion: Int = 1, val kind: String,
    val title: String, val summary: String, val license: String, val attribution: String,
    val provenance: CreationProvenance, val tags: List<String>, val items: List<CreationItem>, val preview: CreationPreview? = null,
) {
    fun metadata() = CreationMetadata(title, summary, license, attribution, provenance, tags)
    fun json(): JsonObject = creationJson.encodeToJsonElement(this).jsonObject
    fun validate() {
        require(format == "orbis-creation" && schemaVersion == 1 && kind in setOf("sticker", "asset_pack", "avatar_frame", "theme", "plugin", "font", "popup_skin", "character_pet")) { "creation_format_invalid" }
        metadata().validate()
        require(items.size in 1..96 && items.map { it.id }.distinct().size == items.size && items.map { it.path.lowercase() }.distinct().size == items.size) { "creation_items_invalid" }
        items.forEach { item ->
            creationText(item.name, 80, false)
            require(item.sha256.matches(Regex("[a-f0-9]{64}")) && item.bytes > 0) { "creation_item_hash_invalid" }
            CreationMetadata(title, summary, item.license ?: license, item.attribution ?: attribution, item.provenance ?: provenance).validate()
            when (item.kind) {
                "image" -> {
                    require(item.id.matches(Regex("P0(?:0[1-9]|[1-8][0-9]|9[0-6])"))) { "creation_item_id_invalid" }
                    val ext = creationImageExtension(item.mediaType)
                    require(item.path == "assets/${item.sha256}.$ext" && item.bytes <= CREATION_IMAGE_BYTES) { "creation_image_invalid" }
                }
                "vector" -> require(item.id.matches(Regex("P0(?:0[1-9]|[1-8][0-9]|9[0-6])")) && item.path == "vectors/${item.id}.json" && item.mediaType == "application/json" && item.bytes <= 32 * 1024) { "creation_vector_invalid" }
                "avatar_frame" -> require(item.id == "avatar_frame" && item.path == "avatar_frame.json" && item.mediaType == "application/json" && item.bytes <= 32 * 1024) { "creation_avatar_frame_invalid" }
                "theme" -> require(item.id == "theme" && item.path == "theme.json" && item.mediaType == "application/json" && item.bytes <= 32 * 1024) { "creation_theme_invalid" }
                "plugin" -> require(item.id == "plugin" && item.path == "plugin.json" && item.mediaType == "application/json" && item.bytes <= PLUGIN_PACKAGE_BYTES) { "creation_plugin_invalid" }
                "font" -> require(
                    kind == "font" && items.size == 1 && item.id == "font" && item.bytes <= CREATION_FONT_BYTES &&
                        ((item.path == "font.ttf" && item.mediaType == "font/ttf") ||
                            (item.path == "font.otf" && item.mediaType == "font/otf")),
                ) { "creation_font_invalid" }
                "popup_skin" -> require(
                    kind == "popup_skin" && item.id == "popup_skin" && item.path == "popup_skin.json" &&
                        item.mediaType == "application/json" && item.bytes <= POPUP_SKIN_JSON_MAX_BYTES,
                ) { "creation_popup_skin_invalid" }
                "character_pet" -> require(
                    kind == "character_pet" && items.size == 1 && item.id == "character_pet" &&
                        item.path == "character_pet.zip" && item.mediaType == "application/zip" &&
                        item.bytes <= CREATION_PET_BYTES,
                ) { "creation_character_pet_invalid" }
                else -> error("creation_item_kind_invalid")
            }
        }
        when (kind) {
            "sticker" -> require(items.size == 1 && items.single().kind in setOf("image", "vector"))
            "asset_pack" -> require(items.all { it.kind in setOf("image", "vector") })
            "avatar_frame" -> require(items.count { it.kind == "avatar_frame" } == 1 && items.count { it.kind == "image" } <= 1 && items.all { it.kind in setOf("avatar_frame", "image") } && items.filter { it.kind == "image" }.all { it.id == "P001" })
            "theme" -> require(items.count { it.kind == "theme" } == 1 && items.count { it.kind == "image" } <= 8 && items.all { it.kind in setOf("theme", "image") })
            "plugin" -> require(items.size == 1 && items.single().kind == "plugin")
            "font" -> require(items.size == 1 && items.single().kind == "font")
            "popup_skin" -> require(
                items.count { it.kind == "popup_skin" } == 1 &&
                    items.count { it.kind == "image" } <= 1 &&
                    items.all { it.kind in setOf("popup_skin", "image") } &&
                    items.filter { it.kind == "image" }.all { it.id == "P001" && it.mediaType == "image/png" }
            )
            "character_pet" -> require(items.size == 1 && items.single().kind == "character_pet")
        }
        preview?.let { require(it.path == "preview.png" && it.mediaType == "image/png" && it.sha256.matches(Regex("[a-f0-9]{64}")) && it.bytes in 1..CREATION_IMAGE_BYTES) { "creation_preview_invalid" } }
    }
}
internal fun CreationMetadata.validate() {
    creationText(title, 80, false); creationText(summary, 600, false); creationText(attribution, 2000, true)
    require(tags.size <= 12 && tags.distinct().size == tags.size) { "creation_tags_invalid" }; tags.forEach { creationText(it, 24, false) }
    require(license in setOf("CC0-1.0", "CC-BY-4.0", "MIT")) { "creation_license_invalid" }
    require(provenance.type in setOf("original", "derived")) { "creation_provenance_invalid" }
    creationText(provenance.source, 2000, false); provenance.licenseText?.let { creationText(it, 20000, false) }
    require(license != "CC-BY-4.0" || attribution.isNotBlank()) { "creation_attribution_required" }
    require(license != "MIT" || attribution.isNotBlank() && provenance.licenseText.orEmpty().let {
        it.contains("copyright", ignoreCase = true) && it.contains("permission", ignoreCase = true)
    }) { "creation_license_text_required" }
}
private fun creationText(value: String, max: Int, empty: Boolean) {
    require(value.codePointCount(0, value.length) <= max && (empty || value.isNotBlank()) && value.none { it == '\u0000' || it.isISOControl() && it !in "\n\r\t" }) { "creation_metadata_invalid" }
}
internal data class CreationImageInfo(val width: Int, val height: Int, val mediaType: String)
internal fun creationImageExtension(type: String): String = when (type) { "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"; else -> error("creation_image_type_invalid") }
internal fun inspectCreationImage(bytes: ByteArray): CreationImageInfo {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    return CreationImageInfo(options.outWidth, options.outHeight, options.outMimeType ?: "")
}
internal fun validateCreationImage(bytes: ByteArray, expectedType: String, inspect: (ByteArray) -> CreationImageInfo) {
    require(bytes.size in 1..CREATION_IMAGE_BYTES) { "creation_image_size" }
    val image = inspect(bytes)
    require(image.mediaType == expectedType && image.width in 1..8192 && image.height in 1..8192 && image.width.toLong() * image.height <= 32_000_000) { "creation_image_invalid" }
}
internal fun creationObject(bytes: ByteArray, limit: Int): JsonObject {
    require(bytes.size in 1..limit) { "creation_json_size" }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    val root = DeepSeekStrictJson.parse(text) as? JsonObject ?: error("creation_json_invalid")
    fun finite(value: JsonElement) { when (value) {
        is JsonObject -> value.values.forEach(::finite)
        is JsonArray -> value.forEach(::finite)
        is JsonPrimitive -> if (!value.isString && value !is JsonNull && value.booleanOrNull == null) require(value.doubleOrNull?.isFinite() == true) { "creation_number_invalid" }
    } }
    finite(root); return root
}
internal fun parseCreationManifest(raw: JsonObject): CreationManifest {
    val required = setOf("format", "schemaVersion", "kind", "title", "summary", "license", "attribution", "provenance", "tags", "items")
    require(raw.keys.containsAll(required) && raw.keys.all { it in required || it == "preview" }) { "creation_manifest_invalid" }
    fun strings(o: JsonObject, names: Set<String>) { names.forEach { require(o[it] is JsonPrimitive && o.getValue(it).jsonPrimitive.isString) { "creation_manifest_type" } } }
    fun provenance(value: JsonElement) {
        val o = value.jsonObject; strings(o, setOf("type", "source"))
        if ("licenseText" in o) strings(o, setOf("licenseText"))
    }
    strings(raw, setOf("format", "kind", "title", "summary", "license", "attribution"))
    require(raw.getValue("schemaVersion").jsonPrimitive.let { !it.isString && it.intOrNull == 1 })
    provenance(raw.getValue("provenance"))
    raw.getValue("tags").jsonArray.forEach { require(it is JsonPrimitive && it.isString) { "creation_manifest_type" } }
    raw.getValue("items").jsonArray.forEach { value ->
        val o = value.jsonObject; strings(o, setOf("id", "name", "kind", "path", "sha256", "mediaType"))
        require(o.getValue("bytes").jsonPrimitive.let { !it.isString && it.intOrNull != null })
        strings(o, setOf("license", "attribution").filter { it in o }.toSet())
        o["provenance"]?.let(::provenance)
    }
    raw["preview"]?.let { val p = it.jsonObject; strings(p, setOf("path", "sha256", "mediaType")); require(p.getValue("bytes").jsonPrimitive.let { !it.isString && it.intOrNull != null }) }
    return creationJson.decodeFromJsonElement<CreationManifest>(raw).also { it.validate() }
}
internal data class CreationArchive(val manifest: CreationManifest, val files: Map<String, ByteArray>) {
    val theme: ThemePackage? get() = files["theme.json"]?.let { parseTheme(it.toString(Charsets.UTF_8)) }
    val avatarFrame: ThemeAvatarFrame? get() = files["avatar_frame.json"]?.let { parseAvatarFrame(it.toString(Charsets.UTF_8)) }
    val popupSkin: PopupSkinDefinition? get() = files["popup_skin.json"]?.let { parsePopupSkin(it.toString(Charsets.UTF_8)) }
    val plugin: PluginManifest? get() = files["plugin.json"]?.let(::decodePluginPackage)
    val fontItem: CreationItem? get() = manifest.items.singleOrNull { it.kind == "font" }
    val fontBytes: ByteArray? get() = fontItem?.let { files[it.path] }
    val characterPetBytes: ByteArray? get() = files["character_pet.zip"]
    val permissions: List<String> get() = plugin?.permissions.orEmpty()
    val compatibility: String get() = when (manifest.kind) { "theme" -> "Orbis 原生主题 v1"; "avatar_frame" -> "Orbis 静态/动态头像框 v1"; "popup_skin" -> "Orbis 后台悬浮回复窗独立美化皮肤 v1（仅改展开窗）"; "character_pet" -> "Orbis 官方桌宠与小部件形象包 v1（存入形象衣柜，保留原有立绘、台词与卡片背景）"; "plugin" -> "Orbis 插件包 v1；导入后仍需逐版本确认权限"; "font" -> "Orbis 自定义字体 v1（.ttf / .otf，缺字自动回退系统字体）"; else -> "Orbis PNG/JPEG/WebP 或原生矢量贴纸" }
    fun validate(inspect: (ByteArray) -> CreationImageInfo = ::inspectCreationImage) {
        manifest.validate()
        require(files.keys == manifest.items.map { it.path }.toSet() + listOfNotNull(manifest.preview?.path)) { "creation_files_mismatch" }
        require(files.values.sumOf { it.size.toLong() } <= CREATION_EXPANDED_BYTES) { "creation_expanded_size" }
        manifest.items.forEach { item ->
            val bytes = files.getValue(item.path)
            require(bytes.size == item.bytes && creationSha(bytes) == item.sha256) { "creation_item_hash_mismatch" }
            when (item.kind) {
                "image" -> validateCreationImage(bytes, item.mediaType, inspect)
                "vector" -> creationJson.decodeFromJsonElement<ThemeSticker>(creationObject(bytes, 32 * 1024)).also {
                    it.validate(); require(it.asset == null && it.drawing != null) { "creation_vector_not_self_contained" }
                }
                "avatar_frame" -> { creationObject(bytes, 32 * 1024); parseAvatarFrame(bytes.toString(Charsets.UTF_8)) }
                "theme" -> { creationObject(bytes, 32 * 1024); parseTheme(bytes.toString(Charsets.UTF_8)) }
                "plugin" -> { creationObject(bytes, PLUGIN_PACKAGE_BYTES); decodePluginPackage(bytes) }
                "font" -> {
                    val ext = if (item.path == "font.ttf") "ttf" else "otf"
                    inspectFontBytes(bytes, expectedExtension = ext, expectedMediaType = item.mediaType)
                }
                "popup_skin" -> { creationObject(bytes, POPUP_SKIN_JSON_MAX_BYTES); parsePopupSkin(bytes.toString(Charsets.UTF_8)) }
                "character_pet" -> validateCreationCharacterPetZip(bytes)
            }
        }
        theme?.let { body -> require(body.assets.toSet() == manifest.items.filter { it.kind == "image" }.map { it.path.removePrefix("assets/") }.toSet()) { "creation_theme_assets_mismatch" } }
        avatarFrame?.let { frame ->
            val declaredImages = manifest.items.filter { it.kind == "image" }.map { it.path.removePrefix("assets/") }.toSet()
            val expectedImages = listOfNotNull(frame.asset).toSet()
            require(declaredImages == expectedImages) { "creation_avatar_frame_assets_mismatch" }
        }
        popupSkin?.let { skin ->
            val declaredImages = manifest.items.filter { it.kind == "image" }.map { it.path.removePrefix("assets/") }.toSet()
            val expectedImages = listOfNotNull(skin.frame).toSet()
            require(declaredImages == expectedImages) { "creation_popup_skin_assets_mismatch" }
            skin.frame?.let { assetName ->
                val info = inspect(files.getValue("assets/$assetName"))
                validatePopupSkinFrameDimensions(skin, info.width, info.height)
            }
        }
        manifest.preview?.let { p ->
            val bytes = files.getValue(p.path); require(bytes.size == p.bytes && creationSha(bytes) == p.sha256) { "creation_preview_hash_mismatch" }
            validateCreationImage(bytes, p.mediaType, inspect)
        }
    }
}
/** Public design files only. No extraction to package-supplied paths or state deserialization. */
internal fun decodeCreationPackage(bytes: ByteArray, inspect: (ByteArray) -> CreationImageInfo = ::inspectCreationImage): CreationArchive {
    require(bytes.size in 1..CREATION_PACKAGE_BYTES) { "creation_package_size" }
    val central = creationZipEntries(bytes)
    val files = linkedMapOf<String, ByteArray>(); var expanded = 0L
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            require(!entry.isDirectory && entry.name in central && entry.name !in files) { "creation_zip_entry_invalid" }
            val entryLimit = if (entry.name == "character_pet.zip") CREATION_PET_BYTES.toLong() else CREATION_IMAGE_BYTES.toLong()
            val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
            while (true) {
                val n = zip.read(buffer); if (n < 0) break
                expanded += n; require(expanded <= CREATION_EXPANDED_BYTES && output.size().toLong() + n <= entryLimit) { "creation_expanded_size" }
                output.write(buffer, 0, n)
            }
            files[entry.name] = output.toByteArray(); zip.closeEntry()
        }
    }
    require(files.keys == central) { "creation_zip_entry_invalid" }
    val manifest = parseCreationManifest(creationObject(files.remove("manifest.json") ?: error("creation_manifest_missing"), 256 * 1024))
    return CreationArchive(manifest, files).also { it.validate(inspect) }
}
internal fun encodeCreationPackage(archive: CreationArchive, inspect: (ByteArray) -> CreationImageInfo = ::inspectCreationImage): ByteArray {
    archive.validate(inspect)
    val manifest = creationJson.encodeToString(archive.manifest).toByteArray(); require(manifest.size <= 256 * 1024)
    creationMemoryBudget(minOf(CREATION_PACKAGE_BYTES.toLong(), archive.files.values.sumOf { it.size.toLong() } + manifest.size + 8192) * 3)
    val output = object : ByteArrayOutputStream() {
        override fun write(b: ByteArray, off: Int, len: Int) { require(count.toLong() + len <= CREATION_PACKAGE_BYTES) { "creation_package_size" }; super.write(b, off, len) }
        override fun write(b: Int) { require(count < CREATION_PACKAGE_BYTES) { "creation_package_size" }; super.write(b) }
    }
    ZipOutputStream(output).use { zip ->
        (mapOf("manifest.json" to manifest) + archive.files).toSortedMap().forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name).apply { time = 0L }); zip.write(bytes); zip.closeEntry()
        }
    }
    return output.toByteArray().also { require(it.size <= CREATION_PACKAGE_BYTES) { "creation_package_size" } }
}
/** Inspect the central directory as well as local records; ZipInputStream alone hides Unix symlinks. */
private fun creationZipEntries(bytes: ByteArray): Set<String> {
    fun u16(at: Int): Int { require(at >= 0 && at + 2 <= bytes.size); return (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8) }
    fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
    val end = (bytes.size - 22 downTo maxOf(0, bytes.size - 65557)).firstOrNull { u32(it) == 0x06054b50L && it + 22 + u16(it + 20) == bytes.size } ?: error("creation_zip_invalid")
    require(u16(end + 4) == 0 && u16(end + 6) == 0 && u16(end + 8) == u16(end + 10)) { "creation_zip_invalid" }
    val count = u16(end + 10); require(count in 1..200)
    var cursor = u32(end + 16).toInt(); val centralStart = cursor; val size = u32(end + 12); require(cursor >= 0 && cursor.toLong() + size == end.toLong())
    val names = linkedSetOf<String>(); val folded = hashSetOf<String>()
    var expanded = 0L; var largest = 0L
    repeat(count) {
        require(u32(cursor) == 0x02014b50L && u16(cursor + 8) and 1 == 0 && u32(cursor + 20) != 0xffffffffL && u32(cursor + 24) != 0xffffffffL) { "creation_zip_invalid" }
        val unixType = (u32(cursor + 38) shr 16).toInt() and 0xf000
        require(unixType == 0 || unixType == 0x8000) { "creation_zip_symlink" }
        val length = u16(cursor + 28); val extra = u16(cursor + 30); val comment = u16(cursor + 32)
        val uncompressed = u32(cursor + 24); expanded += uncompressed; largest = maxOf(largest, uncompressed)
        require(length in 1..160 && cursor + 46L + length + extra + comment <= end)
        val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, cursor + 46, length)).toString()
        val entryLimit = if (name == "character_pet.zip") CREATION_PET_BYTES.toLong() else CREATION_IMAGE_BYTES.toLong()
        require(uncompressed <= entryLimit && expanded <= CREATION_EXPANDED_BYTES) { "creation_expanded_size" }
        require(name.matches(Regex("[A-Za-z0-9_./-]+")) && !name.startsWith('/') && name.split('/').none { it.isEmpty() || it == "." || it == ".." } && names.add(name) && folded.add(name.lowercase())) { "creation_zip_path_invalid" }
        val local = u32(cursor + 42).toInt(); require(local >= 0 && local.toLong() + 30 + length <= centralStart && u32(local) == 0x04034b50L && u16(local + 6) == u16(cursor + 8) && u16(local + 26) == length && u16(local + 8) == u16(cursor + 10))
        require(local.toLong() + 30 + length + u16(local + 28) + u32(cursor + 20) <= centralStart) { "creation_zip_invalid" }
        require(bytes.copyOfRange(local + 30, local + 30 + length).contentEquals(bytes.copyOfRange(cursor + 46, cursor + 46 + length))) { "creation_zip_name_mismatch" }
        cursor += 46 + length + extra + comment
    }
    require(cursor == end && "manifest.json" in names)
    creationMemoryBudget(expanded + largest * 3)
    return names
}
/** Reject before allocation; normal failures leave all repositories untouched. */
internal fun ensureCreationMemoryBudget(additionalBytes: Long, message: String = "creation_memory_budget") {
    val runtime = Runtime.getRuntime()
    fun availableBytes(): Long = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()
    val required = additionalBytes + 16L * 1024 * 1024
    if (required < availableBytes()) return
    System.gc()
    require(required < availableBytes()) { message }
}
private fun creationMemoryBudget(additionalBytes: Long) = ensureCreationMemoryBudget(additionalBytes)
internal data class CreationPreparedPackage(
    val packageFile: File, val sha256: String, internal val archive: CreationArchive,
    val source: CreationSourceRef? = null, val purpose: String = "local", val localDraftId: String = "",
) {
    val manifest: JsonObject get() = archive.manifest.json()
    val items: List<CreationItem> get() = archive.manifest.items
    val kind: String get() = archive.manifest.kind
    val title: String get() = archive.manifest.title
    val permissions: List<String> get() = archive.permissions
    val compatibility: String get() = archive.compatibility
    val previewBytes: ByteArray? get() = archive.files["preview.png"] ?: items.singleOrNull()?.takeIf { it.kind == "image" }?.let { archive.files[it.path] }
    val theme: ThemePackage? get() = archive.theme
    val avatarFrame: ThemeAvatarFrame? get() = archive.avatarFrame
    val popupSkin: PopupSkinDefinition? get() = archive.popupSkin
    val popupSkinFrameBytes: ByteArray? get() = archive.popupSkin?.frame?.let { archive.files["assets/$it"] }
    val fontItem: CreationItem? get() = archive.fontItem
    val fontBytes: ByteArray? get() = archive.fontBytes
    val characterPetBytes: ByteArray? get() = archive.characterPetBytes
}

/** Validates an inner CharacterArchive gallery ZIP strictly without carrying private text/device flags. */
internal fun validateCreationCharacterPetZip(bytes: ByteArray) {
    require(bytes.size in 1..CREATION_PET_BYTES) { "creation_character_pet_invalid" }
    val draft = CharacterArchive.read(bytes.inputStream())
    require(draft.isWidgetGallery()) { "creation_character_pet_invalid" }
    require(draft.interactions.lines.isEmpty()) { "creation_character_pet_invalid" }
    val p = requireNotNull(draft.presentation) { "creation_character_pet_invalid" }
    require(
        p.expressionPolicy == null &&
            p.greeting.isEmpty() &&
            p.todayNote.isEmpty() &&
            p.todayNoteDate.isEmpty() &&
            p.widgetUnlockGreetings.isEmpty() &&
            !p.showTodayNoteOnWidget &&
            !p.widgetTouchBodyEnabled &&
            !p.widgetUnlockRefreshEnabled,
    ) { "creation_character_pet_invalid" }
}
