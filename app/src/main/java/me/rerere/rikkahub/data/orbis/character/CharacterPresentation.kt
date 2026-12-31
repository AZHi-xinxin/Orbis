package me.rerere.rikkahub.data.orbis.character

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable enum class CharacterAssetKind { POSE, EXPRESSION, ROOM_DAY, ROOM_NIGHT, CARD }

/** Opaque content-addressed local images; never executable paths or URLs. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class CharacterAsset(
    val id: String, val kind: CharacterAssetKind, val tag: String,
    val sha256: String, val width: Int, val height: Int,
    val emotion: String = "calm",
    // Display-only framing for busts with a straight waist cutoff. Original PNG stays intact.
    val trimBodyAtCardEdge: Boolean = false,
    val faceAnchor: CharacterFaceAnchor? = null,
    // Explicit opt-in; private/imported art is never recolored by filename or visual guessing.
    val colorModel: String? = null,
    // Optional human display name (max 16 chars) for custom poses/expressions/cards.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val label: String? = null,
)
/** Human calibrated compatible face patches. No automatic identity/landmark inference. */
@Serializable data class CharacterFaceAnchor(val group: String, val x: Float, val y: Float, val width: Float, val height: Float)
@Serializable data class CharacterExpressionPolicy(val allowed: List<String>, val expiresAt: Long)
@OptIn(ExperimentalSerializationApi::class)
@Serializable data class CharacterPresentation(
    val assets: List<CharacterAsset> = emptyList(),
    val widgetAssetId: String? = null,
    val scene: String = "living",
    val card: String = "cloud-blue",
    val greeting: String = "",
    val expressionPolicy: CharacterExpressionPolicy? = null,
    val widgetExpressionId: String? = null,
    val colors: CharacterColors = CharacterColors(),
    val widgetCardAlpha: Float = 1.0f,
    val widgetTextColor: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val todayNote: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val todayNoteDate: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val showTodayNoteOnWidget: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val widgetTouchBodyEnabled: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val widgetUnlockRefreshEnabled: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val widgetUnlockGreetings: List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val widgetUnlockQuietStart: String? = "23:00",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val widgetUnlockQuietEnd: String? = "07:00",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val builtinDefaultSuppressed: Boolean = false,
)

/** Preset pose tags (all satisfy `assetId`) and their Chinese labels for widget asset management. */
val characterPosePresets: List<Pair<String, String>> = listOf(
    "pose-neutral" to "自然站立",
    "pose-wave" to "挥手打招呼",
    "pose-invite" to "伸手邀请",
    "pose-arms" to "抱臂",
    "pose-cup" to "捧杯",
    "pose-think" to "托腮思考",
    "pose-heart" to "比心",
    "pose-hug" to "张手抱抱",
    "pose-study" to "学习工作",
    "pose-relax" to "放松休息",
    "pose-sleep" to "晚安困倦",
    "pose-cheer" to "开心加油",
    "pose-listen" to "认真倾听",
    "pose-explain" to "比划讲解",
    "pose-stretch" to "伸懒腰",
)

val characterEmotionDisplayNames: Map<String, String> = linkedMapOf(
    "calm" to "平静",
    "smile" to "笑",
    "cry" to "哭",
    "think" to "思考",
    "angry" to "怒",
    "shy" to "害羞",
    "sleepy" to "困",
    "excited" to "激动",
)

private val legacyPoseLabels = mapOf(
    "neutral" to "自然站立",
    "invite" to "伸手邀请",
    "wave" to "挥手打招呼",
    "arms" to "抱臂",
    "fold" to "抱臂",
    "cup" to "捧杯",
    "mug" to "捧杯",
    "think" to "托腮思考",
    "heart" to "比心",
    "hug" to "张手抱抱",
    "study" to "学习工作",
    "relax" to "放松休息",
    "sleep" to "晚安困倦",
    "cheer" to "开心加油",
    "stretch" to "伸懒腰",
    "listen" to "认真倾听",
    "explain" to "比划讲解",
)

private val posePresetLabelMap: Map<String, String> = characterPosePresets.toMap()

fun normalizePosePresetTag(tag: String): String? {
    if (tag in posePresetLabelMap) return tag
    val prefixed = "pose-${tag.removePrefix("pose-")}"
    if (prefixed in posePresetLabelMap) return prefixed
    return when (tag.removePrefix("pose-")) {
        "fold" -> "pose-arms"
        "mug" -> "pose-cup"
        else -> null
    }
}

