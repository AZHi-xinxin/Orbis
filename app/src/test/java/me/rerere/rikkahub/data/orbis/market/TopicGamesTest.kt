package me.rerere.rikkahub.data.orbis.market
import me.rerere.ai.ui.UIMessage
import org.junit.Test
import org.junit.Assert.*

class TopicGamesTest {
    @Test fun `only explicitly tagged game turns are selected and ordinary conversation remains`() {
        val begin=UIMessage.user("开始小剧场");val a=UIMessage.assistant("第一轮")
        val private=UIMessage.user("顺便明天去散步吗");val b=UIMessage.assistant("好呀")
        val second=UIMessage.user("接着玩");val c=UIMessage.assistant("第二轮")
        val summary=UIMessage.assistant("这次的小结")
        val messages=listOf(begin,a,private,b,second,c,summary)
        assertEquals(listOf(begin,a,second,c),topicRoundMessages(messages,setOf(begin.id.toString(),second.id.toString()),summary.id.toString()))
        assertTrue(topicRoundMessages(messages,emptySet(),summary.id.toString()).isEmpty())
    }
}
