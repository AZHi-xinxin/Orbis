package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

internal val AVATAR_FRAME_SHAPES = setOf("inherit", "circle", "rounded")
internal val PROCESS_CARD_STYLES = setOf("match_bubble", "frosted", "solid", "minimal", "borderless")
internal val FLOATING_CARD_STYLES = setOf("match_bubble", "frosted", "solid", "deepseek", "paper", "night")

/**
 * Pure declarative static or animated avatar frame.
 * Shared verbatim by ThemePackage.avatarFrames, standalone assistant avatar frame slots,
 * and OrbisMarket `kind = "avatar_frame"` packages (`avatar_frame.json`).
 */
@Serializable
internal data class ThemeAvatarFrame(
    val asset: String? = null,
    val drawing: ThemeDrawing? = null,
    val motion: ThemeMotion? = null,
    val audioResponse: ThemeAudioResponse? = null,
    val scale: Float = 1.42f,
    val opacity: Float = 1f,
    val shape: String = "inherit",
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    fun validate(field: String = "avatarFrame", declaredAssets: List<String>? = null) {
        val hasAsset = !asset.isNullOrBlank()
        val hasDrawing = drawing != null && drawing.layers.isNotEmpty()
        require(hasAsset || hasDrawing) { "theme_avatar_frame_invalid" }
        if (asset != null) {
            require(asset.matches(Regex("[a-f0-9]{64}\\.(png|jpg|webp)"))) { "theme_asset_invalid" }
            if (declaredAssets != null && asset !in declaredAssets) {
                throw ThemeAssetException("$field.asset", issue = "not_declared")
            }
        }
        drawing?.let {
            it.validate()
            require(it.layers.isNotEmpty() && it.outline == null && it.gradient == null && it.stroke == null) {
                "theme_avatar_frame_invalid"
            }
        }
        motion?.validate()
        audioResponse?.validate()
        require(
            scale.isFinite() && scale in 1.0f..1.85f &&
                opacity.isFinite() && opacity in 0f..1f &&
                shape in AVATAR_FRAME_SHAPES &&
                offsetX.isFinite() && offsetX in -20f..20f &&
                offsetY.isFinite() && offsetY in -20f..20f
        ) { "theme_avatar_frame_invalid" }
    }

    fun hasMotion(): Boolean =
        motion != null || drawing?.layers.orEmpty().any { it.motion != null }
}

@Serializable
internal data class ThemeAvatarFrames(
    val assistant: ThemeAvatarFrame? = null,
    val user: ThemeAvatarFrame? = null,
) {
    fun validate(declaredAssets: List<String>? = null) {
        assistant?.validate("avatarFrames.assistant", declaredAssets)
        user?.validate("avatarFrames.user", declaredAssets)
    }

    fun hasMotion(): Boolean = assistant?.hasMotion() == true || user?.hasMotion() == true

    fun isEmpty(): Boolean = assistant == null && user == null

    fun assetList(): List<String> = listOfNotNull(assistant?.asset, user?.asset).distinct()
}

/**
 * Optional theme-level styling for the thinking & tool collapsed/expanded header card.
 * Absent fields inherit the assistant bubble's own material/palette with adaptive contrast protection.
 */
@Serializable
internal data class ThemeProcessCard(
    val bg: String? = null,
    val text: String? = null,
    val border: String? = null,
    val opacity: Float? = null,
    val radius: Int? = null,
    val style: String = "match_bubble",
) {
    fun validate() {
        bg?.let(::themeArgb)
        text?.let(::themeArgb)
        border?.let(::themeArgb)
        if (opacity != null) {
            require(opacity.isFinite() && opacity in 0f..1f) { "theme_process_card_invalid" }
        }
        if (radius != null) {
            require(radius in 6..28) { "theme_process_card_invalid" }
        }
        require(style in PROCESS_CARD_STYLES) { "theme_process_card_invalid" }
    }
}

/**
 * Optional theme-level styling for the system background floating reply popup.
 * Pure declarative data; absent fields inherit the assistant bubble and theme palette with contrast guards.
 */
