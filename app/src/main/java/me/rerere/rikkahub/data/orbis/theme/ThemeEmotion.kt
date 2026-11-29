package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

/** Authored by the assistant. The app supplies drawing primitives, never an emotion taxonomy. */
@Serializable internal data class ThemeExpression(
    val backdrop: ThemeDrawing? = null,
    val textGlow: String? = null,
    val glowStrength: Float = .35f,
    val breathe: Boolean = false,
    val animate: Boolean = true,
    val textStyles: Map<String, ThemeExpressiveTextStyle> = emptyMap(),
    val textStyle: ThemeExpressiveTextStyle? = null,
    val textVariation: ThemeTextVariation? = null,
    val scene: List<ThemeSceneLayer> = emptyList(),
    val playback: ThemeExpressionPlayback = ThemeExpressionPlayback(),
) {
    fun validate() {
        backdrop?.validate(); textGlow?.let(::themeArgb)
        require(glowStrength.isFinite() && glowStrength in 0f..1f) { "theme_expression_invalid" }
        require(backdrop == null || (backdrop.outline == null && backdrop.gradient == null && backdrop.stroke == null)) {
            "theme_expression_backdrop_layers_only"
        }
        require(textStyles.size <= 24 && textStyles.keys.all { it.matches(Regex("[a-z][a-z0-9_-]{0,31}")) }) {
            "theme_expression_text_styles_invalid"
        }
        textStyles.values.forEach { it.validate() }; textStyle?.validate(); textVariation?.validate()
        require(scene.size <= 24 && scene.map { it.id }.distinct().size == scene.size) { "theme_expression_scene_invalid" }
        scene.forEach { it.validate() }; playback.validate()
    }
    fun hasMotion() = animate && (breathe || backdrop?.layers.orEmpty().any { it.motion != null } ||
        (textStyle?.shake ?: 0f) > 0f || textStyles.values.any { it.shake > 0f } ||
        (textVariation?.refreshMs ?: 0) > 0 || scene.any { it.hasMotion() })
}

internal fun ThemeState.expressionRefs() = listOfNotNull(expression) + messageExpressions.values + bodyFollow.bindings.map { it.target }
internal fun ThemeState.validateExpressions() {
    validateBodyFollow()
    require(messageExpressions.size <= 256 && messageExpressions.keys.all { key ->
        runCatching { java.util.UUID.fromString(key).toString() == key }.getOrDefault(false)
    }) { "theme_expression_invalid" }
    expressionRefs().forEach { require(resolve(it)?.expression != null) { "theme_expression_missing" } }
}