fun characterPoseDisplayLabel(tag: String, customLabel: String? = null): String {
    customLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    posePresetLabelMap[tag]?.let { return it }
    legacyPoseLabels[tag.removePrefix("pose-")]?.let { return it }
    return "自定义动作"
}

fun CharacterAsset.displayLabel(): String = when (kind) {
    CharacterAssetKind.POSE -> characterPoseDisplayLabel(tag, label)
    CharacterAssetKind.EXPRESSION -> label?.trim()?.takeIf { it.isNotEmpty() }
        ?: characterEmotionDisplayNames[emotion]
        ?: "表情"
    CharacterAssetKind.CARD -> label?.trim()?.takeIf { it.isNotEmpty() } ?: "自定义"
    else -> label?.trim()?.takeIf { it.isNotEmpty() } ?: tag
}

const val WIDGET_CARD_TRANSPARENT = "transparent"
const val WIDGET_CARD_FROSTED_LIGHT = "frosted-light"
const val WIDGET_CARD_FROSTED_DARK = "frosted-dark"
val characterSpecialWidgetCards = listOf(WIDGET_CARD_TRANSPARENT, WIDGET_CARD_FROSTED_LIGHT, WIDGET_CARD_FROSTED_DARK)
private val widgetHexColorRegex = Regex("#[0-9A-Fa-f]{6}")

data class WidgetColorPreset(val hex: String?, val label: String, val previewArgb: Long)
val widgetTextColorPresets = listOf(
    WidgetColorPreset(null, "默认深青", 0xFF283B40L),
    WidgetColorPreset("#FFFFFF", "纯白", 0xFFFFFFFFL),
    WidgetColorPreset("#FFF6E8", "暖象牙", 0xFFFFF6E8L),
    WidgetColorPreset("#1C2329", "炭黑", 0xFF1C2329L),
    WidgetColorPreset("#FFD6E7", "樱花粉", 0xFFFFD6E7L),
    WidgetColorPreset("#D8D2F2", "浅暮紫", 0xFFD8D2F2L),
    WidgetColorPreset("#CFE8FF", "浅冰蓝", 0xFFCFE8FFL),
)

data class WidgetTextColors(val primaryArgb: Int, val secondaryArgb: Int)

fun normalizeWidgetTextColorHex(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val withHash = if (trimmed.startsWith("#")) trimmed else "#$trimmed"
    return withHash.uppercase().takeIf { widgetHexColorRegex.matches(it) }
}

fun resolveWidgetTextColors(hex: String?): WidgetTextColors {
    val normalized = normalizeWidgetTextColorHex(hex)
        ?: return WidgetTextColors(primaryArgb = 0xFF283B40.toInt(), secondaryArgb = 0xFF465C60.toInt())
    val rgb = normalized.substring(1).toInt(16) and 0x00FFFFFF
    return WidgetTextColors(
        primaryArgb = (0xFF shl 24) or rgb,
        secondaryArgb = (0xCC shl 24) or rgb,
    )
}

fun resolveEffectiveWidgetCardAlpha(card: String, alpha: Float): Float {
    if (card == WIDGET_CARD_TRANSPARENT) return 0f
    return alpha.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
}

data class WidgetGreetingPage(val text: String, val pageIndex: Int, val pageCount: Int)

data class WidgetAdaptiveLayout(
    val widgetWidthDp: Int = 340,
    val stageHeightDp: Int,
    val cardTopMarginDp: Int,
    val cardBottomMarginDp: Int,
    val textStartMarginDp: Int,
    val textVerticalPaddingDp: Int,
    val titleSizeDp: Float,
    val dateSizeDp: Float,
    val clockSizeDp: Float,
    val hintSizeDp: Float,
    val singlePageMaxUnits: Int,
    val multiPageMaxUnits: Int,
) {
    /** Actual card container width in dp (widget width minus 14dp start + 8dp end margins). */
    val cardWidthDp: Int
        get() = (widgetWidthDp - 22).coerceAtLeast(180)

    /** Actual card container height in dp (stage height minus top and bottom card margins). */
    val cardHeightDp: Int
        get() = (stageHeightDp - cardTopMarginDp - cardBottomMarginDp).coerceAtLeast(64)

    /** Net vertical text-column height inside the card after margins and vertical padding. */
    val innerTextHeightDp: Int
        get() = (stageHeightDp - cardTopMarginDp - cardBottomMarginDp - textVerticalPaddingDp * 2).coerceAtLeast(1)

    /** Conservative estimated total height of title + date + clock + 2-line greeting in dp. */
    val estimatedContentHeightDp: Float
        get() = titleSizeDp * 1.28f + dateSizeDp * 1.28f + clockSizeDp * 1.12f + hintSizeDp * 1.28f * 2f
}