@Serializable
internal data class ThemeFloatingCard(
    val bg: String? = null,
    val text: String? = null,
    val secondaryText: String? = null,
    val border: String? = null,
    val accent: String? = null,
    val replyBg: String? = null,
    val replyText: String? = null,
    val thinkingBg: String? = null,
    val thinkingText: String? = null,
    val inputBg: String? = null,
    val inputText: String? = null,
    val opacity: Float? = null,
    val radius: Int? = null,
    val style: String = "match_bubble",
) {
    fun validate() {
        listOfNotNull(
            bg, text, secondaryText, border, accent,
            replyBg, replyText, thinkingBg, thinkingText, inputBg, inputText,
        ).forEach(::themeArgb)
        if (bg != null && text != null) {
            require(themeColorContrast(text, bg) >= 4.5) { "theme_floating_card_invalid" }
        }
        if (replyBg != null && replyText != null) {
            require(themeColorContrast(replyText, replyBg) >= 4.5) { "theme_floating_card_invalid" }
        }
        if (thinkingBg != null && thinkingText != null) {
            require(themeColorContrast(thinkingText, thinkingBg) >= 4.5) { "theme_floating_card_invalid" }
        }
        if (inputBg != null && inputText != null) {
            require(themeColorContrast(inputText, inputBg) >= 4.5) { "theme_floating_card_invalid" }
        }
        if (opacity != null) {
            require(opacity.isFinite() && opacity in 0.35f..1f) { "theme_floating_card_invalid" }
        }
        if (radius != null) {
            require(radius in 12..32) { "theme_floating_card_invalid" }
        }
        require(style in FLOATING_CARD_STYLES) { "theme_floating_card_invalid" }
    }
}

internal fun parseAvatarFrame(text: String): ThemeAvatarFrame {
    require(text.toByteArray().size <= 32 * 1024) { "theme_avatar_frame_invalid" }
    return themeJson.decodeFromString<ThemeAvatarFrame>(text).also { it.validate() }
}

internal data class OrbisBuiltinAvatarFramePreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val frame: ThemeAvatarFrame,
)

/**
 * Built-in pure-vector animated Orbis starter avatar frames (zero external images, 100% declarative).
 */
