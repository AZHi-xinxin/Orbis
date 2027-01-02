package me.rerere.rikkahub.data.orbis.encounter

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.Base64

/** Private bridge. Only a short, run-bound code and a label leave this channel for the model. */
internal class EncounterPhotoChannel(
    private val seat: EncounterSeatedBinding,
    private val bridge: EncounterWebBridge,
    private val current: () -> Boolean,
) {
    internal class Entry(val code: String, val name: String, val id: String)
    private val assistant = EncounterPolicy.deriveOpaqueAssistantId(seat.assistantId)

    fun verifySeat() = check(current()) { "space_encounter_seat" }

    private suspend fun request(
        action: String, id: String? = null, ticket: String? = null, offset: Int? = null,
    ): JsonObject {
        verifySeat()
        val args = buildJsonObject {
            put("assistant", assistant)
            put("room", seat.roomCode)
            put("action", action)
            id?.let { put("id", it) }
            ticket?.let { put("ticket", it) }
            offset?.let { put("offset", it) }
        }
        val timeout = when (action) {
            "prepare" -> 15_000L
            "release" -> 1_000L
            else -> 5_000L
        }
        val result = try {
            bridge.invokeCompanionWithMeta("__orbis_wall", args, timeout).result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error(SOURCE)
        }
        verifySeat()
        require(result["ok"] == JsonPrimitive(true)) { SOURCE }
        return result
    }

    suspend fun list(): List<Entry> {
        val rows = request("list")["photos"] as? JsonArray ?: error(SOURCE)
        require(rows.size <= 100) { SOURCE }
        val ids = mutableSetOf<String>()
        return rows.map {
            val item = it as? JsonObject ?: error(SOURCE)
            val id = item.string("id")
            val name = item.string("name")
            require(KEY.matches(id) && ids.add(id) && name.isNotBlank() &&
                name.codePointCount(0, name.length) <= 64 && name.none(Char::isISOControl)) { SOURCE }
            val identity = listOf(seat.assistantId, seat.conversationId, seat.sessionId, seat.archiveRunId, seat.roomCode, id)
            val hash = MessageDigest.getInstance("SHA-256").digest(identity.joinToString("\u0000").toByteArray())
            val code = "xy_" + hash.take(10).joinToString("") { byte -> "%02x".format(byte) }
            Entry(code, name, id)
        }
    }

    suspend fun download(entry: Entry): ByteArray = withTimeoutOrNull(45_000L) {
        val info = request("prepare", id = entry.id)
        val ticket = info.string("ticket").also { require(KEY.matches(it)) { SOURCE } }
        try {
            require(info["id"] == JsonPrimitive(entry.id) && info["name"] == JsonPrimitive(entry.name) &&
                info["mime"] == JsonPrimitive("image/jpeg")) { SOURCE }
            val size = (info["bytes"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?.takeIf { it in 1..2 * 1024 * 1024 } ?: error(SOURCE)
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val part = request("part", ticket = ticket, offset = offset)
                val count = minOf(24_576, size - offset)
                val data = part.string("data")
                require(part["offset"] == JsonPrimitive(offset) && data.length == 4 * ((count + 2) / 3)) { SOURCE }
                val chunk = try {
                    Base64.getDecoder().decode(data)
                } catch (_: IllegalArgumentException) {
                    error(SOURCE)
                }
                require(chunk.size == count) { SOURCE }
                chunk.copyInto(bytes, offset)
                offset += count
            }
            bytes
        } finally {
            withContext(NonCancellable) {
                try { request("release", ticket = ticket) } catch (_: Exception) { /* Page also expires tickets. */ }
            }
        }
    } ?: error(SOURCE)

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error(SOURCE)

    private companion object {
        const val SOURCE = "space_encounter_source"
        val KEY = Regex("[A-Za-z0-9_.:-]{1,128}")
    }
}
