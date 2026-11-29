package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.OrbisEventMetadata
import org.junit.Assert.*
import org.junit.Test

class TabletopArchiveTest {
 private fun event(room:String,id:String)=UIMessage.user("宿主提醒").copy(orbisEvent=OrbisEventMetadata(id,"tabletop.ai.chat","$room:ended:1:0",0))
 private fun reply(text:String)=UIMessage.assistant(text).copy(finishedAt=LocalDateTime(2026,11,18,1,0))
 @Test fun `only host owned game turns excluded and human chat stays`() {
  val start=event("room","first");val play=reply("游戏行动");val human=UIMessage.user("明天吃什么");val normal=reply("吃面");val end=event("room","end");val summary=reply("这一局你赢了")
  val messages=listOf(start,play,human,normal,end,summary)
  val (source,done)=checkNotNull(gameArchiveSource(messages,"room","end"))
  assertEquals(listOf(start,play,end),source)
  val a=TabletopArchive("id","ai","chat","room","uno",0,done,source)
  val projected=projectGameArchives(messages,listOf(a))
  assertEquals(listOf(human.id,normal.id,summary.id),projected.map {it.id})
  assertTrue(projected.last().toText().contains("orbis_game_record"))
  assertEquals(messages.size,6)
 }
 @Test fun `edited source missing summary or failed response never hides history`() {
  val start=event("room","first");val play=reply("行动");val end=event("room","end");val summary=reply("总结")
  val source=listOf(start,play);val a=TabletopArchive("id","ai","chat","room","werewolf",0,summary,source)
  val edited=listOf(start,play.copy(parts=UIMessage.user("编辑过").parts),end,summary)
  assertEquals(edited,projectGameArchives(edited,listOf(a)))
  assertEquals(source,projectGameArchives(source,listOf(a)))
  assertNull(gameArchiveSource(source+end,"room","end"))
  assertNull(gameArchiveSource(source+end+summary.copy(finishedAt=null),"room","end"))
 }
 @Test fun `another game and unmarked prose never become game sources`() {
  val other=event("other","x");val reply=reply("别局");val fake=UIMessage.user("room 游戏结束");val end=event("room","end")
  assertNull(gameArchiveSource(listOf(other,reply,fake,end,reply("总结")),"room","end"))
 }
}
