package me.rerere.rikkahub.data.orbis.agentwork

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal const val ORBIS_TOOL_ALIAS_MAX_TOOLS = 120
internal const val ORBIS_TOOL_ALIAS_MAX_PER_TOOL = 8
internal const val ORBIS_TOOL_ALIAS_MAX_LENGTH = 24
internal const val ORBIS_RECENT_TOOL_SUCCESS_LIMIT = 30
private const val ORBIS_RECENT_TOOL_ARG_KEY_LIMIT = 12
private val SAFE_ARG_KEY_REGEX = Regex("[\\p{L}\\p{N}_.-]{1,48}")

@Serializable
internal data class OrbisRecentToolSuccess(
    val toolName: String,
    val category: String,
    val argKeys: List<String> = emptyList(),
    val lastOkAtMs: Long,
    val successCount: Int = 1,
)

@Serializable
internal data class OrbisToolDiscoveryState(
    val version: Int = 1,
    val aliases: Map<String, List<String>> = emptyMap(),
    val recentSuccesses: List<OrbisRecentToolSuccess> = emptyList(),
)

/**
 * Per-assistant persistent store for on-demand tool discovery enhancements:
 * 1. AI-maintained short aliases/keywords per tool (boosts `orbis_tool_discover(query=...)`).
 * 2. Recently succeeded tool paths (tool name, Chinese category, top-level argument KEYS only —
 *    NEVER argument values, user text, secrets, file paths, or outputs).
 *
 * Strictly queried on demand via `orbis_tool_discover` / `orbis_tool_folding`; NEVER injected into
 * system prompts or static wire tool schemas, preserving upstream prefix cache stability.
 */
