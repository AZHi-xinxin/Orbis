package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Portable code only; never export local data, grants, usage, jobs or conversation bindings. */
@Serializable internal data class PluginPackage(val format: String="orbis-plugin", val version: Int=1, val manifest: PluginManifest)
internal const val PLUGIN_PACKAGE_BYTES=384*1024
internal fun encodePluginPackage(manifest: PluginManifest): String {
    manifest.validate()
    return pluginJson.encodeToString(PluginPackage(manifest=manifest)).also {
        require(it.toByteArray().size<=PLUGIN_PACKAGE_BYTES) { "plugin_request_size" }
    }
}
internal fun decodePluginPackage(bytes: ByteArray): PluginManifest {
    require(bytes.size<=PLUGIN_PACKAGE_BYTES) { "plugin_request_size" }
    val pack=pluginJson.decodeFromString<PluginPackage>(bytes.toString(Charsets.UTF_8))
    require(pack.format=="orbis-plugin" && pack.version==1) { "plugin_package_invalid" }
    pack.manifest.validate()
    return pack.manifest
}
