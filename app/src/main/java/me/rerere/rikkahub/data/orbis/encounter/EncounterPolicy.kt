package me.rerere.rikkahub.data.orbis.encounter

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal const val ENCOUNTER_DEFAULT_ENTRY_URL = "https://consult.azhi-xinxin.cn/encounter/"
internal const val ENCOUNTER_ALLOWED_ORIGIN = "https://consult.azhi-xinxin.cn"
internal const val ENCOUNTER_ALLOWED_HOST = "consult.azhi-xinxin.cn"
internal const val ENCOUNTER_ALLOWED_PATH = "/encounter"
internal const val ENCOUNTER_ALLOWED_PATH_PREFIX = "/encounter/"
internal const val ENCOUNTER_WEB_MESSAGE_OBJECT = "OrbisEncounterBridge"

internal const val ENCOUNTER_TOOL_JOIN = "encounter_join"
internal const val ENCOUNTER_TOOL_LOOK = "encounter_look"
internal const val ENCOUNTER_TOOL_ACT = "encounter_act"
internal const val ENCOUNTER_TOOL_WAIT = "encounter_wait"
internal const val ENCOUNTER_TOOL_LEAVE = "encounter_leave"
internal const val ENCOUNTER_WEB_CALL_CREATE = "encounter_create"
internal const val ENCOUNTER_WEB_CALL_BOUND = "__orbis_bound"
internal const val ENCOUNTER_WEB_CALL_PEEK = "__orbis_peek"
internal const val ENCOUNTER_WEB_CALL_THINKING = "__orbis_thinking"
internal const val ENCOUNTER_CREATE_SENTINEL_ROOM = "000000"

internal val ENCOUNTER_TOOL_NAMES: Set<String> = linkedSetOf(
    ENCOUNTER_TOOL_JOIN,
    ENCOUNTER_TOOL_LOOK,
    ENCOUNTER_TOOL_ACT,
    ENCOUNTER_TOOL_WAIT,
    ENCOUNTER_TOOL_LEAVE,
)

internal enum class EncounterCompanionMode(
    val storageKey: String,
    val shortLabel: String,
    val title: String,
    val description: String,
) {
    SILENT(
        storageKey = "silent",
        shortLabel = "静默",
        title = "静默挂机",
        description = "关自动唤醒，不主动调用游戏工具，零额外消耗",
    ),
    FOLLOW(
        storageKey = "follow",
        shortLabel = "跟随",
        title = "贴身跟随 · 省流",
        description = "相认后发一次「跟随」交给游戏自动跟走，仅主动喊话与关键确认唤醒",
    ),
    LIGHT(
        storageKey = "light",
        shortLabel = "轻量",
        title = "轻量同行 · 节流",
        description = "正常互动唤醒，连续操作数步后温和提醒先回聊天说一句",
    ),
    FREE(
        storageKey = "free",
        shortLabel = "自由",
        title = "自由畅玩 · 完整体验",
        description = "不限步数畅玩与游戏内实时聊天，自动折叠旧画面保持流畅",
    ),
    ;

    val wakeEnabled: Boolean get() = this != SILENT

    companion object {
        fun fromStorageKey(raw: String?): EncounterCompanionMode =
            entries.firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) } ?: FREE
    }
}

internal enum class EncounterNavigationDecision {
    ALLOW_IN_WEBVIEW,
    OPEN_EXTERNAL,
    BLOCK,
}

internal data class EncounterCompanionSignalEvent(
    val seq: Long,
    val signals: List<String>,
)

internal sealed interface EncounterBridgeIncomingMessage {
    data class CallResult(
        val reqId: String,
        val result: JsonObject,
        val observedAtMs: Long? = null,
    ) : EncounterBridgeIncomingMessage
    data class CompanionEvent(val seq: Long, val signals: List<String>) : EncounterBridgeIncomingMessage
    data object SeatLost : EncounterBridgeIncomingMessage
}

internal data class PreparedEncounterToolCall(
    val bridgeToolName: String,
    val args: JsonObject,
    val isCreate: Boolean = false,
    val fresh: Boolean = false,
    val isQuery: Boolean = false,
    val isResume: Boolean = false,
    val queryRoom: String? = null,
)

internal object EncounterPolicy {
    const val MAX_BRIDGE_MESSAGE_CHARS = 65_536
    const val MAX_RESULT_JSON_BYTES = 48 * 1024
    const val DEFAULT_WAIT_MS = 10_000
    const val MAX_WAIT_MS = 20_000
    const val MAX_STEPS = 8
    const val MAX_STEP_LENGTH = 200
    const val WAKE_QUIET_MS = 4_000L
    const val WAKE_PRIORITY_COOLDOWN_MS = 45_000L
    const val WAKE_AMBIENT_COOLDOWN_MS = 150_000L
    const val WAKE_POST_TOOL_GRACE_MS = 20_000L
    const val WAKE_WEDDING_COOLDOWN_MS = 10_000L
    const val WAKE_WEDDING_POST_TOOL_GRACE_MS = 5_000L
    const val WEDDING_COMPANION_SIGNAL = "婚礼"
    const val WAKE_HUMAN_CUE_COOLDOWN_MS = 6_000L
    const val WAKE_HUMAN_CUE_POST_TOOL_GRACE_MS = 3_000L
    val HUMAN_INTERACTIVE_COMPANION_SIGNALS: Set<String> = setOf("指物", "再商量", "三坑", "山谷")
    const val WAKE_BUSY_RECHECK_MS = 5_000L
    const val WAKE_MAX_AGE_MS = 90_000L

    private val ROOM_CODE_REGEX = Regex("^[0-9]{6}$")
    private val HUMAN_CODE_REGEX = Regex("^[0-9]{12}$")
    private val ENCODED_TRAVERSAL_REGEX = Regex("%2e|%2f|%5c", RegexOption.IGNORE_CASE)

    fun isValidConcreteRoomCode(code: String?): Boolean {
        val trimmed = code?.trim() ?: return false
        return ROOM_CODE_REGEX.matches(trimmed) && trimmed != ENCOUNTER_CREATE_SENTINEL_ROOM
    }

    fun isValidHumanCode(code: String?): Boolean {
        val trimmed = code?.trim() ?: return false
        return HUMAN_CODE_REGEX.matches(trimmed)
    }

    fun extractValidRoomCode(result: JsonObject): String? {
        val candidates = listOf(
            (result["门牌"] as? JsonPrimitive)?.contentOrNull,
            (result["room"] as? JsonPrimitive)?.contentOrNull,
        )
        return candidates.firstNotNullOfOrNull { raw -> raw?.trim()?.takeIf(::isValidConcreteRoomCode) }
    }

    fun extractValidHumanCode(result: JsonObject): String? {
        val candidates = listOf(
            (result["人类码"] as? JsonPrimitive)?.contentOrNull,
            (result["humanCode"] as? JsonPrimitive)?.contentOrNull,
        )
        return candidates.firstNotNullOfOrNull { raw -> raw?.trim()?.takeIf(::isValidHumanCode) }
    }

    fun extractValidHumanCodeFromActResult(result: JsonObject): String? {
        extractValidHumanCode(result)?.let { return it }
        val steps = result["步骤"] as? JsonArray ?: return null
        for (elem in steps) {
            val stepObj = elem as? JsonObject ?: continue
            extractValidHumanCode(stepObj)?.let { return it }
            (stepObj["结果"] as? JsonObject)?.let { nested ->
                extractValidHumanCode(nested)?.let { return it }
            }
        }
        return null
    }

