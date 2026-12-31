package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PetImeObserverTest {
    @Test fun topUsesImeIncludingNavigationBar() {
        assertEquals(1500, petKeyboardTop(2400, 3f, 108, 900, 2292, 1080, 1080))
    }
    @Test fun usesSystemFrameOnOlderDevicesOrOverlays() {
        assertEquals(1464, petKeyboardTop(2400, 3f, 0, 0, 1464, 1080, 1080))
        assertEquals(616, petKeyboardTop(1080, 3f, 0, 0, 616, 2256, 2400))
    }
    @Test fun ignoresSmallBottomBarClippedFrameAndRotationTransients() {
        assertNull(petKeyboardTop(2400, 3f, 108, 108, 2292, 1080, 1080))
        assertNull(petKeyboardTop(2400, 3f, 0, 0, 1200, 312, 1080))
        assertNull(petKeyboardTop(1080, 3f, 0, 0, 2400, 1080, 2400))
        assertNull(petKeyboardTop(2400, 3f, 0, 0, 0, 0, 1080))
        assertNull(petKeyboardTop(2400, 3f, 160, 245, 2240, 1080, 1080))
    }
}
