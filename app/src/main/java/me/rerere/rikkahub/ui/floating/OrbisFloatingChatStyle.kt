package me.rerere.rikkahub.ui.floating

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import me.rerere.rikkahub.data.orbis.theme.MaterialThemePreset
import me.rerere.rikkahub.data.orbis.theme.optics
import me.rerere.rikkahub.data.orbis.theme.themeArgb
import java.io.File
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val FLOATING_CHAT_PREF_NAME = "orbis_floating_chat_window"
internal const val KEY_PANEL_X = "panel_x"
internal const val KEY_PANEL_Y = "panel_y"
internal const val KEY_PANEL_W = "panel_w"
internal const val KEY_PANEL_H = "panel_h"
internal const val KEY_PANEL_SIZE_PRESET = "panel_size_preset"
internal const val KEY_PANEL_HAS_CUSTOM_BOUNDS = "panel_has_custom_bounds"

internal const val FLOATING_CARD_MIN_OPACITY = 0.20f
internal const val FLOATING_CARD_MAX_OPACITY = 1.0f

/**
 * Built-in visual presets for the system background floating reply popup.
 * The three clear finishes share optical parameters with chat, independently of its wallpaper.
 */
enum class OrbisFloatingCardPreset(
    val key: String,
    val label: String,
    val shortLabel: String,
    val subtitle: String,
    val defaultOpacity: Float,
    val defaultBlurDp: Int,
    internal val finish: MaterialThemePreset? = null,
) {
    MIST_BLUE(MaterialThemePreset.FROSTED, "雾蓝"),
    STILL_WATER(MaterialThemePreset.LIQUID_STILL, "静澜"),
    ICE_FLOWER(MaterialThemePreset.ICE, "霜花"),
    FROSTED_GLASS(
        key = "frosted_glass",
        label = "暗雾磨砂",
        shortLabel = "暗雾",
        subtitle = "深青灰 · 25dp 实景磨砂 · 56% 不透明度，整窗一体化纯玻璃配莹白清晰字色",
        defaultOpacity = 0.56f,
        defaultBlurDp = 25,
    ),
    FROSTED_LIGHT(
        key = "frosted_light",
        label = "冰透玻璃",
        shortLabel = "冰透",
        subtitle = "冰白 · 11dp 柔焦玻璃 · 62% 不透明度，轻盈清透配深墨清晰字色",
        defaultOpacity = 0.62f,
        defaultBlurDp = 11,
    ),
    DEEPSEEK_OFFICIAL(
        key = "deepseek",
        label = "蓝白简洁",
        shortLabel = "简洁",
        subtitle = "瓷白 · 无模糊 · 96% 不透明度，清爽高对比简洁阅读卡片配主题蓝",
        defaultOpacity = 0.96f,
        defaultBlurDp = 0,
    );

    private constructor(optic: MaterialThemePreset, shortLabel: String) : this(
        optic.id, optic.title, shortLabel, optic.description,
        optic.optics().tintOpacity, optic.optics().blur.roundToInt(), optic,
    )

    companion object {
        fun fromKey(key: String?): OrbisFloatingCardPreset = when (val id = key?.trim()?.lowercase()) {
            "follow_theme", null, "" -> MIST_BLUE
            "frosted_glass", "dark", "night_glass" -> FROSTED_GLASS
            "frosted_light", "light" -> FROSTED_LIGHT
            "deepseek", "blue", "warm_paper" -> DEEPSEEK_OFFICIAL
            else -> entries.firstOrNull { it.key == id } ?: MIST_BLUE
        }
    }
}

/** Control surface archetype for the input capsule, stop/send buttons, and action pills. */
enum class PopupControlStyle(val key: String) {
    GLASS("glass"),
    PLAIN("plain"),
    RELIEF("relief"),
    NEON("neon"),
    JELLY("jelly"),
    TAPE("tape"),
    SKETCH("sketch"),
    WASH("wash"),
    RETRO("retro"),
    PIXEL("pixel"),
    ENAMEL("enamel");

