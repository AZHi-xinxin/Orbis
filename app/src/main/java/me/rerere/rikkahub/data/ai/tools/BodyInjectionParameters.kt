package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.body.BodyInjectionConfig
import me.rerere.rikkahub.data.orbis.body.BodyInjectionRule
import me.rerere.rikkahub.data.orbis.body.BodyRules

/** Paths and expected types below come from the schema, never from submitted values or unknown keys. */
internal class BodyInjectionParametersError(
    val path: String,
    val expected: String,
    val issue: String,
    val allowedFields: List<String> = emptyList(),
) : IllegalArgumentException("body_parameters_invalid") {
    fun toJson() = buildJsonObject {
        put("path", path); put("expected", expected); put("issue", issue)
        if (allowedFields.isNotEmpty()) put("allowed_fields", JsonArray(allowedFields.map(::JsonPrimitive)))
    }

    fun userMessage(): String {
        val type = when (expected) {
            "object" -> "对象"; "array" -> "数组"; "string" -> "字符串"
            "boolean" -> "布尔值"; "number_or_null" -> "数字或null"; else -> "规则结构"
        }
        return when (issue) {
            "unknown_field" -> "$path 支持字段：${allowedFields.joinToString("、")}。"
            "missing" -> "$path 为必填字段，类型为$type。"
            else -> "$path 需要$type。"
        }
    }
}

internal fun decodeBodyInjectionConfig(value: JsonElement?): BodyInjectionConfig {
    val obj = injectionObject(value, "injection", listOf("enabled", "rules", "visibleToHuman"))
    obj["enabled"]?.let { injectionPrimitive(it, "injection.enabled", "boolean") }
    obj["visibleToHuman"]?.let { injectionPrimitive(it, "injection.visibleToHuman", "boolean") }
    obj["rules"]?.let { rules ->
        injectionArray(rules, "injection.rules").forEachIndexed { index, rule ->
            validateInjectionRule(rule, "injection.rules[$index]")
        }
    }
    return try { BodyRules.json.decodeFromJsonElement<BodyInjectionConfig>(obj) }
    catch (_: SerializationException) { throw BodyInjectionParametersError("injection", "object", "invalid_structure") }
}

internal fun decodeBodyInjectionRule(value: JsonElement?): BodyInjectionRule {
    val obj = validateInjectionRule(value, "rule")
    return try { BodyRules.json.decodeFromJsonElement<BodyInjectionRule>(obj) }
    catch (_: SerializationException) { throw BodyInjectionParametersError("rule", "object", "invalid_structure") }
}

private fun validateInjectionRule(value: JsonElement?, path: String): JsonObject {
    val obj = injectionObject(value, path, listOf("id", "conditions", "text", "description"))
    for (name in listOf("id", "text")) injectionPrimitive(obj[name], "$path.$name", "string")
    obj["description"]?.let { injectionPrimitive(it, "$path.description", "string") }
    injectionArray(obj["conditions"], "$path.conditions").forEachIndexed { index, condition ->
        val conditionPath = "$path.conditions[$index]"
        val fields = injectionObject(condition, conditionPath, listOf("dimension", "op", "value", "min", "max"))
        for (name in listOf("dimension", "op")) injectionPrimitive(fields[name], "$conditionPath.$name", "string")
        for (name in listOf("value", "min", "max")) fields[name]?.let {
            injectionPrimitive(it, "$conditionPath.$name", "number_or_null")
        }
    }
    return obj
}

private fun injectionObject(value: JsonElement?, path: String, allowed: List<String>): JsonObject {
    val obj = value as? JsonObject ?: throw BodyInjectionParametersError(path, "object", if (value == null) "missing" else "wrong_type")
    if (obj.keys.any { it !in allowed }) throw BodyInjectionParametersError(path, "object", "unknown_field", allowed)
    return obj
}

private fun injectionArray(value: JsonElement?, path: String): JsonArray = value as? JsonArray
    ?: throw BodyInjectionParametersError(path, "array", if (value == null) "missing" else "wrong_type")

private fun injectionPrimitive(value: JsonElement?, path: String, expected: String) {
    val primitive = value as? JsonPrimitive
    val valid = when (expected) {
        "string" -> primitive?.isString == true
        "boolean" -> primitive != null && !primitive.isString && primitive.booleanOrNull != null
        "number_or_null" -> value == JsonNull || primitive != null && !primitive.isString && primitive.doubleOrNull != null
        else -> false
    }
    if (!valid) throw BodyInjectionParametersError(path, expected, if (value == null) "missing" else "wrong_type")
    if (expected == "number_or_null" && value != JsonNull) {
        require(primitive!!.double.isFinite()) { "body_injection_nonfinite" }
    }
}