/**
 * Resolves effective widget width/height in dp from launcher options.
 *
 * On API 31+, [sizesDp] (from AppWidgetManager.OPTION_APPWIDGET_SIZES) carries the exact host
 * layout sizes and is preferred so OEM launchers (such as OriginOS / HyperOS / ColorOS) that report
 * conservative MIN_WIDTH / MIN_HEIGHT bounds do not shrink margins or over-paginate greetings.
 *
 * Without [sizesDp], follows the Android AppWidgetManager contract:
 * - Portrait uses MIN_WIDTH x MAX_HEIGHT (fallback to MIN_HEIGHT when MAX_HEIGHT is absent or
 *   when both bounds represent a compact 2x4 slot).
 * - Landscape uses MAX_WIDTH x MIN_HEIGHT.
 */
fun resolveWidgetBoundsDpFromOptions(
    sizesDp: List<Pair<Float, Float>>,
    minWidthDp: Int,
    maxWidthDp: Int,
    minHeightDp: Int,
    maxHeightDp: Int,
    isLandscape: Boolean = false,
): Pair<Int, Int> {
    val validSizes = sizesDp.filter { (w, h) -> w.isFinite() && h.isFinite() && w > 0f && h > 0f }
    if (validSizes.isNotEmpty()) {
        val chosen = if (validSizes.size == 1) {
            validSizes.first()
        } else if (isLandscape) {
            validSizes.maxWith(compareBy<Pair<Float, Float>> { it.first }.thenBy { it.second })
        } else {
            // Portrait entry in OPTION_APPWIDGET_SIZES has the taller height (or narrower width among ties).
            validSizes.maxWith(compareBy<Pair<Float, Float>> { it.second }.thenByDescending { it.first })
        }
        val widthDp = chosen.first.toInt().coerceIn(220, 600)
        val heightDp = chosen.second.toInt().coerceIn(110, 180)
        return widthDp to heightDp
    }
    return resolveWidgetBoundsDp(minWidthDp, maxWidthDp, minHeightDp, maxHeightDp, isLandscape)
}

/**
 * Resolves effective widget width/height in dp from legacy MIN/MAX launcher options.
 * Portrait follows Android's AppWidgetManager contract:
 * - When MAX_HEIGHT is notably taller than MIN_HEIGHT (e.g. OriginOS reports landscape height in
 *   MIN_HEIGHT and portrait height in MAX_HEIGHT), use MAX_HEIGHT so portrait cards keep full proportions.
 * - When MIN_HEIGHT and MAX_HEIGHT are both compact (2x4), keep the tight bound so 2x4 never clips.
 */
fun resolveWidgetBoundsDp(
    minWidthDp: Int,
    maxWidthDp: Int,
    minHeightDp: Int,
    maxHeightDp: Int,
    isLandscape: Boolean = false,
): Pair<Int, Int> {
    val rawWidth = if (isLandscape) {
        maxWidthDp.takeIf { it > 0 } ?: minWidthDp
    } else {
        // Guard against OEM launchers that report a tiny MIN_WIDTH (~220..255dp) for a full 4-col card
        // while MAX_WIDTH reflects the true 4-col width (~320..400dp).
        when {
            minWidthDp <= 0 -> maxWidthDp
            maxWidthDp > 0 && minWidthDp < 260 && maxWidthDp - minWidthDp >= 70 -> maxWidthDp
            else -> minWidthDp
        }
    }
    val rawHeight = if (isLandscape) {
        minHeightDp.takeIf { it > 0 } ?: maxHeightDp
    } else {
        when {
            minHeightDp <= 0 -> maxHeightDp
            maxHeightDp <= 0 -> minHeightDp
            // True portrait height per Android AppWidgetManager is MAX_HEIGHT; when MIN_HEIGHT is a
            // landscape-only floor far below MAX_HEIGHT (gap >= 30dp and MAX_HEIGHT >= 150dp), trust MAX_HEIGHT.
            maxHeightDp >= 150 && maxHeightDp - minHeightDp >= 30 -> maxHeightDp
            else -> minHeightDp
        }
    }
    val widthDp = (rawWidth.takeIf { it > 0 } ?: 320).coerceIn(220, 600)
    val heightDp = (rawHeight.takeIf { it > 0 } ?: 180).coerceIn(110, 180)
    return widthDp to heightDp
}