    companion object {
        fun fromKeyOrBase(controlKey: String?, base: String): PopupControlStyle {
            entries.firstOrNull { it.key == controlKey?.trim()?.lowercase() }?.let { return it }
            return when (base.trim().lowercase()) {
                "frosted_glass", "frosted_light" -> GLASS
                "deepseek" -> PLAIN
                "relief" -> RELIEF
                "cyber" -> NEON
                "paper" -> TAPE
                "retro" -> RETRO
                "pixel" -> PIXEL
                else -> GLASS
            }
        }
    }
}

internal enum class PopupThinkingDividerStyle {
    LEFT_BAR,
    BOTTOM_HAIRLINE,
    DEEPSEEK_BLUE,
}

/** Curated readable text color options (matches Orbis-preview.html options + custom #RRGGBB). */
enum class OrbisFloatingTextColorOption(
    val key: String,
    val label: String,
    val color: Color?,
    val swatchColor: Color,
) {
    AUTO("auto", "自动", null, Color(0xFF94A3B8)),
    PURE_WHITE("pure_white", "莹白", Color(0xFFFFFFFF), Color(0xFFFFFFFF)),
    WARM_IVORY("warm_ivory", "暖白", Color(0xFFFFF4E0), Color(0xFFFFF4E0)),
    ICE_CYAN("ice_cyan", "冰蓝", Color(0xFFD8F2FF), Color(0xFF9AD9FF)),
    SAKURA_MIST("sakura_mist", "樱粉", Color(0xFFFFDFE9), Color(0xFFFFB2CE)),
    MINT_GLOW("mint_glow", "薄荷", Color(0xFFD6FCE9), Color(0xFF8BE8BA)),
    DEEP_INK("deep_ink", "深墨", Color(0xFF111827), Color(0xFF111827)),
    ESPRESSO("espresso", "咖啡", Color(0xFF3A261A), Color(0xFF5A3B28)),
    PINE_INK("pine_ink", "松绿", Color(0xFF103B2F), Color(0xFF1B5E4B));

    companion object {
        fun fromKey(key: String?): OrbisFloatingTextColorOption {
            val normalized = key?.trim()?.lowercase().orEmpty()
            if (normalized.isEmpty() || normalized == AUTO.key) return AUTO
            return entries.firstOrNull { it.key == normalized } ?: AUTO
        }
    }
}

internal fun resolveFloatingTextColorOverride(spec: String?): Color? {
    val trimmed = spec?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.equals(OrbisFloatingTextColorOption.AUTO.key, ignoreCase = true)) {
        return null
    }
    OrbisFloatingTextColorOption.entries
        .firstOrNull { it.key.equals(trimmed, ignoreCase = true) }
        ?.color
        ?.let { return it }
    if (trimmed.matches(Regex("^#[0-9a-fA-F]{6}$"))) {
        return runCatching { Color(themeArgb(trimmed)) }.getOrNull()
    }
    return null
}

/** One-tap / double-tap quick size presets for the floating reply popup. */
enum class OrbisFloatingSizePreset(
    val key: String,
    val label: String,
    val shortLabel: String,
    val widthFraction: Float,
    val heightFraction: Float,
) {
    COMPACT("compact", "迷你条", "小", 0.80f, 0.28f),
    BALANCED("balanced", "舒适中窗", "中", 0.92f, 0.44f),
    READING("reading", "大阅读窗", "大", 0.96f, 0.74f);

    fun next(): OrbisFloatingSizePreset = when (this) {
        COMPACT -> BALANCED
        BALANCED -> READING
        READING -> COMPACT
    }

    companion object {
        fun fromKey(key: String?): OrbisFloatingSizePreset =
            entries.firstOrNull { it.key == key?.trim()?.lowercase() } ?: BALANCED
    }
}

/** Pure pixel geometry for the draggable & resizable floating panel (unit-testable on JVM). */
internal data class OrbisFloatingPanelBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

internal object OrbisFloatingPanelGeometry {
    private const val EDGE_MARGIN_DP = 6f
    private const val DEFAULT_TOP_OFFSET_DP = 10f
    private const val MIN_WIDTH_DP = 244f
    private const val MAX_WIDTH_CAP_DP = 560f
    private const val MIN_HEIGHT_DP = 168f

