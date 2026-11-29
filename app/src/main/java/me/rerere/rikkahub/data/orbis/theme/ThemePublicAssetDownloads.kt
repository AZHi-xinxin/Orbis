package me.rerere.rikkahub.data.orbis.theme

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.gallery.galleryPublicAddress
import me.rerere.rikkahub.data.orbis.market.OfficialThemeAssets
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** Fixed public files, never a model-supplied URL. No provider credentials, cookies or redirects. */
internal fun themePublicAssetHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
    .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).cache(null)
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .dns { hostname -> Dns.SYSTEM.lookup(hostname).also { addresses ->
        require(addresses.isNotEmpty() && addresses.all(::galleryPublicAddress)) { "theme_catalog_url_invalid" }
    } }
    .connectTimeout(10, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build()

private val themePublicAssetClient by lazy(::themePublicAssetHttpClient)

internal suspend fun fetchThemePublicAssetFile(file: ThemePublicAssetFile,
    client: OkHttpClient = themePublicAssetClient): ByteArray = withContext(Dispatchers.IO) {
    file.validate()
    val coroutine = currentCoroutineContext()
    coroutine.ensureActive()
    client.newCall(Request.Builder().url(file.url).get().build()).execute().use { response ->
        require(response.code == 200) { "theme_catalog_http_failed" }
        val body = response.body
        require(body.contentLength() == -1L || body.contentLength() == file.bytes) { "theme_catalog_size_mismatch" }
        val data = body.byteStream().use { input ->
            val out = ByteArrayOutputStream(file.bytes.toInt())
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                coroutine.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= file.bytes) { "theme_catalog_size_mismatch" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        file.verify(data)
        data
    }
}

internal fun validateThemePublicAssetImage(file: ThemePublicAssetFile, bytes: ByteArray) {
    file.verify(bytes)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outMimeType == file.mediaType && bounds.outWidth == file.width && bounds.outHeight == file.height &&
        bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 &&
        bounds.outWidth.toLong() * bounds.outHeight <= 32_000_000) { "theme_catalog_image_invalid" }
}

/** Kept in the normal image-output directory so a returned tool image survives cache cleanup. */
private fun publicCatalogImageFile(context: Context, file: ThemePublicAssetFile): File {
    require(file.preview && file.mediaType == "image/jpeg") { "theme_catalog_image_invalid" }
    val root = File(context.filesDir.canonicalFile, "upload")
    require(root.canonicalFile == root.absoluteFile) { "theme_catalog_storage_invalid" }
    check(root.isDirectory || root.mkdirs()) { "theme_catalog_storage_invalid" }
    return File(root, "orbis-public-catalog-${file.sha256}.jpg").also {
        require(it.canonicalFile == it.absoluteFile) { "theme_catalog_storage_invalid" }
    }
}

internal fun createThemePublicAssetAccess(context: Context, open: () -> ThemeRepository,
    enabled: () -> Boolean, supportsImages: Boolean,
    fetchFile: suspend (ThemePublicAssetFile) -> ByteArray = { fetchThemePublicAssetFile(it) },
    owner: String? = null): suspend (JsonObject) -> List<UIMessagePart> {
    val implementation by lazy {
        val catalog = context.assets.open(THEME_PUBLIC_CATALOG_ASSET).bufferedReader(Charsets.UTF_8)
            .use { parseThemePublicAssetCatalog(it.readText()) }
        ThemePublicAssetTool(catalog, THEME_PUBLIC_CATALOG_REVISION, enabled, supportsImages,
            fetch = { file ->
                val cached = if (file.preview) publicCatalogImageFile(context, file) else null
                if (cached?.isFile == true) {
                    require(cached.length() == file.bytes) { "theme_catalog_size_mismatch" }
                    cached.readBytes().also { file.verify(it) }
                } else fetchFile(file)
            },
            previewUri = { file, bytes ->
                validateThemePublicAssetImage(file, bytes)
                check(enabled()) { "theme_tool_disabled" }
                val target = publicCatalogImageFile(context, file)
                if (!target.exists()) {
                    val temporary = File.createTempFile("orbis-public-catalog-", ".tmp", target.parentFile)
                    try {
                        FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
                        check(enabled()) { "theme_tool_disabled" }
                        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } finally { temporary.delete() }
                }
                require(target.length() == file.bytes) { "theme_catalog_size_mismatch" }
                file.verify(target.readBytes())
                Uri.fromFile(target).toString()
            },
            importImage = { item, bytes ->
                validateThemePublicAssetImage(item.file(), bytes)
                check(enabled()) { "theme_tool_disabled" }
                importThemeImage(open(), bytes)
            },
            persistDownloaded = owner?.let { fixedOwner ->
                val official = OfficialThemeAssets(context, fixedOwner, enabled)
                val persist: suspend (ThemePublicAssetItem, ByteArray) -> String? = { item, bytes ->
                    currentCoroutineContext().ensureActive()
                    check(enabled()) { "theme_tool_disabled" }
                    official.importVerified(item.displayNumber, catalog.version, bytes).result.assetNames.singleOrNull()
                }
                persist
            })
    }
    return { args -> withContext(Dispatchers.IO) { implementation.execute(args) } }
}
