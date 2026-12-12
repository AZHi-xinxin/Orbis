package me.rerere.rikkahub.ui.pages.orbis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrbisActionFeedbackTest {
    @Test
    fun badgeLabelFormatsEveryStateWithSafeDefaults() {
        assertNull(orbisActionBadgeLabel(OrbisActionState.Idle))
        assertEquals("处理中…", orbisActionBadgeLabel(OrbisActionState.Working()))
        assertEquals("处理中…", orbisActionBadgeLabel(OrbisActionState.Working("   ")))
        assertEquals("正在准备…", orbisActionBadgeLabel(OrbisActionState.Working("正在准备…")))
        assertEquals("已完成", orbisActionBadgeLabel(OrbisActionState.Success()))
        assertEquals("已完成", orbisActionBadgeLabel(OrbisActionState.Success("")))
        assertEquals("已准备好", orbisActionBadgeLabel(OrbisActionState.Success("已准备好")))
        assertEquals("未完成", orbisActionBadgeLabel(OrbisActionState.Failure()))
        assertEquals("未完成", orbisActionBadgeLabel(OrbisActionState.Failure("  ")))
        assertEquals("准备失败", orbisActionBadgeLabel(OrbisActionState.Failure("准备失败")))
    }

    @Test
    fun detailTextOnlySurfacesNonBlankSuccessOrFailureDetails() {
        assertNull(orbisActionDetailText(OrbisActionState.Idle))
        assertNull(orbisActionDetailText(OrbisActionState.Working("处理中…")))
        assertNull(orbisActionDetailText(OrbisActionState.Success("已准备好", null)))
        assertNull(orbisActionDetailText(OrbisActionState.Success("已准备好", "   ")))
        assertEquals(
            "已准备好，请回聊天告诉 AI。",
            orbisActionDetailText(OrbisActionState.Success("已准备好", "  已准备好，请回聊天告诉 AI。  ")),
        )
        assertEquals(
            "请检查工作区是否已就绪。",
            orbisActionDetailText(OrbisActionState.Failure("未完成", "请检查工作区是否已就绪。")),
        )
    }

    @Test
    fun feedbackPalettesDifferentiateLightDarkAndSuccessFailure() {
        val light = orbisFeedbackPalette(dark = false)
        val dark = orbisFeedbackPalette(dark = true)
        assertNotEquals(light.successContainer, dark.successContainer)
        assertNotEquals(light.successInk, light.failureInk)
        assertNotEquals(dark.successInk, dark.failureInk)
        assertNotEquals(light.successBorder, light.failureBorder)
    }
}