    fun edgeMarginPx(density: Float): Int = (EDGE_MARGIN_DP * density).roundToInt().coerceAtLeast(0)

    fun minWidthPx(screenW: Int, density: Float): Int {
        val margin = edgeMarginPx(density)
        val avail = (screenW - margin * 2).coerceAtLeast(120)
        return (MIN_WIDTH_DP * density).roundToInt().coerceAtMost(avail)
    }

    fun maxWidthPx(screenW: Int, density: Float): Int {
        val margin = edgeMarginPx(density)
        val avail = (screenW - margin * 2).coerceAtLeast(120)
        val cap = (MAX_WIDTH_CAP_DP * density).roundToInt()
        return minOf(avail, cap).coerceAtLeast(minWidthPx(screenW, density))
    }

    fun minHeightPx(screenH: Int, density: Float): Int {
        val margin = edgeMarginPx(density)
        val avail = (screenH - margin * 2).coerceAtLeast(120)
        return (MIN_HEIGHT_DP * density).roundToInt().coerceAtMost(avail)
    }

    fun maxHeightPx(screenH: Int, density: Float): Int {
        val margin = edgeMarginPx(density)
        val avail = (screenH - margin * 2).coerceAtLeast(120)
        val cap = (screenH * 0.86f).roundToInt()
        return minOf(avail, cap).coerceAtLeast(minHeightPx(screenH, density))
    }

    fun defaultBounds(
        preset: OrbisFloatingSizePreset,
        screenW: Int,
        screenH: Int,
        density: Float,
    ): OrbisFloatingPanelBounds {
        val minW = minWidthPx(screenW, density)
        val maxW = maxWidthPx(screenW, density)
        val minH = minHeightPx(screenH, density)
        val maxH = maxHeightPx(screenH, density)
        val w = (screenW * preset.widthFraction).roundToInt().coerceIn(minW, maxW)
        val h = (screenH * preset.heightFraction).roundToInt().coerceIn(minH, maxH)
        val margin = edgeMarginPx(density)
        val x = ((screenW - w) / 2).coerceIn(margin, (screenW - w - margin).coerceAtLeast(margin))
        val y = (DEFAULT_TOP_OFFSET_DP * density).roundToInt()
            .coerceIn(margin, (screenH - h - margin).coerceAtLeast(margin))
        return OrbisFloatingPanelBounds(x = x, y = y, width = w, height = h)
    }

    fun clamp(
        bounds: OrbisFloatingPanelBounds,
        screenW: Int,
        screenH: Int,
        density: Float,
        visibleHeightOverride: Int? = null,
    ): OrbisFloatingPanelBounds {
        val margin = edgeMarginPx(density)
        val minW = minWidthPx(screenW, density)
        val maxW = maxWidthPx(screenW, density)
        val minH = minHeightPx(screenH, density)
        val maxH = maxHeightPx(screenH, density)
        val w = bounds.width.coerceIn(minW, maxW)
        val h = bounds.height.coerceIn(minH, maxH)
        val effectiveH = visibleHeightOverride?.coerceIn(1, (screenH - margin * 2).coerceAtLeast(1)) ?: h
        val maxX = (screenW - w - margin).coerceAtLeast(margin)
        val maxY = (screenH - effectiveH - margin).coerceAtLeast(margin)
        return OrbisFloatingPanelBounds(
            x = bounds.x.coerceIn(margin, maxX),
            y = bounds.y.coerceIn(margin, maxY),
            width = w,
            height = h,
        )
    }

    fun applyDragDelta(
        start: OrbisFloatingPanelBounds,
        dxPx: Float,
        dyPx: Float,
        screenW: Int,
        screenH: Int,
        density: Float,
        visibleHeightOverride: Int? = null,
    ): OrbisFloatingPanelBounds = clamp(
        bounds = start.copy(
            x = start.x + dxPx.roundToInt(),
            y = start.y + dyPx.roundToInt(),
        ),
        screenW = screenW,
        screenH = screenH,
        density = density,
        visibleHeightOverride = visibleHeightOverride,
    )

