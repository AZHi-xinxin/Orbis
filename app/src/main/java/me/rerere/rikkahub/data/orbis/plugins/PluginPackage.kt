package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLConnection
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Portable code only; never export local data, grants, usage, jobs or conversation bindings. */
@Serializable internal data class PluginPackage(val format: String="orbis-plugin", val version: Int=1, val manifest: PluginManifest)
internal const val PLUGIN_PACKAGE_BYTES=384*1024
internal const val PLUGIN_ZIP_PACKAGE_BYTES=24*1024*1024
internal const val PLUGIN_ASSET_FILE_BYTES=8*1024*1024
internal const val PLUGIN_ASSETS_TOTAL_BYTES=32*1024*1024
internal const val PLUGIN_ASSETS_MAX_FILES=120

internal data class DecodedPluginImport(
    val manifest: PluginManifest,
    val assets: Map<String, ByteArray> = emptyMap(),
    val fromZip: Boolean = false,
) {
    val totalAssetBytes: Long
        get() = assets.values.sumOf { it.size.toLong() }
}

private val ASSET_PATH_SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
private val IGNORED_ZIP_METADATA_FILES = setOf("readme.md", "readme.txt", "license", "license.txt")

private fun isZipMagic(bytes: ByteArray, length: Int = bytes.size): Boolean =
    length >= 4 &&
        bytes[0] == 0x50.toByte() &&
        bytes[1] == 0x4B.toByte() &&
        ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
            (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) ||
            (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte()))

internal fun validatePluginAssetPath(relPath: String): String {
    val trimmed = relPath.trim()
    if (trimmed.isEmpty() || trimmed.length > 160 || trimmed.startsWith('/') || trimmed.endsWith('/') ||
        '\\' in trimmed || ':' in trimmed || trimmed.any { it.isISOControl() }
    ) {
        throw PluginFormatException("静态资源路径无效，请仅使用相对路径与字母、数字、点、下划线或短横线。")
    }
    val segments = trimmed.split('/')
    if (segments.size > 4 || segments.any { it.isEmpty() || it == "." || it == ".." || it.contains("..") || !ASSET_PATH_SEGMENT.matches(it) }) {
        throw PluginFormatException("静态资源路径层级或名称不合法（最多 4 层目录，禁止 .. 或非法字符）。")
    }
    return segments.joinToString("/")
}

internal fun sanitizeWorkspaceAssetName(fileName: String, fallbackIndex: Int = 1): String {
    val base = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
    val dot = base.lastIndexOf('.')
    val rawStem = if (dot > 0) base.substring(0, dot) else base
    val rawExt = if (dot > 0 && dot < base.length - 1) base.substring(dot + 1) else ""
    val cleanExt = rawExt.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(10)
    val cleanStem = rawStem.map { ch ->
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch == '.') ch else '_'
    }.joinToString("").replace(Regex("\\.{2,}"), ".").trim('.', '_', '-')
        .let { if (it.isEmpty() || !it.first().isLetterOrDigit()) "asset_$fallbackIndex" else it }
    val maxStemLen = if (cleanExt.isEmpty()) 63 else (62 - cleanExt.length).coerceAtLeast(8)
    val stem = cleanStem.take(maxStemLen).trimEnd('.')
    val candidate = if (cleanExt.isEmpty()) stem else "$stem.$cleanExt"
    return validatePluginAssetPath(candidate)
}

internal fun suggestPluginCopyName(baseName: String, existingNames: Set<String>): String {
    val normalizedBase = baseName.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
        .let { if (it.isEmpty() || it.first() !in 'a'..'z') "plugin" else it }
        .take(40)
    val copyCandidate = "${normalizedBase.take(35)}_copy"
    if (copyCandidate !in existingNames) return copyCandidate
    for (index in 2..999) {
        val suffix = "_$index"
        val candidate = "${normalizedBase.take(40 - suffix.length)}$suffix"
        if (candidate !in existingNames) return candidate
    }
    error("plugin_name_exists")
}

internal fun pluginAssetMimeType(path: String): String {
    val ext = path.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "application/javascript"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "wasm" -> "application/wasm"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        else -> URLConnection.guessContentTypeFromName(path) ?: "application/octet-stream"
    }
}