/**
 * Computes bounded adaptive widget layout metrics so:
 * 1) 2x4 widgets (110..145dp) shrink cleanly without forcing 3x4 or turning the card box overly tall;
 * 2) ColorOS/HyperOS/OriginOS large system font scales never clip line 2 or "(1/2)" at the card bottom edge;
 * 3) Wide 4-column widgets dynamically expand 2-line greeting pagination capacity instead of splitting early.
 */
fun computeWidgetAdaptiveLayout(
    widgetWidthDp: Int,
    widgetHeightDp: Int,
    fontScale: Float = 1.0f,
    canAdjustCardMargins: Boolean = true,
): WidgetAdaptiveLayout {
    val safeWidthDp = widgetWidthDp.coerceIn(220, 600)
    val stageHeightDp = widgetHeightDp.coerceIn(110, 180)
    val heightFraction = ((stageHeightDp - 110f) / 70f).coerceIn(0f, 1f)
    // Preserve balanced top headroom (head pop-out) and bottom edge alignment with the character sprite.
    val cardTopMarginDp = when {
        canAdjustCardMargins -> (14f + 10f * heightFraction).toInt().coerceIn(14, 24)
        stageHeightDp < 150 -> 14
        else -> 24
    }
    val cardBottomMarginDp = when {
        canAdjustCardMargins -> (8f + 4f * heightFraction).toInt().coerceIn(8, 12)
        stageHeightDp < 150 -> 8
        else -> 12
    }
    val textVerticalPaddingDp = if (stageHeightDp < 140) 4 else 6
    val textStartMarginDp = if (canAdjustCardMargins && safeWidthDp < 276) 108 else 122
    val innerHeightDp = (stageHeightDp - cardTopMarginDp - cardBottomMarginDp - textVerticalPaddingDp * 2)
        .coerceAtLeast(48)

    // Allow a gentle accessibility bump from system fontScale, then fit strictly within innerHeightDp.
    val safeFontScale = fontScale.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.90f, 1.12f) ?: 1.0f
    val baseTitle = (10.5f + 1.5f * heightFraction) * safeFontScale
    val baseDate = (9.0f + 1.5f * heightFraction) * safeFontScale
    val baseClock = (22.0f + 8.0f * heightFraction) * safeFontScale
    val baseHint = (10.0f + 1.5f * heightFraction) * safeFontScale
    val baseTotal = baseTitle * 1.28f + baseDate * 1.28f + baseClock * 1.12f + baseHint * 1.28f * 2f
    val maxBudgetDp = innerHeightDp * 0.88f
    val fitScale = if (baseTotal > maxBudgetDp && baseTotal > 0f) (maxBudgetDp / baseTotal).coerceIn(0.55f, 1.0f) else 1.0f

    val titleSizeDp = (baseTitle * fitScale).coerceIn(8.0f, 13.0f)
    val dateSizeDp = (baseDate * fitScale).coerceIn(7.5f, 11.5f)
    val hintSizeDp = (baseHint * fitScale).coerceIn(8.0f, 12.0f)
    val nonClockEst = titleSizeDp * 1.28f + dateSizeDp * 1.28f + hintSizeDp * 1.28f * 2f
    val maxClockFromBudget = ((maxBudgetDp - nonClockEst) / 1.12f).coerceAtLeast(14.0f)
    val clockSizeDp = (baseClock * fitScale).coerceIn(14.0f, maxClockFromBudget.coerceIn(14.0f, 32.0f))

    // Real net text area width = widgetWidth - cardStart(14) - cardEnd(8) - textStartMargin - padStart(8) - padEnd(10).
    // Never artificially inflate narrow widths (e.g. 220dp -> 72dp/58dp net width).
    val netTextWidthDp = (safeWidthDp - 14 - 8 - textStartMarginDp - 8 - 10).coerceAtLeast(36)
    // Full-width CJK advance is ~1.00 * hintSizeDp; floor to whole CJK chars per line to stay safely inside 2 lines.
    val cjkCharsPerLine = (netTextWidthDp / (hintSizeDp * 1.00f)).toInt().coerceAtLeast(3)
    val unitsPerLine = cjkCharsPerLine * 2
    // Reserve 1 CJK char (2 units) across 2 lines for punctuation/wrap slack so line 2 never overflows onto line 3.
    val singlePageMaxUnits = (unitsPerLine * 2 - 2).coerceIn(10, 86)
    // Reserve ~6 units for the trailing " (1/2)" badge on multi-page greetings.
    val multiPageMaxUnits = (singlePageMaxUnits - 6).coerceAtLeast(8)

    return WidgetAdaptiveLayout(
        widgetWidthDp = safeWidthDp,
        stageHeightDp = stageHeightDp,
        cardTopMarginDp = cardTopMarginDp,
        cardBottomMarginDp = cardBottomMarginDp,
        textStartMarginDp = textStartMarginDp,
        textVerticalPaddingDp = textVerticalPaddingDp,
        titleSizeDp = titleSizeDp,
        dateSizeDp = dateSizeDp,
        clockSizeDp = clockSizeDp,
        hintSizeDp = hintSizeDp,
        singlePageMaxUnits = singlePageMaxUnits,
        multiPageMaxUnits = multiPageMaxUnits,
    )
}