    fun applyResizeDelta(
        start: OrbisFloatingPanelBounds,
        dxPx: Float,
        dyPx: Float,
        screenW: Int,
        screenH: Int,
        density: Float,
    ): OrbisFloatingPanelBounds {
        val minW = minWidthPx(screenW, density)
        val maxW = maxWidthPx(screenW, density)
        val minH = minHeightPx(screenH, density)
        val maxH = maxHeightPx(screenH, density)
        val nextW = (start.width + dxPx.roundToInt()).coerceIn(minW, maxW)
        val nextH = (start.height + dyPx.roundToInt()).coerceIn(minH, maxH)
        return clamp(
            bounds = start.copy(width = nextW, height = nextH),
            screenW = screenW,
            screenH = screenH,
            density = density,
        )
    }

    fun applySizePreset(
        preset: OrbisFloatingSizePreset,
        current: OrbisFloatingPanelBounds,
        screenW: Int,
        screenH: Int,
        density: Float,
    ): OrbisFloatingPanelBounds {
        val target = defaultBounds(preset, screenW, screenH, density)
        val deltaW = target.width - current.width
        val nextX = current.x - deltaW / 2
        return clamp(
            bounds = OrbisFloatingPanelBounds(
                x = nextX,
                y = current.y,
                width = target.width,
                height = target.height,
            ),
            screenW = screenW,
            screenH = screenH,
            density = density,
        )
    }
}

internal fun resetOrbisFloatingPanelBoundsPrefs(context: Context) {
    resetOrbisFloatingPanelBoundsPrefs(
        context.getSharedPreferences(FLOATING_CHAT_PREF_NAME, Context.MODE_PRIVATE)
    )
}

internal fun resetOrbisFloatingPanelBoundsPrefs(prefs: SharedPreferences) {
    prefs.edit()
        .remove(KEY_PANEL_X)
        .remove(KEY_PANEL_Y)
        .remove(KEY_PANEL_W)
        .remove(KEY_PANEL_H)
        .remove(KEY_PANEL_HAS_CUSTOM_BOUNDS)
        .putString(KEY_PANEL_SIZE_PRESET, OrbisFloatingSizePreset.BALANCED.key)
        .apply()
}

/** Fully resolved visual palette & rendering contract for the floating reply popup. */
internal data class ResolvedFloatingCardStyle(
    val preset: OrbisFloatingCardPreset,
    val skinId: String?,
    val skinName: String?,
    val baseKind: String,
    val controlStyle: PopupControlStyle,
    val containerBg: Color,
    val containerGradientEnd: Color,
    val materialAlpha: Float,
    val readingVeilColor: Color,
    val readingVeilAlpha: Float,
    val isDarkBacking: Boolean,
    val isFrosted: Boolean,
    val blurRadiusDp: Int,
    val cornerRadiusDp: Int,
    val rimColors: List<Color>,
    val rimWidthDp: Float,
    val quietLineColor: Color,
    val washBg: Color,
    val titleColor: Color,
    val subtitleColor: Color,
    val handleColor: Color,
    val sparkColor: Color,
    val actionColor: Color,
    val accentColor: Color,
    val onAccentColor: Color,
    val fieldStart: Color,
    val fieldEnd: Color,
    val fieldInk: Color,
    val fieldPlaceholder: Color,
    val fieldRadiusDp: Int,
    val stopBg: Color,
    val stopInk: Color,
    val menuSolidBg: Color,
    val inlineIdentity: Boolean,
    val thinkingDivider: PopupThinkingDividerStyle,
    val frameFile: File?,
    val capDp: Int,
    val worstCaseContrast: Double,
    /** Base tint, before any local reading surface. */
    val effectiveOpacity: Float,
) {
    val finish get() = if (skinId == null) preset.finish else null
    val adjustable get() = skinId == null && finish == null
}

