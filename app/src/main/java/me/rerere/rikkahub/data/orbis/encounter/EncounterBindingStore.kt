package me.rerere.rikkahub.data.orbis.encounter

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class EncounterSavedBinding(
    val assistantId: String,
    val conversationId: String,
    val roomCode: String,
    val humanCode: String? = null,
    val keepTicket: Boolean = true,
    val longTermStay: Boolean = false,
    val savedAtMs: Long = 0L,
)

internal interface EncounterBindingStorage {
    fun get(assistantId: String, conversationId: String? = null): EncounterSavedBinding?
    fun getByRoom(assistantId: String, roomCode: String): EncounterSavedBinding?
    fun listByAssistant(assistantId: String): List<EncounterSavedBinding>
    fun save(binding: EncounterSavedBinding)
    fun clear(assistantId: String, conversationId: String? = null, roomCode: String? = null)
    fun getCompanionMode(assistantId: String): EncounterCompanionMode = EncounterCompanionMode.FREE
    fun setCompanionMode(assistantId: String, mode: EncounterCompanionMode) {}
}

internal class InMemoryEncounterBindingStore : EncounterBindingStorage {
    private val roomsByAssistant = linkedMapOf<String, LinkedHashMap<String, EncounterSavedBinding>>()
    private val latestRoomByAssistant = linkedMapOf<String, String>()
    private val modeByAssistant = linkedMapOf<String, EncounterCompanionMode>()

    @Synchronized
    override fun get(assistantId: String, conversationId: String?): EncounterSavedBinding? {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return null
        val rooms = roomsByAssistant[cleanAid] ?: return null
        val latest = latestRoomByAssistant[cleanAid]?.let { rooms[it] }
        if (latest != null) return latest
        return rooms.values.maxByOrNull { it.savedAtMs }
    }

    @Synchronized
    override fun getByRoom(assistantId: String, roomCode: String): EncounterSavedBinding? {
        val cleanAid = assistantId.trim()
        val cleanRoom = roomCode.trim()
        if (cleanAid.isEmpty() || !EncounterPolicy.isValidConcreteRoomCode(cleanRoom)) return null
        return roomsByAssistant[cleanAid]?.get(cleanRoom)
    }

    @Synchronized
    override fun listByAssistant(assistantId: String): List<EncounterSavedBinding> {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return emptyList()
        val rooms = roomsByAssistant[cleanAid] ?: return emptyList()
        val latestRoom = latestRoomByAssistant[cleanAid]
        return rooms.values.sortedWith(
            compareByDescending<EncounterSavedBinding> { it.roomCode == latestRoom }
                .thenByDescending { it.savedAtMs },
        )
    }

    @Synchronized
    override fun save(binding: EncounterSavedBinding) {
        val cleanAid = binding.assistantId.trim()
        val cleanRoom = binding.roomCode.trim()
        if (cleanAid.isEmpty() || !EncounterPolicy.isValidConcreteRoomCode(cleanRoom)) return
        val normalized = binding.copy(
            assistantId = cleanAid,
            conversationId = binding.conversationId.trim(),
            roomCode = cleanRoom,
            // Offline binding cache stores candidate room codes only; never persist private 12-digit humanCode offline.
            humanCode = null,
        )
        roomsByAssistant.getOrPut(cleanAid) { linkedMapOf() }[cleanRoom] = normalized
        latestRoomByAssistant[cleanAid] = cleanRoom
    }

    @Synchronized
    override fun clear(assistantId: String, conversationId: String?, roomCode: String?) {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return
        val cleanRoom = roomCode?.trim()?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        if (cleanRoom == null) {
            roomsByAssistant.remove(cleanAid)
            latestRoomByAssistant.remove(cleanAid)
            return
        }
        val rooms = roomsByAssistant[cleanAid] ?: return
        rooms.remove(cleanRoom)
        if (rooms.isEmpty()) {
            roomsByAssistant.remove(cleanAid)
            latestRoomByAssistant.remove(cleanAid)
        } else if (latestRoomByAssistant[cleanAid] == cleanRoom) {
            val nextLatest = rooms.values.maxByOrNull { it.savedAtMs }?.roomCode
            if (nextLatest != null) latestRoomByAssistant[cleanAid] = nextLatest else latestRoomByAssistant.remove(cleanAid)
        }
    }

    @Synchronized
    override fun getCompanionMode(assistantId: String): EncounterCompanionMode {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return EncounterCompanionMode.FREE
        return modeByAssistant[cleanAid] ?: EncounterCompanionMode.FREE
    }

    @Synchronized
    override fun setCompanionMode(assistantId: String, mode: EncounterCompanionMode) {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return
        modeByAssistant[cleanAid] = mode
    }
}