/**
 * Splits a long desktop widget greeting into clean 2-line pages without breaking surrogate pairs.
 * Short greetings (<= 1 page) stay unbadged; multi-page greetings append "(i/n)" for in-place tap cycling.
 */
fun paginateWidgetGreeting(
    greeting: String,
    requestedPage: Int = 0,
    singlePageMaxUnits: Int = 50,
    multiPageMaxUnits: Int = 44,
): WidgetGreetingPage {
    val normalized = greeting.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (normalized.isEmpty()) return WidgetGreetingPage("", 0, 1)

    fun codePointUnits(cp: Int): Int = when {
        cp == '\n'.code -> 0
        cp > 0xFFFF || cp >= 0x2E80 -> 2
        else -> 1
    }

    val safeSingleBudget = singlePageMaxUnits.coerceAtLeast(10)
    val lineUnitCapacity = (safeSingleBudget / 2).coerceAtLeast(5)

    fun visualUnits(text: String): Int {
        var total = 0
        var lineUnits = 0
        var lines = 1
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val step = Character.charCount(cp)
            if (cp == '\n'.code) {
                val extraWrappedLines = if (lineUnits > lineUnitCapacity) (lineUnits - 1) / lineUnitCapacity else 0
                lines += extraWrappedLines + 1
                total += maxOf(lineUnits, lineUnitCapacity)
                lineUnits = 0
            } else {
                lineUnits += codePointUnits(cp)
            }
            i += step
        }
        val trailingWrappedLines = if (lineUnits > lineUnitCapacity) (lineUnits - 1) / lineUnitCapacity else 0
        lines += trailingWrappedLines
        total += lineUnits
        return if (lines > 2) safeSingleBudget + 1 else total
    }

    if (visualUnits(normalized) <= safeSingleBudget) {
        return WidgetGreetingPage(normalized, 0, 1)
    }

    val safeBudget = multiPageMaxUnits.coerceAtLeast(8)
    val breakChars = setOf('。', '！', '？', '，', '；', '、', '.', '!', '?', ',', ';', ' ')
    val pages = mutableListOf<String>()
    val current = StringBuilder()
    var units = 0
    var linesInPage = 1
    var lastBreakPos = -1
    var i = 0
    while (i < normalized.length) {
        val cp = Character.codePointAt(normalized, i)
        val step = Character.charCount(cp)
        val cpStr = normalized.substring(i, i + step)
        if (cp == '\n'.code) {
            if (current.isNotEmpty() && (linesInPage >= 2 || units >= (safeBudget * 0.55f).toInt())) {
                val flushed = current.toString().trim()
                if (flushed.isNotEmpty()) pages.add(flushed)
                current.setLength(0)
                units = 0
                linesInPage = 1
                lastBreakPos = -1
            } else if (current.isNotEmpty()) {
                current.append('\n')
                linesInPage++
                units = maxOf(units, safeBudget / 2)
                lastBreakPos = current.length
            }
            i += step
            continue
        }
        val cpUnits = codePointUnits(cp)
        if (current.isNotEmpty() && units + cpUnits > safeBudget) {
            val splitAt = if (lastBreakPos > 0 && lastBreakPos >= (current.length * 0.55f).toInt()) lastBreakPos else current.length
            val head = current.substring(0, splitAt).trim()
            val tail = current.substring(splitAt).trimStart()
            if (head.isNotEmpty()) pages.add(head)
            current.setLength(0)
            current.append(tail)
            units = 0
            linesInPage = 1
            lastBreakPos = -1
            var t = 0
            while (t < current.length) {
                val tcp = Character.codePointAt(current, t)
                if (tcp == '\n'.code) {
                    linesInPage++
                    units = maxOf(units, safeBudget / 2)
                } else {
                    units += codePointUnits(tcp)
                }
                t += Character.charCount(tcp)
            }
        }
        current.append(cpStr)
        units += cpUnits
        if (step == 1 && cpStr[0] in breakChars) {
            lastBreakPos = current.length
        }
        i += step
    }
    val remaining = current.toString().trim()
    if (remaining.isNotEmpty()) pages.add(remaining)
    if (pages.isEmpty()) return WidgetGreetingPage(normalized, 0, 1)
    if (pages.size == 1) return WidgetGreetingPage(pages[0], 0, 1)
    val safeIndex = ((requestedPage % pages.size) + pages.size) % pages.size
    return WidgetGreetingPage("${pages[safeIndex]} (${safeIndex + 1}/${pages.size})", safeIndex, pages.size)
}