internal fun relativeLuminance(color: Color): Double {
    fun chan(v: Float): Double {
        val d = v.toDouble().coerceIn(0.0, 1.0)
        return if (d <= 0.04045) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * chan(color.red) + 0.7152 * chan(color.green) + 0.0722 * chan(color.blue)
}

internal fun colorContrastRatio(a: Color, b: Color): Double {
    val l1 = relativeLuminance(a)
    val l2 = relativeLuminance(b)
    return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
}

internal fun ensureReadableInk(
    preferred: Color,
    surface: Color,
    minRatio: Double = 4.5,
): Color {
    if (colorContrastRatio(preferred, surface) >= minRatio) return preferred
    val darkInk = Color(0xFF111827)
    val lightInk = Color(0xFFF8FAFC)
    return if (colorContrastRatio(darkInk, surface) >= colorContrastRatio(lightInk, surface)) {
        darkInk
    } else {
        lightInk
    }
}

private fun compositeOver(fg: Color, alpha: Float, extremeLight: Boolean): Color {
    val a = alpha.coerceIn(0f, 1f)
    val bgVal = if (extremeLight) 1f else 0f
    return Color(
        red = a * fg.red + (1f - a) * bgVal,
        green = a * fg.green + (1f - a) * bgVal,
        blue = a * fg.blue + (1f - a) * bgVal,
        alpha = 1f,
    )
}

internal data class ReadingVeilComputation(
    val floorAlpha: Float,
    val veilAlpha: Float,
    val worstCaseContrast: Double,
)

/**
 * Exact contrast-floor reading veil algorithm aligned with Orbis-preview.html:
 * - Material opacity stays untouched on the outer edges (`materialAlpha`);
 * - Local reading veil (`veilAlpha`) lifts ONLY the text region until BOTH primary & secondary inks
 *   achieve >= 4.65 contrast against worst-case pure white (for light ink) or pure black (for dark ink).
 * - When real blur is disabled on translucent surfaces, lifts baseline to dark 92% / light 94% (90% for deepseek).
 */
internal fun computeReadingVeil(
    surfaceStart: Color,
    surfaceEnd: Color,
    primaryInk: Color,
    mutedInk: Color,
    materialAlpha: Float,
    darkBacking: Boolean,
    blurActive: Boolean,
    isSolidCard: Boolean,
    targetContrast: Double = 4.65,
): ReadingVeilComputation {
    // Pick the worst-case (closest to extreme backdrop) channel pair across surfaceStart & surfaceEnd.
    val worstBase = if (darkBacking) {
        Color(
            red = maxOf(surfaceStart.red, surfaceEnd.red),
            green = maxOf(surfaceStart.green, surfaceEnd.green),
            blue = maxOf(surfaceStart.blue, surfaceEnd.blue),
            alpha = 1f,
        )
    } else {
        Color(
            red = minOf(surfaceStart.red, surfaceEnd.red),
            green = minOf(surfaceStart.green, surfaceEnd.green),
            blue = minOf(surfaceStart.blue, surfaceEnd.blue),
            alpha = 1f,
        )
    }

    val fallbackFloor = when {
        isSolidCard -> 0.90f
        blurActive -> 0f
        darkBacking -> 0.92f
        else -> 0.94f
    }
    var a = maxOf(materialAlpha.coerceIn(FLOATING_CARD_MIN_OPACITY, FLOATING_CARD_MAX_OPACITY), fallbackFloor)

    fun minContrast(alpha: Float): Double {
        val worstBack = compositeOver(worstBase, alpha, extremeLight = darkBacking)
        return minOf(colorContrastRatio(primaryInk, worstBack), colorContrastRatio(mutedInk, worstBack))
    }

    var currentContrast = minContrast(a)
    while (currentContrast < targetContrast && a < 1f) {
        a = (a + 0.005f).coerceAtMost(1f)
        currentContrast = minContrast(a)
    }
    val veilAlpha = if (materialAlpha >= 1f) {
        0f
    } else {
        ((a - materialAlpha) / (1f - materialAlpha)).coerceIn(0f, 1f)
    }
    return ReadingVeilComputation(
        floorAlpha = a,
        veilAlpha = veilAlpha,
        worstCaseContrast = currentContrast,
    )
}

private fun parseHex(hex: String): Color = Color(themeArgb(hex))

internal fun resolveOrbisFloatingCardStyle(
    presetKey: String?,
    userOpacityOverride: Float? = null,
    userTextColorOverride: String? = null,
    hardwareBlurAvailable: Boolean = true,
    activeSkin: LoadedPopupSkin? = null,
): ResolvedFloatingCardStyle {
    val clampedUserOpacity = userOpacityOverride?.takeIf { it.isFinite() }
        ?.coerceIn(FLOATING_CARD_MIN_OPACITY, FLOATING_CARD_MAX_OPACITY)
    val customInk = resolveFloatingTextColorOverride(userTextColorOverride)

    if (activeSkin != null) {
        // Official Market popup skins lock their curated palette & opacity; never carry over user custom overrides.
        val def = activeSkin.definition
        val surfaceStart = parseHex(def.surface)
        val surfaceEnd = parseHex(def.surfaceEnd)
        val baseInk = parseHex(def.text)
        val baseMuted = parseHex(def.muted)
        val darkBacking = relativeLuminance(surfaceStart) < 0.25
        val readableInk = ensureReadableInk(baseInk, surfaceStart)
        val readableMuted = ensureReadableInk(baseMuted, surfaceStart, 4.5)
        val effectiveOpacity = def.opacity.coerceIn(FLOATING_CARD_MIN_OPACITY, FLOATING_CARD_MAX_OPACITY)
        val hasBlur = def.blurDp > 0
        val blurActive = hardwareBlurAvailable && hasBlur
        val isSolidCard = !hasBlur && def.base in setOf("deepseek", "paper", "retro", "pixel", "relief")
        val veil = computeReadingVeil(
            surfaceStart = surfaceStart,
            surfaceEnd = surfaceEnd,
            primaryInk = readableInk,
            mutedInk = readableMuted,
            materialAlpha = effectiveOpacity,
            darkBacking = darkBacking,
            blurActive = blurActive,
            isSolidCard = isSolidCard,
        )
        val accent = parseHex(def.accent)
        val onAccent = ensureReadableInk(parseHex(def.onAccent), accent, 4.5)
        val fieldStart = parseHex(def.field)
        val fieldEnd = def.fieldEnd?.let(::parseHex) ?: fieldStart
        val fieldInk = def.fieldInk?.let(::parseHex) ?: ensureReadableInk(readableInk, fieldStart, 4.5)
        val controlStyle = PopupControlStyle.fromKeyOrBase(def.control, def.base)
        val rimColors = when (controlStyle) {
            PopupControlStyle.NEON -> listOf(accent.copy(alpha = 0.88f), accent.copy(alpha = 0.35f), accent.copy(alpha = 0.78f))
            PopupControlStyle.PIXEL -> listOf(accent, accent)
            PopupControlStyle.ENAMEL -> listOf(accent.copy(alpha = 0.72f), Color.White.copy(alpha = 0.45f), accent.copy(alpha = 0.58f))
            else -> if (darkBacking) {
                listOf(Color(0xDDFFFFFF), Color(0x36FFFFFF), Color(0x22FFFFFF), Color(0xBBFFFFFF))
            } else {
                listOf(Color.White, Color(0xA1FFFFFF), Color(0x2E88A0B5), Color.White)
            }
        }
        val stopBg = if (def.fieldInk != null) {
            fieldInk.copy(alpha = if (darkBacking) 0.16f else 0.12f)
        } else {
            if (darkBacking) Color(0x22EFFFFF) else Color(0x161F3A54)
        }
        val quietLine = if (darkBacking) Color(0x38D6FBFF) else Color(0x27113754)
        val washBg = if (darkBacking) Color(0x22EFFFFF) else Color(0x141F3A54)
        return ResolvedFloatingCardStyle(
            preset = OrbisFloatingCardPreset.fromKey(def.base),
            skinId = activeSkin.id,
            skinName = def.name,
            baseKind = def.base,
            controlStyle = controlStyle,
            containerBg = surfaceStart,
            containerGradientEnd = surfaceEnd,
            materialAlpha = effectiveOpacity,
            readingVeilColor = surfaceStart,
            readingVeilAlpha = veil.veilAlpha,
            isDarkBacking = darkBacking,
            isFrosted = hasBlur,
            blurRadiusDp = if (blurActive) def.blurDp else 0,
            cornerRadiusDp = def.radiusDp,
            rimColors = rimColors,
            rimWidthDp = when (controlStyle) {
                PopupControlStyle.PIXEL -> 2f
                PopupControlStyle.NEON -> 1.25f
                else -> if (darkBacking) 1f else 1.2f
            },
            quietLineColor = quietLine,
            washBg = washBg,
            titleColor = readableInk,
            subtitleColor = readableMuted,
            handleColor = readableInk.copy(alpha = 0.34f),
            sparkColor = accent,
            actionColor = accent,
            accentColor = accent,
            onAccentColor = onAccent,
            fieldStart = fieldStart,
            fieldEnd = fieldEnd,
            fieldInk = fieldInk,
            fieldPlaceholder = fieldInk.copy(alpha = 0.62f),
            fieldRadiusDp = def.fieldRadiusDp,
            stopBg = stopBg,
            stopInk = fieldInk,
            menuSolidBg = surfaceStart,
            inlineIdentity = false,
            thinkingDivider = when (def.base) {
                "deepseek" -> PopupThinkingDividerStyle.DEEPSEEK_BLUE
                else -> PopupThinkingDividerStyle.LEFT_BAR
            },
            frameFile = activeSkin.frameFile,
            capDp = def.capDp ?: 0,
            worstCaseContrast = veil.worstCaseContrast,
            effectiveOpacity = effectiveOpacity,
        )
    }

    // Explicit clear finishes keep their original ink even when an older preset used white text.
    val preset = OrbisFloatingCardPreset.fromKey(presetKey)
    val isDeepSeek = preset == OrbisFloatingCardPreset.DEEPSEEK_OFFICIAL
    val finish = preset.finish
    val clear = finish != null
    val liquid = finish == MaterialThemePreset.LIQUID_STILL
    val ice = finish == MaterialThemePreset.ICE
    val defaultInk = when (preset) {
        OrbisFloatingCardPreset.MIST_BLUE, OrbisFloatingCardPreset.STILL_WATER,
        OrbisFloatingCardPreset.ICE_FLOWER -> Color(0xFF182F46)
        OrbisFloatingCardPreset.FROSTED_GLASS -> Color(0xFFF8FAFC)
        OrbisFloatingCardPreset.FROSTED_LIGHT -> Color(0xFF111827)
        OrbisFloatingCardPreset.DEEPSEEK_OFFICIAL -> Color(0xFF172033)
    }
    val chosenInk = if (clear) defaultInk else customInk ?: defaultInk
    // Exact Orbis-preview.html polarity rule: light ink (>0.179) pairs with dark mist backing; dark ink pairs with light backing.
    val darkBacking = relativeLuminance(chosenInk) > 0.179
    val (bgStart, bgEnd) = when {
        clear -> Color(0xFFEEF7FF) to Color(0xFFF8F0FC)
        darkBacking -> Color(0xFF0E1B22) to Color(0xFF142831)
        isDeepSeek -> Color(0xFFFFFFFF) to Color(0xFFFAFBFF)
        else -> Color(0xFFF4F8FF) to Color(0xFFE5EFFA)
    }
    val mutedInk = when {
        clear -> Color(0xFF233A50)
        darkBacking -> Color(0xFFD8E9F0)
        isDeepSeek -> Color(0xFF475569)
        else -> Color(0xFF304657)
    }
    val effectiveOpacity = if (clear) preset.defaultOpacity else clampedUserOpacity ?: preset.defaultOpacity
    val blurDp = if (isDeepSeek) 0 else preset.defaultBlurDp
    val blurActive = hardwareBlurAvailable && blurDp > 0
    val veil = computeReadingVeil(
        surfaceStart = bgStart,
        surfaceEnd = bgEnd,
        primaryInk = chosenInk,
        mutedInk = mutedInk,
        materialAlpha = effectiveOpacity,
        darkBacking = darkBacking,
        blurActive = blurActive,
        isSolidCard = isDeepSeek,
    )

    val quietLine = if (darkBacking) Color(0x38D6FBFF) else Color(0x27113754)
    val washBg = if (darkBacking) Color(0x22EFFFFF) else Color(0x111F3A54)
    val spark = when {
        clear -> Color(0xFF23435D)
        darkBacking -> Color(0xFF96F9EA)
        isDeepSeek -> Color(0xFF3B57E8)
        else -> Color(0xFF14736C)
    }
    // Protect the input on dark and busy backdrops without raising the tint of the entire panel.
    val fieldColor = when {
        clear -> Color(0xFFF2F5FD).copy(alpha = veil.veilAlpha)
        darkBacking -> Color(0x5901181F)
        isDeepSeek -> Color(0xFFEDF1F9)
        else -> Color(0x88FFFFFF)
    }
    val goColor = when {
        liquid -> Color(0xFF525889)
        ice -> Color(0xFF265C78)
        clear -> Color(0xFF425F83)
        darkBacking -> Color(0xFFF1FFFE)
        isDeepSeek -> Color(0xFF3B57E8)
        else -> Color(0xFF173E51)
    }
    val onGoColor = when {
        darkBacking -> Color(0xFF10333E)
        else -> Color.White
    }
    val actionColor = when {
        clear -> Color(0xFF18374D)
        darkBacking -> Color(0xFFA3F3F1)
        isDeepSeek -> Color(0xFF3B57E8)
        else -> Color(0xFF0E5466)
    }
    val rimColors = when {
        liquid -> listOf(Color.White, Color(0xCC98DBFF), Color(0x7EFFFFFF), Color(0xD8FFD8FC), Color.White)
        ice -> listOf(Color.White, Color(0xBCBEF2FF), Color(0xB6FFFFFF), Color(0xAB99CAEC), Color.White)
        isDeepSeek && !darkBacking -> listOf(Color(0x2E879AB0), Color(0x2E879AB0))
        darkBacking -> listOf(Color(0xDDFFFFFF), Color(0x36FFFFFF), Color(0x22FFFFFF), Color(0xBBFFFFFF))
        else -> listOf(Color.White, Color(0xA1FFFFFF), Color(0x2E88A0B5), Color.White)
    }

    return ResolvedFloatingCardStyle(
        preset = preset,
        skinId = null,
        skinName = null,
        baseKind = preset.key,
        controlStyle = if (isDeepSeek) PopupControlStyle.PLAIN else PopupControlStyle.GLASS,
        containerBg = bgStart,
        containerGradientEnd = bgEnd,
        materialAlpha = effectiveOpacity,
        readingVeilColor = bgStart,
        readingVeilAlpha = veil.veilAlpha,
        isDarkBacking = darkBacking,
        isFrosted = !isDeepSeek,
        blurRadiusDp = if (blurActive) blurDp else 0,
        cornerRadiusDp = when { clear -> 28; isDeepSeek -> 22; else -> 24 },
        rimColors = rimColors,
        rimWidthDp = when {
            liquid -> 2f
            ice -> 1.6f
            isDeepSeek -> 1f
            darkBacking -> 1f
            else -> 1.3f
        },
        quietLineColor = quietLine,
        washBg = washBg,
        titleColor = chosenInk,
        subtitleColor = mutedInk,
        handleColor = chosenInk.copy(alpha = 0.33f),
        sparkColor = spark,
        actionColor = actionColor,
        accentColor = goColor,
        onAccentColor = onGoColor,
        fieldStart = fieldColor,
        fieldEnd = if (liquid) Color(0xFFE5FAFF).copy(alpha = fieldColor.alpha) else fieldColor,
        fieldInk = chosenInk,
        fieldPlaceholder = mutedInk,
        fieldRadiusDp = if (isDeepSeek) 17 else 24,
        stopBg = washBg,
        stopInk = chosenInk,
        menuSolidBg = bgStart,
        inlineIdentity = liquid || (preset == OrbisFloatingCardPreset.FROSTED_LIGHT && !darkBacking),
        thinkingDivider = when {
            isDeepSeek -> PopupThinkingDividerStyle.DEEPSEEK_BLUE
            liquid || (preset == OrbisFloatingCardPreset.FROSTED_LIGHT && !darkBacking) -> PopupThinkingDividerStyle.BOTTOM_HAIRLINE
            else -> PopupThinkingDividerStyle.LEFT_BAR
        },
        frameFile = null,
        capDp = 0,
        worstCaseContrast = veil.worstCaseContrast,
        effectiveOpacity = effectiveOpacity,
    )
}
