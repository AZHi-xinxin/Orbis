package me.rerere.rikkahub.data.orbis.encounter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.lastActiveTurnUserIndex

private val FOLDABLE_ENCOUNTER_TOOLS = setOf(
    ENCOUNTER_TOOL_LOOK,
    ENCOUNTER_TOOL_ACT,
    ENCOUNTER_TOOL_WAIT,
)

private val encounterFoldJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

internal const val ENCOUNTER_FOLDED_FRAME_PREFIX = "[相遇旧帧已折叠]"
private const val ENCOUNTER_MIN_FOLDABLE_CHARS = 220

/**
 * Request-only projection that folds stale Encounter tool frame outputs (`encounter_look`,
 * `encounter_act`, `encounter_wait`) into compact lossless-story one-liners so long continuous
 * play & in-game chatting never balloons context or drags thinking latency.
 *
 * - Never mutates persisted Room history or UI display bubbles.
 * - Preserves full verbatim JSON for the latest [keepRecentInTurnMin]..([keepRecentInTurnMin]+[inTurnFoldStride]-1)
 *   frames in the active turn using strided chunk folding (keeps prompt-cache prefix stable 75% of
 *   the time inside an active turn, and 100% stable across the entire historical prefix!).
 * - Preserves ALL in-game chat (`说 ...`, `留话 ...`, `搭档说`), `同行路记`, `这一路`, `小插曲`,
 *   `节庆`, `风铃夜`, `门牌`, `跟随中`, `动静`, and failure/notice text when folding older frames;
 *   never folds `encounter_join`, `encounter_leave`, `查号`, or receipts containing `人类码`.
 */
internal fun projectEncounterToolFramesForRequest(
    messages: List<UIMessage>,
    keepRecentInTurnMin: Int = 3,
    inTurnFoldStride: Int = 4,
    keepRecentHistory: Int = 1,
): List<UIMessage> {
    if (messages.isEmpty()) return messages
    val activeTurnStart = lastActiveTurnUserIndex(messages).coerceAtLeast(0)

    data class CandidateRef(val messageIndex: Int, val partIndex: Int)

    val historyCandidates = mutableListOf<CandidateRef>()
    val inTurnCandidates = mutableListOf<CandidateRef>()

    for (msgIdx in messages.indices) {
        val parts = messages[msgIdx].parts
        for (partIdx in parts.indices) {
            val part = parts[partIdx] as? UIMessagePart.Tool ?: continue
            if (!isFoldableEncounterTool(part)) continue
            val ref = CandidateRef(msgIdx, partIdx)
            if (msgIdx < activeTurnStart) {
                historyCandidates.add(ref)
            } else {
                inTurnCandidates.add(ref)
            }
        }
    }

    val toFold = hashSetOf<CandidateRef>()
    val histFoldCount = (historyCandidates.size - keepRecentHistory.coerceAtLeast(0)).coerceAtLeast(0)
    for (i in 0 until histFoldCount) {
        toFold.add(historyCandidates[i])
    }

    val safeKeepMin = keepRecentInTurnMin.coerceAtLeast(1)
    val safeStride = inTurnFoldStride.coerceAtLeast(1)
    val inTurnExcess = inTurnCandidates.size - safeKeepMin
    val inTurnFoldCount = if (inTurnExcess >= safeStride) {
        (inTurnExcess / safeStride) * safeStride
    } else {
        0
    }
    for (i in 0 until inTurnFoldCount) {
        toFold.add(inTurnCandidates[i])
    }

    if (toFold.isEmpty()) return messages

    var anyChanged = false
    val result = ArrayList<UIMessage>(messages.size)
    for (msgIdx in messages.indices) {
        val message = messages[msgIdx]
        var msgChanged = false
        val newParts = ArrayList<UIMessagePart>(message.parts.size)
        for (partIdx in message.parts.indices) {
            val part = message.parts[partIdx]
            if (part is UIMessagePart.Tool && CandidateRef(msgIdx, partIdx) in toFold) {
                val foldedPart = foldSingleEncounterToolPart(part)
                if (foldedPart !== part) {
                    msgChanged = true
                    anyChanged = true
                }
                newParts.add(foldedPart)
            } else {
                newParts.add(part)
            }
        }
        result.add(if (msgChanged) message.copy(parts = newParts) else message)
    }
    return if (anyChanged) result else messages
}

