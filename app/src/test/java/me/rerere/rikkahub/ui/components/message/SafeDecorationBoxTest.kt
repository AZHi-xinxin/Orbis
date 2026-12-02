package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.unit.Constraints
import org.junit.Assert.*
import org.junit.Test

class SafeDecorationBoxTest {
    @Test fun actualHuaweiDimensionsRejectOnlyFiniteOverlayConstraints() {
        assertThrows(IllegalArgumentException::class.java) { Constraints.fixed(833, 514102) }
        assertNull(safeDecorationConstraints(833, 514102))
        assertNull(safeDecorationConstraints(514102, 833))
    }

    @Test fun ordinaryAndBoundaryDimensionsRemainExactRatherThanClamped() {
        for ((width, height) in listOf(0 to 0, 833 to 900, 833 to 262142, 262142 to 833, 32766 to 65534)) {
            assertEquals(Constraints.fixed(width, height), safeDecorationConstraints(width, height))
        }
        assertNull(safeDecorationConstraints(833, 262143))
        assertNull(safeDecorationConstraints(65534, 65534))
    }

    @Test fun intrinsicInfinitySentinelsRetainTheOriginalBoxApproximation() {
        assertEquals(Constraints(minWidth = 833, maxWidth = 833), safeDecorationConstraints(833, Constraints.Infinity))
        assertEquals(Constraints(minHeight = 833, maxHeight = 833), safeDecorationConstraints(Constraints.Infinity, 833))
        assertEquals(Constraints(), safeDecorationConstraints(Constraints.Infinity, Constraints.Infinity))
    }
}
