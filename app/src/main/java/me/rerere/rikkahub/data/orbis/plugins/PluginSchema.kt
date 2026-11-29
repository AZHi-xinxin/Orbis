package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*

/** Schema describes the author's arguments, not a host permission boundary.
 * Unknown annotations/constraints remain available to the model and plugin code.
 */
internal object PluginSchema {
    fun validateSchema(schema: JsonObject) {
        val type = schema["type"]
        require(type == null || type == JsonPrimitive("object") || type is JsonArray && JsonPrimitive("object") in type) {
            "plugin_schema_object_required"
        }
    }
    fun validateArguments(schema: JsonObject, value: JsonElement) {
        require(value.toString().toByteArray().size <= 64 * 1024) { "plugin_arguments_invalid" }
        require(matches(schema, value, 0)) { "plugin_arguments_invalid" }
    }
    private fun matches(s: JsonObject, value: JsonElement, depth: Int): Boolean {
        if (depth > 128) return false
        if (s["enum"] is JsonArray && value !in s["enum"]!!.jsonArray) return false
        fun range(n: Double, low: String, high: String) = n.isFinite() &&
            (s[low]?.jsonPrimitive?.doubleOrNull?.let { n >= it } ?: true) &&
            (s[high]?.jsonPrimitive?.doubleOrNull?.let { n <= it } ?: true)
        if (s["const"] != null && s["const"] != value) return false
        val choices = s["type"] as? JsonArray
        if (choices != null) return choices.any { matches(JsonObject(s + ("type" to it)), value, depth + 1) }
        fun alternatives(key: String) = (s[key] as? JsonArray)?.mapNotNull { it as? JsonObject }
        alternatives("allOf")?.let { if (!it.all { child -> matches(child, value, depth + 1) }) return false }
        alternatives("anyOf")?.let { if (!it.any { child -> matches(child, value, depth + 1) }) return false }
        alternatives("oneOf")?.let { if (it.count { child -> matches(child, value, depth + 1) } != 1) return false }
        return when (pluginSchemaType(s)) {
            "object" -> value is JsonObject && run {
                val props = s["properties"] as? JsonObject ?: JsonObject(emptyMap())
                (s["required"] as? JsonArray).orEmpty().all { it.jsonPrimitive.content in value } &&
                    (s["additionalProperties"] != JsonPrimitive(false) || value.keys.all { it in props }) &&
                    props.all { (k,v) -> k !in value || (if (v is JsonObject) matches(v, value.getValue(k), depth + 1) else v != JsonPrimitive(false)) }
            }
            "array" -> value is JsonArray && range(value.size.toDouble(), "minItems", "maxItems") &&
                ((s["items"] as? JsonObject)?.let { item -> value.all { matches(item,it,depth+1) } } ?: true)
            "string" -> value is JsonPrimitive && value.isString && range(value.content.length.toDouble(), "minLength", "maxLength")
            "number", "integer" -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.let {
                range(it,"minimum","maximum") && (s["type"]!!.jsonPrimitive.content != "integer" || it % 1.0 == 0.0)
            } == true
            "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
            "null" -> value == JsonNull
            else -> true
        }
    }
}

internal fun pluginSchemaType(schema: JsonObject): String? = when (val type = schema["type"]) {
    is JsonPrimitive -> type.contentOrNull
    is JsonArray -> type.filterIsInstance<JsonPrimitive>().firstOrNull { it.content != "null" }?.contentOrNull
    else -> if (schema["properties"] is JsonObject || schema["required"] is JsonArray) "object" else null
}
