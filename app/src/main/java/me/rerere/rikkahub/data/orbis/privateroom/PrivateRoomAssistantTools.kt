package me.rerere.rikkahub.data.orbis.privateroom

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.orbis.privacy.PrivateVaultAiSession
import me.rerere.rikkahub.data.orbis.privacy.PrivateVaultAvailability
import me.rerere.rikkahub.data.orbis.privacy.PrivateVaultException
import me.rerere.rikkahub.data.orbis.privacy.PrivateVaultRepository
import java.util.UUID

/**
 * Same-assistant tools, not a second model conversation. The owner is bound by the host factory,
 * never by tool arguments or the selected UI tab. Stored records remain encrypted; tool inputs
 * and read results now belong to the ordinary generation's context. Front-end hiding is NOT a
 * promise that the provider, gateway, persisted conversation or device owner cannot read them.
 */
internal fun buildPrivateRoomAssistantTools(
    assistantId: String,
    assistantExists: () -> Boolean,
    openRepository: (String) -> PrivateVaultRepository,
    consultationReferenceOnly: Boolean = false,
    address: HostUserAddress = HostUserAddress(),
): List<Tool> {
    if (consultationReferenceOnly) return emptyList()

    fun fail(code: String): Nothing = throw PrivateVaultException(code)
    fun requireOwner() {
        if (assistantId.isBlank() || !assistantExists()) fail("assistant_unavailable")
    }
    fun readyRepository(): PrivateVaultRepository {
        requireOwner()
        val repository = openRepository(assistantId)
        val state = repository.status()
        when (state.availability) {
            PrivateVaultAvailability.ABSENT -> fail("room_not_created")
            PrivateVaultAvailability.RECOVERY_REQUIRED -> fail("recovery_required")
            PrivateVaultAvailability.UNREADABLE -> fail("storage_unavailable")
            PrivateVaultAvailability.READY -> Unit
        }
        if (!state.recoveryConfirmed) fail("recovery_unconfirmed")
        if (!state.enabled) fail("room_paused")
        requireOwner()
        return repository
    }
    fun args(value: JsonElement, allowed: Set<String>, required: Set<String>): JsonObject {
        val obj = value as? JsonObject ?: fail("invalid_arguments")
        if (!obj.keys.all(allowed::contains) || !obj.keys.containsAll(required)) fail("invalid_arguments")
        return obj
    }
    fun JsonObject.text(key: String): String {
        val primitive = get(key) as? JsonPrimitive ?: fail("invalid_arguments")
        if (!primitive.isString) fail("invalid_arguments")
        return primitive.content
    }
    fun JsonObject.id(key: String): String = text(key).also {
        if (!it.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) fail("invalid_arguments")
    }
    fun schema(vararg fields: Pair<String, String>, optional: Set<String> = emptySet()) = InputSchema.Obj(
        buildJsonObject { fields.forEach { (name, type) -> put(name, buildJsonObject { put("type", type) }) } },
        required = fields.map { it.first }.filterNot(optional::contains),
    )
    fun receipt(status: String, idKey: String? = null, id: String? = null) = buildJsonObject {
        put("status", status)
        put("private_content_returned", false)
        if (idKey != null && id != null) put(idKey, id)
    }
    fun content(key: String, value: JsonElement) = buildJsonObject {
        put("status", "ok"); put("private_content_returned", true); put(key, value)
    }
    fun tool(name: String, description: String, parameters: () -> InputSchema,
             execute: (JsonElement, PrivateVaultRepository) -> JsonObject) = Tool(
        name = "orbis_private_room_$name",
        description = "$description $PRIVATE_ASSISTANT_TOOL_WARNING",
        parameters = parameters,
        systemPrompt = { _, _ -> if (name == "visit") address.template(PRIVATE_ASSISTANT_TOOL_RULES) else "" },
        isApprovalCurrent = { runCatching { assistantExists() }.getOrDefault(false) },
        execute = { value -> withContext(Dispatchers.IO) {
            val result = try {
                val repository = readyRepository()
                execute(value, repository)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: PrivateVaultException) { privateAssistantToolFailure(error.reasonCode) }
            catch (_: Exception) { privateAssistantToolFailure("operation_failed") }
            listOf(UIMessagePart.Text(result.toString()))
        } },
    )
    fun <T> withSession(repository: PrivateVaultRepository, action: (PrivateVaultAiSession) -> T): T {
        requireOwner()
        return repository.openAiSession("assistant-tool:${UUID.randomUUID()}").use { session ->
            requireOwner()
            // Repository rechecks enabled/recovery/epoch under its own lock for every action.
            action(session)
        }
    }
    return listOf(
        tool("visit", "查看你自己的隐私室是否已开启和可用操作。", { schema() }) { value, _ ->
            args(value, emptySet(), emptySet())
            receipt("ready").toMutableMap().also { out ->
                out["mode"] = JsonPrimitive("current_assistant")
                out["operations"] = JsonArray(listOf("list", "read", "write", "delete", "requests", "decide", "revoke")
                    .map { JsonPrimitive("orbis_private_room_$it") })
            }.let(::JsonObject)
        },
        tool("list", "列出属于你的加密记录ID和标题。", { schema() }) { value, repository ->
            args(value, emptySet(), emptySet())
            withSession(repository) { content("records", Json.encodeToJsonElement(it.listRecords())) }
        },
        tool("read", "按record_id读取你自己的加密记录。", { schema("record_id" to "string") }) { value, repository ->
            val obj = args(value, setOf("record_id"), setOf("record_id"))
            val id = obj.id("record_id")
            withSession(repository) { content("record", Json.encodeToJsonElement(it.readRecord(id))) }
        },
        tool("write", "保存你的私密标题与正文；省略record_id创建，提供自己的record_id则更新。", {
            schema("title" to "string", "body" to "string", "record_id" to "string", optional = setOf("record_id"))
        }) { value, repository ->
            val obj = args(value, setOf("title", "body", "record_id"), setOf("title", "body"))
            val title = obj.text("title")
            val body = obj.text("body")
            val id = if ("record_id" in obj) obj.id("record_id") else null
            withSession(repository) { receipt("saved", "record_id", it.writeRecord(title, body, id).id) }
        },
        tool("delete", "自愿永久删除你自己的指定加密记录，并撤销涉及该条记录的人类待批或已批阅读许可；仅当你自己决定删除时调用，不可恢复。", {
            schema("record_id" to "string")
        }) { value, repository ->
            val obj = args(value, setOf("record_id"), setOf("record_id"))
            val id = obj.id("record_id")
            withSession(repository) { it.deleteRecord(id); receipt("deleted", "record_id", id) }
        },
        tool("requests", "读取你房间的真实待批人类申请。", { schema() }) { value, repository ->
            args(value, emptySet(), emptySet())
            withSession(repository) { content("requests", Json.encodeToJsonElement(it.pendingRequests())) }
        },
        tool("decide", "自主批准或拒绝真实request_id。approved=true必须显式填写非空record_ids子集；拒绝时省略record_ids。仅分享申请冻结版本。", {
            InputSchema.Obj(buildJsonObject {
                put("request_id", buildJsonObject { put("type", "string") })
                put("approved", buildJsonObject { put("type", "boolean") })
                put("record_ids", buildJsonObject {
                    put("type", "array"); put("minItems", 1); put("maxItems", 1024); put("uniqueItems", true)
                    put("items", buildJsonObject { put("type", "string") })
                })
            }, required = listOf("request_id", "approved"))
        }) { value, repository ->
            val obj = args(value, setOf("request_id", "approved", "record_ids"), setOf("request_id", "approved"))
            val requestId = obj.id("request_id")
            val flag = obj["approved"] as? JsonPrimitive ?: fail("invalid_arguments")
            val approved = if (flag.isString) fail("invalid_arguments") else flag.booleanOrNull ?: fail("invalid_arguments")
            val ids = if (approved) {
                val values = obj["record_ids"] as? JsonArray ?: fail("explicit_scope_required")
                if (values.isEmpty() || values.size > 1024) fail("explicit_scope_required")
                values.map { value ->
                    val p = value as? JsonPrimitive ?: fail("invalid_arguments")
                    if (!p.isString) fail("invalid_arguments")
                    p.content
                }.also { if (it.distinct().size != it.size) fail("invalid_scope") }
            } else {
                if ("record_ids" in obj) fail("invalid_scope")
                null
            }
            withSession(repository) {
                it.decideAccess(requestId, approved, ids)
                receipt(if (approved) "approved" else "denied", "request_id", requestId)
            }
        },
        tool("revoke", "撤销真实申请对应的人类阅读许可，不删除私密原件。", { schema("request_id" to "string") }) { value, repository ->
            val obj = args(value, setOf("request_id"), setOf("request_id"))
            val id = obj.id("request_id")
            withSession(repository) { it.revokeAccess(id); receipt("revoked", "request_id", id) }
        },
    )
}