private fun isFoldableEncounterTool(part: UIMessagePart.Tool): Boolean {
    if (!part.isExecuted) return false
    if (part.toolName !in FOLDABLE_ENCOUNTER_TOOLS) return false
    val textOut = part.output.firstOrNull { it is UIMessagePart.Text } as? UIMessagePart.Text ?: return false
    if (textOut.text.length < ENCOUNTER_MIN_FOLDABLE_CHARS) return false
    if (textOut.text.startsWith(ENCOUNTER_FOLDED_FRAME_PREFIX)) return false
    // Never fold live room-code / human-code query receipts
    if ("\"人类码\"" in textOut.text || "\"humanCode\"" in textOut.text) return false
    if (part.toolName == ENCOUNTER_TOOL_ACT && "\"查号\"" in part.input) return false
    return true
}

private fun foldSingleEncounterToolPart(part: UIMessagePart.Tool): UIMessagePart.Tool {
    val textIndex = part.output.indexOfFirst { it is UIMessagePart.Text }
    if (textIndex < 0) return part
    val originalTextPart = part.output[textIndex] as UIMessagePart.Text
    val raw = originalTextPart.text
    val obj = runCatching { encounterFoldJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return part

    val summary = buildFoldedEncounterSummary(part.toolName, part.input, obj)
    if (summary.length >= raw.length) return part

    val updatedOutput = part.output.toMutableList()
    updatedOutput[textIndex] = originalTextPart.copy(text = summary)
    return part.copy(output = updatedOutput)
}

internal fun buildFoldedEncounterSummary(
    toolName: String,
    argumentsJson: String,
    obj: JsonObject,
): String {
    val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull
    val place = (obj["地点"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val indoorRoom = ((obj["后宅"] as? JsonObject)?.get("房间") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val travelMode = (obj["赶路方式"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    val following = EncounterPolicy.extractFollowingState(obj)
    val roomCode = EncounterPolicy.extractValidRoomCode(obj)

    val segments = mutableListOf<String>()
    val headerParts = mutableListOf<String>()
    if (place.isNotEmpty()) headerParts.add(place)
    if (indoorRoom.isNotEmpty() && indoorRoom !in place) headerParts.add("后宅:$indoorRoom")
    if (roomCode != null) headerParts.add("门牌:$roomCode")
    if (following == true) headerParts.add("跟随中")
    else if (travelMode.isNotEmpty()) headerParts.add(travelMode)
    if (ok == false) headerParts.add("失败")

    val header = if (headerParts.isEmpty()) toolName else "${toolName}(${headerParts.joinToString(" · ")})"
    segments.add("$ENCOUNTER_FOLDED_FRAME_PREFIX $header")

    // Preserve executed commands (especially any in-game `说 ...` / `留话 ...` speech lines!)
    if (toolName == ENCOUNTER_TOOL_ACT) {
        val steps = extractActStepsFromArgs(argumentsJson)
        if (steps.isNotEmpty()) {
            segments.add("执行:${steps.joinToString(" → ")}")
        }
    }

    // Preserve ALL partner speech (prefer new `搭档消息` array, fallback to legacy `搭档说`) and story/journey digests verbatim
    val partnerMessages = extractPartnerMessages(obj["搭档消息"])
    if (!partnerMessages.isNullOrBlank()) {
        segments.add("搭档消息:$partnerMessages")
    } else {
        val partnerSaid = extractReadableField(obj["搭档说"])
        if (!partnerSaid.isNullOrBlank()) {
            segments.add("搭档说:$partnerSaid")
        }
    }
    val roadNotes = extractReadableField(obj["同行路记"])
    if (!roadNotes.isNullOrBlank()) {
        segments.add("同行路记:$roadNotes")
    }
    val alongTheWay = extractReadableField(obj["这一路"])
    if (!alongTheWay.isNullOrBlank()) {
        segments.add("这一路:$alongTheWay")
    }
    val extras = extractReadableField(obj["小插曲"])
    if (!extras.isNullOrBlank()) {
        segments.add("小插曲:$extras")
    }
    val festival = extractReadableField(obj["节庆"])
    if (!festival.isNullOrBlank()) {
        segments.add("节庆:$festival")
    }
    val bellNight = extractReadableField(obj["风铃夜"])
    if (!bellNight.isNullOrBlank()) {
        segments.add("风铃夜:$bellNight")
    }
    val newYearSky = extractReadableField(obj["跨年"])
    if (!newYearSky.isNullOrBlank()) {
        segments.add("跨年:${newYearSky.take(120)}")
    }
    val newYearPacket = extractReadableField(obj["跨年红包"])
    if (!newYearPacket.isNullOrBlank()) {
        segments.add("跨年红包:${newYearPacket.take(80)}")
    }
    val newYearCharm = extractReadableField(obj["新年挂饰"])
    if (!newYearCharm.isNullOrBlank()) {
        segments.add("新年挂饰:${newYearCharm.take(80)}")
    }
    val dawnCrown = extractReadableField(obj["初照鹿冕"])
    if (!dawnCrown.isNullOrBlank()) {
        segments.add("初照鹿冕:${dawnCrown.take(80)}")
    }
    val fireworks = extractReadableField(obj["烟花"])
    if (!fireworks.isNullOrBlank()) {
        segments.add("烟花:${fireworks.take(200)}")
    }
    val fireworkReceipt = extractReadableField(obj["烟花回执"])
    if (!fireworkReceipt.isNullOrBlank()) {
        segments.add("烟花回执:${fireworkReceipt.take(180)}")
    }
    val encounterCritter = extractReadableField(obj["奇遇"])
    if (!encounterCritter.isNullOrBlank()) {
        segments.add("奇遇:$encounterCritter")
    }
    val behindTrail = extractReadableField(obj["身后"])
    if (!behindTrail.isNullOrBlank()) {
        segments.add("身后:$behindTrail")
    }
    val weddingStatus = extractWeddingStatusSummary(obj["婚礼"])
    if (!weddingStatus.isNullOrBlank()) {
        segments.add("婚礼:$weddingStatus")
    }
    val pointedTarget = extractReadableField(obj["指物"])
    if (!pointedTarget.isNullOrBlank()) {
        segments.add("指物:${pointedTarget.take(80)}")
    }
    val neighbors = extractReadableField(obj["街坊"])
    if (!neighbors.isNullOrBlank()) {
        segments.add("街坊:${neighbors.take(80)}")
    }
    val valleyReceipts = EncounterPolicy.summarizeValleyReceipts(obj["山谷回执"])
    if (!valleyReceipts.isNullOrBlank()) {
        segments.add("山谷回执:${valleyReceipts.take(240)}")
    }
    val valleyStatus = extractValleyStatusSummary(obj["山谷"])
    if (!valleyStatus.isNullOrBlank()) {
        segments.add("山谷:$valleyStatus")
    }
    val pitStatus = extractPitStatusSummary(obj["三坑"])
    if (!pitStatus.isNullOrBlank()) {
        segments.add("三坑:$pitStatus")
    }
    val pitGallery = extractPitGallerySummary(obj["三坑图鉴"])
    if (!pitGallery.isNullOrBlank()) {
        segments.add("三坑图鉴:$pitGallery")
    }
    // Preserve solo errand (`去送信`/`看差事`/`停送信`) & Miner (`听矿人`/`找活`/`定制首饰`) receipts verbatim-compact
    val errandStatus = (obj["状态"] as? JsonPrimitive)?.contentOrNull?.trim()
    val errandDetail = extractReadableField(obj["差事"])
    if (!errandDetail.isNullOrBlank()) {
        val statusPrefix = if (!errandStatus.isNullOrEmpty()) "${errandStatus.take(24)} · " else ""
        segments.add("差事:${statusPrefix}${errandDetail.take(180)}")
    } else if (!errandStatus.isNullOrEmpty() && place.isEmpty()) {
        segments.add("状态:${errandStatus.take(40)}")
    }
    val mineSight = extractReadableField(obj["见闻"])
    if (!mineSight.isNullOrBlank()) {
        segments.add("见闻:${mineSight.take(420)}")
    }
    val mineChoices = extractReadableField(obj["可选"])
    if (!mineChoices.isNullOrBlank()) {
        segments.add("可选:${mineChoices.take(200)}")
    }
    val mineLedger = extractReadableField(obj["账本"])
    if (!mineLedger.isNullOrBlank()) {
        segments.add("账本:${mineLedger.take(180)}")
    }
    val mineDiary = extractReadableField(obj["手记"])
    if (!mineDiary.isNullOrBlank()) {
        segments.add("手记:${mineDiary.take(100)}")
    }
    if ((obj["重复回执"] as? JsonPrimitive)?.booleanOrNull == true) {
        segments.add("重复回执:true")
    }
    val soloAdventure = extractReadableField(obj["独自冒险"])
    if (!soloAdventure.isNullOrBlank()) {
        segments.add("独自冒险:${soloAdventure.take(120)}")
    }
    val signals = extractStringList(obj["动静"])
    if (signals.isNotEmpty()) {
        segments.add("动静:${signals.joinToString("、")}")
    }

    // Preserve batch & resume metadata (`动作批号` / `执行状态` / `可继续` / `继续指令` / `待继续` / `暂停原因`)
    val batchId = (obj["动作批号"] as? JsonPrimitive)?.contentOrNull?.trim()
    val execState = (obj["执行状态"] as? JsonPrimitive)?.contentOrNull?.trim()
    val canResume = (obj["可继续"] as? JsonPrimitive)?.booleanOrNull
    val resumeCmd = (obj["继续指令"] as? JsonPrimitive)?.contentOrNull?.trim()
    val pendingSteps = extractReadableField(obj["待继续"])
    val pauseReason = (obj["暂停原因"] as? JsonPrimitive)?.contentOrNull?.trim()
    val batchMeta = buildList {
        if (!batchId.isNullOrEmpty()) add("动作批号:$batchId")
        if (!execState.isNullOrEmpty()) add("执行状态:$execState")
        if (canResume != null) add("可继续:$canResume")
        if (!resumeCmd.isNullOrEmpty()) add("继续指令:$resumeCmd")
        if (!pendingSteps.isNullOrEmpty()) add("待继续:${pendingSteps.take(120)}")
        if (!pauseReason.isNullOrEmpty()) add("暂停原因:${pauseReason.take(80)}")
    }
    if (batchMeta.isNotEmpty()) segments.add(batchMeta.joinToString("，"))

    // Preserve concise failure / key notice details
    val stopReason = (obj["停步原因"] as? JsonPrimitive)?.contentOrNull?.trim()
    if (!stopReason.isNullOrEmpty()) segments.add("停步:$stopReason")

    val keyHint = (obj["关键提示"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?: (obj["提示"] as? JsonPrimitive)?.contentOrNull?.trim()
    if (!keyHint.isNullOrEmpty()) segments.add("提示:${keyHint.take(120)}")

    val explanation = (obj["说明"] as? JsonPrimitive)?.contentOrNull?.trim()
    if (!explanation.isNullOrEmpty() && (ok == false || explanation.length <= 120)) {
        val maxLen = if (ok == false) 420 else 140
        segments.add("说明:${explanation.take(maxLen)}")
    }

    // Preserve step execution outcomes (`步`/`动作`/`成功`/`状态` distinguishing committed vs unexecuted, plus legacy failures)
    val stepSummary = extractStepOutcomeSummary(obj["步骤"])
    if (stepSummary.isNotEmpty()) {
        segments.add("步骤:${stepSummary.joinToString("；")}")
    }

    return segments.joinToString(" | ")
}

private fun extractPartnerMessages(element: kotlinx.serialization.json.JsonElement?): String? {
    val arr = element as? JsonArray ?: return null
    val lines = arr.mapNotNull { item ->
        when (item) {
            is JsonObject -> {
                val body = (item["正文"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (item["内容"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (item["text"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (body.isNullOrEmpty()) return@mapNotNull null
                val num = (item["编号"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!num.isNullOrEmpty()) "#$num $body" else body
            }
            is JsonPrimitive -> item.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }
    return lines.takeIf { it.isNotEmpty() }?.joinToString("；")
}

private fun extractActStepsFromArgs(argumentsJson: String): List<String> {
    val obj = runCatching { encounterFoldJson.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
        ?: return emptyList()
    val arr = obj["steps"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { elem ->
        val s = (elem as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        // Never truncate in-game speech (`说 ...` / `留话 ...`), ring-gift speech (`单膝赠戒 ...` / `回应并戴上 ...`),
        // or Miner diary/custom-jewelry engraving (`探矿 写手记 ...` / `探矿 定制 ...`);
        // preserve longer Valley/Three-Pits/Miner commands
        if (s.startsWith("说 ") || s.startsWith("留话 ") || s.startsWith("单膝赠戒 ") || s.startsWith("回应并戴上 ") ||
            s.startsWith("探矿 写手记 ") || s.startsWith("写手记 ") || s.startsWith("探矿 定制 ") || s.startsWith("定制 ")
        ) s
        else if (s.startsWith("布阵 ") || s.startsWith("配时 ") || s.startsWith("探矿 ") || s.startsWith("听矿人 ") ||
            s.startsWith("提议预算 ") || s.startsWith("去送信 ")
        ) s.take(140)
        else s.take(40)
    }
}

private fun extractStringList(element: kotlinx.serialization.json.JsonElement?): List<String> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
}

private fun extractWeddingStatusSummary(element: kotlinx.serialization.json.JsonElement?): String? {
    val obj = element as? JsonObject ?: return null
    val parts = mutableListOf<String>()
    val progress = (obj["进度"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    if (progress != null) {
        parts.add("进度:${progress.take(24)}")
    }
    val recited = obj["已宣读"]
    when (recited) {
        is JsonArray -> if (recited.isNotEmpty()) parts.add("已宣读:${recited.size}人")
        is JsonPrimitive -> if (!recited.contentOrNull.isNullOrBlank()) parts.add("已宣读")
        else -> if (progress == "宣读誓词") parts.add("未宣读")
    }
    val certRaw = (obj["证书"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    if (certRaw != null) {
        parts.add(if ("遗失" in certRaw) "证书:遗失" else "证书:已领")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("，")
}

private fun extractValleyStatusSummary(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null) return null
    if (element is JsonPrimitive) {
        return element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(80)
    }
    val obj = element as? JsonObject ?: return null
    val parts = mutableListOf<String>()
    val title = (obj["关卡"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val level = (obj["level"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val boardNo = (obj["盘面号"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val run = (obj["run"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val rev = (obj["rev"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val phase = (obj["此刻"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["phase"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["阶段"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val walked = (obj["已走"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val beat = (obj["beat"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["拍"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val hp = (obj["红心"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["hp"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["心"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val scene = (obj["现场"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val weapon = (obj["武器"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val memorial = (obj["纪念"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    if (title != null) parts.add(title.take(20))
    else if (level != null) parts.add("第${level}关")
    if (boardNo != null) parts.add(boardNo.take(16))
    else if (run != null && rev != null) parts.add("V$run.$rev")
    if (phase != null) parts.add("阶段:${phase.take(16)}")
    if (walked != null) parts.add(walked.take(12))
    else if (beat != null) parts.add("第${beat}拍")
    if (hp != null) parts.add("${hp}心")
    if (weapon != null) parts.add("武器:${weapon.take(14)}")
    if (scene != null) parts.add(scene.take(40))
    if (memorial != null) parts.add(memorial.take(36))
    val note = (obj["动静"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: (obj["note"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    if (note != null) parts.add(note.take(48))
    return parts.takeIf { it.isNotEmpty() }?.joinToString("，")
}

private fun extractPitStatusSummary(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null) return null
    if (element is JsonPrimitive) {
        return element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(100)
    }
    val obj = element as? JsonObject ?: return null
    val parts = mutableListOf<String>()
    (obj["关卡"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(24)) }
    (obj["局号"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(16)) }
    (obj["剩余重排"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add("重排:$it") }
    (obj["现场"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(48)) }
    extractReadableField(obj["已交秒数"])?.let { parts.add("已交:${it.take(48)}") }
    (obj["进展"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(48)) }
    (obj["复盘"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add("复盘:${it.take(48)}") }
    (obj["宝箱"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add("宝箱:${it.take(24)}") }
    (obj["合拍"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(40)) }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("，")?.take(240)
}

private fun extractPitGallerySummary(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null) return null
    if (element is JsonPrimitive) {
        return element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(100)
    }
    val obj = element as? JsonObject ?: return null
    val parts = mutableListOf<String>()
    (obj["回执"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it.take(64)) }
    extractReadableField(obj["收藏"])?.let { parts.add("收藏:${it.take(64)}") }
    extractReadableField(obj["穿戴"])?.let { parts.add("穿戴:${it.take(64)}") }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("，")?.take(180)
}

private fun extractReadableField(element: kotlinx.serialization.json.JsonElement?): String? = when (element) {
    null -> null
    is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    is JsonArray -> element.mapNotNull { extractReadableField(it) }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("；")
    is JsonObject -> element.entries.mapNotNull { (k, v) ->
        val text = extractReadableField(v) ?: return@mapNotNull null
        "$k:$text"
    }.takeIf { it.isNotEmpty() }?.joinToString("，")
}

private fun extractStepOutcomeSummary(element: kotlinx.serialization.json.JsonElement?): List<String> {
    val arr = element as? JsonArray ?: return emptyList()
    val out = mutableListOf<String>()
    for (item in arr) {
        val stepObj = item as? JsonObject ?: continue
        val stepNo = (stepObj["步"] as? JsonPrimitive)?.contentOrNull?.trim()
        val action = (stepObj["动作"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (stepObj["指令"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (stepObj["step"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: ""
        val status = (stepObj["状态"] as? JsonPrimitive)?.contentOrNull?.trim()
        val succeeded = (stepObj["成功"] as? JsonPrimitive)?.booleanOrNull
            ?: (stepObj["ok"] as? JsonPrimitive)?.booleanOrNull
        val msg = (stepObj["说明"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (stepObj["结果"] as? JsonObject)?.get("说明")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }

        // Keep explicit new-schema state (`已提交` / `未执行` / failure) or any legacy failure (`ok == false`).
        val hasNotableStatus = !status.isNullOrEmpty() && (
            status in setOf("已提交", "未执行", "已暂停", "已跳过", "失败") || succeeded == false
            )
        if (hasNotableStatus || succeeded == false) {
            val prefix = buildString {
                if (!stepNo.isNullOrEmpty()) append("第${stepNo}步")
                if (action.isNotEmpty()) {
                    if (isNotEmpty()) append(" ")
                    append(action.take(32))
                }
            }
            val detail = buildList {
                if (!status.isNullOrEmpty()) add(status)
                else if (succeeded == false) add("失败")
                if (!msg.isNullOrEmpty()) add(msg.take(if (succeeded == false) 180 else 60))
            }.joinToString(":")
            out.add(if (prefix.isNotEmpty()) "$prefix→$detail" else detail)
        }
    }
    return out.take(8)
}
