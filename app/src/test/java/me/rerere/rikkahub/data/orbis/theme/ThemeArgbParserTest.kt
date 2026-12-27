package me.rerere.rikkahub.data.orbis.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ThemeArgbParserTest {
    @Test
    fun `parses valid 6-digit hex colors with full alpha`() {
        assertEquals(0xFF000000.toInt(), themeArgb("#000000"))
        assertEquals(0xFFFFFFFF.toInt(), themeArgb("#FFFFFF"))
        assertEquals(0xFFFFFFFF.toInt(), themeArgb("#ffffff"))
        assertEquals(0xFF1A2B3C.toInt(), themeArgb("#1a2B3c"))
        assertEquals(0xFF7B203D.toInt(), themeArgb("#7B203D"))
    }

    @Test
    fun `rejects malformed hex colors with exact theme_color_invalid error`() {
        val invalid = listOf(
            "",
            "#",
            "#12345",
            "#1234567",
            "#12345678",
            "123456",
            "#12345G",
            "#12345g",
            "#12345/",
            "#12345:",
            "#12345\n",
            " #123456",
        )
        invalid.forEach { sample ->
            val err = assertThrows(IllegalArgumentException::class.java) {
                themeArgb(sample)
            }
            assertEquals("theme_color_invalid", err.message)
        }
    }
}
