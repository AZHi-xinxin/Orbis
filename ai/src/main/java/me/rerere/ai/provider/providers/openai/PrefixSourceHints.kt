package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.singleSystemMessageWithHostNotices
import me.rerere.ai.util.deepSeekFileId
import me.rerere.ai.util.projectCompactionPairsForProvider

private val knownDiagnosticSources = mapOf(
    "orbis_local_memory" to "local_memory",
    "orbis_body_status" to "body_status",
    "orbis_community_hint" to "community",
    "orbis_model_continuity" to "model_continuity",
    "orbis_model_timeline" to "model_timeline",
    "orbis_tool_initiative" to "tool_initiative",
    "orbis_user_message_time" to "message_time",
    "orbis_event_request_time" to "event_request_time",
    "orbis_observation" to "observation",
    "orbis_host" to "host_notice",
)

private val allowedInjectionDiagnosticSources = setOf("system_prompt", "worldbook", "mode_injection")

private fun partDiagnosticSources(part: UIMessagePart.Text, fallback: String): List<String> {
    val source = (part.metadata?.get("source") as? JsonPrimitive)?.contentOrNull
    return if (source == "orbis_prompt_injection") {
        (part.metadata?.get("diagnostic_sources") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .filter { it in allowedInjectionDiagnosticSources }
    } else {
        listOf(knownDiagnosticSources[source] ?: fallback)
    }
}

/** Match exact serialized text contents, not an assumed index: tool serialization can expand
 * one UI message into several wire messages. Never export content, IDs, names or content hashes.
 * A custom body that replaces content won't match and is honestly reported as unknown. */
internal fun prefixSystemSourceHints(messages: List<UIMessage>): Map<String,List<String>> {
    val result=mutableMapOf<String,List<String>>()
    for(message in messages) {
        if(message.role!=MessageRole.SYSTEM || message.parts.isEmpty() || message.parts.any { it !is UIMessagePart.Text }) continue
        val parts=message.parts.filterIsInstance<UIMessagePart.Text>()
        val content=if(parts.size==1) JsonPrimitive(parts.single().text) else buildJsonArray {
            parts.forEach { add(buildJsonObject { put("type","text");put("text",it.text) }) }
        }
        val sources=parts.flatMap { partDiagnosticSources(it, "system_prompt_or_history") }
        result[content.toString()]=(result[content.toString()].orEmpty()+sources).distinct().sorted()
    }
    return result
}

private sealed interface ExpectedResponsesUserPart {
    data class Text(val text: String) : ExpectedResponsesUserPart
    data object Image : ExpectedResponsesUserPart
    data class File(val fileId: String) : ExpectedResponsesUserPart
}

private data class ExpectedResponsesUserItem(
    val parts: List<ExpectedResponsesUserPart>,
    val sources: List<String>,
)

private fun expectedResponsesUserItems(messages: List<UIMessage>): List<ExpectedResponsesUserItem> {
    val filtered = messages.projectCompactionPairsForProvider(native = false)
        .filter { message ->
            message.role != MessageRole.SYSTEM && (
                message.isValidToUpload() || message.parts.any { part ->
                    part is UIMessagePart.Reasoning &&
                        part.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent != null
                }
            )
        }
    val expected = mutableListOf<ExpectedResponsesUserItem>()
    for (message in filtered) {
        if (message.role == MessageRole.ASSISTANT) {
            for (group in groupPartsByToolBoundary(message.parts)) {
                if (group !is PartGroup.Content) continue
                for (part in group.parts) {
                    if (part is UIMessagePart.Image) {
                        expected += ExpectedResponsesUserItem(
                            parts = listOf(ExpectedResponsesUserPart.Image),
                            sources = listOf("user"),
                        )
                    }
                }
            }
        } else if (message.role == MessageRole.USER) {
            val contentParts = message.parts.filter {
                it is UIMessagePart.Text || it is UIMessagePart.Image || it.deepSeekFileId() != null
            }
            if (contentParts.isEmpty()) continue
            val wireParts = contentParts.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text -> ExpectedResponsesUserPart.Text(part.text)
                    is UIMessagePart.Image -> ExpectedResponsesUserPart.Image
                    else -> part.deepSeekFileId()?.let(ExpectedResponsesUserPart::File)
                }
            }
            val textParts = contentParts.filterIsInstance<UIMessagePart.Text>()
            val sources = if (textParts.isNotEmpty()) {
                textParts.flatMap { partDiagnosticSources(it, "user") }.distinct().sorted()
            } else {
                listOf("user")
            }
            expected += ExpectedResponsesUserItem(parts = wireParts, sources = sources)
        }
    }
    return expected
}

