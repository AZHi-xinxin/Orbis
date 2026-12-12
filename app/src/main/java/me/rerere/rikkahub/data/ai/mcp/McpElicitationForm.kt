package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

private const val MAX_FIELDS = 32
private const val MAX_OPTIONS = 128
private const val MAX_INPUT_LENGTH = 4096
private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]{1,3})?")
private val DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val DATE_TIME = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]+)?([Zz]|[+-][0-9]{2}:[0-9]{2})")
private val EMAIL_LOCAL = Regex("[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*")
private val FORMATS = setOf("email", "uri", "date", "date-time")

enum class McpElicitationFieldKind { STRING, NUMBER, INTEGER, BOOLEAN, SINGLE_SELECT, MULTI_SELECT }

data class McpElicitationOption(val value: String, val title: String = value)

data class McpElicitationField(
    val name: String,
    val title: String,
    val description: String?,
    val required: Boolean,
    val kind: McpElicitationFieldKind,
    val options: List<McpElicitationOption> = emptyList(),
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val format: String? = null,
    val minimum: BigDecimal? = null,
    val maximum: BigDecimal? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val defaultValue: JsonElement? = null,
)

data class McpElicitationForm(
    val fields: List<McpElicitationField>,
    val title: String? = null,
    val description: String? = null,
)

/** The finite, flat schema subset defined for MCP form elicitation. */
fun parseMcpElicitationForm(schema: JsonObject): McpElicitationForm {
    schema.onlyKeys(setOf("\$schema", "type", "title", "description", "properties", "required", "additionalProperties"))
    require(schema.text("type") == "object") { "表单必须是对象" }
    schema.text("\$schema", 2048)
    schema["additionalProperties"]?.let {
        require(it is JsonPrimitive && !it.isString && it.booleanOrNull == false) { "表单不支持额外字段" }
    }
    val properties = schema["properties"]?.let {
        require(it is JsonObject) { "表单字段必须是对象" }
        it
    } ?: JsonObject(emptyMap())
    require(properties.size <= MAX_FIELDS) { "表单字段不能超过 $MAX_FIELDS 项" }
    val required = schema["required"]?.let { value ->
        require(value is JsonArray && value.size <= MAX_FIELDS) { "必填字段列表无效" }
        value.map { it.stringValue(128) }.also {
            require(it.distinct().size == it.size && properties.keys.containsAll(it)) { "必填字段必须存在且不能重复" }
        }.toSet()
    } ?: emptySet()

    val fields = properties.map { (name, value) ->
        require(name.isNotBlank() && name.length <= 128) { "字段名称无效" }
        require(value is JsonObject) { "字段定义必须是对象" }
        parseField(name, value, name in required)
    }
    require(fields.sumOf { it.options.size } <= MAX_OPTIONS) { "表单选项总数不能超过 $MAX_OPTIONS 项" }
    return McpElicitationForm(fields, schema.text("title", 256), schema.text("description", 4096))
}