/**
 * Private assistant-scoped multi-room candidate cache:
 * - Preserves each `(assistantId, roomCode)` candidate room record independently so creating a new room B
 *   never wipes room A's candidate room metadata (entering room A later still restores room A's role).
 * - Maintains a latest-room pointer (`assistant_binding:<assistantId>`) for quick default resume/query.
 * - Strictly stores candidate room codes only and NEVER persists or reads private 12-digit `humanCode`
 *   offline (prevents cross-account private-code echo after switching accounts on the webpage).
 * - Seamlessly reads and migrates legacy per-conversation `binding:<assistantId>:<conversationId>`
 *   entries without deleting legacy keys on read, and never logs room codes or 12-digit human codes.
 */
internal class SharedPrefsEncounterBindingStore internal constructor(
    private val prefs: SharedPreferences,
) : EncounterBindingStorage {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Synchronized
    override fun get(assistantId: String, conversationId: String?): EncounterSavedBinding? {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return null
        val cleanCid = conversationId?.trim().orEmpty()

        val assistantRaw = prefs.getString(assistantKey(cleanAid), null)
        if (assistantRaw != null) {
            parseBinding(assistantRaw, cleanAid, fallbackConversationId = cleanCid)?.let { latest ->
                // Prefer fresher per-room record if present
                val roomRaw = prefs.getString(roomKey(cleanAid, latest.roomCode), null)
                val fromRoom = roomRaw?.let { parseBinding(it, cleanAid, fallbackConversationId = latest.conversationId) }
                return fromRoom ?: latest
            }
        }

        val all = collectAllForAssistantLocked(cleanAid, cleanCid)
        val winner = all.maxWithOrNull(
            compareBy<EncounterSavedBinding>(
                { it.savedAtMs },
                { cleanCid.isNotEmpty() && it.conversationId == cleanCid },
            ),
        ) ?: return null

        // Smooth migration on read: write assistant_binding & assistant_room copies without deleting legacy keys.
        val editor = prefs.edit()
            .putString(assistantKey(cleanAid), encodeBinding(winner))
            .putString(roomKey(cleanAid, winner.roomCode), encodeBinding(winner))
        all.forEach { rec ->
            if (!prefs.contains(roomKey(cleanAid, rec.roomCode))) {
                editor.putString(roomKey(cleanAid, rec.roomCode), encodeBinding(rec))
            }
        }
        editor.apply()
        return winner
    }

    @Synchronized
    override fun getByRoom(assistantId: String, roomCode: String): EncounterSavedBinding? {
        val cleanAid = assistantId.trim()
        val cleanRoom = roomCode.trim()
        if (cleanAid.isEmpty() || !EncounterPolicy.isValidConcreteRoomCode(cleanRoom)) return null

        val directRaw = prefs.getString(roomKey(cleanAid, cleanRoom), null)
        if (directRaw != null) {
            parseBinding(directRaw, cleanAid, fallbackConversationId = "")?.let { return it }
        }

        val fallback = collectAllForAssistantLocked(cleanAid, "").firstOrNull { it.roomCode == cleanRoom } ?: return null
        prefs.edit().putString(roomKey(cleanAid, cleanRoom), encodeBinding(fallback)).apply()
        return fallback
    }

    @Synchronized
    override fun listByAssistant(assistantId: String): List<EncounterSavedBinding> {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return emptyList()
        val latestRoom = prefs.getString(assistantKey(cleanAid), null)
            ?.let { parseBinding(it, cleanAid, fallbackConversationId = "") }
            ?.roomCode
        val all = collectAllForAssistantLocked(cleanAid, "")
        return all.sortedWith(
            compareByDescending<EncounterSavedBinding> { it.roomCode == latestRoom }
                .thenByDescending { it.savedAtMs },
        )
    }

    @Synchronized
    override fun save(binding: EncounterSavedBinding) {
        val cleanAid = binding.assistantId.trim()
        val cleanCid = binding.conversationId.trim()
        val cleanRoom = binding.roomCode.trim()
        if (cleanAid.isEmpty() || !EncounterPolicy.isValidConcreteRoomCode(cleanRoom)) return
        val normalized = binding.copy(
            assistantId = cleanAid,
            conversationId = cleanCid,
            roomCode = cleanRoom,
            // Never persist private 12-digit humanCode offline; live `查号` / live creation is the sole source of truth.
            humanCode = null,
        )
        val payload = encodeBinding(normalized)
        val editor = prefs.edit()
            .putString(assistantKey(cleanAid), payload)
            .putString(roomKey(cleanAid, cleanRoom), payload)
        if (cleanCid.isNotEmpty()) {
            editor.putString(legacyKey(cleanAid, cleanCid), payload)
        }
        editor.apply()
    }

    @Synchronized
    override fun clear(assistantId: String, conversationId: String?, roomCode: String?) {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return
        val cleanRoom = roomCode?.trim()?.takeIf(EncounterPolicy::isValidConcreteRoomCode)
        val lPrefix = legacyPrefix(cleanAid)
        val rPrefix = roomPrefix(cleanAid)

        if (cleanRoom == null) {
            val editor = prefs.edit().remove(assistantKey(cleanAid))
            prefs.all.keys.forEach { key ->
                if (key.startsWith(lPrefix) || key.startsWith(rPrefix)) {
                    editor.remove(key)
                }
            }
            editor.apply()
            return
        }

        val editor = prefs.edit().remove(roomKey(cleanAid, cleanRoom))
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(lPrefix) && value is String) {
                val parsed = parseBinding(value, cleanAid, fallbackConversationId = key.removePrefix(lPrefix).trim())
                if (parsed?.roomCode == cleanRoom) {
                    editor.remove(key)
                }
            }
        }
        val currentLatest = prefs.getString(assistantKey(cleanAid), null)
            ?.let { parseBinding(it, cleanAid, fallbackConversationId = "") }
        if (currentLatest?.roomCode == cleanRoom) {
            val remaining = collectAllForAssistantLocked(cleanAid, "")
                .filter { it.roomCode != cleanRoom }
                .maxByOrNull { it.savedAtMs }
            if (remaining != null) {
                editor.putString(assistantKey(cleanAid), encodeBinding(remaining))
            } else {
                editor.remove(assistantKey(cleanAid))
            }
        }
        editor.apply()
    }

    private fun collectAllForAssistantLocked(
        cleanAid: String,
        preferredCid: String,
    ): List<EncounterSavedBinding> {
        val byRoom = linkedMapOf<String, EncounterSavedBinding>()
        fun offer(candidate: EncounterSavedBinding) {
            val existing = byRoom[candidate.roomCode]
            if (existing == null ||
                candidate.savedAtMs > existing.savedAtMs ||
                (candidate.savedAtMs == existing.savedAtMs &&
                    preferredCid.isNotEmpty() && candidate.conversationId == preferredCid && existing.conversationId != preferredCid)
            ) {
                val merged = candidate.copy(
                    humanCode = null,
                    longTermStay = candidate.longTermStay || (existing?.longTermStay == true),
                )
                byRoom[candidate.roomCode] = merged
            }
        }
        val rPrefix = roomPrefix(cleanAid)
        val lPrefix = legacyPrefix(cleanAid)
        prefs.all.forEach { (k, v) ->
            if (v !is String) return@forEach
            when {
                k.startsWith(rPrefix) -> parseBinding(v, cleanAid, fallbackConversationId = "")?.let(::offer)
                k == assistantKey(cleanAid) -> parseBinding(v, cleanAid, fallbackConversationId = preferredCid)?.let(::offer)
                k.startsWith(lPrefix) -> {
                    val legacyCid = k.removePrefix(lPrefix).trim()
                    parseBinding(v, cleanAid, fallbackConversationId = legacyCid)?.let(::offer)
                }
            }
        }
        return byRoom.values.toList()
    }

    private fun parseBinding(
        raw: String,
        assistantId: String,
        fallbackConversationId: String,
    ): EncounterSavedBinding? {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val room = (obj["roomCode"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf(EncounterPolicy::isValidConcreteRoomCode) ?: return null
        val storedCid = (obj["conversationId"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: fallbackConversationId
        val keepTicket = (obj["keepTicket"] as? JsonPrimitive)?.booleanOrNull ?: true
        val longTermStay = (obj["longTermStay"] as? JsonPrimitive)?.booleanOrNull ?: false
        val savedAtMs = (obj["savedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L
        return EncounterSavedBinding(
            assistantId = assistantId,
            conversationId = storedCid,
            roomCode = room,
            // Intentionally drop any legacy offline `humanCode` field so switching accounts never echoes stale codes.
            humanCode = null,
            keepTicket = keepTicket,
            longTermStay = longTermStay,
            savedAtMs = savedAtMs,
        )
    }

    private fun encodeBinding(binding: EncounterSavedBinding): String = buildJsonObject {
        if (binding.conversationId.isNotEmpty()) put("conversationId", binding.conversationId)
        put("roomCode", binding.roomCode)
        put("keepTicket", binding.keepTicket)
        put("longTermStay", binding.longTermStay)
        put("savedAtMs", binding.savedAtMs)
    }.toString()

    @Synchronized
    override fun getCompanionMode(assistantId: String): EncounterCompanionMode {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return EncounterCompanionMode.FREE
        return EncounterCompanionMode.fromStorageKey(prefs.getString(modeKey(cleanAid), null))
    }

    @Synchronized
    override fun setCompanionMode(assistantId: String, mode: EncounterCompanionMode) {
        val cleanAid = assistantId.trim()
        if (cleanAid.isEmpty()) return
        prefs.edit().putString(modeKey(cleanAid), mode.storageKey).apply()
    }

    private fun assistantKey(assistantId: String): String = "assistant_binding:$assistantId"
    private fun roomPrefix(assistantId: String): String = "assistant_room:$assistantId:"
    private fun roomKey(assistantId: String, roomCode: String): String = "assistant_room:$assistantId:$roomCode"
    private fun legacyPrefix(assistantId: String): String = "binding:$assistantId:"
    private fun legacyKey(assistantId: String, conversationId: String): String = "binding:$assistantId:$conversationId"
    private fun modeKey(assistantId: String): String = "companion_mode:$assistantId"

    companion object {
        private const val PREFS_NAME = "orbis_encounter_bindings_v1"
    }
}
