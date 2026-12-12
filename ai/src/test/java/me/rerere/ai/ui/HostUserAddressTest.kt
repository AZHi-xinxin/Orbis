package me.rerere.ai.ui

import org.junit.Assert.*
import org.junit.Test

class HostUserAddressTest {
    @Test fun unsetKeepsEachOriginalFallback() {
        val address = HostUserAddress()
        assertEquals("人类", address.human)
        assertEquals("用户", address.user)
        assertEquals("（人类已读）", address.template("（人类已读）"))
    }

    @Test fun addressIsLiteralAndNotRecursivelyRendered() {
        val address = HostUserAddress("  人类的\$伙伴\\昕昕  ")
        assertEquals("（人类的\$伙伴\\昕昕已读）", address.template("（人类已读）"))
    }

    @Test fun invalidStoredValuesFallBackAndUnicodeNamesAreNotCut() {
        assertEquals("人类", HostUserAddress("a\nb").human)
        assertEquals("人类", HostUserAddress("a\u2028b").human)
        assertEquals("人类", HostUserAddress("昕".repeat(81)).human)
        val name = "🌟".repeat(80)
        assertEquals(name, HostUserAddress(name).human)
    }

    @Test fun renderingNeverMutatesSeparatelyAppendedHumanWords() {
        val body = "人类文明：这是我写的原文"
        assertEquals("昕昕的原话：$body", HostUserAddress("昕昕").template("人类的原话：") + body)
    }
}
