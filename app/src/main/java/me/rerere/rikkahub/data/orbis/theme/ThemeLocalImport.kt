package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.ui.theme.CustomTheme
import java.io.InputStream
import kotlin.uuid.Uuid

/** The two existing theme formats are deliberately distinct, even when both have a name. */
internal sealed interface LocalThemeFile {
    data class Palette(val theme: CustomTheme) : LocalThemeFile
    data class Design(val body: ThemePackage, val archive: CreationArchive? = null) : LocalThemeFile
}

internal fun readLocalThemeFile(input: InputStream): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(65536)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size().toLong() + count <= CREATION_PACKAGE_BYTES) { "theme_import_file_too_large" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal fun parseLocalThemeFile(
    bytes: ByteArray,
    inspectImage: (ByteArray) -> CreationImageInfo = ::inspectCreationImage,
): LocalThemeFile {
    require(bytes.isNotEmpty() && bytes.size <= CREATION_PACKAGE_BYTES) { "theme_import_file_too_large" }
    if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
        val archive = decodeCreationPackage(bytes, inspectImage)
        require(archive.manifest.kind == "theme") { "theme_import_not_theme_package" }
        return LocalThemeFile.Design(checkNotNull(archive.theme), archive)
    }
    val obj = creationObject(bytes, 32 * 1024)
    val paletteFields = setOf("id", "name", "primaryColorArgb", "secondaryColorArgb", "tertiaryColorArgb", "backgroundColorArgb", "contextFrameJson", "contextMeterJson")
    val designFields = setOf("schemaVersion", "basedOn", "colors", "typography", "bubbles", "background", "assets", "chrome", "interface", "expression", "avatarFrames", "processCard", "floatingCard")
    if (obj.keys.any { it in designFields }) {
        require(obj.keys.none { it in paletteFields - setOf("id", "name") }) { "theme_import_mixed_formats" }
        return LocalThemeFile.Design(parseTheme(obj.toString()))
    }
    require(obj.keys.all { it in paletteFields } && obj["name"]?.jsonPrimitive?.isString == true) { "theme_import_unknown_format" }
    val palette = themeJson.decodeFromJsonElement<CustomTheme>(obj)
    require(palette.name.isNotBlank() && palette.name.length <= 80 && palette.name.none { it.isISOControl() }) { "theme_name_invalid" }
    require(listOfNotNull(palette.primaryColorArgb, palette.secondaryColorArgb, palette.tertiaryColorArgb, palette.backgroundColorArgb).all { it in 0L..0xffffffffL }) { "theme_color_invalid" }
    palette.contextFrameJson?.let { value ->
        require(value.toByteArray().size <= 32768) { "theme_package_too_large" }
        themeJson.decodeFromString<ThemeDrawing>(value).validateContextFrame()
    }
    palette.contextMeterJson?.let { value ->
        require(value.toByteArray().size <= 8192) { "theme_package_too_large" }
        themeJson.decodeFromString<ThemeContextMeter>(value).validate()
    }
    // A file's ID must never replace another local palette or impersonate an AI-owned entry.
    return LocalThemeFile.Palette(palette.copy(id = Uuid.random().toString()))
}

/** Preview reads only this assistant's dependencies; importing a JSON never fetches a URL. */
internal fun localThemePreviewAssets(file: LocalThemeFile.Design, themes: ThemeRepository): Map<String, ByteArray> =
    file.body.assets.associateWith { name ->
        file.archive?.files?.get("assets/$name") ?: themes.asset(name).let { asset ->
            if (!asset.isFile) throw ThemeAssetException(file.body.assetReferences().entries.firstOrNull { it.value == name }?.key ?: "assets")
            asset.readBounded(CREATION_IMAGE_BYTES).also {
                require(creationSha(it) == name.substringBefore('.')) { "creation_item_hash_mismatch" }
            }
        }
    }

/** Narrow merge into the latest settings. Neither another palette nor any assistant is replaced. */
internal fun Settings.withImportedPalette(theme: CustomTheme, apply: Boolean): Settings {
    check(!init) { "theme_import_settings_loading" }
    val previous = customThemes.firstOrNull { it.id == theme.id }
    check(previous == null || previous == theme) { "theme_import_palette_changed" }
    check(previous != null || customThemes.size < 256) { "theme_native_library_full" }
    return copy(customThemes = if (previous == null) customThemes + theme else customThemes,
        themeId = if (apply) theme.id else themeId)
}

/** Created for one reviewed file and one fixed owner. No selection or grant is changed by save(). */
internal class LocalThemeDesignImport(
    private val file: LocalThemeFile.Design,
    private val themes: ThemeRepository,
    private val library: () -> CreationLocalLibrary,
) {
    private var savedId: String? = null
    private var savedBody: ThemePackage? = null

    @Synchronized fun save(): String {
        savedId?.let { return it }
        // Check dependencies before any write. ZIP images were also checked by the archive decoder.
        localThemePreviewAssets(file, themes)
        val id = if (file.archive == null) {
            themes.write(themeJson.encodeToString(file.body)).id
        } else {
            val local = library()
            val bytes = encodeCreationPackage(file.archive, local.imageInspector)
            val prepared = local.prepareFile(bytes)
            val importer = CreationImporter(local)
            checkNotNull(importer.importNew(importer.inspect(prepared)).themeId)
        }
        savedId = id
        savedBody = file.body
        return id
    }

    /** Publish and apply only the exact saved design, never later AI edits of that same entry. */
    @Synchronized fun apply(): ThemeRef = themes.withLock {
        val id = savedId ?: error("theme_import_save_first")
        val entry = themes.snapshot().entries.firstOrNull { it.id == id } ?: error("theme_not_found")
        check((entry.draft ?: entry.versions.lastOrNull()?.body) == savedBody) { "theme_import_design_changed" }
        val published = if (entry.draft != null) themes.publish(id, entry.revision) else entry
        val ref = ThemeRef(id, published.versions.last().revision)
        themes.confirm(ref)
        ref
    }
}

internal fun localThemeImportError(error: Exception): String = when (error) {
    is ThemeAssetException -> error.hint
    else -> when (error.message) {
        "theme_import_file_too_large", "creation_package_size" -> "文件过大；JSON 最多 32 KiB，ZIP 最多 64 MiB。"
        "theme_import_not_theme_package" -> "请选择主题资源包；这里不安装插件或其他作品。"
        "theme_import_mixed_formats", "theme_import_unknown_format" -> "这不是完整的 Orbis 色盘或主题设计。色盘与工作室主题的字段不能混用。"
        "theme_import_owner_missing" -> "原来选择的 AI 已不存在，请关闭后重新选择。"
        "theme_import_design_changed", "theme_revision_or_owner_conflict" -> "本机设计已改变，未应用旧预览。请回工作室查看最新版本。"
        "theme_import_settings_loading" -> "设置尚未读完，请稍后再试。"
        "theme_contrast_too_low" -> "文字与背景对比不足，请调整配色后再导入。"
        "theme_store_full", "theme_native_library_full" -> "主题库已满，请保留重要设计后清理不用的主题。"
        "theme_storage_full" -> "存储空间不足；原主题和图片仍保留。"
        "theme_package_too_large", "creation_json_size" -> "主题 JSON 最多 32 KiB，请精简定义；图片放入资源包。"
        else -> "主题未能处理。请检查 JSON 格式、图片和资源包清单；原来的外观保持。"
    }
}
