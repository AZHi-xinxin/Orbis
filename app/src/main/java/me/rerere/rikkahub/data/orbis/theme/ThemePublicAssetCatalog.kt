package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Locale

internal const val THEME_PUBLIC_ASSET_SOURCE_REVISION = "866d401016a27e4b263984545f1f79da0d986fd3"
internal const val THEME_PUBLIC_ASSET_ROOT = "optional-assets/scrapbook/volume-01"
internal const val THEME_PUBLIC_ASSET_REPOSITORY = "AZHi-xinxin/Orbis"
// The publication commit is filled from the separately verified public-assets publication receipt.
internal const val THEME_PUBLIC_CATALOG_REVISION = "dbf7a4a18434a8c6d16df53dba403913a9be3c38"
internal const val THEME_PUBLIC_CATALOG_ASSET = "orbis-public-theme-assets-v1.json"

@Serializable internal data class ThemePublicAssetPage(
    val page: Int,
    val path: String,
    val sha256: String,
    val bytes: Long,
    @SerialName("media_type") val mediaType: String,
    val width: Int,
    val height: Int,
    @SerialName("item_count") val itemCount: Int,
    @SerialName("display_numbers") val displayNumbers: List<String>,
)

@Serializable internal data class ThemePublicAssetItem(
    @SerialName("display_number") val displayNumber: String,
    val number: Int,
    @SerialName("asset_id") val assetId: String,
    @SerialName("original_id") val originalId: String,
    @SerialName("family_id") val familyId: String,
    val name: String,
    val category: String,
    val kind: String,
    val page: Int,
    val path: String,
    @SerialName("source_url") val sourceUrl: String,
    val sha256: String,
    val bytes: Long,
    @SerialName("media_type") val mediaType: String,
    val width: Int?,
    val height: Int?,
    val license: String,
) {
    fun file() = ThemePublicAssetFile(sourceUrl, sha256, bytes, mediaType, width, height)
}

/** Shipped public metadata only. No remote manifest, provider credentials, private art or executable fields. */
@Serializable internal data class ThemePublicAssetCatalog(
    @SerialName("schema_version") val schemaVersion: Int,
    @SerialName("catalog_version") val version: String,
    @SerialName("source_revision") val sourceRevision: String,
    @SerialName("source_repository") val sourceRepository: String,
    @SerialName("source_root") val sourceRoot: String,
    @SerialName("page_index_base") val pageIndexBase: Int,
    @SerialName("page_size") val pageSize: Int,
    @SerialName("page_count") val pageCount: Int,
    @SerialName("asset_count") val assetCount: Int,
    val pages: List<ThemePublicAssetPage>,
    val items: List<ThemePublicAssetItem>,
) {
    fun validate() {
        require(schemaVersion == 1 && version.matches(Regex("[a-z0-9-]{1,80}"))) { "theme_catalog_invalid" }
        require(sourceRevision == THEME_PUBLIC_ASSET_SOURCE_REVISION &&
            sourceRepository == THEME_PUBLIC_ASSET_REPOSITORY && sourceRoot == THEME_PUBLIC_ASSET_ROOT) { "theme_catalog_invalid" }
        require(pageIndexBase == 0 && pageSize in 1..24 && pageCount in 1..32 && pages.size == pageCount &&
            assetCount in 1..768 && items.size == assetCount && pageCount == (assetCount + pageSize - 1) / pageSize) { "theme_catalog_invalid" }
        require(pages.map { it.page } == pages.indices.toList() && items.map { it.assetId }.distinct().size == assetCount &&
            items.map { it.displayNumber }.distinct().size == assetCount && items.map { it.number } == (1..assetCount).toList()) { "theme_catalog_invalid" }
        pages.forEach { page ->
            require(page.path == "$sourceRoot/numbered/pages/contact-sheet-${page.page.toString().padStart(2, '0')}.jpg" &&
                page.mediaType == "image/jpeg") { "theme_catalog_invalid" }
            ThemePublicAssetFile(themePublicAssetUrl(sourceRevision, page.path), page.sha256, page.bytes,
                page.mediaType, page.width, page.height, true).validate()
            val members = items.filter { it.page == page.page }
            require(page.itemCount == members.size && page.itemCount in 1..pageSize &&
                page.displayNumbers == members.map { it.displayNumber }) { "theme_catalog_invalid" }
        }
        items.forEach { item ->
            require(item.page == (item.number - 1) / pageSize && item.page in pages.indices &&
                item.displayNumber == String.format(Locale.ROOT, "SB%03d", item.number)) { "theme_catalog_invalid" }
            require(item.assetId.matches(Regex("(png|textures|vectors)/[a-z0-9][a-z0-9_-]{0,140}\\.(png|jpg|webp|json)")) &&
                item.path == "$sourceRoot/${item.assetId}" && item.originalId == item.assetId.substringAfter('/')) { "theme_catalog_invalid" }
            require(item.sourceUrl == themePublicAssetUrl(sourceRevision, item.path)) { "theme_catalog_invalid" }
            require(item.name.length in 1..100 && item.name.none { it.isISOControl() } &&
                item.familyId.matches(Regex("[a-z0-9-]{1,80}")) && item.category.matches(Regex("[a-z_]{1,32}")) &&
                item.license in setOf("CC0-1.0", "MIT")) { "theme_catalog_invalid" }
            require((item.kind == "image" && item.mediaType in setOf("image/png", "image/jpeg", "image/webp") &&
                !item.assetId.startsWith("vectors/")) || (item.kind == "vector" && item.mediaType == "application/json" &&
                item.assetId.startsWith("vectors/") && item.width == null && item.height == null)) { "theme_catalog_invalid" }
            item.file().validate()
        }
    }

    fun page(number: Int): ThemePublicAssetPage = pages.getOrNull(number) ?: error("theme_catalog_page_invalid")
    fun item(id: String, requestedVersion: String): ThemePublicAssetItem {
        require(requestedVersion == version) { "theme_catalog_version_mismatch" }
        return items.firstOrNull { it.displayNumber == id || it.assetId == id } ?: error("theme_catalog_asset_missing")
    }
    fun sheet(page: ThemePublicAssetPage, publicationRevision: String = THEME_PUBLIC_CATALOG_REVISION) =
        ThemePublicAssetFile(themePublicAssetUrl(publicationRevision, page.path), page.sha256, page.bytes,
            page.mediaType, page.width, page.height, true)
}

