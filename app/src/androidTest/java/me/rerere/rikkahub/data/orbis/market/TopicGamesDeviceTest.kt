package me.rerere.rikkahub.data.orbis.market

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.createGenerationTerminalEvidence
import me.rerere.rikkahub.data.orbis.tabletop.*
import org.junit.Assert.*
import org.junit.Test

class TopicGamesDeviceTest {
    @Test fun longPaperExportsEveryNumberedPageWithoutChatContent()=runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        check(ctx.packageName=="org.orbis.agent.bodylab")
        val id=UUID.randomUUID().toString()
        val body=(1..360).joinToString("\n") {"第${it}题：写一句小小的故事。"}
        val paper=buildJsonObject {put("id",id);put("title","合成长纸条");put("body",body);put("guide","按编号慢慢玩");put("revision",1);put("author",buildJsonObject {put("name","合成作者")})}
        assertTrue(topicPaperText(paper).contains(body))
        val resolver=ctx.contentResolver;val collection=android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val exported=mutableListOf<android.net.Uri>()
        try {
            val count=saveTopicImages(ctx,paper);assertTrue(count>1)
            resolver.query(collection,arrayOf("_id","is_pending"),"_display_name LIKE ?",arrayOf("Orbis话题-$id-%"),"_id")!!.use {cursor ->
                while(cursor.moveToNext()) {
                    val uri=android.content.ContentUris.withAppendedId(collection,cursor.getLong(0));exported+=uri
                    assertEquals(0,cursor.getInt(1))
                    val options=android.graphics.BitmapFactory.Options().apply {inJustDecodeBounds=true}
                    resolver.openInputStream(uri)!!.use {android.graphics.BitmapFactory.decodeStream(it,null,options)}
                    assertEquals(1080,options.outWidth);assertTrue(options.outHeight in 200..5500)
                }
            }
            assertEquals(count,exported.size)
        } finally {exported.forEach {resolver.delete(it,null,null)}}
    }
    private fun fixture(block:suspend (Context,String,String)->Unit)=runBlocking {
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName=="org.orbis.agent.bodylab")
        val name="topic-round-test-"+UUID.randomUUID();val root=File(base.cacheDir,name).apply {mkdirs()}
        val ctx=object:ContextWrapper(base) {
            override fun getFilesDir()=root
            override fun getSharedPreferences(unused:String,mode:Int)=base.getSharedPreferences(name,mode)
        }
        try {block(ctx,UUID.randomUUID().toString(),UUID.randomUUID().toString())}
        finally {root.deleteRecursively();base.deleteSharedPreferences(name)}
    }
    private fun reply(text:String)=UIMessage.assistant(text).copy(finishedAt=LocalDateTime(2026,11,19,1,0))
    private fun completed(game:TopicGames,messages:List<UIMessage>,raw:UIMessage=messages.last()) {
        game.completed(messages,checkNotNull(createGenerationTerminalEvidence(raw,raw,messages.last(),0)))
    }
    @Test fun restartAndSavedOriginalSummaryArchiveOnlyExplicitGameTurns()=fixture {ctx,ai,chat ->
        val start=UIMessage.user("我们开始文字游戏");val play=reply("游戏回答")
        val ordinary=UIMessage.user("顺便明天散步");val ordinaryReply=reply("明天见")
        val end=UIMessage.user("游戏结束，总结这局吧")
        val messages=listOf(start,play,ordinary,ordinaryReply,end)
        TopicGames(ctx,ai,chat).action("game_begin",listOf(start))
        TopicGames(ctx,ai,chat).action("game_end",messages)
        TopicGames(ctx,ai,chat).commit(messages)
        assertTrue(TabletopArchiveStore(ctx).indexes(ai).isEmpty())
        val summary=reply("这局的原AI总结")
        val finished=messages+summary
        completed(TopicGames(ctx,ai,chat),finished)
        assertTrue(TabletopArchiveStore(ctx).indexes(ai).isEmpty())
        TopicGames(ctx,ai,chat).commit(finished)
        val indexes=TabletopArchiveStore(ctx).indexes(ai)
        assertEquals(1,indexes.size)
        assertEquals(listOf(ordinary.id,ordinaryReply.id,summary.id),gameArchiveProjection(ctx,ai,chat,finished).map {it.id})
        assertTrue(TabletopArchiveStore(ctx).query(ai,indexes.single().id).toString().contains("游戏回答"))
        assertEquals("playing",TopicGames(ctx,ai,chat).action("game_begin",listOf(UIMessage.user("新游戏"))).ms("state"))
    }
    @Test fun failedSummaryCannotConsumeLaterChatAndDisabledSettingKeepsRawTurns()=fixture {ctx,ai,chat ->
        val start=UIMessage.user("玩文字游戏");val end=UIMessage.user("结束")
        val game=TopicGames(ctx,ai,chat)
        game.action("game_begin",listOf(start));game.action("game_end",listOf(start,end))
        val later=listOf(start,end,UIMessage.user("普通聊天"),reply("普通回答"))
        completed(game,later);game.commit(later)
        assertTrue(TabletopArchiveStore(ctx).indexes(ai).isEmpty())
        TabletopArchiveStore(ctx).setEnabled(false)
        val finished=listOf(start,end,reply("总结"))
        completed(game,finished);game.commit(finished)
        assertEquals(finished,gameArchiveProjection(ctx,ai,chat,finished))
        assertEquals("playing",game.action("game_begin",listOf(UIMessage.user("再玩一次"))).ms("state"))
    }
    @Test fun mergedToolBubbleRequiresSeparateTerminalProofAndExactSavedTail()=fixture {ctx,ai,chat ->
        val game=TopicGames(ctx,ai,chat);val start=UIMessage.user("开始");val end=UIMessage.user("结束")
        val tool=UIMessagePart.Tool("end-call","orbis_topics","{\"action\":\"game_end\"}")
        val pending=reply("准备总结").copy(parts=listOf(tool))
        game.action("game_begin",listOf(start));game.action("game_end",listOf(start,end,pending))
        val raw=reply("本局总结完成")
        val merged=raw.copy(id=pending.id,parts=listOf(tool.copy(output=listOf(UIMessagePart.Text("ending"))))+raw.parts)
        val messages=listOf(start,end,merged)
        completed(game,messages,raw)
        game.commit(listOf(start,end,merged.copy(parts=merged.parts+UIMessagePart.Text("编辑后的尾部"))))
        assertTrue(TabletopArchiveStore(ctx).indexes(ai).isEmpty())
        game.commit(messages)
        assertEquals(1,TabletopArchiveStore(ctx).indexes(ai).size)
    }
}