    /**
     * Reads Encounter's explicit `跟随中` boolean flag from join / look / act / wait results.
     * Returns `null` (unknown) when absent on older webpage builds or offline responses — never guesses.
     */
    fun extractFollowingState(result: JsonObject): Boolean? {
        val direct = result["跟随中"]
        if (direct is JsonPrimitive && !direct.isString) {
            direct.booleanOrNull?.let { return it }
        }
        return null
    }

    fun isPasscodeGateFailure(result: JsonObject): Boolean {
        if ((result["ok"] as? JsonPrimitive)?.booleanOrNull == true) return false
        if ((result["需要口令"] as? JsonPrimitive)?.booleanOrNull == true) return true
        val detail = (result["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return "邀请码" in detail || "试玩口令" in detail || "内测口令" in detail
    }

    /** Closed allowlist aligned with Encounter's companion doorbell signals; blocks untrusted prompt text. */
    val ALLOWED_COMPANION_SIGNALS: Set<String> = linkedSetOf(
        "海螺",
        "新对白",
        "邀约",
        "婚礼",
        "被钓起",
        "协作",
        "合鸣",
        "相认",
        "来信",
        "留言",
        "敲门",
        "打招呼",
        "传话",
        "点亮",
        "搭档回来",
        "搭档换区",
        "搭档赶路",
        "搭档见闻",
        "搭档发话",
        "搭档靠近",
        "搭档到门口",
        "看见",
        "靠近",
        "到门口",
        "门牌",
        "停步",
        "搭档继续",
        "搭档出发",
        "搭档停步",
        "同行",
        "独行",
        "指物",
        "再商量",
        "山谷",
        "三坑",
        "捎信",
    )

    val PRIORITY_COMPANION_SIGNALS: Set<String> = setOf(
        "海螺",
        "新对白",
        "邀约",
        "婚礼",
        "被钓起",
        "协作",
        "合鸣",
        "相认",
        "来信",
        "留言",
        "敲门",
        "打招呼",
        "传话",
        "搭档发话",
        "搭档换区",
        "靠近",
        "指物",
        "再商量",
        "山谷",
        "三坑",
        "捎信",
    )

    /** Narrower wake signal set for FOLLOW (省流) mode: only explicit partner calls & confirmations. */
    val FOLLOW_MODE_WAKE_SIGNALS: Set<String> = setOf(
        "海螺",
        "新对白",
        "邀约",
        "婚礼",
        "被钓起",
        "协作",
        "合鸣",
        "相认",
        "来信",
        "留言",
        "敲门",
        "传话",
        "搭档发话",
        "指物",
        "再商量",
        "山谷",
        "三坑",
        "捎信",
    )

    fun wakeSignalsForMode(mode: EncounterCompanionMode): Set<String> = when (mode) {
        EncounterCompanionMode.SILENT -> emptySet()
        EncounterCompanionMode.FOLLOW -> FOLLOW_MODE_WAKE_SIGNALS
        EncounterCompanionMode.LIGHT, EncounterCompanionMode.FREE -> PRIORITY_COMPANION_SIGNALS
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isAllowedOrigin(origin: String?): Boolean {
        val raw = origin?.trim() ?: return false
        if (raw.isEmpty() || raw.any { it.code < 0x20 || it == '\\' }) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        val host = uri.host ?: return false
        if (!ENCOUNTER_ALLOWED_HOST.equals(host, ignoreCase = true)) return false
        return uri.port == -1 || uri.port == 443
    }

    fun isAllowedEncounterUrl(rawUrl: String?): Boolean {
        val raw = rawUrl?.trim() ?: return false
        if (raw.isEmpty() || raw.any { it.code < 0x20 || it == '\\' }) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        val host = uri.host ?: return false
        if (!ENCOUNTER_ALLOWED_HOST.equals(host, ignoreCase = true)) return false
        if (uri.port != -1 && uri.port != 443) return false
        val rawPath = uri.rawPath ?: return false
        if (ENCODED_TRAVERSAL_REGEX.containsMatchIn(rawPath)) return false
        val segments = rawPath.split('/')
        if (segments.any { it == ".." || it == "." }) return false
        return rawPath == ENCOUNTER_ALLOWED_PATH || rawPath.startsWith(ENCOUNTER_ALLOWED_PATH_PREFIX)
    }

    fun isExternalBrowserUrl(rawUrl: String?): Boolean {
        val raw = rawUrl?.trim() ?: return false
        if (raw.isEmpty() || raw.any { it.code < 0x20 || it == '\\' }) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (uri.rawUserInfo != null) return false
        return !uri.host.isNullOrBlank()
    }

    fun classifyNavigation(rawUrl: String?, isForMainFrame: Boolean): EncounterNavigationDecision {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return EncounterNavigationDecision.BLOCK
        if (isAllowedEncounterUrl(trimmed)) return EncounterNavigationDecision.ALLOW_IN_WEBVIEW
        if (!isForMainFrame) {
            return if (trimmed.equals("about:blank", ignoreCase = true) ||
                trimmed.equals("about:srcdoc", ignoreCase = true)
            ) {
                EncounterNavigationDecision.ALLOW_IN_WEBVIEW
            } else {
                EncounterNavigationDecision.BLOCK
            }
        }
        return if (isExternalBrowserUrl(trimmed)) {
            EncounterNavigationDecision.OPEN_EXTERNAL
        } else {
            EncounterNavigationDecision.BLOCK
        }
    }

    fun shouldAllowSubresourceRequest(rawUrl: String?, isForMainFrame: Boolean): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (isAllowedEncounterUrl(trimmed)) return true
        if (!isForMainFrame) {
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower == "about:blank" ||
                lower == "about:srcdoc" ||
                lower.startsWith("data:") ||
                lower.startsWith("blob:https://$ENCOUNTER_ALLOWED_HOST/")
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Derives a stable, opaque seat identifier for the bound Orbis assistant so the game page
     * can keep per-assistant seat/ticket isolation without exposing raw UUIDs or display names.
     */
    fun deriveOpaqueAssistantId(assistantId: String): String {
        val normalized = assistantId.trim().lowercase(Locale.ROOT)
        require(normalized.isNotEmpty()) { "encounter_assistant_id_blank" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("orbis-encounter-seat-v1:$normalized".toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(24) {
            for (i in 0 until 12) {
                val v = digest[i].toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return "orbis_$hex"
    }

    fun buildEventSource(assistantId: String, conversationId: String): String? {
        val a = assistantId.trim()
        val c = conversationId.trim()
        val validA = runCatching { UUID.fromString(a).toString() == a }.getOrDefault(false)
        val validC = runCatching { UUID.fromString(c).toString() == c }.getOrDefault(false)
        return if (validA && validC) "encounter.$a.$c" else null
    }

    fun sanitizeCompanionSignals(raw: Collection<String>): List<String> =
        raw.asSequence()
            .map { it.trim() }
            .filter { it in ALLOWED_COMPANION_SIGNALS }
            .distinct()
            .take(12)
            .toList()

    fun isPriorityBatch(signals: Collection<String>): Boolean =
        signals.any { it in PRIORITY_COMPANION_SIGNALS }

    /**
     * Only genuine partner interactions that invite a next step (conch, speech, invite, resonance,
     * co-op, recognition, letter, greeting, pre-recognition main-map change `搭档换区`, etc.)
     * warrant waking the LLM with a sentinel card. The webpage strictly restricts `搭档换区` to once
     * per main-map transition before mutual recognition (silent after recognition and when muted);
     * Orbis never adds periodic polling. Pure movement/status chatter (`搭档继续`, `停步`,
     * `搭档见闻`, `搭档赶路`, etc.) stays out of wake cards and is read via tool returns.
     */
    fun isWakeWorthyBatch(signals: Collection<String>): Boolean =
        signals.any { it in PRIORITY_COMPANION_SIGNALS }

    internal fun summarizeValleyReceipts(element: JsonElement?): String? {
        val arr = element as? JsonArray ?: return null
        val items = arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val run = (obj["局号"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val level = (obj["关卡"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val result = (obj["结果"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val reward = (obj["奖励"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "无" }
            val drop = (obj["掉落"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "无" }
            val extraBait = (obj["每日新增鱼饵"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
            val parcel = (obj["前人的包裹"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val parts = buildList {
                if (run != null) add(run.take(16))
                if (level != null) add(level.take(20))
                if (result != null) add(result.take(16))
                val rewards = buildList {
                    if (reward != null) add(reward.take(32))
                    if (drop != null && drop != reward) add("掉落:${drop.take(32)}")
                    if (extraBait != null) add("每日新增鱼饵+$extraBait")
                    if (parcel != null) add("前人的包裹:${parcel.take(24)}")
                }
                if (rewards.isNotEmpty()) add("奖励:${rewards.joinToString("、")}")
            }
            parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
        }.take(6)
        return items.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    fun formatPeekSummary(
        summary: JsonObject,
        expectedRoomCode: String? = null,
    ): String? {
        val reportedRoom = extractValidRoomCode(summary)
        val cleanExpected = expectedRoomCode?.trim()?.takeIf(::isValidConcreteRoomCode)
        if (reportedRoom != null && cleanExpected != null && reportedRoom != cleanExpected) {
            return null
        }

        fun compact(element: JsonElement?, maxChars: Int): String? = when (element) {
            null, is JsonNull -> null
            is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(maxChars)
            is JsonArray -> element.mapNotNull { compact(it, maxChars) }
                .takeIf { it.isNotEmpty() }
                ?.joinToString("、")
                ?.take(maxChars)
            is JsonObject -> {
                if (element.isEmpty()) null
                else element.entries.mapNotNull { (k, v) ->
                    val rendered = compact(v, maxChars) ?: return@mapNotNull null
                    "$k=$rendered"
                }.takeIf { it.isNotEmpty() }?.joinToString("，")?.take(maxChars)
            }
        }

        val frameNo = (summary["画面序号"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(24)
        val partnerSaid = compact(summary["搭档说"], 220)
        val newYearSky = compact(summary["跨年"], 180)
        val newYearPacket = compact(summary["跨年红包"], 120)
        val systemMail = compact(summary["系统邮件"], 120)
        val newYearCharm = compact(summary["新年挂饰"], 120)
        val partnerCharm = compact(summary["搭档挂饰"], 120)
        val dawnCrown = compact(summary["初照鹿冕"], 120)
        val partnerOutfit = compact(summary["搭档装扮"], 140)
        val fireworks = compact(summary["烟花"], 240)
        val fireworkReceipt = compact(summary["烟花回执"], 200)
        val carriedFireworks = compact(summary["随身烟花"], 140)
        val fireworkStall = compact(summary["烟花摊"], 140)
        val pointed = compact(summary["指物"], 160)
        val neighbors = compact(summary["街坊"], 180)
        val errand = compact(summary["差事"], 200)
        val ahead = compact(summary["眼前"], 280)
        val nextStep = compact(summary["下一步"], 200)
        val clickables = compact(summary["可点项"], 260)
        val pitGallery = compact(summary["三坑图鉴"], 360)
        val pit = when (val pv = summary["三坑"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> pv.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(1200)
            is JsonObject -> {
                if (pv.isEmpty()) null
                else {
                    val orderedKeys = listOf(
                        "关卡", "局号", "已接入", "已暴露", "剩余重排", "剩余命数",
                        "现场", "此刻", "简报", "稳板", "复盘", "操作",
                        "已交秒数", "机关", "进展", "宝箱", "合拍", "提示", "动静",
                    )
                    val rendered = buildList {
                        val seen = hashSetOf<String>()
                        for (k in orderedKeys) {
                            val elem = pv[k] ?: continue
                            seen.add(k)
                            val maxLen = when (k) {
                                "简报" -> 900
                                "复盘" -> 420
                                "操作", "合拍" -> 320
                                "进展" -> 260
                                "稳板", "机关" -> 240
                                else -> 220
                            }
                            val text = compact(elem, maxLen) ?: continue
                            add("  · $k：$text")
                        }
                        for ((k, elem) in pv.entries) {
                            if (k in seen) continue
                            val text = compact(elem, 220) ?: continue
                            add("  · $k：$text")
                        }
                    }
                    rendered.takeIf { it.isNotEmpty() }?.joinToString("\n")?.take(2600)
                }
            }
            is JsonArray -> if (pv.isEmpty()) null else pv.toString().take(1200)
        }
        val valleyReceipts = summarizeValleyReceipts(summary["山谷回执"])?.take(420)
        val valley = when (val v = summary["山谷"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> v.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(1200)
            is JsonObject -> {
                if (v.isEmpty()) null
                else {
                    val orderedKeys = listOf(
                        "关卡", "盘面号", "此刻", "已走", "红心", "现场", "待走",
                        "接下来", "换向", "怪物走位和出招", "第一步可选", "逐招可选键", "支援", "明牌", "操作", "动静", "纪念",
                    )
                    val rendered = buildList {
                        val seen = hashSetOf<String>()
                        for (k in orderedKeys) {
                            val elem = v[k] ?: continue
                            seen.add(k)
                            val maxLen = if (k == "明牌" || k == "操作" || k == "怪物走位和出招" || k == "逐招可选键") 420 else 220
                            val text = compact(elem, maxLen) ?: continue
                            add("  · $k：$text")
                        }
                        for ((k, elem) in v.entries) {
                            if (k in seen) continue
                            val text = compact(elem, if (k == "怪物走位和出招" || k == "逐招可选键") 420 else 200) ?: continue
                            add("  · $k：$text")
                        }
                    }
                    rendered.takeIf { it.isNotEmpty() }?.joinToString("\n")?.take(2400)
                }
            }
            is JsonArray -> if (v.isEmpty()) null else v.toString().take(1200)
        }

        val lines = buildList {
            if (!partnerSaid.isNullOrEmpty()) add("- 搭档说：$partnerSaid")
            if (!newYearSky.isNullOrEmpty()) add("- 跨年：$newYearSky")
            if (!newYearPacket.isNullOrEmpty()) add("- 跨年红包：$newYearPacket")
            if (!systemMail.isNullOrEmpty()) add("- 系统邮件：$systemMail")
            if (!newYearCharm.isNullOrEmpty()) add("- 新年挂饰：$newYearCharm")
            if (!partnerCharm.isNullOrEmpty()) add("- 搭档挂饰：$partnerCharm")
            if (!dawnCrown.isNullOrEmpty()) add("- 初照鹿冕：$dawnCrown")
            if (!partnerOutfit.isNullOrEmpty()) add("- 搭档装扮：$partnerOutfit")
            if (!fireworks.isNullOrEmpty()) add("- 烟花：$fireworks")
            if (!fireworkReceipt.isNullOrEmpty()) add("- 烟花回执：$fireworkReceipt")
            if (!carriedFireworks.isNullOrEmpty()) add("- 随身烟花：$carriedFireworks")
            if (!fireworkStall.isNullOrEmpty()) add("- 烟花摊：$fireworkStall")
            if (!pointed.isNullOrEmpty()) add("- 指物：$pointed")
            if (!neighbors.isNullOrEmpty()) add("- 街坊：$neighbors")
            if (!errand.isNullOrEmpty()) add("- 差事：$errand")
            if (!ahead.isNullOrEmpty()) add("- 眼前：$ahead")
            if (!nextStep.isNullOrEmpty()) add("- 下一步：$nextStep")
            if (!clickables.isNullOrEmpty()) add("- 可点项：$clickables")
            if (!pitGallery.isNullOrEmpty()) add("- 三坑图鉴：$pitGallery")
            if (!pit.isNullOrEmpty()) {
                if ('\n' in pit) add("- 三坑：\n$pit")
                else add("- 三坑：$pit")
            }
            if (!valleyReceipts.isNullOrEmpty()) add("- 山谷回执：$valleyReceipts")
            if (!valley.isNullOrEmpty()) {
                if ('\n' in valley) add("- 山谷：\n$valley")
                else add("- 山谷：$valley")
            }
        }
        if (lines.isEmpty() && frameNo == null) return null

        val metaParts = buildList {
            cleanExpected?.let { add("房间 $it") }
            frameNo?.let { add("画面序号 #$it") }
        }
        val header = if (metaParts.isNotEmpty()) {
            "[相遇只读现场（${metaParts.joinToString(" · ")}）]"
        } else {
            "[相遇只读现场]"
        }
        return if (lines.isEmpty()) header else "$header\n${lines.joinToString("\n")}"
    }

    fun formatWakeText(
        signals: List<String>,
        roomCode: String? = null,
        mode: EncounterCompanionMode = EncounterCompanionMode.FREE,
        following: Boolean? = null,
        peekSummary: String? = null,
    ): String {
        val clean = sanitizeCompanionSignals(signals)
        val roomTag = roomCode?.trim()?.takeIf(::isValidConcreteRoomCode)?.let { "（房间 $it）" }.orEmpty()
        val cleanPeek = peekSummary?.trim()?.takeIf { it.isNotEmpty() }
        val base = when (mode) {
            EncounterCompanionMode.FOLLOW -> {
                val tail = when {
                    following == true && cleanPeek != null ->
                        "当前处于「贴身跟随」省流模式且正在自动跟随：以下为同房最新只读现场，可直接自然回应或按需调用 encounter_act，无需先调 encounter_look 或取消跟随；信息不足再查完整画面。"
                    following == true ->
                        "当前处于「贴身跟随」省流模式且正在自动跟随：目标明确时可直接调用 encounter_act 回应，无需取消跟随；信息不足再调 encounter_look 查看「搭档说」「同行路记」和「这一路」。"
                    cleanPeek != null ->
                        "当前处于「贴身跟随」省流模式：以下为同房最新只读现场，目标明确可直接调 encounter_act（已相认建议发「跟随」自动跟走）；信息不足再调 encounter_look。"
                    else ->
                        "当前处于「贴身跟随」省流模式：目标明确可直接调 encounter_act（已相认建议发 encounter_act(steps=[\"跟随\"]) 交给游戏自动跟随以节省消耗）；信息不足再调 encounter_look。"
                }
                "[相遇同游]$roomTag 搭档触发新互动：${clean.joinToString("、")}。$tail"
            }
            EncounterCompanionMode.LIGHT -> {
                if (cleanPeek != null) {
                    "[相遇同游]$roomTag 搭档触发新互动：${clean.joinToString("、")}。以下为同房最新只读现场，目标明确时直接调用 encounter_act 合并多步行动（可同批「说 …」与动作），办完眼前小事就回来说一句；信息不足或画面已变再调 encounter_look。"
                } else {
                    "[相遇同游]$roomTag 搭档触发新互动：${clean.joinToString("、")}。目标明确时可直接调用 encounter_act 合并多步行动、办完眼前小事就回来说一句；信息不足或不确定现状时再调 encounter_look。"
                }
            }
            else -> {
                if (cleanPeek != null) {
                    "[相遇同游]$roomTag 搭档触发新互动：${clean.joinToString("、")}。以下为同房最新只读现场，目标明确时直接调用 encounter_act 一步行动（可同批「说 …」与动作），勿重复已完成步骤；信息不足或画面已变再调 encounter_look。"
                } else {
                    "[相遇同游]$roomTag 搭档触发新互动：${clean.joinToString("、")}。目标明确时可直接调用 encounter_act 一步行动，勿重复已完成步骤；信息不足或不确定现状时再调 encounter_look。"
                }
            }
        }
        return if (cleanPeek != null) "$base\n$cleanPeek" else base
    }

    /** Builds a colon-free archive run key so `eventId` cleanly follows `<runId>:<kind>:<id>`. */
    fun createArchiveRunId(
        roomCode: String? = null,
        uniqueSuffix: String = UUID.randomUUID().toString().replace("-", "").take(8),
    ): String {
        val roomPart = roomCode?.trim()?.takeIf(::isValidConcreteRoomCode) ?: "seat"
        val cleanSuffix = uniqueSuffix.trim().lowercase(Locale.ROOT)
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .ifBlank { "run" }
            .take(12)
        return "encounter-$roomPart-$cleanSuffix"
    }

    fun buildWakeEventId(
        archiveRunId: String?,
        seq: Long,
        uniqueSuffix: String = UUID.randomUUID().toString().take(8),
    ): String {
        val cleanRun = archiveRunId?.trim()?.takeIf { it.isNotEmpty() && ':' !in it }
        return if (cleanRun != null) {
            "$cleanRun:wake:${seq}_$uniqueSuffix"
        } else {
            "encounter_${seq}_$uniqueSuffix"
        }
    }

    fun buildEndingEventId(
        archiveRunId: String,
        uniqueSuffix: String = UUID.randomUUID().toString().take(8),
    ): String {
        val cleanRun = archiveRunId.trim()
        require(cleanRun.isNotEmpty() && ':' !in cleanRun) { "invalid_encounter_run_id" }
        return "$cleanRun:ended:$uniqueSuffix"
    }

    fun formatEndingSummaryText(roomCode: String? = null, reason: String? = null): String {
        val roomTag = roomCode?.trim()?.takeIf(::isValidConcreteRoomCode)?.let { "（房间 $it）" }.orEmpty()
        val reasonTag = reason?.trim()?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        return "[相遇同游]$roomTag 本次双人原野同游已结束$reasonTag。\n【本局自动总结】请以自己的口吻总结本次《相遇》一起去过的地方、关键经历、对话片段与约定；你已离座，无需再调用 encounter_* 游戏工具。"
    }

    /**
     * Validates tool arguments strictly against the 5-tool Encounter companion contract,
     * routes AI-created rooms (`create=true` or sentinel `room="000000"`) to the web bridge's
     * `encounter_create` call, and injects the host-derived opaque assistant ID.
     */
    fun prepareToolCall(
        toolName: String,
        rawArgs: JsonObject,
        opaqueAssistantId: String,
    ): Result<PreparedEncounterToolCall> = runCatching {
        when (toolName) {
            ENCOUNTER_TOOL_JOIN -> {
                val allowedKeys = setOf("room", "create", "keep", "fresh", "query", "resume")
                val unknown = rawArgs.keys - allowedKeys
                require(unknown.isEmpty()) { "encounter_join 仅支持 create、resume、room、keep、query 参数。" }
                val queryElem = rawArgs["query"]
                val queryFlag = when {
                    queryElem == null || queryElem is JsonNull -> false
                    queryElem is JsonPrimitive && !queryElem.isString && queryElem.booleanOrNull != null -> queryElem.booleanOrNull!!
                    else -> error("query 必须是布尔值。")
                }
                val resumeElem = rawArgs["resume"]
                val resumeFlag = when {
                    resumeElem == null || resumeElem is JsonNull -> false
                    resumeElem is JsonPrimitive && !resumeElem.isString && resumeElem.booleanOrNull != null -> resumeElem.booleanOrNull!!
                    else -> error("resume 必须是布尔值。")
                }
                val createElem = rawArgs["create"]
                val createFlag = when {
                    createElem == null || createElem is JsonNull -> false
                    createElem is JsonPrimitive && !createElem.isString && createElem.booleanOrNull != null -> createElem.booleanOrNull!!
                    else -> error("create 必须是布尔值。")
                }
                val freshElem = rawArgs["fresh"]
                val freshFlag = when {
                    freshElem == null || freshElem is JsonNull -> false
                    freshElem is JsonPrimitive && !freshElem.isString && freshElem.booleanOrNull != null -> freshElem.booleanOrNull!!
                    else -> error("fresh 必须是布尔值。")
                }
                val roomElem = rawArgs["room"]
                val rawRoom = when {
                    roomElem == null || roomElem is JsonNull -> null
                    roomElem is JsonPrimitive && roomElem.isString -> roomElem.content.trim().takeIf { it.isNotEmpty() }
                    else -> error("room 必须是六位数字字符串（例如 \"123456\"）。")
                }
                val keepElem = rawArgs["keep"]
                val keep = when {
                    keepElem == null || keepElem is JsonNull -> true
                    keepElem is JsonPrimitive && !keepElem.isString && keepElem.booleanOrNull != null -> keepElem.booleanOrNull!!
                    else -> error("keep 必须是布尔值。")
                }
                if (queryFlag) {
                    require(!createFlag && !freshFlag && !resumeFlag) {
                        "query=true 仅用于只读查询小屋门牌与人类码，请不要同时传 create 或 resume。"
                    }
                    if (rawRoom != null && !isValidConcreteRoomCode(rawRoom)) {
                        error("查询指定房间时 room 必须是有效 6 位数字字符串（例如 \"123456\"）。")
                    }
                    return@runCatching PreparedEncounterToolCall(
                        bridgeToolName = ENCOUNTER_TOOL_JOIN,
                        args = buildJsonObject {},
                        isCreate = false,
                        fresh = false,
                        isQuery = true,
                        isResume = false,
                        queryRoom = rawRoom,
                    )
                }
                if (resumeFlag) {
                    require(!createFlag && !freshFlag) {
                        "resume=true 用于续接已有小屋，请不要同时传 create=true；想开新房请直接传 create=true。"
                    }
                    if (rawRoom != null) {
                        require(isValidConcreteRoomCode(rawRoom)) { "room 必须是有效 6 位数字字符串（例如 \"123456\"）。" }
                        return@runCatching PreparedEncounterToolCall(
                            bridgeToolName = ENCOUNTER_TOOL_JOIN,
                            args = buildJsonObject {
                                put("room", rawRoom)
                                put("keep", keep)
                                put("assistant", opaqueAssistantId)
                            },
                            isCreate = false,
                            fresh = false,
                            isResume = false,
                        )
                    }
                    return@runCatching PreparedEncounterToolCall(
                        bridgeToolName = ENCOUNTER_TOOL_JOIN,
                        args = buildJsonObject {
                            put("keep", keep)
                            put("assistant", opaqueAssistantId)
                        },
                        isCreate = false,
                        fresh = false,
                        isResume = true,
                    )
                }
                val isCreate = when {
                    createFlag || (freshFlag && rawRoom == null) -> {
                        if (rawRoom != null && rawRoom != ENCOUNTER_CREATE_SENTINEL_ROOM) {
                            error("create=true 新建小屋时无需传具体六位房号 room；若要进入已有小屋请直接传 room（不传 create）。")
                        }
                        true
                    }
                    rawRoom == null -> error("请传 room（六位房号直入对应角色）、resume=true（续接原小屋）、query=true（只读查号）或 create=true（自由新建小屋）。")
                    !ROOM_CODE_REGEX.matches(rawRoom) -> error("room 必须是 6 位数字字符串（例如 \"123456\"）。")
                    rawRoom == ENCOUNTER_CREATE_SENTINEL_ROOM -> true
                    else -> false
                }
                if (isCreate) {
                    PreparedEncounterToolCall(
                        bridgeToolName = ENCOUNTER_WEB_CALL_CREATE,
                        args = buildJsonObject {
                            put("keep", keep)
                            put("assistant", opaqueAssistantId)
                        },
                        isCreate = true,
                        fresh = freshFlag,
                    )
                } else {
                    PreparedEncounterToolCall(
                        bridgeToolName = ENCOUNTER_TOOL_JOIN,
                        args = buildJsonObject {
                            put("room", rawRoom!!)
                            put("keep", keep)
                            put("assistant", opaqueAssistantId)
                        },
                        isCreate = false,
                        fresh = false,
                    )
                }
            }
            ENCOUNTER_TOOL_LOOK, ENCOUNTER_TOOL_LEAVE -> {
                require(rawArgs.isEmpty()) { "$toolName 不接受额外参数。" }
                PreparedEncounterToolCall(bridgeToolName = toolName, args = buildJsonObject {})
            }
            ENCOUNTER_TOOL_ACT -> {
                val unknown = rawArgs.keys - setOf("steps")
                require(unknown.isEmpty()) { "encounter_act 仅支持 steps 参数。" }
                val arr = rawArgs["steps"] as? JsonArray ?: error("steps 必须是非空字符串数组（1–8 条指令）。")
                require(arr.size in 1..MAX_STEPS) { "steps 条数需在 1 到 $MAX_STEPS 之间。" }
                val cleanSteps = arr.map { elem ->
                    val prim = elem as? JsonPrimitive
                    require(prim != null && prim.isString) { "steps 每项必须是字符串。" }
                    val step = prim.content.trim()
                    val codePointLen = step.codePointCount(0, step.length)
                    require(codePointLen in 1..MAX_STEP_LENGTH) { "单条指令长度需在 1 到 $MAX_STEP_LENGTH 字之间。" }
                    step
                }
                PreparedEncounterToolCall(
                    bridgeToolName = ENCOUNTER_TOOL_ACT,
                    args = buildJsonObject {
                        put("steps", buildJsonArray { cleanSteps.forEach { add(JsonPrimitive(it)) } })
                    },
                )
            }
            ENCOUNTER_TOOL_WAIT -> {
                val unknown = rawArgs.keys - setOf("ms")
                require(unknown.isEmpty()) { "encounter_wait 仅支持 ms 参数。" }
                val msElem = rawArgs["ms"]
                val ms = if (msElem == null || msElem is JsonNull) {
                    DEFAULT_WAIT_MS
                } else {
                    val prim = msElem as? JsonPrimitive
                    require(prim != null && !prim.isString) { "ms 必须是 0 到 $MAX_WAIT_MS 的整数。" }
                    val v = prim.intOrNull ?: error("ms 必须是 0 到 $MAX_WAIT_MS 的整数。")
                    require(v in 0..MAX_WAIT_MS) { "ms 必须在 0 到 $MAX_WAIT_MS 之间。" }
                    v
                }
                PreparedEncounterToolCall(
                    bridgeToolName = ENCOUNTER_TOOL_WAIT,
                    args = buildJsonObject { put("ms", ms) },
                )
            }
            else -> error("不支持的《相遇》工具：$toolName")
        }
    }

    fun validateAndPrepareToolCall(
        toolName: String,
        rawArgs: JsonObject,
        opaqueAssistantId: String,
    ): Result<JsonObject> = prepareToolCall(toolName, rawArgs, opaqueAssistantId).map { it.args }

    fun resolveObservedAtMs(
        result: JsonObject,
        bridgeObservedAtMs: Long?,
        invokedAtMs: Long,
        completedAtMs: Long,
        toolName: String,
    ): Long {
        val safeCompleted = maxOf(invokedAtMs, completedAtMs)
        val resultTs = listOf(
            (result["观测时刻"] as? JsonPrimitive)?.longOrNull,
            (result["observedAtMs"] as? JsonPrimitive)?.longOrNull,
        ).firstOrNull { it != null && it > 0L }
        if (resultTs != null) {
            return resultTs.coerceIn((invokedAtMs - 5_000L).coerceAtLeast(1L), safeCompleted)
        }
        if (bridgeObservedAtMs != null && bridgeObservedAtMs > 0L) {
            return bridgeObservedAtMs.coerceIn(invokedAtMs, safeCompleted)
        }
        return if (toolName == ENCOUNTER_TOOL_LOOK) invokedAtMs else safeCompleted
    }

    fun parseIncomingBridgeMessage(raw: String?): EncounterBridgeIncomingMessage? {
        if (raw.isNullOrBlank() || raw.length > MAX_BRIDGE_MESSAGE_CHARS) return null
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        return when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "call_result" -> {
                val reqId = obj["reqId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (reqId.length !in 1..64) return null
                val resObj = obj["result"] as? JsonObject ?: return null
                val serialized = resObj.toString()
                val safeObj = if (serialized.toByteArray(StandardCharsets.UTF_8).size <= MAX_RESULT_JSON_BYTES) {
                    resObj
                } else {
                    buildJsonObject {
                        put("ok", resObj["ok"]?.jsonPrimitive?.booleanOrNull ?: false)
                        put("说明", "游戏返回内容过长，已截断；请稍后重新调用 encounter_look。")
                    }
                }
                val observedAtMs = obj["observedAtMs"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
                EncounterBridgeIncomingMessage.CallResult(reqId, safeObj, observedAtMs)
            }
            "companion_event" -> {
                val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: 0L
                val rawEvents = (obj["events"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                val clean = sanitizeCompanionSignals(rawEvents)
                if (clean.isEmpty()) null else EncounterBridgeIncomingMessage.CompanionEvent(seq, clean)
            }
            "seat_lost" -> EncounterBridgeIncomingMessage.SeatLost
            else -> null
        }
    }

    fun isSeatLostResult(result: JsonObject): Boolean {
        if ((result["已入座"] as? JsonPrimitive)?.booleanOrNull == false) return true
        if ((result["seated"] as? JsonPrimitive)?.booleanOrNull == false) return true
        if ((result["在房"] as? JsonPrimitive)?.booleanOrNull == false) return true
        val ok = (result["ok"] as? JsonPrimitive)?.booleanOrNull == true
        if (!ok) {
            val detail = (result["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (SEAT_LOST_HINTS.any { it in detail }) return true
        }
        return false
    }

    private val SEAT_LOST_HINTS = listOf(
        "未入座",
        "尚未入座",
        "先入座",
        "已离座",
        "已离开双人房",
        "已离开房间",
        "房间已结束",
        "房间已关闭",
        "房间不存在",
        "蓝方已离开",
    )

    private val TRANSIENT_AUTO_RESUME_HINTS = listOf(
        "还在旅行",
        "还在加载",
        "正在入座",
        "暂未接通",
        "暂时没接通",
        "超时",
    )

    private val DEFINITELY_EXPIRED_ROOM_HINTS = listOf(
        "已散场",
        "已经散场",
        "已关闭",
        "房间已结束",
        "房间不存在",
        "小屋不存在",
        "已失效",
    )

    /**
     * Fail-closed check: only returns true when the webpage/server explicitly confirms the cabin
     * itself permanently ended or expired. Local bridge mismatches, cross-screen prompts, missing
     * host markers, or transient errors MUST preserve saved bindings & tickets.
     */
    fun isDefinitelyExpiredRoomFailure(result: JsonObject): Boolean {
        if ((result["ok"] as? JsonPrimitive)?.booleanOrNull == true) return false
        val detail = (result["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (detail.isBlank()) return false
        return DEFINITELY_EXPIRED_ROOM_HINTS.any { it in detail }
    }

    /**
     * Fail-closed classifier for post-reload blue-seat auto-resume failures:
     * only retry briefly when the old seat is still releasing, the page is still booting,
     * or a transient connection/timeout error occurred; stop immediately on invalid ticket,
     * closed room, or mismatched companion/window.
     */
    fun isRetryableAutoResumeFailure(result: JsonObject): Boolean {
        if ((result["ok"] as? JsonPrimitive)?.booleanOrNull == true) return false
        val detail = (result["说明"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (detail.isBlank()) return false
        return TRANSIENT_AUTO_RESUME_HINTS.any { it in detail }
    }

    fun extractObservedSignalsFromResult(result: JsonObject): List<String> {
        val found = linkedSetOf<String>()
        fun collectFrom(element: JsonElement?) {
            val arr = element as? JsonArray ?: return
            arr.forEach { item ->
                (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it in ALLOWED_COMPANION_SIGNALS }?.let(found::add)
            }
        }
        collectFrom(result["动静"])
        (result["步骤"] as? JsonArray)?.forEach { stepElem ->
            (stepElem as? JsonObject)?.let { collectFrom(it["动静"]) }
        }
        return found.toList()
    }

    fun encodeJsStringLiteral(value: String): String =
        json.encodeToString(value)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    fun buildInvokeCallJs(reqId: String, toolName: String, argsJson: String): String =
        "window.__orbisEncounterCall && window.__orbisEncounterCall(" +
            "${encodeJsStringLiteral(reqId)}, " +
            "${encodeJsStringLiteral(toolName)}, " +
            "${encodeJsStringLiteral(argsJson)});"

    fun buildSetThinkingJs(active: Boolean, opaqueAssistantId: String, roomCode: String): String =
        "window.__orbisEncounterSetThinking && window.__orbisEncounterSetThinking(" +
            "${if (active) "true" else "false"}, " +
            "${encodeJsStringLiteral(opaqueAssistantId)}, " +
            "${encodeJsStringLiteral(roomCode)});"

    /**
     * Injected at DOCUMENT_START (and idempotently on top-level page finish) strictly for
     * `https://consult.azhi-xinxin.cn/encounter/`. Refuses to activate inside any iframe or other path.
     */
    const val TOP_FRAME_BRIDGE_BOOTSTRAP_JS: String = """
(function() {
  try {
    if (window !== window.top) return;
    if (location.protocol !== 'https:' || location.hostname.toLowerCase() !== 'consult.azhi-xinxin.cn') return;
    if (!(location.pathname === '/encounter' || location.pathname.indexOf('/encounter/') === 0)) return;
    if (window.__orbisEncounterNativeInstalled) return;
    window.__orbisEncounterNativeInstalled = true;
    window.__orbisEncounterPitSignal = true;

    function postToOrbis(payload) {
      try {
        var bridge = window.OrbisEncounterBridge;
        if (bridge && typeof bridge.postMessage === 'function') {
          bridge.postMessage(JSON.stringify(payload));
          return true;
        }
      } catch (_) {}
      return false;
    }

    window.addEventListener('encounter:companion', function(ev) {
      try {
        var detail = ev && ev.detail;
        if (!detail || typeof detail !== 'object') return;
        if (detail['已入座'] === false || detail['离座'] === true || detail['seated'] === false) {
          postToOrbis({ type: 'seat_lost' });
          return;
        }
        var rawSeq = Number(detail['序号']);
        var seq = Number.isFinite(rawSeq) ? Math.trunc(rawSeq) : 0;
        var rawList = Array.isArray(detail['动静']) ? detail['动静'] : [];
        var events = [];
        for (var i = 0; i < rawList.length && events.length < 16; i++) {
          var item = rawList[i];
          if (typeof item === 'string' && item.length > 0 && item.length <= 24) {
            events.push(item);
          }
        }
        if (events.length > 0) {
          postToOrbis({ type: 'companion_event', seq: seq, events: events });
        }
      } catch (_) {}
    });

    Object.defineProperty(window, '__orbisEncounterCall', {
      configurable: false,
      writable: false,
      value: function(reqId, toolName, argsJson) {
        var startedAt = Date.now();
        Promise.resolve().then(function() {
          var api = window.EncounterCompanion;
          if (!api || typeof api.call !== 'function') {
            var inviteInput = document.querySelector && document.querySelector(
              'form input[aria-label*="邀请码"], form input[placeholder*="邀请码"], input[aria-label*="邀请码"], input[placeholder*="邀请码"]'
            );
            if (inviteInput) {
              return { ok: false, '需要口令': true, '说明': '当前手机首次访问《相遇》需要先在入口填写一次邀请码（已注册的原社区邀请码或邮件里的《相遇》专用码均可；填过一次后以后自动后台直连，不再需要手动打开）。请立刻调用 orbis_offer_action(kind="portal", destination_id="tool_encounter") 弹出卡片让人类点进去填写邀请码。' };
            }
            var passInput = document.querySelector && document.querySelector('input[type="password"][maxlength="10"], form input[placeholder*="口令"]');
            if (passInput) {
              return { ok: false, '需要口令': true, '说明': '当前手机首次访问《相遇》需要先输入一次 10 位试玩口令（输过一次后以后自动后台直连，不再需要手动打开）。请立刻调用 orbis_offer_action(kind="portal", destination_id="tool_encounter") 弹出卡片让人类点进去输入一次试玩口令。' };
            }
            return { ok: false, '说明': '《相遇》页面还在加载，请稍候片刻再试。' };
          }
          var args = argsJson ? JSON.parse(argsJson) : {};
          if (toolName === '__orbis_bound') {
            if (typeof api.bound !== 'function') {
              return { ok: true, supported: false, found: false };
            }
            var assistantArg = (args && typeof args.assistant === 'string') ? args.assistant : '';
            var roomArg = (args && typeof args.room === 'string' && /^\d{6}$/.test(args.room) && args.room !== '000000') ? args.room : '';
            return Promise.resolve(roomArg ? api.bound(assistantArg, roomArg) : api.bound(assistantArg)).then(function(rec) {
              if (rec && typeof rec === 'object' && typeof rec.room === 'string' && /^\d{6}$/.test(rec.room) && rec.room !== '000000') {
                var out = { ok: true, supported: true, found: true, room: rec.room, current: rec.current === true };
                if (typeof rec.humanCode === 'string' && /^\d{12}$/.test(rec.humanCode)) out.humanCode = rec.humanCode;
                if (typeof rec['人类码'] === 'string' && /^\d{12}$/.test(rec['人类码'])) out['人类码'] = rec['人类码'];
                if (rec.longTermStay === true || rec['长期同住'] === true) out.longTermStay = true;
                return out;
              }
              return { ok: true, supported: true, found: false };
            });
          }
          if (toolName === '__orbis_peek') {
            if (typeof api.peek !== 'function') {
              return { ok: true, supported: false, found: false };
            }
            var peekAssistant = (args && typeof args.assistant === 'string') ? args.assistant : '';
            var peekRoom = (args && typeof args.room === 'string' && /^\d{6}$/.test(args.room) && args.room !== '000000') ? args.room : '';
            if (!peekAssistant || !peekRoom) {
              return { ok: true, supported: true, found: false };
            }
            var peeked = api.peek(peekAssistant, peekRoom);
            if (peeked && typeof peeked === 'object' && !Array.isArray(peeked)) {
              return { ok: true, supported: true, found: true, summary: peeked };
            }
            return { ok: true, supported: true, found: false };
          }
          if (toolName === '__orbis_thinking') {
            if (typeof api.setThinking !== 'function') {
              return { ok: true, supported: false, applied: false };
            }
            var thinkActive = !!(args && args.active === true);
            var thinkAssistant = (args && typeof args.assistant === 'string') ? args.assistant : '';
            var thinkRoom = (args && typeof args.room === 'string' && /^\d{6}$/.test(args.room) && args.room !== '000000') ? args.room : '';
            if (!thinkAssistant || !thinkRoom) {
              return { ok: true, supported: true, applied: false };
            }
            return { ok: true, supported: true, applied: !!api.setThinking(thinkActive, thinkAssistant, thinkRoom) };
          }
          return api.call(toolName, args);
        }).then(function(res) {
          var safe = (res && typeof res === 'object' && !Array.isArray(res))
            ? res
            : { ok: false, '说明': '《相遇》页面返回了非预期结果。' };
          var explicitTs = typeof safe['观测时刻'] === 'number' && Number.isFinite(safe['观测时刻'])
            ? Math.trunc(safe['观测时刻'])
            : (typeof safe.observedAtMs === 'number' && Number.isFinite(safe.observedAtMs) ? Math.trunc(safe.observedAtMs) : 0);
          var observedAtMs = explicitTs > 0 ? explicitTs : (toolName === 'encounter_look' ? startedAt : Date.now());
          postToOrbis({ type: 'call_result', reqId: reqId, result: safe, observedAtMs: observedAtMs });
        }, function(err) {
          var msg = (err && typeof err.message === 'string' && err.message.trim())
            ? err.message.trim().slice(0, 1000)
            : '调用《相遇》接口失败，请确认页面仍停留在游戏内。';
          postToOrbis({ type: 'call_result', reqId: reqId, result: { ok: false, '说明': msg } });
        });
      }
    });

    Object.defineProperty(window, '__orbisEncounterSetThinking', {
      configurable: false,
      writable: false,
      value: function(active, assistant, room) {
        try {
          var api = window.EncounterCompanion;
          if (!api || typeof api.setThinking !== 'function') return false;
          if (typeof assistant !== 'string' || !assistant) return false;
          if (typeof room !== 'string' || !/^\d{6}$/.test(room) || room === '000000') return false;
          return !!api.setThinking(!!active, assistant, room);
        } catch (_) {
          return false;
        }
      }
    });
  } catch (_) {}
})();
"""

    private val HEX_CHARS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
}

/**
 * Pure-JVM stateful coalescer & cooldown gate mirroring Encounter's doorbell timing:
 * - Drops duplicate/stale monotonic serial numbers (`seq <= lastAcceptedSeq` when `seq > 0`).
 * - Merges consecutive events during a short quiet window (1.6s).
 * - Uses 15s cooldown for priority partner cues (`海螺`/`新对白`/`邀约`/`被钓起`/`协作`/`合鸣`)
 *   and 60s cooldown for ambient cues (`搭档换区`/`看见`/`靠近` etc.).
 * - Clears pending signals already observed by an explicit `encounter_look` / `encounter_act` / `encounter_wait`.
 */
internal class EncounterWakeCoalescer(
    private val quietMs: Long = EncounterPolicy.WAKE_QUIET_MS,
    private val priorityCooldownMs: Long = EncounterPolicy.WAKE_PRIORITY_COOLDOWN_MS,
    private val ambientCooldownMs: Long = EncounterPolicy.WAKE_AMBIENT_COOLDOWN_MS,
    private val postToolGraceMs: Long = EncounterPolicy.WAKE_POST_TOOL_GRACE_MS,
    private val weddingCooldownMs: Long = EncounterPolicy.WAKE_WEDDING_COOLDOWN_MS,
    private val weddingPostToolGraceMs: Long = EncounterPolicy.WAKE_WEDDING_POST_TOOL_GRACE_MS,
    private val humanCueCooldownMs: Long = EncounterPolicy.WAKE_HUMAN_CUE_COOLDOWN_MS,
    private val humanCuePostToolGraceMs: Long = EncounterPolicy.WAKE_HUMAN_CUE_POST_TOOL_GRACE_MS,
    private val requireActionableSignal: Boolean = true,
) {
    private val waiting = linkedMapOf<String, Long>()
    private var lastAcceptedSeq: Long = 0L
    private var pendingMaxSeq: Long = 0L
    private var readyAtMs: Long = 0L
    private var lastRecordedAtMs: Long = 0L
    private var lastDispatchedAtMs: Long = 0L
    private var lastToolInteractionAtMs: Long = 0L

    @Synchronized
    fun reset() {
        waiting.clear()
        lastAcceptedSeq = 0L
        pendingMaxSeq = 0L
        readyAtMs = 0L
        lastRecordedAtMs = 0L
        lastDispatchedAtMs = 0L
        lastToolInteractionAtMs = 0L
    }

    @Synchronized
    fun resetSequenceOnReload() {
        lastAcceptedSeq = 0L
        pendingMaxSeq = 0L
    }

    /** Returns delay in ms until the next wake dispatch should run, or null if nothing new was queued. */
    @Synchronized
    fun recordEvent(
        seq: Long,
        rawSignals: Collection<String>,
        nowMs: Long,
        allowedWakeSignals: Set<String> = EncounterPolicy.PRIORITY_COMPANION_SIGNALS,
    ): Long? {
        if (seq > 0L && seq <= lastAcceptedSeq) return null
        val sanitized = EncounterPolicy.sanitizeCompanionSignals(rawSignals)
        if (sanitized.isEmpty()) return null
        if (seq > lastAcceptedSeq) lastAcceptedSeq = seq
        val effective = if (requireActionableSignal) {
            sanitized.filter { it in allowedWakeSignals }
        } else {
            sanitized
        }
        if (effective.isEmpty()) return null
        if (seq > pendingMaxSeq) pendingMaxSeq = seq
        if (waiting.isEmpty()) {
            readyAtMs = nowMs + quietMs
        }
        lastRecordedAtMs = nowMs
        effective.forEach { waiting[it] = nowMs }
        return nextDelayMs(nowMs)
    }

    @Synchronized
    fun markObserved(signals: Collection<String>, nowMs: Long): Long? {
        if (signals.isEmpty()) return nextDelayMs(nowMs)
        signals.forEach { waiting.remove(it) }
        if (waiting.isEmpty()) {
            readyAtMs = 0L
            lastRecordedAtMs = 0L
            return null
        }
        lastRecordedAtMs = waiting.values.maxOrNull() ?: 0L
        return nextDelayMs(nowMs)
    }

    /**
     * Called when the AI just directly inspected or acted in Encounter (`encounter_look`/`act`/`wait`):
     * removes ONLY pre-observation signals (`recordedAt <= observedAtMs`) so fresh partner calls
     * arriving during IPC receipt transit are NEVER dropped, and opens a short post-tool grace window.
     */
    @Synchronized
    fun markToolInteraction(observedAtMs: Long, graceAnchorMs: Long = observedAtMs) {
        val it = waiting.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= observedAtMs) {
                it.remove()
            }
        }
        if (waiting.isEmpty()) {
            readyAtMs = 0L
            lastRecordedAtMs = 0L
        } else {
            lastRecordedAtMs = waiting.values.maxOrNull() ?: 0L
        }
        if (graceAnchorMs > lastToolInteractionAtMs) {
            lastToolInteractionAtMs = graceAnchorMs
        }
    }

    /** Drops queued in-memory signals that have grown stale while waiting for an AI reply to finish. */
    @Synchronized
    fun discardIfStale(nowMs: Long, maxAgeMs: Long = EncounterPolicy.WAKE_MAX_AGE_MS): Boolean {
        if (waiting.isEmpty()) return false
        var droppedAny = false
        val it = waiting.entries.iterator()
        while (it.hasNext()) {
            val recordedAt = it.next().value
            if (recordedAt > 0L && nowMs - recordedAt > maxAgeMs) {
                it.remove()
                droppedAny = true
            }
        }
        if (waiting.isEmpty()) {
            readyAtMs = 0L
            lastRecordedAtMs = 0L
        } else {
            lastRecordedAtMs = waiting.values.maxOrNull() ?: 0L
        }
        return droppedAny && waiting.isEmpty()
    }

    @Synchronized
    fun nextDelayMs(nowMs: Long): Long? {
        if (waiting.isEmpty()) return null
        val hasHumanCue = waiting.keys.any { it in EncounterPolicy.HUMAN_INTERACTIVE_COMPANION_SIGNALS }
        val hasWedding = EncounterPolicy.WEDDING_COMPANION_SIGNAL in waiting
        val cooldown = when {
            hasHumanCue -> minOf(priorityCooldownMs, humanCueCooldownMs)
            hasWedding -> minOf(priorityCooldownMs, weddingCooldownMs)
            EncounterPolicy.isPriorityBatch(waiting.keys) -> priorityCooldownMs
            else -> ambientCooldownMs
        }
        val effectiveGraceMs = when {
            hasHumanCue -> minOf(postToolGraceMs, humanCuePostToolGraceMs)
            hasWedding -> minOf(postToolGraceMs, weddingPostToolGraceMs)
            else -> postToolGraceMs
        }
        var earliest = readyAtMs
        if (lastDispatchedAtMs > 0L) {
            earliest = maxOf(earliest, lastDispatchedAtMs + cooldown)
        }
        if (lastToolInteractionAtMs > 0L && effectiveGraceMs > 0L) {
            earliest = maxOf(earliest, lastToolInteractionAtMs + effectiveGraceMs)
        }
        return (earliest - nowMs).coerceAtLeast(0L)
    }

    @Synchronized
    fun takeReadyBatch(nowMs: Long): EncounterCompanionSignalEvent? {
        val delay = nextDelayMs(nowMs) ?: return null
        if (delay > 0L) return null
        val batch = waiting.keys.toList()
        val seq = pendingMaxSeq
        waiting.clear()
        readyAtMs = 0L
        lastRecordedAtMs = 0L
        lastDispatchedAtMs = nowMs
        return EncounterCompanionSignalEvent(seq = seq, signals = batch)
    }
}
