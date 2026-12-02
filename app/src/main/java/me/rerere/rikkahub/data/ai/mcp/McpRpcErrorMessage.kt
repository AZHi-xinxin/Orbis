package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.redactHttpLogHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.Normalizer

internal const val MCP_RPC_MESSAGE_LIMIT = 512
private const val MAX_RPC_MESSAGE_INPUT = 16_384
private const val HIDDEN = "[已隐藏]"

/** Only the connected server's credentials are used, in memory, to redact its error reply. */
internal fun mcpRpcRedactionValues(config: McpServerConfig): List<String> = buildList {
    config.commonOptions.headers.forEach { (name, value) ->
        if (isCredentialName(name) || name.lowercase() !in setOf("accept", "content-type", "user-agent", "mcp-protocol-version")) add(value)
        if (value.startsWith("Bearer ", true) || value.startsWith("Basic ", true)) add(value.substringAfter(' '))
    }
    config.commonOptions.oauth?.let {
        addAll(listOfNotNull(it.accessToken, it.refreshToken, it.clientSecret))
    }
    config.serverUrl.toHttpUrlOrNull()?.let { url ->
        add(url.username); add(url.password)
        url.queryParameterNames.filter(::isCredentialName).forEach { addAll(url.queryParameterValues(it).filterNotNull()) }
    }
}.filter(String::isNotBlank).distinct()

private fun isCredentialName(name: String): Boolean =
    redactHttpLogHeaders(mapOf(name to "synthetic-value"))[name] != "synthetic-value"

private fun normalized(text: String): String = Normalizer.normalize(
    Regex("""\\u([0-9a-fA-F]{4})""").replace(text) { it.groupValues[1].toInt(16).toChar().toString() }, Normalizer.Form.NFKC)
    .filterNot { Character.getType(it) == Character.FORMAT.toInt() || (it.isISOControl() && it !in "\r\n\t") }
    .replace("\\/", "/")

private val url = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s<>"']+|https?%3a%2f%2f[^\s<>"']+""")
private val authorizationLine = Regex("""(?im)\b(?:proxy[-_ ]?)?authorization\s*[=:]\s*[^\r\n]+|\b(?:set[-_ ]?)?cookie\s*[=:]\s*[^\r\n]+""")
private val authorizationValue = Regex("""(?i)\b(?:bearer|basic)\s+[^\s,;"'<>]+""")
private val credentialAssignment = Regex("""(?i)(?:\b(?:[a-z0-9]+[-_])*(?:api[-_ ]?key|access[-_ ]?key|token|password|passwd|secret|credential|signature|key)|密码|密钥|令牌|凭据)\s*["']?\s*(?:[:=]|是)\s*(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s,;，；<>]+)""")
private val opaqueToken = Regex("""\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b|\b(?:sk|ghp|github_pat)[-_][A-Za-z0-9_-]{8,}\b|(?<![A-Za-z0-9])[A-Za-z0-9+/_=-]{40,}(?![A-Za-z0-9])""")
private val privateAddress = Regex("""[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}|(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)""")

private fun isStructuredMessage(text: String): Boolean {
    if (text.startsWith('{')) return true
    if (!text.startsWith('[')) return false
    // Bound JSON recursion before parsing; a normal prefix such as [400] is not an array payload.
    var depth = 0; var quoted = false; var escaped = false
    for (character in text) {
        if (quoted) {
            if (escaped) escaped = false
            else if (character == '\\') escaped = true
            else if (character == '"') quoted = false
        } else when (character) {
            '"' -> quoted = true
            '{', '[' -> { depth++; if (depth > 32) return true }
            '}', ']' -> depth--
        }
    }
    return runCatching { Json.parseToJsonElement(text) is JsonArray }.getOrDefault(false)
}

/** Display projection, never a request rewrite. RPC data/HTTP bodies are not inputs here.
 * Structured/oversized messages are omitted rather than partially decoding arbitrary payloads. */
internal fun safeMcpRpcMessage(raw: String?, sensitiveValues: List<String> = emptyList()): String? {
    if (raw == null || raw.length > MAX_RPC_MESSAGE_INPUT) return null
    var text = raw.trim()
    if (text.startsWith('"')) {
        val value = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonPrimitive
        if (value?.isString == true) text = value.content
    }
    text = normalized(text).trim()
    // Do not expose nested data/request objects masquerading as the message field.
    if (isStructuredMessage(text)) return null
    sensitiveValues.map(::normalized).filter(String::isNotBlank).distinct().sortedByDescending(String::length)
        .forEach { text = text.replace(it, HIDDEN) }
    text = authorizationLine.replace(text, HIDDEN)
    text = url.replace(text, "[链接已隐藏]")
    text = authorizationValue.replace(text, HIDDEN)
    text = credentialAssignment.replace(text, HIDDEN)
    text = opaqueToken.replace(text, HIDDEN)
    text = privateAddress.replace(text, HIDDEN)
    text = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()
    if (text.isBlank()) return null
    if (text.length <= MCP_RPC_MESSAGE_LIMIT) return text
    var end = MCP_RPC_MESSAGE_LIMIT - 1
    if (text[end - 1].isHighSurrogate()) end--
    return text.take(end) + "…"
}
