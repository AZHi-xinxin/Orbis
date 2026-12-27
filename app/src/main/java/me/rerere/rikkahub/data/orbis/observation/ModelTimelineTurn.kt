package me.rerere.rikkahub.data.orbis.observation

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** One generation's metadata snapshot; no message bodies, settings or database are retained. */
internal class ModelTimelineTurn(
    private val owner: String,
    private val window: String,
    private val currentRequest: ConfiguredModelReceipt?,
    private val initiallyAware: Boolean,
    private val allowed: suspend () -> Boolean,
    private val aware: suspend () -> Boolean,
    private val scopeSupported: Boolean = true,
    private val currentRequestRejectionReason: String? = null,
) {
    private val revoked = AtomicBoolean(false)
    private val hintRevoked = AtomicBoolean(false)
    @Volatile private var observed: ModelTimeline? = null

    /** Pure preparation/rebase: never publish a tentative context as the tool's snapshot. */
    fun prepare(messages: List<UIMessage>): List<UIMessage> = projectModelTimelineHint(messages,
        if (!initiallyAware) null else if (!scopeSupported) CUSTOM_SCOPE_HINT
        else projectModelTimeline(owner, window, messages, currentRequest, currentRequestRejectionReason).compactHint())

    /** Inspect live consent at every request. A retry never restores this turn's withdrawn hint. */
    suspend fun project(messages: List<UIMessage>): List<UIMessage> {
        if (!parentAllowed()) return removeModelTimelineHint(messages)
        if (!safeGate(aware)) hintRevoked.set(true)
        if (!parentAllowed() || !initiallyAware || hintRevoked.get()) return removeModelTimelineHint(messages)
        // Placement is owned by the prepared snapshot. Turning the child on cannot add a hint.
        return messages
    }

    /** Only the final prepared request may replace the in-memory metadata available to tools. */
    fun observe(messages: List<UIMessage>) {
        if (!scopeSupported || revoked.get()) return
        val snapshot = projectModelTimeline(owner, window, messages, currentRequest, currentRequestRejectionReason)
        if (!revoked.get()) observed = snapshot
    }

    fun tool(): Tool = Tool(
        name = "orbis_model_timeline",
        description = "分页查询本窗口本轮实际可见上下文的模型使用区间。记录客户端请求配置。offset从0开始，limit默认50、最大100。",
        parameters = { InputSchema.Obj(properties = buildJsonObject {
            put("offset", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 1_000_000) })
            put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 100) })
        }) },
        execute = { args ->
            val payload = if (!parentAllowed()) status("observation_disabled") else {
                val page = pagination(args)
                when {
                    !scopeSupported -> status("custom_request_override")
                    page == null -> status("invalid_arguments")
                    else -> observed?.let { snapshot -> buildJsonObject {
                        put("status", "ok")
                        snapshot.toJson(page.first, page.second).forEach { (key, value) -> put(key, value) }
                    } } ?: status("not_ready")
                }
            }
            // The gate can suspend. Recheck before returning metadata to the model.
            val permitted = parentAllowed()
            listOf(UIMessagePart.Text((if (permitted) payload else status("observation_disabled")).toString()))
        },
    )

    private suspend fun parentAllowed(): Boolean {
        if (revoked.get()) return false
        if (!safeGate(allowed)) {
            revoked.set(true)
            observed = null
        }
        return !revoked.get()
    }

    private suspend fun safeGate(gate: suspend () -> Boolean): Boolean = try {
        gate()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun status(value: String): JsonObject = buildJsonObject {
        put("status", value)
        if (value == "custom_request_override") put("message", CUSTOM_SCOPE_HINT)
    }

    private fun pagination(args: JsonElement): Pair<Int, Int>? {
        val obj = args as? JsonObject ?: return null
        if (obj.keys.any { it != "offset" && it != "limit" }) return null
        fun integer(key: String, default: Int): Int? {
            val value = obj[key] ?: return default
            val primitive = value as? JsonPrimitive ?: return null
            return primitive.takeUnless { it.isString }?.intOrNull
        }
        val offset = integer("offset", 0)?.takeIf { it in 0..1_000_000 } ?: return null
        val limit = integer("limit", 50)?.takeIf { it in 1..100 } ?: return null
        return offset to limit
    }

    private companion object {
        const val CUSTOM_SCOPE_HINT = "本窗模型时间线：自定义请求体覆盖了模型或消息，当前范围无法确认。"
    }
}