/** Untrusted exception text and unknown reason codes never cross into normal chat/logs. */
internal fun privateAssistantToolFailure(code: String): JsonObject {
    val reason = code.takeIf { it in PRIVATE_ASSISTANT_SAFE_REASONS } ?: "operation_failed"
    return buildJsonObject {
        put("status", if (reason in PRIVATE_ASSISTANT_UNAVAILABLE_REASONS) "unavailable" else "failed")
        put("reason_code", reason)
        put("message", "本次操作未确认完成。请保留已有内容并核对房间状态或操作参数。")
        put("private_content_returned", false)
        put("automatic_retry", false)
    }
}

private val PRIVATE_ASSISTANT_UNAVAILABLE_REASONS = setOf("assistant_unavailable", "room_not_created",
    "recovery_required", "storage_unavailable", "recovery_unconfirmed", "room_paused", "session_expired")
private val PRIVATE_ASSISTANT_SAFE_REASONS = PRIVATE_ASSISTANT_UNAVAILABLE_REASONS + setOf(
    "invalid_arguments", "explicit_scope_required", "invalid_scope", "outside_scope", "record_missing",
    "request_missing", "request_not_pending", "request_scope_changed", "invalid_text", "record_limit",
    "size_limit", "invalid_clock", "storage_failed", "device_key_unavailable", "authentication_failed",
    "unsafe_path", "invalid_format", "operation_failed")