internal class OrbisToolDiscoveryStore(
    private val file: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cached: OrbisToolDiscoveryState? = null

    @Synchronized
    private fun loadLocked(): OrbisToolDiscoveryState {
        cached?.let { return it }
        val loaded = if (!file.isFile) {
            OrbisToolDiscoveryState()
        } else {
            runCatching {
                json.decodeFromString(OrbisToolDiscoveryState.serializer(), file.readText(Charsets.UTF_8))
            }.getOrElse { OrbisToolDiscoveryState() }
        }
        cached = loaded
        return loaded
    }

    @Synchronized
    private fun saveLocked(state: OrbisToolDiscoveryState) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val encoded = json.encodeToString(OrbisToolDiscoveryState.serializer(), state)
        val tmp = File(file.parentFile, "${file.name}.tmp.${System.nanoTime()}")
        tmp.writeText(encoded, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(encoded, Charsets.UTF_8)
            tmp.delete()
        }
        cached = state
    }

    @Synchronized
    fun allAliases(): Map<String, List<String>> = loadLocked().aliases

    @Synchronized
    fun aliasesFor(tool: Tool): List<String> {
        val map = loadLocked().aliases
        if (map.isEmpty()) return emptyList()
        val primary = map[tool.name].orEmpty()
        val orig = tool.originalMcpName?.let { map[it] }.orEmpty()
        return when {
            primary.isEmpty() -> orig
            orig.isEmpty() -> primary
            else -> (primary + orig).distinct()
        }
    }

    @Synchronized
    fun setAliases(toolName: String, rawAliases: List<String>): List<String> {
        val key = toolName.trim()
        require(key.length in 1..200) { "invalid_alias_tool" }
        val sanitized = rawAliases.map { raw ->
            raw.filterNot(Char::isISOControl).trim()
        }.filter { it.isNotEmpty() }.distinct()
        require(sanitized.size <= ORBIS_TOOL_ALIAS_MAX_PER_TOOL) { "alias_too_many" }
        require(sanitized.all { it.length in 1..ORBIS_TOOL_ALIAS_MAX_LENGTH }) { "alias_too_long" }

        val current = loadLocked()
        val nextMap = current.aliases.toMutableMap()
        if (sanitized.isEmpty()) {
            nextMap.remove(key)
        } else {
            if (key !in nextMap && nextMap.size >= ORBIS_TOOL_ALIAS_MAX_TOOLS) {
                throw IllegalStateException("alias_limit_exceeded")
            }
            nextMap[key] = sanitized
        }
        saveLocked(current.copy(aliases = nextMap.toSortedMap()))
        return sanitized
    }

    @Synchronized
    fun removeAliases(toolName: String, alternateName: String? = null): Boolean {
        val key = toolName.trim()
        val alt = alternateName?.trim()?.takeIf { it.isNotEmpty() }
        val current = loadLocked()
        val nextMap = current.aliases.toMutableMap()
        var removed = nextMap.remove(key) != null
        if (alt != null && nextMap.remove(alt) != null) removed = true
        if (removed) {
            saveLocked(current.copy(aliases = nextMap.toSortedMap()))
        }
        return removed
    }

    @Synchronized
    fun recentSuccesses(limit: Int = 15): List<OrbisRecentToolSuccess> =
        loadLocked().recentSuccesses.take(limit.coerceIn(1, ORBIS_RECENT_TOOL_SUCCESS_LIMIT))

    /**
     * Records a successful tool call with strict privacy hygiene:
     * - Skips meta discovery/folding tools and private-room tools.
     * - Skips outputs whose JSON explicitly reports `"ok": false`.
     * - Stores ONLY sanitized top-level argument key names (never values).
     * - Failure-isolated so disk errors never disrupt generation.
     */
    fun recordSuccessIfEligible(
        tool: Tool,
        arguments: JsonElement,
        output: List<UIMessagePart>,
    ) {
        runCatching {
            val name = tool.name.trim()
            if (name.isEmpty()) return
            if (name in EXCLUDED_RECENT_TOOLS) return
            if (me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolName(name)) return
            if (!isToolOutputSuccessful(output)) return
            val keys = extractSafeArgumentKeys(arguments)
            val category = orbisToolCategory(tool)
            recordSuccessInternal(name, category, keys)
        }
    }

    @Synchronized
    private fun recordSuccessInternal(
        toolName: String,
        category: String,
        argKeys: List<String>,
    ) {
        val current = loadLocked()
        val existing = current.recentSuccesses.firstOrNull { it.toolName == toolName }
        val updated = OrbisRecentToolSuccess(
            toolName = toolName,
            category = category,
            argKeys = argKeys,
            lastOkAtMs = nowMs(),
            successCount = (existing?.successCount ?: 0).coerceAtMost(999_999) + 1,
        )
        val merged = (listOf(updated) + current.recentSuccesses.filterNot { it.toolName == toolName })
            .take(ORBIS_RECENT_TOOL_SUCCESS_LIMIT)
        saveLocked(current.copy(recentSuccesses = merged))
    }

    companion object {
        private val EXCLUDED_RECENT_TOOLS = setOf(
            DISCOVERY_TOOL,
            DEFERRED_CALL_TOOL,
            TOOL_FOLDING_TOOL,
        )
        private val instances = ConcurrentHashMap<String, OrbisToolDiscoveryStore>()

        fun open(context: Context, assistantId: String): OrbisToolDiscoveryStore {
            val safeId = assistantId.filter { it.isLetterOrDigit() || it in "-_" }.ifBlank { "default" }
            val dir = File(context.applicationContext.filesDir, "orbis_tool_discovery")
            val target = File(dir, "$safeId.json")
            return instances.computeIfAbsent(target.absolutePath) {
                OrbisToolDiscoveryStore(target)
            }
        }

        internal fun extractSafeArgumentKeys(arguments: JsonElement): List<String> {
            val obj = arguments as? JsonObject ?: return emptyList()
            return obj.keys
                .map { it.trim() }
                .filter { SAFE_ARG_KEY_REGEX.matches(it) }
                .distinct()
                .sorted()
                .take(ORBIS_RECENT_TOOL_ARG_KEY_LIMIT)
        }

        internal fun isToolOutputSuccessful(output: List<UIMessagePart>): Boolean {
            val firstText = output.filterIsInstance<UIMessagePart.Text>()
                .firstOrNull { it.text.isNotBlank() }?.text?.trim() ?: return true
            if (!firstText.startsWith("{")) return true
            val parsed = runCatching { Json.parseToJsonElement(firstText) as? JsonObject }.getOrNull() ?: return true
            val ok = (parsed["ok"] as? JsonPrimitive)?.booleanOrNull
            if (ok == false) return false
            val isError = (parsed["isError"] as? JsonPrimitive)?.booleanOrNull
            if (isError == true) return false
            return true
        }
    }
}
