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

    @Test fun `recovered archive collapses source into one anchored card and keeps interleaved chat`() {
        val turn1=UIMessage.user("游戏回合1")
        val play1=UIMessage.assistant("游戏发言1")
        val endNotice=UIMessage.user("谁是卧底结束通知")
        val chat=UIMessage.user("普通聊天")
        val nodes=listOf(turn1,play1,endNotice,chat).map {it.toMessageNode()}
        val summary=UIMessage.assistant("恢复后的本局总结")
        val index=TabletopArchiveIndex(
            "recovered-archive","ai","chat","undercover","room",1L,
            summary.id.toString(),digest(summary),summary.toText(),
            mapOf(turn1.id.toString() to digest(turn1),play1.id.toString() to digest(play1),endNotice.id.toString() to digest(endNotice)),
            anchorId=endNotice.id.toString(),
        )
        val entries=orbisGameArchiveTimeline(nodes,orbisCallTimeline(nodes),listOf(index),true)
        assertEquals(2,entries.size)
        assertEquals(summary.toText(),entries.first().gameArchive!!.summaryText)
        assertEquals(setOf(0,1,2),entries.first().sourceIndices.toSet())
        assertEquals(chat,entries.last().nodes.single().currentMessage)
        assertEquals(0,orbisTimelineIndex(nodes,0,true,listOf(index)))
        assertEquals(0,orbisTimelineIndex(nodes,2,true,listOf(index)))
        assertEquals(1,orbisTimelineIndex(nodes,3,true,listOf(index)))

        // Editing any source message (same ID or switched to a new ID or deleted) falls back to showing raw nodes
        val edited=nodes.toMutableList().apply {set(1,play1.copy(parts=UIMessage.assistant("改过").parts).toMessageNode())}
        assertEquals(4,orbisGameArchiveTimeline(edited,orbisCallTimeline(edited),listOf(index),true).size)
        val switched=listOf(turn1,UIMessage.assistant("新分支：选择蓝色"),endNotice,chat).map {it.toMessageNode()}
        assertEquals(4,orbisGameArchiveTimeline(switched,orbisCallTimeline(switched),listOf(index),true).size)
        assertEquals(0,orbisGameArchiveTimeline(switched,orbisCallTimeline(switched),listOf(index),true).count {it.gameArchive!=null})
        val deleted=listOf(turn1,endNotice,chat).map {it.toMessageNode()}
        assertEquals(3,orbisGameArchiveTimeline(deleted,orbisCallTimeline(deleted),listOf(index),true).size)
        assertEquals(0,orbisGameArchiveTimeline(deleted,orbisCallTimeline(deleted),listOf(index),true).count {it.gameArchive!=null})
    }
}
