package me.rerere.rikkahub.data.orbis.pat

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.OrbisPatMetadata
import me.rerere.rikkahub.data.orbis.sentinel.readSentinelAtomicText
import java.io.File

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OrbisPatAssistantConfig(
    /** AI's own patted suffix (e.g. "的头"). Empty = none; no host default. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val aiSuffix: String = "",
    /** Human-pat burst merge window in seconds (1..60), chosen by AI. Null = unset (uses 3s technical debounce). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val humanPatDebounceSeconds: Int? = null,
    /** Whether human patting AI counts as "she spoke" and resets agreement silence timer. Null = unset (false). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val humanPatResetsSilence: Boolean? = null,
    /** Whether PAT satisfies 14581 forced-wake deadlines. Null = unset (false). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val patCountsForDeadline: Boolean? = null,
    /** Optional global stale rule/drive disabled/unarmed self-check threshold (hours). Null = unset. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val staleAlertHours: Double? = null,
    /** AI's custom private keyword -> effectId table (14587 §3). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val customKeywords: Map<String, String> = emptyMap(),
)

@Serializable
data class OrbisPatLedgerEntry(
    val assistantId: String,
    val conversationId: String,
    val pat: OrbisPatMetadata,
)

@Serializable
data class OrbisPatStoreState(
    val version: Int = 1,
    val configs: Map<String, OrbisPatAssistantConfig> = emptyMap(),
    val records: List<OrbisPatLedgerEntry> = emptyList(),
)

/**
 * Pure durable store for per-assistant pat config (AI-owned) and recent pat records.
 */
class OrbisPatStore(
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val lock: Any = LOCK,
    private val cacheInMemory: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var cachedState: OrbisPatStoreState? = null

    fun snapshot(): OrbisPatStoreState = synchronized(lock) { load() }

    fun config(assistantId: String): OrbisPatAssistantConfig = synchronized(lock) {
        load().configs[assistantId] ?: OrbisPatAssistantConfig()
    }

    fun setAiSuffix(assistantId: String, suffix: String): OrbisPatAssistantConfig = synchronized(lock) {
        val cleaned = sanitizePatText(suffix, OrbisPatEffects.MAX_SUFFIX_LENGTH, "被拍后缀")
        updateConfig(assistantId) { it.copy(aiSuffix = cleaned) }
    }

    fun updateConfig(
        assistantId: String,
        transform: (OrbisPatAssistantConfig) -> OrbisPatAssistantConfig,
    ): OrbisPatAssistantConfig = synchronized(lock) {
        val state = load()
        val old = state.configs[assistantId] ?: OrbisPatAssistantConfig()
        val next = transform(old)
        validateConfig(next)
        if (next != old) {
            save(state.copy(configs = state.configs + (assistantId to next)))
        }
        next
    }

    fun recordPat(assistantId: String, conversationId: String, pat: OrbisPatMetadata): OrbisPatLedgerEntry = synchronized(lock) {
        val state = load()
        val existing = state.records.firstOrNull { it.pat.patId == pat.patId }
        if (existing != null) return@synchronized existing
        val entry = OrbisPatLedgerEntry(assistantId, conversationId, pat)
        val trimmed = (state.records + entry).takeLast(MAX_RECORDS)
        save(state.copy(records = trimmed))
        entry
    }

    fun recentInConversation(
        assistantId: String,
        conversationId: String,
        offset: Int = 0,
        limit: Int = 20,
    ): Pair<Int, List<OrbisPatLedgerEntry>> = synchronized(lock) {
        require(offset >= 0 && limit in 1..50) { "pat_page_invalid" }
        val all = load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId }
            .sortedByDescending { it.pat.createdAtMs }
        all.size to all.drop(offset).take(limit)
    }

    fun recentAiPats(
        assistantId: String,
        conversationId: String,
        limit: Int = 3,
    ): List<OrbisPatMetadata> = synchronized(lock) {
        load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId && it.pat.actor == "ai" }
            .sortedByDescending { it.pat.createdAtMs }
            .take(limit)
            .map { it.pat }
    }

    fun lastHumanPatAt(assistantId: String, conversationId: String): Long? = synchronized(lock) {
        load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId && it.pat.actor == "human" && it.pat.target == "ai" }
            .maxOfOrNull { it.pat.createdAtMs }
    }

    fun lastAiPatAt(assistantId: String, conversationId: String): Long? = synchronized(lock) {
        load().records
            .filter { it.assistantId == assistantId && it.conversationId == conversationId && it.pat.actor == "ai" }
            .maxOfOrNull { it.pat.createdAtMs }
    }

    private fun validateConfig(cfg: OrbisPatAssistantConfig) {
        require(cfg.aiSuffix.length <= OrbisPatEffects.MAX_SUFFIX_LENGTH && !cfg.aiSuffix.contains('\n') && !cfg.aiSuffix.contains('\r')) {
            "pat_suffix_invalid"
        }
        cfg.humanPatDebounceSeconds?.let {
            require(it in 1..60) { "pat_debounce_invalid" }
        }
        cfg.staleAlertHours?.let {
            require(it.isFinite() && it in 0.5..720.0) { "pat_stale_alert_invalid" }
        }
        require(cfg.customKeywords.size <= OrbisPatEffects.MAX_CUSTOM_KEYWORDS) { "pat_custom_keywords_limit" }
        cfg.customKeywords.forEach { (kw, effectId) ->
            require(kw.isNotBlank() && kw.length <= OrbisPatEffects.MAX_CUSTOM_KEYWORD_LENGTH && !kw.contains('\n')) {
                "pat_custom_keyword_invalid"
            }
            require(OrbisPatEffects.findById(effectId) != null) { "pat_effect_id_unknown" }
        }
    }

    private fun load(): OrbisPatStoreState {
        if (cacheInMemory) {
            cachedState?.let { return it }
        }
        val raw = read()
        val parsed = if (raw == null) {
            OrbisPatStoreState()
        } else {
            runCatching { json.decodeFromString<OrbisPatStoreState>(raw) }.getOrDefault(OrbisPatStoreState())
        }
        if (cacheInMemory) {
            cachedState = parsed
        }
        return parsed
    }

    private fun save(state: OrbisPatStoreState) {
        val encoded = json.encodeToString(state)
        write(encoded)
        if (cacheInMemory) {
            cachedState = state
        }
    }

    companion object {
        private val LOCK = Any()
        private const val MAX_RECORDS = 1000
        @Volatile private var instance: OrbisPatStore? = null

        fun open(context: Context): OrbisPatStore = instance ?: synchronized(this) {
            instance ?: run {
                val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "orbis-pat-v1.json"))
                OrbisPatStore(
                    read = { readSentinelAtomicText(file.baseFile) { file.openRead() } },
                    write = { text ->
                        val out = file.startWrite()
                        try {
                            out.write(text.toByteArray(Charsets.UTF_8))
                            file.finishWrite(out)
                        } catch (error: Throwable) {
                            file.failWrite(out)
                            throw error
                        }
                    },
                    cacheInMemory = true,
                ).also { instance = it }
            }
        }
    }
}

internal fun sanitizePatText(raw: String, maxLen: Int, fieldLabel: String): String {
    val trimmed = raw.trim()
    require(!trimmed.contains('\n') && !trimmed.contains('\r')) { "${fieldLabel}不能包含换行。" }
    require(trimmed.length <= maxLen) { "${fieldLabel}最多 $maxLen 个字符。" }
    return trimmed
}