private const val PRIVATE_ASSISTANT_TOOL_WARNING =
    "私密工具参数、结果和首次隐私室工具调用之后的思考在前端隐藏，但会进入本轮模型上下文；正常给人的Text回复和调用之前的思考仍会显示。可以说明操作状态和需要人类完成的步骤。"
private const val PRIVATE_ASSISTANT_TOOL_RULES = """
隐私室属于当前助手本人，一位助手一间，使用当前对话上下文。
只有已由人类创建、离线保管恢复码并开启的房间可用。
隐私室工具的参数、结果，以及首次隐私室工具调用之后的Reasoning由应用前端隐藏；调用之前的Reasoning仍可见，正常给人的Text正文仍会显示。磁盘原件保持加密，但普通模型请求、网关和保存的工具历史可能含这些内容。
此显示规则只限发生隐私室调用的当前一轮；新一轮没有调用隐私室时，Reasoning照常显示。

请正常回复人类，可说明“已保存”“申请已处理”等操作状态及需要人类完成的步骤。
分享仅通过真实人类申请与orbis_private_room_decide的明确条目批准。
保存请调用orbis_private_room_write。
如需自愿删除自己的某条记录，可调用orbis_private_room_delete（不可恢复，并会自动撤销涉及该条记录的待批或已批阅读许可）；是否删除完全由你自己决定。
"""
