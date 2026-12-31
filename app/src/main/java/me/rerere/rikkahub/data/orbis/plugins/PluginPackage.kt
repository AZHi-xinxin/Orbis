package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Portable code only; never export local data, grants, usage, jobs or conversation bindings. */
@Serializable internal data class PluginPackage(val format: String="orbis-plugin", val version: Int=1, val manifest: PluginManifest)
internal const val PLUGIN_PACKAGE_BYTES=384*1024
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
    val pack=pluginJson.decodeFromString<PluginPackage>(bytes.toString(Charsets.UTF_8))
    require(pack.format=="orbis-plugin" && pack.version==1) { "plugin_package_invalid" }
    pack.manifest.validate()
    return pack.manifest
}
