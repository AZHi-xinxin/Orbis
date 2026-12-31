package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlin.math.pow

internal val themeJson = Json { encodeDefaults = true; ignoreUnknownKeys = false }

@Serializable internal data class ThemeColors(
    val background: String = "#F5F3ED", val surface: String = "#FFFFFF",
    val primary: String = "#466A80", val onPrimary: String = "#FFFFFF",
    val text: String = "#263342", val textSecondary: String = "#596879",
)
@Serializable internal data class ThemeTypography(
    val fontFamily: String = "default", val fontSizeScale: Float = 1f, val lineHeight: Float = 1.6f,
    val weight: Int = 400, val italic: Boolean = false, val letterSpacing: Float = 0f,
) {
    fun validate() {
        require(fontFamily in setOf("default", "sans", "serif", "monospace", "NotoSerifSC") &&
            fontSizeScale.isFinite() && fontSizeScale in .85f..1.4f && lineHeight.isFinite() && lineHeight in 1.2f..2f &&
            weight in 100..900 && letterSpacing.isFinite() && letterSpacing in -.05f.. .2f) { "theme_typography_invalid" }
    }
}
@Serializable internal data class ThemeBubble(
    val bg: String = "#FFFFFF", val text: String = "#263342", val radius: Int = 20,
    val padding: Int = 12, val maxWidthRatio: Float = .92f, val tail: String = "none",
    val shape: String = "round", val pattern: String = "none", val decoration: String = "none",
    val decorationAsset: String? = null, val opacity: Float = 1f,
    val typography: ThemeTypography? = null, val drawing: ThemeDrawing? = null,
    val material: ThemeBubbleMaterial? = null, val stickers: List<ThemeSticker> = emptyList(),
    val texture: ThemeBubbleTexture? = null,
    val imageFrame: ThemeImageFrame? = null,
)
@Serializable internal data class ThemeChrome(
    val dock: String? = null, val onDock: String? = null, val star: String? = null,
    val composer: String? = null, val onComposer: String? = null,
    val surface: ThemeSurface? = null,
    val composerSurface: ThemeSurface? = null,
    val dockSurface: ThemeSurface? = null,
    val starSurface: ThemeSurface? = null,
    val contextFrame: ThemeDrawing? = null,
    val contextMeter: ThemeContextMeter? = null,
    val headerIcon: String? = null,
    val headerSurface: ThemeSurface? = null,
    val sendSurface: ThemeSurface? = null,
)
@Serializable internal data class ThemeBubbles(
    val assistant: ThemeBubble = ThemeBubble(),
    val user: ThemeBubble = ThemeBubble(bg = "#DFEBEF"),
    val voiceAssistant: ThemeBubble? = null, val voiceUser: ThemeBubble? = null,
)
@Serializable internal data class ThemeBackground(
    val type: String = "solid", val asset: String? = null, val dim: Float = .15f, val scroll: String = "fixed",
)
/** Opt-in native interface styling. Absence preserves the human interface palette. */
@Serializable internal data class ThemeInterface(
    val colors: ThemeColors? = null, val background: ThemeBackground? = null,
    val surface: ThemeSurface? = null, val drawer: ThemeSurface? = null,
    val composerPanel: ThemeSurface? = null, val navigation: ThemeSurface? = null,
    val card: ThemeSurface? = null,
    val header: ThemeSurface? = null, val dock: ThemeSurface? = null, val star: ThemeSurface? = null,
) {
    fun surfaces() = mapOf("surface" to surface, "drawer" to drawer, "composerPanel" to composerPanel,
        "navigation" to navigation, "card" to card, "header" to header, "dock" to dock, "star" to star)
    fun surfaceFor(role: String): ThemeSurface = surfaces()[role] ?: surface ?: ThemeSurface()
}
internal fun ThemeBubbles.roles() = mapOf("assistant" to assistant, "user" to user,
    "voiceAssistant" to voiceAssistant, "voiceUser" to voiceUser).filterValues { it != null }.mapValues { it.value!! }