val characterEmotions = setOf("smile", "cry", "calm", "think", "angry", "shy", "sleepy", "excited")
val characterSceneNames = listOf("living", "study", "terrace")
val characterCardNames = listOf("cloud-blue", "peach-cream", "sage-mint", "lavender-night", "latte-sand")
private fun assetId(value: String) = value.matches(Regex("[a-z][a-z0-9_-]{0,47}"))

fun validatePresentation(p: CharacterPresentation) {
    validateCharacterColors(p.colors)
    require(p.assets.size <= 64 && p.assets.map { it.id }.distinct().size == p.assets.size) { "character_assets" }
    p.assets.forEach {
        require(it.colorModel == null || it.colorModel in BuiltinCharacter.SUPPORTED_COLOR_MODELS) { "character_assets" }
        require(it.label == null || CharacterRules.text(it.label, 16, blank = false)) { "character_assets" }
        require(assetId(it.id) && assetId(it.tag) && it.emotion in characterEmotions &&
            it.sha256.matches(Regex("[a-f0-9]{64}")) && it.width in 1..4096 &&
            it.height in 1..4096 && it.width.toLong() * it.height <= 2048L * 2048) { "character_assets" }
        it.faceAnchor?.let { f ->
            require(it.kind in widgetKinds && assetId(f.group) &&
                listOf(f.x, f.y, f.width, f.height).all { v -> v.isFinite() && v in 0f..1f } &&
                f.width >= .03f && f.height >= .03f && f.x + f.width <= 1f && f.y + f.height <= 1f) { "character_face_anchor" }
        }
    }
    require(p.widgetAssetId == null || p.assets.any { it.id == p.widgetAssetId && it.kind in widgetKinds }) { "character_assets" }
    require(p.widgetExpressionId == null || p.assets.any { it.id == p.widgetExpressionId && it.kind == CharacterAssetKind.EXPRESSION }) { "character_assets" }
    require(assetId(p.scene) && assetId(p.card) && CharacterRules.text(p.greeting, 120, blank = true)) { "character_assets" }
    require(CharacterRules.text(p.todayNote, 120, blank = true)) { "character_assets" }
    require(p.todayNoteDate.isEmpty() || Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(p.todayNoteDate)) { "character_assets" }
    require(p.widgetUnlockGreetings.size <= 10 && p.widgetUnlockGreetings.all { CharacterRules.text(it, 80, blank = false) }) { "character_assets" }
    require(p.widgetUnlockQuietStart == null || isValidWidgetClockHm(p.widgetUnlockQuietStart)) { "character_assets" }
    require(p.widgetUnlockQuietEnd == null || isValidWidgetClockHm(p.widgetUnlockQuietEnd)) { "character_assets" }
    require(p.widgetCardAlpha.isFinite() && p.widgetCardAlpha in 0f..1f) { "character_assets" }
    require(p.widgetTextColor == null || widgetHexColorRegex.matches(p.widgetTextColor)) { "character_assets" }
    p.expressionPolicy?.let {
        require(it.allowed.isNotEmpty() && it.allowed.size <= characterEmotions.size &&
            it.allowed.distinct().size == it.allowed.size && it.allowed.all(characterEmotions::contains) &&
            it.expiresAt > 0) { "character_expression_policy" }
    }
}
private val widgetKinds = setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)