private fun parseField(name: String, schema: JsonObject, required: Boolean): McpElicitationField {
    val common = setOf("type", "title", "description", "default")
    val type = schema.text("type")
    val extra = when (type) {
        "string" -> setOf("minLength", "maxLength", "format", "enum", "enumNames", "oneOf")
        "number", "integer" -> setOf("minimum", "maximum")
        "boolean" -> emptySet()
        "array" -> setOf("items", "minItems", "maxItems")
        else -> throw IllegalArgumentException("不支持的表单字段类型")
    }
    schema.onlyKeys(common + extra)
    val options = when (type) {
        "string" -> parseOptions(schema, "oneOf", allowAbsent = true)
        "array" -> {
            val items = schema["items"] as? JsonObject ?: throw IllegalArgumentException("多选项定义无效")
            items.onlyKeys(setOf("type", "enum", "anyOf"))
            items.text("type")?.let { require(it == "string") { "多选项必须是字符串" } }
            parseOptions(items, "anyOf", allowAbsent = false)
        }
        else -> emptyList()
    }
    val kind = when (type) {
        "string" -> if (options.isEmpty()) McpElicitationFieldKind.STRING else McpElicitationFieldKind.SINGLE_SELECT
        "number" -> McpElicitationFieldKind.NUMBER
        "integer" -> McpElicitationFieldKind.INTEGER
        "boolean" -> McpElicitationFieldKind.BOOLEAN
        else -> McpElicitationFieldKind.MULTI_SELECT
    }
    val field = McpElicitationField(
        name = name,
        title = schema.text("title", 256) ?: name,
        description = schema.text("description", 4096),
        required = required,
        kind = kind,
        options = options,
        minLength = schema.nonNegativeInt("minLength", MAX_INPUT_LENGTH),
        maxLength = schema.nonNegativeInt("maxLength", MAX_INPUT_LENGTH),
        format = schema.text("format")?.also { require(it in FORMATS) { "不支持的字段格式" } },
        minimum = schema.number("minimum"),
        maximum = schema.number("maximum"),
        minItems = schema.nonNegativeInt("minItems", MAX_OPTIONS),
        maxItems = schema.nonNegativeInt("maxItems", MAX_OPTIONS),
        defaultValue = schema["default"],
    )
    require(field.minLength == null || field.maxLength == null || field.minLength <= field.maxLength) { "字符串长度范围无效" }
    require(field.minimum == null || field.maximum == null || field.minimum <= field.maximum) { "数字范围无效" }
    require(field.minItems == null || field.maxItems == null || field.minItems <= field.maxItems) { "多选数量范围无效" }
    require(field.minItems == null || field.minItems <= options.size) { "多选下限超过可选项数" }
    field.defaultValue?.let { require(validateFieldValue(field, it) == null) { "默认值不符合字段约束" } }
    if (kind == McpElicitationFieldKind.SINGLE_SELECT) {
        require(options.all { validateString(field, it.value) == null }) { "选项值不符合字段约束" }
    }
    return field
}

private fun parseOptions(schema: JsonObject, titledKey: String, allowAbsent: Boolean): List<McpElicitationOption> {
    val plain = schema["enum"]
    val titled = schema[titledKey]
    require(plain == null || titled == null) { "不能同时声明多种枚举" }
    require(schema["enumNames"] == null || plain != null) { "枚举标题缺少对应选项" }
    val options = when {
        plain != null -> {
            require(plain is JsonArray && plain.size in 1..MAX_OPTIONS) { "枚举数量无效" }
            val labels = schema["enumNames"]?.let {
                require(it is JsonArray && it.size == plain.size) { "枚举标题数量不匹配" }
                it.map { label -> label.stringValue(256) }
            }
            plain.mapIndexed { index, item ->
                val value = item.stringValue(256)
                McpElicitationOption(value, labels?.get(index) ?: value)
            }
        }
        titled != null -> {
            require(titled is JsonArray && titled.size in 1..MAX_OPTIONS) { "枚举数量无效" }
            titled.map { item ->
                require(item is JsonObject) { "枚举定义无效" }
                item.onlyKeys(setOf("const", "title"))
                val value = item["const"]?.stringValue(256) ?: throw IllegalArgumentException("枚举缺少值")
                McpElicitationOption(value, item.text("title", 256) ?: value)
            }
        }
        allowAbsent -> emptyList()
        else -> throw IllegalArgumentException("多选字段缺少枚举")
    }
    require(options.map { it.value }.distinct().size == options.size) { "枚举值不能重复" }
    return options
}

/** Returns errors by field name; unknown submitted fields are errors too. */
fun validateMcpElicitationForm(form: McpElicitationForm, content: JsonObject): Map<String, String> = buildMap {
    val names = form.fields.mapTo(mutableSetOf()) { it.name }
    content.keys.filterNot { it in names }.forEach { put(it, "包含未请求的字段") }
    form.fields.forEach { field ->
        val value = content[field.name]
        if (value == null) {
            if (field.required) put(field.name, "请填写此项")
        } else {
            validateFieldValue(field, value)?.let { put(field.name, it) }
        }
    }
}

