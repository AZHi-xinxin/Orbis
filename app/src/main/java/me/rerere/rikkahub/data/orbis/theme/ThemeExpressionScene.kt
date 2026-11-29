package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

/** Local, authored display primitives. These never change a message's stored or sent text. */
@Serializable internal data class ThemeExpressiveTextStyle(
    val scale: Float = 1f,
    val opacity: Float = 1f,
    val color: String? = null,
    val blur: Float = 0f,
    val glow: String? = null,
    val glowStrength: Float = .5f,
    val shake: Float = 0f,
) {
    fun validate() {
        require(scale.finiteIn(.25f, 6f) && opacity.finiteIn(0f, 1f) && blur.finiteIn(0f, 16f) &&
            glowStrength.finiteIn(0f, 1f) && shake.finiteIn(0f, .3f)) { "theme_expression_text_style_invalid" }
        color?.let(::themeArgb); glow?.let(::themeArgb)
    }
}

/** Seeded variation is repeatable; refreshMs=0 is a static, still-authored distribution. */
@Serializable internal data class ThemeTextVariation(
    val unit: String = "character",
    val minScale: Float = .8f,
    val maxScale: Float = 1.2f,
    val seed: Int = 0,
    val refreshMs: Int = 0,
) {
    fun validate() {
        require(unit in setOf("character", "word") && minScale.finiteIn(.25f, 6f) &&
            maxScale.finiteIn(.25f, 6f) && minScale <= maxScale && refreshMs.validExpressionRefresh()) {
            "theme_expression_variation_invalid"
        }
    }
}

@Serializable internal data class ThemeNoiseText(
    val alphabet: String = "01░▒▓",
    val length: Int = 24,
    val seed: Int = 0,
    val refreshMs: Int = 240,
) {
    fun validate() {
        require(alphabet.length in 1..128 && alphabet.none(Char::isISOControl) &&
            length in 1..96 && refreshMs.validExpressionRefresh()) { "theme_expression_noise_invalid" }
    }
}

/** Only painted text/noise. No hit targets, scripts, remote sources or input interception. */
@Serializable internal data class ThemeSceneLayer(
    val id: String,
    val text: String? = null,
    val noise: ThemeNoiseText? = null,
    val scope: String = "viewport",
    val plane: String = "back",
    val x: Float = 50f,
    val y: Float = 50f,
    val width: Float = 100f,
    val fontSize: Float = 32f,
    val color: String = "#FF3344",
    val opacity: Float = .3f,
    val rotation: Float = 0f,
    val blur: Float = 0f,
    val motion: ThemeMotion? = null,
) {
    fun validate() {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && ((text != null) != (noise != null)) &&
            (text == null || text.length in 1..256) && scope in setOf("viewport", "message") &&
            plane in setOf("back", "front") && x.finiteIn(-50f, 150f) && y.finiteIn(-50f, 150f) &&
            width.finiteIn(1f, 200f) && fontSize.finiteIn(8f, 320f) && opacity.finiteIn(0f, 1f) &&
            rotation.finiteIn(-720f, 720f) && blur.finiteIn(0f, 16f)) { "theme_expression_scene_invalid" }
        themeArgb(color); noise?.validate(); motion?.validate()
    }
    fun hasMotion() = motion != null || (noise?.refreshMs ?: 0) > 0
}

/** Defaults preserve the existing latest-message animation policy. */
@Serializable internal data class ThemeExpressionPlayback(
    val target: String = "latest",
    val mode: String = "loop",
    val durationMs: Int = 6000,
    val restartOnEnter: Boolean = false,
) {
    fun validate() {
        require(target in setOf("latest", "visible") && mode in setOf("loop", "once") &&
            durationMs in 1000..60000) { "theme_expression_playback_invalid" }
    }
}

private fun Float.finiteIn(min: Float, max: Float) = isFinite() && this in min..max
private fun Int.validExpressionRefresh() = this == 0 || this in 120..60000