fun CharacterPresentation.allowedAssets(now: Long, kind: CharacterAssetKind? = null): List<CharacterAsset> {
    val allowed = expressionPolicy?.takeIf { now < it.expiresAt }?.allowed
    return selectableSprites().filter { (kind == null || it.kind == kind) && (allowed == null || it.emotion in allowed) }
}
fun CharacterPresentation.widgetAsset(now: Long): CharacterAsset? {
    return widgetLayers(now).pose
}
data class CharacterWidgetLayers(val pose: CharacterAsset?, val expression: CharacterAsset?)
/** A standing pose can supply the base bitmap even when every pose is automatic. */
internal fun CharacterPresentation.preferredWidgetPose(
    sprites: List<CharacterAsset> = selectableSprites(),
): CharacterAsset? = sprites.firstOrNull { it.kind == CharacterAssetKind.POSE && it.id == widgetAssetId }
    ?: sprites.firstOrNull { it.kind == CharacterAssetKind.POSE }
    ?: assets.firstOrNull { DragPose.of(it) == DragPose.STAND }

fun CharacterPresentation.widgetLayers(now: Long): CharacterWidgetLayers {
    val sprites = selectableSprites()
    val requested = sprites.firstOrNull { it.id == widgetAssetId }
        ?: preferredWidgetPose(sprites)
        ?: allowedAssets(now).firstOrNull()
    if (requested != null && requested !in sprites &&
        expressionPolicy?.takeIf { now < it.expiresAt }?.allowed?.contains(requested.emotion) != false
    ) return CharacterWidgetLayers(requested, null)
    if (requested != null) {
        val expressions = compatibleExpressions(requested, now)
        val expression = expressions.firstOrNull { it.id == widgetExpressionId }
            ?: if (expressionPolicy?.takeIf { now < it.expiresAt }?.allowed?.contains(requested.emotion) == false)
                expressions.firstOrNull { it.emotion == "calm" } ?: expressions.firstOrNull() else null
        if (expression != null) return CharacterWidgetLayers(requested, expression)
        if (allowedAssets(now).any { it.id == requested.id }) return CharacterWidgetLayers(requested, null)
    }
    val candidates = allowedAssets(now)
    return CharacterWidgetLayers(candidates.firstOrNull { it.emotion == "calm" } ?: candidates.firstOrNull(), null)
}
fun CharacterPresentation.compatibleExpressions(pose: CharacterAsset, now: Long): List<CharacterAsset> {
    val anchor = pose.faceAnchor ?: return emptyList()
    return allowedAssets(now, CharacterAssetKind.EXPRESSION).filter { it.faceAnchor?.group == anchor.group }
}
fun CharacterPresentation.selectSprite(id: String, now: Long): CharacterPresentation {
    val selected = requireNotNull(selectableSprites().firstOrNull { it.id == id }) { "character_assets" }
    if (selected.kind == CharacterAssetKind.EXPRESSION) {
        val pose = widgetAsset(now) ?: error("character_face_anchor")
        require(compatibleExpressions(pose, now).any { it.id == id }) { "character_face_anchor" }
        return copy(widgetAssetId = pose.id, widgetExpressionId = id)
    }
    val candidate = copy(widgetAssetId = id)
    require(candidate.widgetLayers(now).pose?.id == id) { "character_expression_assets_missing" }
    return candidate
}
fun CharacterPresentation.cycle(kind: CharacterAssetKind, now: Long): CharacterPresentation {
    val pose = widgetAsset(now)
    val candidates = if (kind == CharacterAssetKind.EXPRESSION) {
        pose?.let { compatibleExpressions(it, now) }.orEmpty()
    } else {
        val sprites = selectableSprites()
        val hasLegacyGestures = sprites.any { DragPose.of(it) == DragPose.PICK } &&
            sprites.any { DragPose.of(it) == DragPose.LAND }
        sprites.filter {
            it.kind == CharacterAssetKind.POSE && (!hasLegacyGestures || DragPose.of(it)?.isAmbient != false) &&
                copy(widgetAssetId = it.id).widgetLayers(now).pose?.id == it.id
        }
    }
    if (candidates.isEmpty()) return this
    val index = candidates.indexOfFirst { it.id == if (kind == CharacterAssetKind.EXPRESSION) widgetLayers(now).expression?.id else pose?.id }
    return selectSprite(candidates[(index + 1) % candidates.size].id, now)
}

