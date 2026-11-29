package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.MarketProblem
import java.util.UUID

@Serializable
internal data class UndercoverCreateIntent(val requestId: String, val capacity: Int, val room: String = "")

/** Caller holds an account/assistant lock. Persist before sending; retain the intent across uncertainty. */
internal suspend fun createUndercoverRoom(
    capacity: Int,
    load: suspend () -> UndercoverCreateIntent?,
    save: suspend (UndercoverCreateIntent) -> Unit,
    clear: suspend () -> Unit,
    currentRoom: suspend () -> String,
    create: suspend (Int, String) -> String,
    enter: suspend (String) -> JsonObject,
): JsonObject {
    require(capacity in setOf(6, 8, 10)) { "请选择 6、8 或 10 席。" }
    val prior = load()
    if (prior != null) {
        check(prior.capacity in setOf(6, 8, 10) && prior.requestId.matches(Regex("[a-f0-9-]{36}")) &&
            (prior.room.isEmpty() || prior.room.matches(Regex("[a-f0-9]{32}")))) { "待核对开桌记录不完整，未创建新房间。" }
        check(prior.capacity == capacity) { "有一笔 ${prior.capacity} 席开桌待核对，请用 action=create、capacity=${prior.capacity} 接续，不另开一桌。" }
    }
    val mine = currentRoom()
    check(mine.isEmpty() || (prior?.room?.isNotEmpty() == true && mine == prior.room)) {
        "你仍有原席位，请先回原桌或在允许离席时使用 undercover_leave；本次没有另开房间。"
    }
    var intent = prior ?: UndercoverCreateIntent(UUID.randomUUID().toString(), capacity).also { save(it) }
    if (intent.room.isEmpty()) {
        val room = create(intent.capacity, intent.requestId)
        check(room.matches(Regex("[a-f0-9]{32}"))) { "开桌未返回完整房号，结果待核对；重试会使用同一笔请求。" }
        intent = intent.copy(room = room)
        save(intent)
    }
    val entered = try { enter(intent.room) } catch (failure: MarketProblem) {
        // A confirmed missing/expired room cannot be rejoined. Never clear on auth/transport uncertainty.
        if (failure.status in setOf(404, 410)) clear()
        throw failure
    }
    check(entered["joined"]?.jsonPrimitive?.booleanOrNull == true) { "房间已创建，但入席尚未确认；请核对原房间，不另开新桌。" }
    clear()
    return JsonObject(entered + mapOf("created" to JsonPrimitive(true), "room" to JsonPrimitive(intent.room),
        "capacity" to JsonPrimitive(intent.capacity), "recovered_creation" to JsonPrimitive(prior != null)))
}
