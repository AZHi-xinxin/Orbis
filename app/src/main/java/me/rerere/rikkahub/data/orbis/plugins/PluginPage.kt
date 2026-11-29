package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class PluginPage(
    val title: String = "", val description: String = "",
    val fields: List<String> = emptyList(),
    val actions: List<PluginPageAction> = listOf(PluginPageAction()),
) {
    fun validate(schema: JsonObject) {
        val properties=schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        require(fields.distinct()==fields &&
            fields.all { it in properties } && actions.isNotEmpty() && actions.map { it.id }.distinct().size==actions.size) { "plugin_page_invalid" }
        actions.forEach { action ->
            require(action.id.matches(Regex("[a-z][a-z0-9_]{0,39}")) && action.label.isNotBlank() &&
                action.arguments.toString().toByteArray().size<=16*1024) { "plugin_page_invalid" }
        }
    }
}
@Serializable internal data class PluginPageAction(val id: String="run", val label: String="运行",
    val arguments: JsonObject=JsonObject(emptyMap()))

internal fun pluginPageArguments(schema: JsonObject, values: Map<String,String>, action: PluginPageAction): JsonObject {
    val properties=schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val result=buildJsonObject {
        values.forEach { (key,value) ->
            val field=properties[key] as? JsonObject ?: JsonObject(emptyMap())
            if(value.isNotEmpty() || pluginSchemaType(field)=="string") {
                put(key,when(pluginSchemaType(field)) {
                    "boolean" -> JsonPrimitive(value.toBooleanStrictOrNull() ?: error("plugin_arguments_invalid"))
                    "integer", "number", "array", "object" -> runCatching { pluginJson.parseToJsonElement(value) }.getOrElse { error("plugin_arguments_invalid") }
                    "string" -> if(value=="null" && (field["type"] as? JsonArray)?.contains(JsonPrimitive("null"))==true) JsonNull else JsonPrimitive(value)
                    else -> runCatching { pluginJson.parseToJsonElement(value) }.getOrElse { JsonPrimitive(value) }
                })
            }
        }
        action.arguments.forEach { (key,value) -> put(key,value) }
    }
    PluginSchema.validateArguments(schema,result)
    return result
}
