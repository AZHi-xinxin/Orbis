package me.rerere.rikkahub.ui.pages.chat

import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveIndex
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class OrbisGameArchiveTimelineTest {
    private fun digest(m:UIMessage)=java.security.MessageDigest.getInstance("SHA-256").digest((m.role.name+JsonInstant.encodeToString(m.parts)).toByteArray()).joinToString(""){"%02x".format(it)}
    @Test fun `card shows exact summary while interleaved chat and jump ownership remain`() {
        val raw=UIMessage.user("原轮次");val chat=UIMessage.user("普通聊天");val summary=UIMessage.assistant("我自己写的总结")
        val nodes=listOf(raw,chat,summary).map {it.toMessageNode()}
        val index=TabletopArchiveIndex("archive","ai","chat","uno","room",0,summary.id.toString(),digest(summary),summary.toText(),mapOf(raw.id.toString() to digest(raw)))
        val entries=orbisGameArchiveTimeline(nodes,orbisCallTimeline(nodes),listOf(index),true)
        assertEquals(2,entries.size);assertEquals(chat,entries.first().nodes.single().currentMessage)
        assertEquals(summary.toText(),entries.last().gameArchive!!.summaryText)
        assertEquals(1,orbisTimelineIndex(nodes,0,true,listOf(index)))
        assertEquals(3,orbisGameArchiveTimeline(nodes,orbisCallTimeline(nodes),listOf(index),false).size)
        val edited=nodes.toMutableList().apply {set(0,raw.copy(parts=UIMessage.user("已编辑").parts).toMessageNode())}
        assertEquals(3,orbisGameArchiveTimeline(edited,orbisCallTimeline(edited),listOf(index),true).size)
    }
}