internal val ORBIS_BUILTIN_AVATAR_FRAME_PRESETS: List<OrbisBuiltinAvatarFramePreset> = listOf(
    OrbisBuiltinAvatarFramePreset(
        id = "builtin:bubbles",
        name = "浮光泡泡",
        subtitle = "淡彩透明气泡环绕轻浮（动态）",
        frame = ThemeAvatarFrame(
            shape = "circle",
            scale = 1.48f,
            drawing = ThemeDrawing(
                layers = listOf(
                    // Soft pastel outer aura ring
                    ThemeVectorLayer(
                        path = "M 50 11 C 71.5 11 89 28.5 89 50 C 89 71.5 71.5 89 50 89 C 28.5 89 11 71.5 11 50 C 11 28.5 28.5 11 50 11 Z",
                        stroke = "#D8ECFF",
                        strokeWidth = 1.8f,
                        opacity = 0.72f,
                    ),
                    // Top-left floating bubble cluster
                    ThemeVectorLayer(
                        path = "M 22 16 C 27 16 31 20 31 25 C 31 30 27 34 22 34 C 17 34 13 30 13 25 C 13 20 17 16 22 16 Z",
                        gradient = ThemeGradient(listOf("#FFFFFF", "#D8ECFF", "#F5D9EE"), 13f, 16f, 31f, 34f),
                        stroke = "#FFFFFF",
                        strokeWidth = 1.1f,
                        opacity = 0.85f,
                        motion = ThemeMotion(
                            durationMs = 3600,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, y = -2f, scale = 0.94f, opacity = 0.78f),
                                ThemeKeyframe(1f, y = 2f, scale = 1.06f, opacity = 0.94f),
                            ),
                        ),
                    ),
                    // Top-right small bubble
                    ThemeVectorLayer(
                        path = "M 81 18 C 84.5 18 87.5 21 87.5 24.5 C 87.5 28 84.5 31 81 31 C 77.5 31 74.5 28 74.5 24.5 C 74.5 21 77.5 18 81 18 Z",
                        gradient = ThemeGradient(listOf("#FFF6FD", "#CFE9FF"), 74f, 18f, 88f, 31f),
                        stroke = "#FFFFFF",
                        strokeWidth = 1f,
                        opacity = 0.84f,
                        motion = ThemeMotion(
                            durationMs = 4200,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, y = 2f, scale = 1.05f),
                                ThemeKeyframe(1f, y = -2.5f, scale = 0.92f),
                            ),
                        ),
                    ),
                    // Bottom-right accent bubble
                    ThemeVectorLayer(
                        path = "M 79 71 C 84 71 88 75 88 80 C 88 85 84 89 79 89 C 74 89 70 85 70 80 C 70 75 74 71 79 71 Z",
                        gradient = ThemeGradient(listOf("#FFFFFF", "#E8D7FF", "#CFEFFF"), 70f, 71f, 88f, 89f),
                        stroke = "#FFFFFF",
                        strokeWidth = 1.1f,
                        opacity = 0.88f,
                        motion = ThemeMotion(
                            durationMs = 4800,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, x = -1.5f, y = 1.5f, scale = 0.95f),
                                ThemeKeyframe(1f, x = 1.5f, y = -1.5f, scale = 1.07f),
                            ),
                        ),
                    ),
                    // Bottom-left tiny bubble
                    ThemeVectorLayer(
                        path = "M 20 75 C 23 75 25.5 77.5 25.5 80.5 C 25.5 83.5 23 86 20 86 C 17 86 14.5 83.5 14.5 80.5 C 14.5 77.5 17 75 20 75 Z",
                        fill = "#E9F5FF",
                        stroke = "#FFFFFF",
                        strokeWidth = 0.9f,
                        opacity = 0.82f,
                        motion = ThemeMotion(
                            durationMs = 3100,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, y = 1.5f, opacity = 0.7f),
                                ThemeKeyframe(1f, y = -2f, opacity = 0.95f),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    ),
    OrbisBuiltinAvatarFramePreset(
        id = "builtin:starlight_orbit",
        name = "星轨流光",
        subtitle = "细金星环缓转与四芒星轻闪（动态）",
        frame = ThemeAvatarFrame(
            shape = "circle",
            scale = 1.48f,
            drawing = ThemeDrawing(
                layers = listOf(
                    // Tilted golden orbit arc
                    ThemeVectorLayer(
                        path = "M 14 58 C 12 36 32 14 58 14 C 80 14 91 31 86 52 C 81 73 59 88 36 86 C 22 85 15 73 14 58 Z",
                        stroke = "#E6C78A",
                        strokeWidth = 1.9f,
                        opacity = 0.88f,
                        motion = ThemeMotion(
                            durationMs = 14000,
                            alternate = false,
                            frames = listOf(
                                ThemeKeyframe(0f, rotation = 0f),
                                ThemeKeyframe(1f, rotation = 360f),
                            ),
                        ),
                    ),
                    // Inner luminous hairline circle
                    ThemeVectorLayer(
                        path = "M 50 13 C 70.4 13 87 29.6 87 50 C 87 70.4 70.4 87 50 87 C 29.6 87 13 70.4 13 50 C 13 29.6 29.6 13 50 13 Z",
                        stroke = "#FFF3D4",
                        strokeWidth = 1.1f,
                        opacity = 0.65f,
                    ),
                    // Top-right 4-point star twinkling
                    ThemeVectorLayer(
                        path = "M 82 12 L 84.3 18.7 L 91 21 L 84.3 23.3 L 82 30 L 79.7 23.3 L 73 21 L 79.7 18.7 Z",
                        fill = "#FFE7AC",
                        stroke = "#D8AA57",
                        strokeWidth = 0.7f,
                        motion = ThemeMotion(
                            durationMs = 2800,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, scale = 0.78f, opacity = 0.65f),
                                ThemeKeyframe(1f, scale = 1.12f, opacity = 1f),
                            ),
                        ),
                    ),
                    // Bottom-left tiny crescent sparkle
                    ThemeVectorLayer(
                        path = "M 19 74 L 20.5 78.5 L 25 80 L 20.5 81.5 L 19 86 L 17.5 81.5 L 13 80 L 17.5 78.5 Z",
                        fill = "#FFF5D6",
                        motion = ThemeMotion(
                            durationMs = 3400,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, scale = 1.08f, opacity = 0.95f),
                                ThemeKeyframe(1f, scale = 0.72f, opacity = 0.55f),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    ),
    OrbisBuiltinAvatarFramePreset(
        id = "builtin:ink_halo",
        name = "墨染丹心",
        subtitle = "宣纸水墨留白笔环与朱砂点印",
        frame = ThemeAvatarFrame(
            shape = "circle",
            scale = 1.44f,
            drawing = ThemeDrawing(
                layers = listOf(
                    // Bold sweeping calligraphy ink brushstroke arc
                    ThemeVectorLayer(
                        path = "M 22 24 C 38 8 68 9 82 26 C 93 41 92 67 76 80 C 60 93 33 92 19 76 C 10 65 9 46 16 33",
                        stroke = "#2F2823",
                        strokeWidth = 3.8f,
                        opacity = 0.86f,
                    ),
                    // Secondary wash ink trailing stroke
                    ThemeVectorLayer(
                        path = "M 27 18 C 46 8 73 14 84 34 C 92 50 86 73 70 83",
                        stroke = "#6D6259",
                        strokeWidth = 1.5f,
                        opacity = 0.45f,
                    ),
                    // Vermilion seal accent dot at bottom right
                    ThemeVectorLayer(
                        path = "M 82 74 C 85 74 87.5 76.5 87.5 79.5 C 87.5 82.5 85 85 82 85 C 79 85 76.5 82.5 76.5 79.5 C 76.5 76.5 79 74 82 74 Z",
                        fill = "#B84233",
                        opacity = 0.92f,
                    ),
                ),
            ),
        ),
    ),
    OrbisBuiltinAvatarFramePreset(
        id = "builtin:autumn_garland",
        name = "柔金桂枝",
        subtitle = "暖金叶环配微光桂花，适配羊皮纸与秋日主题（动态）",
        frame = ThemeAvatarFrame(
            shape = "rounded",
            scale = 1.46f,
            drawing = ThemeDrawing(
                layers = listOf(
                    // Warm rounded golden border hugging the squircle avatar
                    ThemeVectorLayer(
                        path = "M 26 12 L 74 12 Q 88 12 88 26 L 88 74 Q 88 88 74 88 L 26 88 Q 12 88 12 74 L 12 26 Q 12 12 26 12 Z",
                        stroke = "#C69C63",
                        strokeWidth = 2.0f,
                        opacity = 0.85f,
                    ),
                    // Top-left tender botanical leaves
                    ThemeVectorLayer(
                        path = "M 12 30 Q 8 15 22 12 Q 20 24 12 30 Z",
                        fill = "#9BA868",
                        stroke = "#6E7944",
                        strokeWidth = 0.8f,
                        motion = ThemeMotion(
                            durationMs = 4400,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, rotation = -4f),
                                ThemeKeyframe(1f, rotation = 4f),
                            ),
                        ),
                    ),
                    // Bottom-right golden leaf sprig
                    ThemeVectorLayer(
                        path = "M 88 70 Q 92 85 78 88 Q 80 76 88 70 Z",
                        fill = "#D4A359",
                        stroke = "#9C7238",
                        strokeWidth = 0.8f,
                        motion = ThemeMotion(
                            durationMs = 4600,
                            alternate = true,
                            frames = listOf(
                                ThemeKeyframe(0f, rotation = 3f),
                                ThemeKeyframe(1f, rotation = -4f),
                            ),
                        ),
                    ),
                    // Tiny warm osmanthus blossom accents
                    ThemeVectorLayer(
                        path = "M 24 11 L 25.4 14.6 L 29 16 L 25.4 17.4 L 24 21 L 22.6 17.4 L 19 16 L 22.6 14.6 Z",
                        fill = "#F8E3B5",
                        stroke = "#C89548",
                        strokeWidth = 0.6f,
                    ),
                    ThemeVectorLayer(
                        path = "M 77 79 L 78.3 82.2 L 81.5 83.5 L 78.3 84.8 L 77 88 L 75.7 84.8 L 72.5 83.5 L 75.7 82.2 Z",
                        fill = "#F8E3B5",
                        stroke = "#C89548",
                        strokeWidth = 0.6f,
                    ),
                ),
            ),
        ),
    ),
)
