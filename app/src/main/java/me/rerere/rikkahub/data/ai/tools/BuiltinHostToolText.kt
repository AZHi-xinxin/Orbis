package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.HostToolTextSource
import me.rerere.ai.core.Tool
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.community.communityLocalUserTemplate
import me.rerere.rikkahub.data.orbis.community.COMMUNITY_PUBLIC_PRIVACY_NOTICE

/** Literal UI names and references to a class of people are not the current person's address. */
private val unchangedHostTerms = listOf(
    "人类思考链", "人类记录", "人类日记录", "人类原创市场", "普通人类常用词",
    "其他人类", "其它人类", "所有人类", "多个人类", "人类玩家", "人类管理员", "人类成员",
    "三位人类", "3位人类", "三个不同人类", "3个不同人类", "至少3个人类", "至少三个人类",
    "用户名", "用户级", "其他用户", "其它用户", "所有用户", "多个用户", "多位用户",
    "普通用户", "系统用户", "新用户", "公开版用户", "第三方用户", "用户manager", "用户/个人资料",
)

// Longest exact role/category or owner phrase wins. All replacement consumes canonical input once.
private val hostAddressTokens = Regex((unchangedHostTerms + fixedOwnerUserPhrases + "人类")
    .distinct().sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })

/** Only for audited, fixed built-in prose. Never use this on a returned value or assembled user data. */
internal fun hostToolTemplate(text: String, address: HostUserAddress): String {
    if (address.value.isEmpty()) return text
    return hostAddressTokens.replace(text) { match -> when {
        match.value in unchangedHostTerms -> match.value
        match.value == "人类" -> address.human
        else -> match.value.replace("用户", address.user)
    } }
}

/** The factory calls this only after source classification and canonical approval binding. */
internal fun markBuiltinToolText(tool: Tool, address: HostUserAddress): Tool =
    projectBuiltinToolAddress(tool.copy(hostTextSource = tool.hostTextSource ?: HostToolTextSource(tool.description, tool.parameters(), address)), address)

internal fun builtinDescriptionForAddress(name: String, canonical: String, address: HostUserAddress): String =
    if (name == "orbis_community") communityLocalUserTemplate(canonical, address) else hostToolTemplate(canonical, address)

/** Safe after approval restoration: unmarked external tools are untouched; rendering is idempotent. */
internal fun projectBuiltinToolAddress(tool: Tool, address: HostUserAddress): Tool {
    val source = tool.hostTextSource ?: return tool
    val render: (String, HostUserAddress) -> String = if (tool.name == "orbis_community") ::communityLocalUserTemplate else ::hostToolTemplate
    val schema = source.parameters?.let { renderHostSchema(it, address, render) }
    return tool.copy(description = render(source.description, address),
        parameters = { schema },
        systemPrompt = if (tool.name == "orbis_community") { _, _ -> communityLocalUserTemplate(COMMUNITY_PUBLIC_PRIVACY_NOTICE, address) } else tool.systemPrompt,
        hostTextSource = source.copy(address = address))
}

/** Schema structure only: examples, enum, const, default and arbitrary object data are opaque. */
internal fun renderHostSchema(schema: InputSchema, address: HostUserAddress,
    render: (String, HostUserAddress) -> String = ::hostToolTemplate): InputSchema = when (schema) {
    is InputSchema.Obj -> schema.copy(
        properties = JsonObject(schema.properties.mapValues { (_, value) -> renderSchemaNode(value, address, render) }),
        defs = schema.defs?.let { JsonObject(it.mapValues { (_, value) -> renderSchemaNode(value, address, render) }) },
    )
}

private fun renderSchemaNode(value: JsonElement, address: HostUserAddress, render: (String, HostUserAddress) -> String): JsonElement {
    val node = value as? JsonObject ?: return value
    return JsonObject(node.mapValues { (key, child) -> when (key) {
        "description" -> if (child is JsonPrimitive && child.isString) JsonPrimitive(render(child.content, address)) else child
        "properties", "\$defs", "definitions", "patternProperties", "dependentSchemas" -> (child as? JsonObject)?.let {
            JsonObject(it.mapValues { (_, property) -> renderSchemaNode(property, address, render) })
        } ?: child
        "items", "additionalProperties", "contains", "not", "if", "then", "else", "propertyNames" -> renderSchemaNode(child, address, render)
        "anyOf", "allOf", "oneOf", "prefixItems" -> (child as? JsonArray)?.let { JsonArray(it.map { item -> renderSchemaNode(item, address, render) }) } ?: child
        else -> child
    } })
}

/** The shared/group game rules describe several people, not this phone's owner. */
internal val collectiveToolDescriptions: Set<String> =
    orbisToolGroupNames.getValue("tabletop") + setOf("orbis_group_list", "orbis_group_read")