/** Data only. Neither a global Settings replacement nor an executable skin. */
@Serializable internal data class ThemePackage(
    val schemaVersion: Int = 1, val name: String,
    val basedOn: String = "builtin:default", val colors: ThemeColors = ThemeColors(),
    val typography: ThemeTypography = ThemeTypography(), val bubbles: ThemeBubbles = ThemeBubbles(),
    val background: ThemeBackground = ThemeBackground(), val assets: List<String> = emptyList(),
    val chrome: ThemeChrome = ThemeChrome(),
    @SerialName("interface") val interfaceTheme: ThemeInterface? = null,
    val expression: ThemeExpression? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val avatarFrames: ThemeAvatarFrames? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val processCard: ThemeProcessCard? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val floatingCard: ThemeFloatingCard? = null,
) {
    fun validate() {
        require(schemaVersion == 1 && basedOn == "builtin:default") { "theme_schema_unsupported" }
        require(name.isNotBlank() && name.length <= 80 && name.none { it.isISOControl() }) { "theme_name_invalid" }
        listOf(colors.background, colors.surface, colors.primary, colors.onPrimary, colors.text, colors.textSecondary,
            bubbles.assistant.bg, bubbles.assistant.text, bubbles.user.bg, bubbles.user.text).forEach(::themeArgb)
        require(themeContrast(colors.text, colors.background) >= 4.5 && themeContrast(colors.text, colors.surface) >= 4.5 &&
            themeContrast(colors.onPrimary, colors.primary) >= 4.5 && themeContrast(colors.textSecondary, colors.background) >= 3) { "theme_contrast_too_low" }
        if (assets.size > 8) throw ThemeAssetException("assets", "theme_asset_invalid", "too_many")
        val seenAssets = mutableSetOf<String>()
        assets.forEachIndexed { index, name ->
            if (!seenAssets.add(name)) throw ThemeAssetException("assets[$index]", "theme_asset_invalid", "duplicate")
            if (!name.matches(Regex("[a-f0-9]{64}\\.(png|jpg|webp)"))) {
                val field = assetReferences().entries.firstOrNull { it.value == name }?.key ?: "assets[$index]"
                throw ThemeAssetException(field, "theme_asset_invalid", "invalid_name")
            }
        }
        bubbles.roles().forEach { (role, it) ->
            themeArgb(it.bg); themeArgb(it.text)
            require(it.radius in 0..32 && it.padding in 6..24 && it.maxWidthRatio.isFinite() && it.maxWidthRatio in .55f..1f &&
                it.tail in setOf("none", "cat", "curl")) { "theme_bubble_invalid" }
            require(it.opacity.isFinite() && it.opacity in 0f..1f) { "theme_bubble_opacity_invalid" }
            require(themeContrast(it.text, it.bg) >= 4.5) { "theme_contrast_too_low" }
            require(it.shape in setOf("round", "cat", "rabbit", "ticket", "speech") &&
                it.pattern in setOf("none", "dots", "stars", "gingham") &&
                it.decoration in setOf("none", "paw", "heart", "star")) { "theme_bubble_invalid" }
            if (it.decorationAsset != null && it.decorationAsset !in assets) throw ThemeAssetException(
                "bubbles.$role.decorationAsset", issue = "not_declared")
            it.typography?.validate(); it.drawing?.validate()
            it.material?.validate()
            it.texture?.validate(); it.imageFrame?.validate()
            require(it.imageFrame == null || (it.material == null && it.texture == null && it.drawing?.outline == null)) { "theme_image_frame_conflict" }
            require(it.material?.type != "liquid" || (it.shape == "round" && it.tail == "none" && it.drawing?.outline == null)) {
                "theme_liquid_requires_round_shape"
            }
            require(it.stickers.size <= 4) { "theme_stickers_too_many" }
            it.stickers.forEach { sticker -> sticker.validate() }
        }
        assetReferences().forEach { (field, asset) ->
            if (asset !in assets) throw ThemeAssetException(field, issue = "not_declared")
        }
        typography.validate(); expression?.validate(); chrome.contextFrame?.validateContextFrame(); chrome.contextMeter?.validate()
        avatarFrames?.validate(assets)
        processCard?.validate()
        floatingCard?.validate()
        listOfNotNull(chrome.surface,chrome.composerSurface,chrome.dockSurface,chrome.starSurface,chrome.headerSurface,chrome.sendSurface).forEach { it.validate() }
        background.validate("background", assets)
        interfaceTheme?.let { ui ->
            ui.colors?.validate()
            ui.background?.validate("interface.background", assets)
            ui.surfaces().values.filterNotNull().forEach { it.validate() }
        }
        listOfNotNull(chrome.dock, chrome.onDock, chrome.star, chrome.composer, chrome.onComposer, chrome.headerIcon).forEach(::themeArgb)
        require(themeContrast(chrome.onDock ?: colors.text, chrome.dock ?: colors.surface) >= 4.5 &&
            themeContrast(chrome.onComposer ?: colors.text, chrome.composer ?: colors.surface) >= 4.5) { "theme_contrast_too_low" }
    }
}
internal class ThemeAssetException(val field: String, code: String = "theme_asset_missing", val issue: String = "missing_file") : IllegalArgumentException(code) {
    val hint: String get() = when (issue) {
        "invalid_name" -> "${this.field} 需要list或import_asset返回的完整图片文件名（64位小写摘要加.png/.jpg/.webp），不能填原图片名、路径、URL或示意占位符。"
        "not_declared" -> "${this.field} 需要填写已导入图片文件名，并将同一文件名列入assets数组；用list查看本助手已有图片。"
        "too_many" -> "assets最多列8张图片；保留本主题实际使用的图片名称。"
        "duplicate" -> "${this.field} 是重复的图片声明；assets中同一文件名只列一次。"
        "solid_has_asset" -> "background.type为solid时，background.asset应省略或设为null；需要图片背景时将type设为image。"
        else -> "${this.field} 引用的图片文件在本机不存在。重新import_asset后将返回文件名填入此字段和assets；改用纯色背景时将background.type设为solid、background.asset设为null。"
    }
}
internal fun ThemePackage.assetReferences(): Map<String, String> = buildMap {
    background.asset?.let { put("background.asset", it) }
    bubbles.assistant.decorationAsset?.let { put("bubbles.assistant.decorationAsset", it) }
    bubbles.user.decorationAsset?.let { put("bubbles.user.decorationAsset", it) }
    listOf("surface" to chrome.surface,"composerSurface" to chrome.composerSurface,
        "dockSurface" to chrome.dockSurface,"starSurface" to chrome.starSurface,"headerSurface" to chrome.headerSurface,"sendSurface" to chrome.sendSurface).forEach { (key, surface) ->
        surface?.texture?.asset?.let { put("chrome.$key.texture.asset",it) }
        surface?.imageFrame?.asset?.let { put("chrome.$key.imageFrame.asset",it) }
    }
    interfaceTheme?.background?.asset?.let { put("interface.background.asset", it) }
    interfaceTheme?.surfaces()?.forEach { (key, surface) ->
        surface?.texture?.asset?.let { put("interface.$key.texture.asset", it) }
        surface?.imageFrame?.asset?.let { put("interface.$key.imageFrame.asset", it) }
    }
    bubbles.roles().forEach { (role, bubble) ->
        bubble.texture?.asset?.let { put("bubbles.$role.texture.asset", it) }
        bubble.imageFrame?.asset?.let { put("bubbles.$role.imageFrame.asset", it) }
        bubble.stickers.forEachIndexed { index, sticker ->
            sticker.asset?.let { put("bubbles.$role.stickers[$index].asset", it) }
        }
    }
    avatarFrames?.assistant?.asset?.let { put("avatarFrames.assistant.asset", it) }
    avatarFrames?.user?.asset?.let { put("avatarFrames.user.asset", it) }
}
internal fun ThemeColors.validate() {
    listOf(background, surface, primary, onPrimary, text, textSecondary).forEach(::themeArgb)
    require(themeContrast(text, background) >= 4.5 && themeContrast(text, surface) >= 4.5 &&
        themeContrast(onPrimary, primary) >= 4.5 && themeContrast(textSecondary, background) >= 3) { "theme_contrast_too_low" }
}
internal fun ThemeBackground.validate(field: String, assets: List<String>) {
    require(type in setOf("solid", "image") && scroll == "fixed" && dim.isFinite() && dim in 0f.. .8f) { "theme_background_invalid" }
    if (type == "image" && asset !in assets) throw ThemeAssetException("$field.asset", issue = "not_declared")
    if (type == "solid" && asset != null) throw ThemeAssetException("$field.asset", "theme_asset_invalid", "solid_has_asset")
}
internal fun themeArgb(value: String): Int {
    require(value.length == 7 && value[0] == '#') { "theme_color_invalid" }
    var rgb = 0
    for (index in 1..6) {
        val c = value[index]
        val digit = when (c) {
            in '0'..'9' -> c.code - '0'.code
            in 'A'..'F' -> c.code - 'A'.code + 10
            in 'a'..'f' -> c.code - 'a'.code + 10
            else -> throw IllegalArgumentException("theme_color_invalid")
        }
        rgb = (rgb shl 4) or digit
    }
    return rgb or 0xff000000.toInt()
}
internal fun themeColorContrast(a: String, b: String): Double = themeContrast(a, b)