/**
 * Floating-pet tap cycling: when a pack has no compatible standalone expressions (e.g. fixed-color
 * 16-pose packs), fall back directly to cycling POSE so every tap responds cleanly.
 */
fun CharacterPresentation.cycleFromPetTap(kind: CharacterAssetKind, now: Long): CharacterPresentation {
    if (kind == CharacterAssetKind.EXPRESSION) {
        val pose = widgetAsset(now)
        if (pose == null || compatibleExpressions(pose, now).isEmpty()) {
            return cycle(CharacterAssetKind.POSE, now)
        }
    }
    return cycle(kind, now)
}

/**
 * Removes matching assets while keeping `widgetAssetId`, `widgetExpressionId`, and `card`
 * valid under [validatePresentation].
 */
fun CharacterPresentation.removingAssets(
    predicate: (CharacterAsset) -> Boolean,
    suppressBuiltinDefault: Boolean = false,
): CharacterPresentation {
    val remaining = assets.filterNot(predicate)
    val reduced = copy(assets = remaining)
    val sprites = reduced.selectableSprites()
    val nextWidgetAssetId = when {
        widgetAssetId != null && sprites.any { it.id == widgetAssetId } -> widgetAssetId
        else -> reduced.preferredWidgetPose(sprites)?.id
            ?: sprites.firstOrNull { it.kind == CharacterAssetKind.EXPRESSION }?.id
    }
    val nextPose = remaining.firstOrNull { it.id == nextWidgetAssetId }
    val nextWidgetExpressionId = widgetExpressionId?.takeIf { exprId ->
        val expr = remaining.firstOrNull { it.id == exprId && it.kind == CharacterAssetKind.EXPRESSION } ?: return@takeIf false
        val poseGroup = nextPose?.faceAnchor?.group
        poseGroup != null && expr.faceAnchor?.group == poseGroup
    }
    val cardStillExists = card in characterSpecialWidgetCards ||
        card in characterCardNames ||
        remaining.any { it.kind == CharacterAssetKind.CARD && it.tag == card }
    val nextCard = if (cardStillExists) card else "cloud-blue"
    val nextSuppressed = builtinDefaultSuppressed || suppressBuiltinDefault || remaining.none { it.kind in widgetKinds }
    return copy(
        assets = remaining,
        widgetAssetId = nextWidgetAssetId,
        widgetExpressionId = nextWidgetExpressionId,
        card = nextCard,
        builtinDefaultSuppressed = nextSuppressed,
    )
}

/** Linear sunrise/sunset blend, based only on local device time (no location permission). */
fun characterNightFraction(hour: Int, minute: Int, mode: RoomMode): Float {
    require(hour in 0..23 && minute in 0..59)
    if (mode == RoomMode.DAY) return 0f
    if (mode == RoomMode.NIGHT) return 1f
    val t = hour + minute / 60f
    return when { t < 6 -> 1f; t < 8 -> (8 - t) / 2; t < 17 -> 0f; t < 19 -> (t - 17) / 2; else -> 1f }
}

fun CharacterProfile.assetHashes(): Set<String> = presentation.assets.map { it.sha256 }.toSet() + listOfNotNull(pack?.sha256)
