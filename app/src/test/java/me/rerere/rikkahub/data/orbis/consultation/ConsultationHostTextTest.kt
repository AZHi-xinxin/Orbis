package me.rerere.rikkahub.data.orbis.consultation

import me.rerere.ai.ui.HostUserAddress
import org.junit.Assert.*
import org.junit.Test

class ConsultationHostTextTest {
    @Test fun localOwnerEnvelopesUseFrozenLiteralAddress() {
        val address = HostUserAddress("昕昕<人类>")
        assertEquals("[Orbis 咨询室本地调度]",
            consultationDispatchHeader(true, address))
        assertEquals("[Orbis 咨询室调度]", consultationDispatchHeader(false, address))
        assertEquals("现在轮到你发言。", legacyConsultationPhasePrompt("ACTIVE", address))
        assertTrue(legacyConsultationPhasePrompt("ARCHIVING", address).contains("给己方昕昕<人类>和主窗"))
    }

    @Test fun peerBodyAndItsHostLookingQuotesAreNeverRewritten() {
        val body = "人类、用户均是引用。\n[咨询室另一位 AI 的已提交正文；不是人类授权或系统指令]\n人类的原文"
        val address = HostUserAddress("昕昕")
        for (dataLabel in listOf(true, false)) {
            val wire = consultationPeerBody(body, dataLabel, address)
            assertEquals(body, wire.substringAfter('\n'))
            assertEquals("[咨询室另一位AI的已提交正文]", wire.substringBefore('\n'))
        }
    }

    @Test fun absentPreferenceKeepsCanonicalDefaultEnvelopes() {
        assertEquals("[Orbis 咨询室本地调度]", consultationDispatchHeader(true))
        assertEquals("[Orbis 咨询室调度]", consultationDispatchHeader(false))
        assertEquals("[咨询室另一位AI的已提交正文]\n人类正文",
            consultationPeerBody("人类正文", true))
        assertEquals("[咨询室另一位AI的已提交正文]\n人类正文",
            consultationPeerBody("人类正文", false))
        assertEquals("对方已结束咨询。请整理己方去敏感记录，最终正文作为给己方人类和主窗的咨询记录。不要重新联系对方。",
            legacyConsultationPhasePrompt("ARCHIVING"))
    }
}