private fun themeContrast(a: String, b: String): Double {
    fun luminance(value: String): Double {
        val color = themeArgb(value)
        fun part(shift: Int): Double { val v = ((color shr shift) and 255) / 255.0; return if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4) }
        return .2126 * part(16) + .7152 * part(8) + .0722 * part(0)
    }
    val x = luminance(a); val y = luminance(b)
    return (maxOf(x, y) + .05) / (minOf(x, y) + .05)
}
internal fun parseTheme(text: String): ThemePackage {
    require(text.toByteArray().size <= 32 * 1024) { "theme_package_too_large" }
    return themeJson.decodeFromString<ThemePackage>(text).also { it.validate() }
}
@Serializable internal data class ThemeVersion(val revision: Int, val body: ThemePackage)
@Serializable internal data class ThemeEntry(val id: String, val revision: Int = 0, val authorRole: String = "ai",
    val draft: ThemePackage? = null, val versions: List<ThemeVersion> = emptyList())
@Serializable internal data class ThemeRef(val id: String, val revision: Int)
@Serializable internal data class ThemeState(val schema: Int = 1, val entries: List<ThemeEntry> = emptyList(),
    val active: ThemeRef? = null, val previous: List<ThemeRef?> = emptyList(), val pending: ThemeRef? = null,
    val autoApply: Set<String> = emptySet(), val followHumanFont: Boolean = true, val allowAiApply: Boolean = false,
    val allowMoodEffects: Boolean = false, val expression: ThemeRef? = null,
    val messageExpressions: Map<String, ThemeRef> = emptyMap(),
    val bodyFollow: ThemeBodyFollow = ThemeBodyFollow(),
    val bodyFollowPaused: Boolean = false,
    val bodyManualAnchor: ThemeBodyManualAnchor? = null,
    val launcher: ThemeLauncherLayout = ThemeLauncherLayout(),
    val materialTextColors: Map<String, MaterialTextColors> = emptyMap(),
    val interfaceBackgroundStrength: Map<String, Float> = emptyMap(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val standaloneAvatarFrames: ThemeAvatarFrames? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val pendingAvatarFrames: ThemeAvatarFrames? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val customFont: ThemeCustomFont? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val messageNotes: Map<String, ThemeBubbleNote> = emptyMap()) {
    fun resolve(ref: ThemeRef? = active) = entries.firstOrNull { it.id == ref?.id }?.versions?.firstOrNull { it.revision == ref?.revision }?.body
}