internal data class ThemePublicAssetFile(val url: String, val sha256: String, val bytes: Long,
    val mediaType: String, val width: Int?, val height: Int?, val preview: Boolean = false) {
    fun validate() {
        require(url.matches(Regex("https://raw\\.githubusercontent\\.com/AZHi-xinxin/Orbis/[a-f0-9]{40}/optional-assets/scrapbook/volume-01/[a-zA-Z0-9_./-]+")) &&
            url.substringAfter("/volume-01/").split('/').none { it in setOf("", ".", "..") }) { "theme_catalog_url_invalid" }
        require(sha256.matches(Regex("[a-f0-9]{64}")) && bytes in 1..10L * 1024 * 1024) { "theme_catalog_invalid" }
        if (mediaType.startsWith("image/")) {
            require(width != null && height != null && width in 1..8192 && height in 1..8192 &&
                width.toLong() * height <= 32_000_000) { "theme_catalog_invalid" }
        } else require(mediaType == "application/json" && width == null && height == null && !preview) { "theme_catalog_invalid" }
    }
    fun verify(data: ByteArray) {
        require(data.size.toLong() == bytes) { "theme_catalog_size_mismatch" }
        require(themeCatalogSha256(data) == sha256) { "theme_catalog_hash_mismatch" }
    }
}

internal fun themeCatalogSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

internal fun themePublicAssetUrl(revision: String, path: String): String {
    require(revision.matches(Regex("[a-f0-9]{40}")) && path.startsWith("$THEME_PUBLIC_ASSET_ROOT/") &&
        path.matches(Regex("[A-Za-z0-9_./-]{1,400}")) && path.split('/').none { it in setOf("", ".", "..") }) { "theme_catalog_url_invalid" }
    return "https://raw.githubusercontent.com/$THEME_PUBLIC_ASSET_REPOSITORY/$revision/$path"
}

internal fun parseThemePublicAssetCatalog(raw: String): ThemePublicAssetCatalog {
    require(raw.toByteArray().size <= 256 * 1024) { "theme_catalog_invalid" }
    return Json { ignoreUnknownKeys = true }.decodeFromString<ThemePublicAssetCatalog>(raw).also { it.validate() }
}
