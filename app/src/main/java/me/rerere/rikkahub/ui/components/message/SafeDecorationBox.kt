package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.roundToInt

/** The real Constraints implementation decides representability; do not copy its bit limits. */
internal fun safeDecorationConstraints(width: Int, height: Int): Constraints? =
    try {
        // Preserve Box 1.12's unbounded sentinel path used by intrinsic approximation.
        if (width == Constraints.Infinity || height == Constraints.Infinity) Constraints(
            minWidth = if (width == Constraints.Infinity) 0 else width, maxWidth = width,
            minHeight = if (height == Constraints.Infinity) 0 else height, maxHeight = height,
        ) else Constraints.fixed(width, height)
    } catch (_: IllegalArgumentException) { null }

/** Box semantics for content and alignment, with a narrow exception for decorative overlays.
 * A LazyColumn item may legitimately be taller than finite Constraints can encode. Preserve its
 * full measured content/scroll extent; only unrepresentable matchParentSize layers are omitted.
 * No content exceptions are caught and no message data or text is shortened. */
@Composable
internal fun SafeDecorationBox(
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    propagateMinConstraints: Boolean = false,
    oversizedBackground: Color = Color.Unspecified,
    content: @Composable BoxScope.() -> Unit,
) {
    val policy = remember(contentAlignment, propagateMinConstraints) {
        MeasurePolicy { measurables, constraints ->
            val childConstraints = if (propagateMinConstraints) constraints else constraints.copy(minWidth = 0, minHeight = 0)
            val placeables = arrayOfNulls<Placeable>(measurables.size)
            var width = constraints.minWidth
            var height = constraints.minHeight
            measurables.forEachIndexed { index, measurable ->
                if ((measurable.parentData as? DecorationData)?.matchParent != true) {
                    val child = measurable.measure(childConstraints)
                    placeables[index] = child
                    width = max(width, child.width)
                    height = max(height, child.height)
                }
            }
            val overlayConstraints = safeDecorationConstraints(width, height)
            if (overlayConstraints != null) measurables.forEachIndexed { index, measurable ->
                if ((measurable.parentData as? DecorationData)?.matchParent == true) {
                    placeables[index] = measurable.measure(overlayConstraints)
                }
            }
            layout(width, height) {
                placeables.forEachIndexed { index, child ->
                    if (child != null) {
                        val alignment = (measurables[index].parentData as? DecorationData)?.alignment ?: contentAlignment
                        val position = alignment.align(IntSize(child.width, child.height), IntSize(width, height), layoutDirection)
                        child.place(position.x, position.y)
                    }
                }
            }
        }
    }
    Layout(content = { DecorationScope.content() }, modifier = modifier.drawBehind {
        if (oversizedBackground.isSpecified && safeDecorationConstraints(size.width.roundToInt(), size.height.roundToInt()) == null) {
            drawRect(oversizedBackground)
        }
    }, measurePolicy = policy)
}

private data class DecorationData(val alignment: Alignment? = null, val matchParent: Boolean = false)

private data class DecorationParentData(val alignment: Alignment, val matchParent: Boolean) : ParentDataModifier {
    // Match Compose 1.12 BoxChildDataNode: each scope modifier replaces the complete data.
    override fun Density.modifyParentData(parentData: Any?): Any = DecorationData(alignment, matchParent)
}

private object DecorationScope : BoxScope {
    @Stable override fun Modifier.align(alignment: Alignment): Modifier = then(DecorationParentData(alignment, false))
    @Stable override fun Modifier.matchParentSize(): Modifier = then(DecorationParentData(Alignment.Center, true))
}
