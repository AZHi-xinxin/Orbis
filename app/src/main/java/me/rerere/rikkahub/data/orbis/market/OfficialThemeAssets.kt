package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.theme.*

internal data class OfficialThemeAssetPage(
    val page: Int, val pageCount: Int, val version: String, val items: List<ThemePublicAssetItem>,
    val previewUri: String?, val previewError: String?, val width: Int, val height: Int,
)
internal data class OfficialThemeAssetDownload(val item: ThemePublicAssetItem, val version: String, val result: CreationImportResult)

/** Human-only adapter over the same frozen SB catalogue and verified file transport as the AI tool. */
internal class OfficialThemeAssets(
    private val context: Context, private val owner: String, private val stillCurrent: () -> Boolean = { true },
    private val fetch: suspend (ThemePublicAssetFile) -> ByteArray = { fetchThemePublicAssetFile(it) },
) {
    private val catalog by lazy { context.assets.open(THEME_PUBLIC_CATALOG_ASSET).bufferedReader(Charsets.UTF_8).use { parseThemePublicAssetCatalog(it.readText()) } }
    private val library by lazy { CreationLocalLibrary(context, owner) }
    private val pageAccess by lazy { createThemePublicAssetAccess(context, { openThemes(context, owner) }, stillCurrent, true, fetch) }
    suspend fun page(number: Int): OfficialThemeAssetPage = withContext(Dispatchers.IO) {
        check(stillCurrent()) { "当前助手已变化，请重新打开素材目录" }
        val page = catalog.page(number)
        val parts = pageAccess(buildJsonObject { put("action", "assets_catalog"); put("page", number) })
        val receipt = Json.parseToJsonElement(parts.filterIsInstance<UIMessagePart.Text>().first().text).jsonObject
        OfficialThemeAssetPage(number, catalog.pageCount, catalog.version, catalog.items.filter { it.page == number },
            parts.filterIsInstance<UIMessagePart.Image>().firstOrNull()?.url,
            receipt["preview_error"]?.jsonPrimitive?.content, page.width, page.height)
    }
    suspend fun find(number: String): ThemePublicAssetItem = withContext(Dispatchers.IO) {
        catalog.item(number.trim().uppercase(java.util.Locale.ROOT), catalog.version)
    }
    suspend fun download(number: String, version: String): OfficialThemeAssetDownload = withContext(Dispatchers.IO) {
        check(stillCurrent()) { "当前助手已变化，请重新打开素材目录" }
        val item = catalog.item(number, version)
        val bytes = fetch(item.file())
        importVerified(number, version, bytes)
    }
    /** The AI and human paths share this local-only import; already fetched bytes are never fetched again. */
    suspend fun importVerified(number: String, version: String, bytes: ByteArray): OfficialThemeAssetDownload = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        check(stillCurrent()) { "当前助手已变化，请重新打开素材目录" }
        val item = catalog.item(number, version)
        val file = item.file(); file.verify(bytes)
        if (item.kind == "image") validateThemePublicAssetImage(file, bytes)
        // Original public licences are shipped unchanged, not generated from an author's claim.
        val licenceAsset = if (item.license == "MIT") "orbis-official-assets-LICENSE-CODE.txt" else "orbis-official-assets-LICENSE-ART.txt"
        val licence = context.assets.open(licenceAsset).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val provenance = CreationProvenance("original", buildString {
            append("Orbis official / "); append(catalog.version); append(" / "); append(item.displayNumber)
            append("\nasset_id: "); append(item.assetId); append("\nsource_revision: "); append(catalog.sourceRevision)
            append("\nsha256: "); append(item.sha256); append("\n"); append(item.sourceUrl)
        }, licence)
        val metadata = CreationMetadata(item.name, "Orbis 官方开源素材 ${item.displayNumber}", item.license,
            "Orbis contributors", provenance, listOf("官方素材"))
        currentCoroutineContext().ensureActive()
        check(stillCurrent()) { "当前助手已变化，请重新打开素材目录" }
        val prepared = library.rememberDownloaded(library.prepareFile(bytes, metadata))
        require(prepared.items.single().kind == item.kind && prepared.items.single().sha256 == item.sha256) { "theme_catalog_hash_mismatch" }
        currentCoroutineContext().ensureActive()
        check(stillCurrent()) { "当前助手已变化，请重新打开素材目录" }
        val importer = CreationImporter(library)
        OfficialThemeAssetDownload(item, catalog.version, importer.importNew(importer.inspect(prepared)))
    }
}
