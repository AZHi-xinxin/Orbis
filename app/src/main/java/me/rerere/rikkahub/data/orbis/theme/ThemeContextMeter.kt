package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable

/** Appearance only. Progress, labels and actions always come from the real context budget. */
@Serializable internal data class ThemeContextMeter(
    val color: String? = null, val trackColor: String? = null,
    val opacity: Float = 1f, val trackOpacity: Float = 1f,
    val width: Float = 3f, val cap: String = "butt",
    val segments: Int = 1, val gap: Float = .18f,
    val path: String? = null,
) {
    fun validate() {
        listOfNotNull(color, trackColor).forEach(::themeArgb)
        require(opacity.isFinite() && opacity in 0f..1f && trackOpacity.isFinite() && trackOpacity in 0f..1f &&
            width.isFinite() && width in .5f..6f && cap in setOf("butt", "round", "square") &&
            segments in 1..64 && gap.isFinite() && gap in 0f.. .8f) { "theme_context_meter_invalid" }
        path?.let {
            val nodes = parseThemePath(it)
            require(nodes.count { n -> n.op == 'M' } == 1 && nodes.any { n -> n.op in "LQC" } &&
                nodes.all { n -> n.values.all { v -> v in 0f..100f } }) { "theme_context_meter_path_invalid" }
        }
    }
}

/** Visible portions of a single path, never a rounded-up or invented usage value. */
internal fun meterSegments(ratio: Double?, segments: Int, gap: Float): List<Pair<Float, Float>> {
    if (ratio == null || !ratio.isFinite()) return emptyList()
    val end = ratio.coerceIn(0.0, 1.0).toFloat()
    return (0 until segments).mapNotNull { index ->
        val start = index.toFloat() / segments
        val stop = minOf(end, (index + 1f - if (segments == 1) 0f else gap) / segments)
        if (stop > start) start to stop else null
    }
}
