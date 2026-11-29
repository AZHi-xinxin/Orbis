package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

/** A baked paper/wood/wax surface. Fixed corners survive long messages without a live shader. */
@Serializable internal data class ThemeImageFrame(
    val asset: String,
    val mode: String = "nineSlice",
    val inset: Float = .2f,
    val edgeDp: Float = 24f,
) {
    fun validate() {
        require(mode in setOf("nineSlice", "stretch") && inset.isFinite() && inset in .05f.. .45f &&
            edgeDp.isFinite() && edgeDp in 4f..48f) { "theme_image_frame_invalid" }
    }
}

internal data class ThemeFrameSpan(val sourceStart: Float, val sourceEnd: Float, val start: Float, val end: Float)

/** Clamp opposite borders together for tiny controls; never create negative/overlapping patches. */
internal fun themeFrameSpans(length: Float, inset: Float, edge: Float): List<ThemeFrameSpan> {
    if (!length.isFinite() || length <= 0f) return emptyList()
    val border = edge.coerceIn(0f, length / 2f)
    return listOf(ThemeFrameSpan(0f, inset, 0f, border),
        ThemeFrameSpan(inset, 1f - inset, border, length - border),
        ThemeFrameSpan(1f - inset, 1f, length - border, length)).filter { it.end > it.start }
}
