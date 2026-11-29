package me.rerere.rikkahub.data.orbis.market

import org.junit.Assert.*
import org.junit.Test

class MarketSharesTest {
    @Test fun draftNavigationAndOtherMessagesNeverCountButActualSendSurvivesRestart() {
        var text: String? = null
        fun store() = MarketShareLedger({ text }, { text = it })
        val s = store()
        s.draft(TopicShareDraft("account", "assistant", "window", "topic", "完整公开纸条"))
        assertTrue(s.pending("account").isEmpty())
        assertFalse(s.human("other", "assistant", "window", "message", "完整公开纸条"))
        assertFalse(s.human("account", "assistant", "other", "message", "完整公开纸条"))
        assertFalse(s.human("account", "assistant", "window", "message", "我改成聊别的了"))
        assertTrue(store().human("account", "assistant", "window", "message", "我的开场：完整公开纸条"))
        val receipt = store().pending("account").single()
        assertEquals("topic", receipt.item)
        assertFalse(store().human("account", "assistant", "window", "message", "完整公开纸条"))
        assertEquals(listOf(receipt), store().pending("account"))
        assertTrue(store().pending("other").isEmpty())
        store().complete(receipt)
        assertTrue(store().pending("account").isEmpty())
        assertFalse(store().human("account", "assistant", "window", "message", "完整公开纸条"))
    }

    @Test fun itemResubmissionUsesSameReceiptAndNextExplicitSendIsIndependent() {
        var text: String? = null
        val s = MarketShareLedger({ text }, { text = it })
        s.item("a", "item", "send1"); s.item("a", "item", "send1")
        assertEquals(1, s.pending("a").size)
        s.item("a", "item", "send2")
        assertEquals(2, s.pending("a").size)
        assertThrows(IllegalArgumentException::class.java) { s.item("a", "other", "send1") }
    }
}