private fun validateFieldValue(field: McpElicitationField, value: JsonElement): String? {
    if (value == JsonNull) return "此项不能为 null"
    return when (field.kind) {
        McpElicitationFieldKind.STRING, McpElicitationFieldKind.SINGLE_SELECT -> {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return "请输入文字"
            validateString(field, text) ?: if (field.options.isNotEmpty() && field.options.none { it.value == text }) "请选择列表中的值" else null
        }
        McpElicitationFieldKind.NUMBER, McpElicitationFieldKind.INTEGER -> {
            val number = parseNumber(value) ?: return "请输入有效数字"
            when {
                field.kind == McpElicitationFieldKind.INTEGER && number.stripTrailingZeros().scale() > 0 -> "请输入整数"
                field.minimum != null && number < field.minimum -> "数值不能小于 " + field.minimum.toPlainString()
                field.maximum != null && number > field.maximum -> "数值不能大于 " + field.maximum.toPlainString()
                else -> null
            }
        }
        McpElicitationFieldKind.BOOLEAN -> if (value is JsonPrimitive && !value.isString && value.booleanOrNull != null) null else "请选择是或否"
        McpElicitationFieldKind.MULTI_SELECT -> {
            val values = value as? JsonArray ?: return "请选择列表中的值"
            if (values.size > MAX_OPTIONS) return "选择项过多"
            val selected = values.map { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return "选项必须是文字" }
            when {
                selected.distinct().size != selected.size -> "选项不能重复"
                selected.any { item -> field.options.none { it.value == item } } -> "包含未提供的选项"
                field.minItems != null && selected.size < field.minItems -> "请至少选择 " + field.minItems + " 项"
                field.maxItems != null && selected.size > field.maxItems -> "最多选择 " + field.maxItems + " 项"
                else -> null
            }
        }
    }
}

private fun validateString(field: McpElicitationField, value: String): String? {
    val length = value.codePointCount(0, value.length)
    return when {
        length > MAX_INPUT_LENGTH -> "输入内容过长"
        field.minLength != null && length < field.minLength -> "请至少输入 " + field.minLength + " 个字符"
        field.maxLength != null && length > field.maxLength -> "最多输入 " + field.maxLength + " 个字符"
        field.format != null && !matchesFormat(field.format, value) -> when (field.format) {
            "email" -> "请输入有效邮箱地址"
            "uri" -> "请输入包含协议的完整地址"
            "date" -> "请输入有效日期（YYYY-MM-DD）"
            else -> "请输入含时区的日期时间（YYYY-MM-DDTHH:mm:ssZ）"
        }
        else -> null
    }
}

private fun matchesFormat(format: String, value: String): Boolean = when (format) {
    "email" -> {
        val at = value.lastIndexOf('@')
        val local = value.substring(0, at.coerceAtLeast(0))
        val domain = value.substring((at + 1).coerceAtLeast(0))
        at > 0 && value.length <= 254 && local.length <= 64 && EMAIL_LOCAL.matches(local) &&
            domain.isNotEmpty() && domain.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            }
    }
    "uri" -> runCatching { URI(value).let { it.isAbsolute && !it.schemeSpecificPart.isNullOrEmpty() } }.getOrDefault(false)
    "date" -> DATE.matches(value) && runCatching { LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE) }.isSuccess
    "date-time" -> DATE_TIME.matches(value) && runCatching {
        OffsetDateTime.parse(value.uppercase(), DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }.isSuccess
    else -> false
}

private fun parseNumber(value: JsonElement): BigDecimal? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString || primitive.content.length > 128 || !NUMBER.matches(primitive.content)) return null
    return primitive.content.toBigDecimalOrNull()
}

private fun JsonObject.onlyKeys(allowed: Set<String>) {
    require(keys.all { it in allowed }) { "表单包含不支持的约束" }
}

private fun JsonElement.stringValue(maxLength: Int): String {
    require(this is JsonPrimitive && isString && content.length <= maxLength) { "文字定义无效或过长" }
    return content
}

private fun JsonObject.text(key: String, maxLength: Int = 256): String? = get(key)?.stringValue(maxLength)

private fun JsonObject.nonNegativeInt(key: String, max: Int): Int? = get(key)?.let {
    val value = (it as? JsonPrimitive)?.takeUnless { primitive -> primitive.isString }?.intOrNull
    require(value != null && value in 0..max) { "字段约束超出支持范围" }
    value
}

private fun JsonObject.number(key: String): BigDecimal? = get(key)?.let {
    parseNumber(it) ?: throw IllegalArgumentException("数字边界无效")
}