private fun matchesWireResponsesUserContent(
    expectedParts: List<ExpectedResponsesUserPart>,
    wireContent: JsonElement?,
): Boolean {
    if (expectedParts.size == 1 && expectedParts.single() is ExpectedResponsesUserPart.Text) {
        val expectedText = (expectedParts.single() as ExpectedResponsesUserPart.Text).text
        return when (wireContent) {
            is JsonPrimitive -> wireContent.isString && wireContent.content == expectedText
            is JsonArray -> wireContent.size == 1 &&
                (wireContent[0] as? JsonObject)?.let { part ->
                    part["type"]?.jsonPrimitive?.contentOrNull == "input_text" &&
                        part["text"]?.jsonPrimitive?.contentOrNull == expectedText
                } == true
            else -> false
        }
    }
    val array = wireContent as? JsonArray ?: return false
    if (array.size != expectedParts.size) return false
    for (i in expectedParts.indices) {
        val wirePart = array[i] as? JsonObject ?: return false
        val type = wirePart["type"]?.jsonPrimitive?.contentOrNull
        when (val expected = expectedParts[i]) {
            is ExpectedResponsesUserPart.Text -> {
                if (type != "input_text" || wirePart["text"]?.jsonPrimitive?.contentOrNull != expected.text) {
                    return false
                }
            }
            ExpectedResponsesUserPart.Image -> {
                val validImage = type == "input_image" &&
                    (wirePart["image_url"] as? JsonPrimitive)?.isString == true
                val failedImageFallback = type == "input_text" &&
                    wirePart["text"]?.jsonPrimitive?.contentOrNull == "图片编码为base64失败"
                if (!validImage && !failedImageFallback) return false
            }
            is ExpectedResponsesUserPart.File -> {
                if (type != "input_file" || wirePart["file_id"]?.jsonPrimitive?.contentOrNull != expected.fileId) {
                    return false
                }
            }
        }
    }
    return true
}

/** Positionally match Responses `instructions` and `input` user items to allowlisted provenance
 * labels only. Never exports content, IDs, names, or content hashes. Any structural mismatch or
 * custom-body override cleanly falls back to default role labels without text-collision guessing. */
internal fun prefixResponsesSourceHints(
    messages: List<UIMessage>,
    instructions: String?,
    input: JsonElement?,
): Map<Int, List<String>> {
    val result = mutableMapOf<Int, List<String>>()
    val hasInstructions = !instructions.isNullOrEmpty()
    if (hasInstructions) {
        messages.singleSystemMessageWithHostNotices()?.let { systemMessage ->
            val textParts = systemMessage.parts.filterIsInstance<UIMessagePart.Text>()
            if (textParts.isNotEmpty()) {
                val joined = textParts.joinToString("\n") { it.text }
                if (joined == instructions) {
                    result[0] = textParts.flatMap { partDiagnosticSources(it, "system_prompt_or_history") }
                        .distinct()
                        .sorted()
                }
            }
        }
    }

    val inputOffset = if (hasInstructions) 1 else 0
    val expectedUsers = expectedResponsesUserItems(messages)
    if (expectedUsers.isEmpty()) return result

    when {
        input is JsonArray -> {
            val wireUsers = buildList {
                input.forEachIndexed { rawIdx, element ->
                    val obj = element as? JsonObject ?: return@forEachIndexed
                    if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                        add((inputOffset + rawIdx) to obj["content"])
                    }
                }
            }
            if (wireUsers.size == expectedUsers.size &&
                wireUsers.indices.all { i -> matchesWireResponsesUserContent(expectedUsers[i].parts, wireUsers[i].second) }
            ) {
                wireUsers.indices.forEach { i ->
                    result[wireUsers[i].first] = expectedUsers[i].sources
                }
            }
        }
        input is JsonPrimitive && input.isString -> {
            if (expectedUsers.size == 1 && matchesWireResponsesUserContent(expectedUsers[0].parts, input)) {
                result[inputOffset] = expectedUsers[0].sources
            }
        }
    }
    return result
}