internal fun decodePluginImport(input: InputStream): DecodedPluginImport {
    val header = ByteArray(4)
    var headerRead = 0
    while (headerRead < header.size) {
        val n = input.read(header, headerRead, header.size - headerRead)
        if (n < 0) break
        headerRead += n
    }
    val zip = isZipMagic(header, headerRead)
    val maxBytes = if (zip) PLUGIN_ZIP_PACKAGE_BYTES else PLUGIN_PACKAGE_BYTES
    val out = ByteArrayOutputStream()
    if (headerRead > 0) out.write(header, 0, headerRead)
    val buffer = ByteArray(8192)
    while (true) {
        val remaining = maxBytes - out.size()
        val toRead = minOf(buffer.size, remaining + 1)
        val n = input.read(buffer, 0, toRead)
        if (n < 0) break
        val total = out.size() + n
        if (total > maxBytes) {
            if (zip) {
                throw PluginFormatException("ZIP 插件包体积已超过上限 ${PLUGIN_ZIP_PACKAGE_BYTES / (1024 * 1024)} MiB，请精简静态资源后重试。")
            }
            throw PluginSizeLimitException(
                code = "plugin_package_size",
                field = "plugin_package",
                actualBytes = total,
                limitBytes = PLUGIN_PACKAGE_BYTES,
                atLeast = true,
            )
        }
        out.write(buffer, 0, n)
    }
    return decodePluginImport(out.toByteArray())
}

internal fun decodePluginImport(bytes: ByteArray): DecodedPluginImport =
    if (isZipMagic(bytes)) decodePluginZip(bytes)
    else DecodedPluginImport(manifest = decodePluginPackage(bytes), assets = emptyMap(), fromZip = false)

