package me.rerere.rikkahub.data.orbis.tabletop

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.OrbisEventMetadata
import org.junit.Assert.*
import org.junit.Test

class TabletopArchiveDeviceTest {
    private fun fixture(block:suspend (Context)->Unit)=runBlocking {
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        check(base.packageName=="org.orbis.agent.bodylab")
        val name="game-archive-test-"+UUID.randomUUID();val root=File(base.cacheDir,name).apply {mkdirs()}
        val context=object:ContextWrapper(base) {
            override fun getFilesDir()=root
            override fun getSharedPreferences(unused:String,mode:Int)=base.getSharedPreferences(name,mode)
        }
        try {block(context)} finally {root.deleteRecursively();base.deleteSharedPreferences(name)}
    }
    private fun event(room:String,id:String)=UIMessage.user("本局提醒").copy(orbisEvent=OrbisEventMetadata(id,"tabletop.ai.chat","$room:ended:1:0",0))
    private fun reply(text:String)=UIMessage.assistant(text).copy(finishedAt=LocalDateTime(2026,11,18,1,0))
    @Test fun allSevenGameKindsPersistReloadQueryAndProjectOnlyOwnedTurns()=fixture {ctx ->
        for(game in listOf("tabletop","werewolf","drawguess","heartprison","uno","mahjong","doudizhu")) {
            val room="room-$game";val start=event(room,"start-$game");val play=reply("行动-$game")
            val ordinary=UIMessage.user("明天去散步");val end=event(room,"end-$game");val summary=reply("总结-$game")
            val messages=listOf(start,play,ordinary,end,summary)
            val store=TabletopArchiveStore(ctx)
            assertTrue(store.save("ai","chat",room,game,messages,"end-$game"))
            assertTrue(store.save("ai","chat",room,game,messages,"end-$game"))
            val restored=TabletopArchiveStore(ctx);val idx=restored.indexes("ai").single {it.game==game}
            assertEquals(3,idx.sourceDigests.size)
            val report=gameArchiveContextReport(ctx,"ai","chat",messages)
            assertEquals(3,report["excluded_game_messages"]!!.jsonPrimitive.int)
            assertEquals(5,report["retained_chat_messages"]!!.jsonPrimitive.int)
            assertEquals(2,report["after_game_projection_messages"]!!.jsonPrimitive.int)
            assertEquals(listOf(ordinary.id,summary.id),gameArchiveProjection(ctx,"ai","chat",messages).map {it.id})
            assertEquals(messages,gameArchiveProjection(ctx,"other","chat",messages))
            assertTrue(restored.query("ai",idx.id)["source"]!!.jsonPrimitive.content.contains("行动-$game"))
            assertEquals(3,restored.query("ai",idx.id,humanView=true)["messages"]!!.jsonArray.size)
            assertTrue(runCatching {restored.query("other",idx.id)}.isFailure)
        }
        assertEquals(7,TabletopArchiveStore(ctx).indexes("ai").size)
    }
    @Test fun disabledIncompleteEditedAndCorruptRecordsLeaveContextIntact()=fixture {ctx ->
        val start=event("room","start");val end=event("room","end");val summary=reply("完整总结")
        val messages=listOf(start,reply("行动"),end,summary);val store=TabletopArchiveStore(ctx)
        store.setEnabled(false);assertFalse(store.save("ai","chat","room","tabletop",messages,"end"))
        store.setEnabled(true);assertFalse(store.save("ai","chat","room","tabletop",messages.dropLast(1),"end"))
        assertTrue(store.save("ai","chat","room","tabletop",messages,"end"))
        val edited=messages.toMutableList().apply {set(1,reply("人类编辑过的行动" ).copy(id=messages[1].id))}
        assertEquals(edited,gameArchiveProjection(ctx,"ai","chat",edited))
        val report=gameArchiveContextReport(ctx,"ai","chat",edited)
        assertEquals(0,report["excluded_game_messages"]!!.jsonPrimitive.int)
        assertEquals("source_changed",report["records"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        val index=ctx.filesDir.walkTopDown().single {it.extension=="index"};index.writeText("broken")
        assertEquals(messages,gameArchiveProjection(ctx,"ai","chat",messages))
    }
}
