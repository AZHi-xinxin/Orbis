package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

internal class OrbisChatHeaderAction(val id: String, val content: @Composable () -> Unit)

/** Measure once and move the same slots when available width or text size changes. */
@Composable
internal fun OrbisChatHeaderLayout(
    modifier: Modifier = Modifier,
    title: @Composable () -> Unit,
    leadingActions: List<OrbisChatHeaderAction>,
    trailingActions: List<OrbisChatHeaderAction>,
    navigationActions: List<OrbisChatHeaderAction>,
    maxActionScale: Float = 1f,
    minimumRowHeightDp: Float = 52f,
) {
    Layout(modifier = modifier, content = {
        Box(contentAlignment = Alignment.CenterStart) { title() }
        listOf(leadingActions, trailingActions, navigationActions).forEachIndexed { group, content ->
            content.forEach { action ->
                key(group, action.id) {
                    Layout(content = action.content) { children, limits ->
                        if (children.isEmpty()) {
                            layout(0, 0) { }
                        } else {
                            // Keep each entry's own size, including its badge and theme frame.
                            val measured = children.map { it.measure(limits) }
                            val slotWidth = measured.maxOf { it.width }
                            val slotHeight = measured.maxOf { it.height }
                            layout(slotWidth, slotHeight) {
                                measured.forEach { it.placeRelative((slotWidth - it.width) / 2, (slotHeight - it.height) / 2) }
                            }
                        }
                    }
                }
            }
        }
    }) { measurables, constraints ->
        val width = constraints.maxWidth
        val actionConstraints = Constraints(maxWidth = width, maxHeight = constraints.maxHeight)
        val measuredActions = measurables.drop(1).map { it.measure(actionConstraints) }
        val actions = measuredActions.filter { it.width > 0 && it.height > 0 }
        // Preserve the name's natural width before fitting controls into the remainder.
        // Bound unusually long titles so they cannot consume the entire toolbar.
        val titlePlaceable = measurables.first().measure(Constraints(
            maxWidth = if (actions.isEmpty()) width else width / 2,
            maxHeight = constraints.maxHeight,
        ))
        val actionScale = minOf(
            orbisChatHeaderActionScale(width - titlePlaceable.width, actions.map { it.width }),
            maxActionScale.coerceIn(0.5f, 1f),
        )
        val actionSizes = actions.map {
            OrbisChatHeaderSize(ceil(it.width * actionScale).toInt(), ceil(it.height * actionScale).toInt())
        }
        val arrangement = arrangeOrbisChatHeader(width,
            OrbisChatHeaderSize(titlePlaceable.width, titlePlaceable.height),
            actionSizes, minimumRowHeightDp.dp.roundToPx())
        layout(width, constraints.constrainHeight(arrangement.height)) {
            titlePlaceable.placeRelative(arrangement.title.x, arrangement.title.y)
            actions.forEachIndexed { index, item ->
                val position = arrangement.actions[index]
                if (actionScale == 1f) item.placeRelative(position.x, position.y)
                else {
                    // RTL mirroring uses the scaled slot, not the unscaled measured width.
                    val x = if (layoutDirection == LayoutDirection.Rtl)
                        width - position.x - actionSizes[index].width else position.x
                    item.placeWithLayer(x, position.y) {
                        scaleX = actionScale
                        scaleY = actionScale
                        transformOrigin = TransformOrigin(0f, 0f)
                    }
                }
            }
        }
    }
}
