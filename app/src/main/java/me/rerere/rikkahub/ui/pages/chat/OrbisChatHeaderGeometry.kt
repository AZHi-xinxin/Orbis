package me.rerere.rikkahub.ui.pages.chat

import kotlin.math.ceil

internal data class OrbisChatHeaderSize(val width: Int, val height: Int)
internal data class OrbisChatHeaderPosition(val x: Int, val y: Int)
internal data class OrbisChatHeaderArrangement(
    val height: Int,
    val title: OrbisChatHeaderPosition,
    val actions: List<OrbisChatHeaderPosition>,
)

/** Reserve rounded pixel bounds while fitting every control into the available width. */
internal fun orbisChatHeaderActionScale(
    availableWidth: Int,
    actionWidths: List<Int>,
): Float {
    val available = availableWidth.coerceAtLeast(0)
    if (actionWidths.sum() <= available) return 1f
    fun fits(scale: Float) = actionWidths.sumOf { ceil(it * scale).toInt() } <= available
    var lower = 0f
    var upper = 1f
    repeat(20) {
        val middle = (lower + upper) / 2f
        if (fits(middle)) lower = middle else upper = middle
    }
    return lower
}

/** One row, preserving control order and spreading spare width across all gaps. */
internal fun arrangeOrbisChatHeader(
    width: Int,
    title: OrbisChatHeaderSize,
    actions: List<OrbisChatHeaderSize>,
    minimumRowHeight: Int,
): OrbisChatHeaderArrangement {
    val height = maxOf(minimumRowHeight, title.height, actions.maxOfOrNull { it.height } ?: 0)
    val freeSpace = (width - title.width - actions.sumOf { it.width }).coerceAtLeast(0)
    var prefixWidth = 0
    val positions = actions.mapIndexed { index, item ->
        val x = title.width + prefixWidth + freeSpace * (index + 1) / actions.size
        prefixWidth += item.width
        OrbisChatHeaderPosition(x, (height - item.height) / 2)
    }
    return OrbisChatHeaderArrangement(height, OrbisChatHeaderPosition(0, (height - title.height) / 2), positions)
}
