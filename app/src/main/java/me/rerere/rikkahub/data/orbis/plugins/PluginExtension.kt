package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class PluginToolDefinition(val name: String, val description: String,
    val code: String, val parameters: JsonObject=buildJsonObject {put("type","object");put("properties",JsonObject(emptyMap()))},
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val humanOnly: Boolean = false) {
    fun validate() {
        require(name.matches(Regex("[a-z][a-z0-9_]{0,39}")) && description.isNotBlank()) {"plugin_tool_invalid"}
        require(code.isNotBlank() && code.toByteArray().size<=PLUGIN_CODE_BYTES) {"plugin_code_size"}
        PluginSchema.validateSchema(parameters)
    }
}
@Serializable internal data class PluginEventHandler(val event: String, val code: String, val intervalSeconds: Int=60) {
    fun validate() {
        require(event.matches(Regex("[a-z][a-z0-9_.-]{0,79}")) && code.isNotBlank() && code.toByteArray().size<=PLUGIN_CODE_BYTES) {"plugin_event_invalid"}
        require(intervalSeconds in 1..31_536_000) {"plugin_event_interval_invalid"}
    }
}
internal fun pluginPermissionGranted(permission: String, declared: Collection<String>, granted: Collection<String>) =
    (permission in declared || "all" in declared) && (permission in granted || "all" in granted)

internal fun pluginToolName(entry: PluginEntry, tool: PluginToolDefinition): String {
    val suffix=java.security.MessageDigest.getInstance("SHA-256").digest("${entry.id}/${tool.name}".toByteArray())
        .take(5).joinToString("") {"%02x".format(it)}
    return "orbis_plugin_${entry.active()?.body?.name?.take(16) ?: entry.latest().body.name.take(16)}_${tool.name.take(20)}_$suffix"
}