internal fun encodePluginZip(manifest: PluginManifest, assets: Map<String, ByteArray>): ByteArray {
    val manifestBytes = encodePluginPackage(manifest).toByteArray(Charsets.UTF_8)
    require(assets.size <= PLUGIN_ASSETS_MAX_FILES) { "plugin_files_full" }
    var totalAssetBytes = 0L
    val normalizedAssets = linkedMapOf<String, ByteArray>()
    assets.entries.sortedBy { it.key }.forEach { (rawPath, content) ->
        val safePath = validatePluginAssetPath(rawPath)
        require(content.size <= PLUGIN_ASSET_FILE_BYTES) { "plugin_file_size" }
        totalAssetBytes += content.size
        require(totalAssetBytes <= PLUGIN_ASSETS_TOTAL_BYTES) { "plugin_files_full" }
        normalizedAssets[safePath] = content
    }
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        zip.putNextEntry(ZipEntry("${manifest.name}.orbis-plugin.json"))
        zip.write(manifestBytes)
        zip.closeEntry()
        normalizedAssets.forEach { (relPath, content) ->
            zip.putNextEntry(ZipEntry("assets/$relPath"))
            zip.write(content)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

private fun decodePluginZip(bytes: ByteArray): DecodedPluginImport {
    if (bytes.size > PLUGIN_ZIP_PACKAGE_BYTES) {
        throw PluginFormatException("ZIP 插件包体积已超过上限 ${PLUGIN_ZIP_PACKAGE_BYTES / (1024 * 1024)} MiB，请精简静态资源后重试。")
    }
    val rawEntries = linkedMapOf<String, ByteArray>()
    var totalUncompressed = 0L
    var entryCount = 0
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            val buf = ByteArray(8192)
            while (true) {
                val entry = zip.nextEntry ?: break
                val rawName = entry.name
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                if (rawName.startsWith("__MACOSX/") || rawName.endsWith("/.DS_Store") ||
                    rawName == ".DS_Store" || rawName.endsWith("/Thumbs.db") || rawName == "Thumbs.db"
                ) {
                    zip.closeEntry()
                    continue
                }
                entryCount++
                if (entryCount > PLUGIN_ASSETS_MAX_FILES + 16) {
                    throw PluginFormatException("ZIP 插件包内文件数量超过上限（最多 $PLUGIN_ASSETS_MAX_FILES 个静态资源）。")
                }
                if (rawName.isBlank() || rawName.startsWith('/') || '\\' in rawName || ':' in rawName ||
                    rawName.any { it.isISOControl() }
                ) {
                    throw PluginFormatException("ZIP 插件包包含非法路径条目，已拒绝导入。")
                }
                val segments = rawName.split('/')
                if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
                    throw PluginFormatException("ZIP 插件包包含不安全的相对路径（..），已拒绝导入。")
                }
                val entryOut = ByteArrayOutputStream()
                while (true) {
                    val n = zip.read(buf)
                    if (n < 0) break
                    if (entryOut.size() + n > PLUGIN_ASSET_FILE_BYTES) {
                        throw PluginFormatException("ZIP 插件包内单个文件超过上限 ${PLUGIN_ASSET_FILE_BYTES / (1024 * 1024)} MiB，请压缩后重试。")
                    }
                    totalUncompressed += n
                    if (totalUncompressed > PLUGIN_ASSETS_TOTAL_BYTES) {
                        throw PluginFormatException("ZIP 插件包解压总体积超过上限 ${PLUGIN_ASSETS_TOTAL_BYTES / (1024 * 1024)} MiB，已停止导入。")
                    }
                    entryOut.write(buf, 0, n)
                }
                if (rawName in rawEntries) {
                    throw PluginFormatException("ZIP 插件包内存在重复条目：$rawName。")
                }
                rawEntries[rawName] = entryOut.toByteArray()
                zip.closeEntry()
            }
        }
    } catch (e: PluginFormatException) {
        throw e
    } catch (e: PluginSizeLimitException) {
        throw e
    } catch (_: Exception) {
        throw PluginFormatException("无法读取 ZIP 插件包，请确认压缩文件完整未损坏。")
    }
    if (rawEntries.isEmpty()) {
        throw PluginFormatException("ZIP 插件包为空，请在根目录放入 .orbis-plugin.json（或 manifest.json）。")
    }
    // Strip a single optional top-level wrapper folder when users zip a directory directly.
    val firstSegments = rawEntries.keys.mapNotNull { key ->
        val slash = key.indexOf('/')
        if (slash > 0) key.substring(0, slash) else null
    }
    val stripPrefix = if (firstSegments.size == rawEntries.size) {
        val uniqueTop = firstSegments.distinct()
        if (uniqueTop.size == 1 && uniqueTop.single() != "assets") "${uniqueTop.single()}/" else ""
    } else ""

    var manifestBytes: ByteArray? = null
    val assets = linkedMapOf<String, ByteArray>()
    rawEntries.forEach { (rawPath, content) ->
        val rel = if (stripPrefix.isNotEmpty()) rawPath.removePrefix(stripPrefix) else rawPath
        when {
            '/' !in rel && (rel.endsWith(".orbis-plugin.json") || rel == "manifest.json") -> {
                if (manifestBytes != null) {
                    throw PluginFormatException("ZIP 插件包根目录只能包含一个 .orbis-plugin.json（或 manifest.json）清单文件。")
                }
                manifestBytes = content
            }
            rel.startsWith("assets/") -> {
                val assetRel = validatePluginAssetPath(rel.removePrefix("assets/"))
                if (assetRel in assets) {
                    throw PluginFormatException("ZIP 插件包内存在重复的静态资源：$assetRel。")
                }
                if (assets.size >= PLUGIN_ASSETS_MAX_FILES) {
                    throw PluginFormatException("ZIP 插件包静态资源数量超过上限（最多 $PLUGIN_ASSETS_MAX_FILES 个）。")
                }
                assets[assetRel] = content
            }
            '/' !in rel && rel.lowercase() in IGNORED_ZIP_METADATA_FILES -> Unit
            else -> throw PluginFormatException("ZIP 插件包包含未支持的条目，请将清单放在根目录（.orbis-plugin.json 或 manifest.json），静态资源放在 assets/ 目录内。")
        }
    }
    val rawManifest = manifestBytes
        ?: throw PluginFormatException("ZIP 插件包缺少清单文件，请在根目录放入 .orbis-plugin.json（或 manifest.json）。")
    val manifest = decodePluginPackage(rawManifest)
    return DecodedPluginImport(manifest = manifest, assets = assets, fromZip = true)
}
internal fun readPluginPackageBytes(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val remaining = PLUGIN_PACKAGE_BYTES - out.size()
        val toRead = minOf(buffer.size, remaining + 1)
        val n = input.read(buffer, 0, toRead)
        if (n < 0) break
        val total = out.size() + n
        if (total > PLUGIN_PACKAGE_BYTES) {
            throw PluginSizeLimitException(
                code = "plugin_package_size",
                field = "plugin_package",
                actualBytes = total,
                limitBytes = PLUGIN_PACKAGE_BYTES,
                atLeast = true,
            )
        }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
internal fun encodePluginPackage(manifest: PluginManifest): String {
    manifest.validate()
    val encoded = pluginJson.encodeToString(PluginPackage(manifest = manifest))
    val encodedBytes = encoded.toByteArray(Charsets.UTF_8).size
    if (encodedBytes > PLUGIN_PACKAGE_BYTES) {
        throw PluginSizeLimitException(
            code = "plugin_package_size",
            field = "plugin_package",
            actualBytes = encodedBytes,
            limitBytes = PLUGIN_PACKAGE_BYTES,
        )
    }
    return encoded
}
internal fun decodePluginPackage(input: InputStream): PluginManifest =
    decodePluginPackage(readPluginPackageBytes(input))
internal fun decodePluginPackage(bytes: ByteArray): PluginManifest {
    if (bytes.size > PLUGIN_PACKAGE_BYTES) {
        throw PluginSizeLimitException(
            code = "plugin_package_size",
            field = "plugin_package",
            actualBytes = bytes.size,
            limitBytes = PLUGIN_PACKAGE_BYTES,
        )
    }
    val text = bytes.toString(Charsets.UTF_8)
    val pack = try {
        pluginJson.decodeFromString<PluginPackage>(text)
    } catch (_: IllegalArgumentException) {
        throw pluginPackageDecodeError(text)
    }
    if (pack.format != "orbis-plugin") throw PluginFormatException("format 请填写字符串 \"orbis-plugin\"。")
    if (pack.version != 1) throw PluginFormatException("version 请填写整数 1。")
    pack.manifest.validate()
    return pack.manifest
}

internal class PluginFormatException(val explanation: String) : IllegalArgumentException("plugin_package_invalid")

internal fun decodeProposedManifest(raw: JsonElement): PluginManifest = try {
    pluginJson.decodeFromJsonElement<PluginManifest>(raw)
} catch (_: IllegalArgumentException) {
    throw PluginFormatException(pluginFieldError(raw, PluginManifest.serializer().descriptor, "manifest")
        ?: "请核对 manifest 的 JSON 格式。")
}

// Keep the existing decoders authoritative. Only inspect the structure on failure, never echo values or parser input.
@OptIn(ExperimentalSerializationApi::class)
private fun pluginPackageDecodeError(text: String): PluginFormatException {
    val raw = try {
        pluginJson.parseToJsonElement(text)
    } catch (e: IllegalArgumentException) {
        val position = (e as? JsonDecodingException)?.offset?.takeIf { it >= 0 }
            ?.let { "，请检查第 ${it + 1} 个字符附近" }.orEmpty()
        return PluginFormatException("插件包 JSON 语法有误$position。")
    }
    return PluginFormatException(pluginFieldError(raw, PluginPackage.serializer().descriptor, "")
        ?: pluginErrorText("plugin_package_invalid"))
}

private val pluginFieldName = Regex("[\\p{L}_$][\\p{L}\\p{N}_$-]{0,63}")

private fun pluginFieldError(value: JsonElement, schema: SerialDescriptor, path: String): String? {
    if (value === JsonNull && schema.isNullable) return null
    val label = path.ifEmpty { "插件包顶层" }
    fun child(key: String) = if (path.isEmpty()) key else "$path.$key"
    fun typeError(expected: String): String {
        val actual = when (value) {
            JsonNull -> "null"
            is JsonObject -> "对象"
            is JsonArray -> "数组"
            is JsonPrimitive -> if (value.isString) "字符串" else if (value.booleanOrNull != null) "布尔值" else "数字"
        }
        return "$label 应为$expected，当前为$actual。"
    }
    when (schema.kind) {
        StructureKind.CLASS -> {
            if (value !is JsonObject) return typeError("对象")
            val fields = schema.elementNames.toList()
            value.keys.firstOrNull { it !in fields }?.let { key ->
                val field = if (key.matches(pluginFieldName)) child(key) else "$label 的第 ${value.keys.indexOf(key) + 1} 个字段"
                val hint = if (field == "manifest.description") "摘要用 summary，详细说明用 introduction。" else ""
                return "未知字段 $field。$hint$label 支持 ${fields.joinToString("、")}。"
            }
            fields.forEachIndexed { index, key ->
                val item = value[key]
                if (item != null) {
                    pluginFieldError(item, schema.getElementDescriptor(index), child(key))?.let { return it }
                } else if (!schema.isElementOptional(index)) return "请补充必填字段 ${child(key)}。"
            }
        }
        StructureKind.LIST -> {
            if (value !is JsonArray) return typeError("数组")
            value.forEachIndexed { index, item ->
                pluginFieldError(item, schema.getElementDescriptor(0), "$path[$index]")?.let { return it }
            }
        }
        StructureKind.MAP -> {
            if (value !is JsonObject) return typeError("对象")
            if (schema != JsonObject.serializer().descriptor) value.forEach { (key, item) ->
                val field = if (key.matches(pluginFieldName)) child(key) else "$path 的值"
                pluginFieldError(item, schema.getElementDescriptor(1), field)?.let { return it }
            }
        }
        PrimitiveKind.STRING -> if (value !is JsonPrimitive || !value.isString) return typeError("字符串")
        PrimitiveKind.INT -> if ((value as? JsonPrimitive)?.intOrNull == null) return typeError(if (path == "version") "整数 1" else "整数")
        PrimitiveKind.BOOLEAN -> if ((value as? JsonPrimitive)?.booleanOrNull == null) return typeError("布尔值")
        else -> Unit
    }
    return null
}
