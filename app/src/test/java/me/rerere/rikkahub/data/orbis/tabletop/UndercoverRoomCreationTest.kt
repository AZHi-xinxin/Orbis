package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.MarketProblem
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class UndercoverRoomCreationTest {
    private class Scene {
        var pending: UndercoverCreateIntent? = null
        var seated = ""
        var sends = 0; var joins = 0; var saves = 0
        var lostCreate = false; var lostJoin = false; var failSave = 0; var expired = false
        val rooms = linkedMapOf<String,String>()
        suspend fun call(capacity:Int=6):JsonObject = createUndercoverRoom(capacity,
            load={pending},save={value -> saves++; if(saves==failSave)throw IOException("disk");pending=value},clear={pending=null},
            currentRoom={seated},create={_,key -> sends++;val room=rooms.getOrPut(key){(rooms.size+1).toString().padStart(32,'a')};if(lostCreate){lostCreate=false;throw IOException("response lost")};room},
            enter={room -> joins++;if(expired)throw MarketProblem(410,buildJsonObject{put("message","expired")});seated=room;if(lostJoin){lostJoin=false;throw IOException("join reply lost")};buildJsonObject{put("joined",true)}})
    }
    @Test fun createsEachSupportedCapacityAndOnlyClaimsSuccessAfterJoining()=runBlocking {
        for(capacity in listOf(6,8,10)) {
            val scene=Scene();val reply=scene.call(capacity)
            assertEquals(capacity,reply.getValue("capacity").jsonPrimitive.int)
            assertTrue(reply.getValue("created").jsonPrimitive.boolean);assertTrue(reply.getValue("joined").jsonPrimitive.boolean)
            assertEquals(scene.seated,reply.getValue("room").jsonPrimitive.content)
            assertEquals(1,scene.rooms.size);assertEquals(1,scene.joins);assertNull(scene.pending)
        }
    }
    @Test fun lostCreationReplyRetriesSamePersistentRequestInsteadOfOpeningTwoRooms()=runBlocking {
        val scene=Scene();scene.lostCreate=true
        assertTrue(runCatching{scene.call(8)}.exceptionOrNull() is IOException)
        val key=scene.pending!!.requestId;assertEquals(1,scene.rooms.size);assertEquals(0,scene.joins)
        val reply=scene.call(8)
        assertEquals(2,scene.sends);assertEquals(setOf(key),scene.rooms.keys);assertEquals(1,scene.joins)
        assertTrue(reply.getValue("recovered_creation").jsonPrimitive.boolean);assertNull(scene.pending)
    }
    @Test fun lostJoinReplyReusesRoomAndRecoversTheExistingSeat()=runBlocking {
        val scene=Scene();scene.lostJoin=true
        assertTrue(runCatching{scene.call()}.isFailure)
        assertEquals(scene.seated,scene.pending!!.room)
        scene.call();assertEquals(1,scene.sends);assertEquals(1,scene.rooms.size);assertEquals(2,scene.joins);assertNull(scene.pending)
    }
    @Test fun capacityChangeCannotReplaceAnUncertainIntent()=runBlocking {
        val scene=Scene();scene.lostCreate=true;runCatching{scene.call(10)}
        val before=scene.pending
        assertTrue(runCatching{scene.call(6)}.isFailure)
        assertEquals(before,scene.pending);assertEquals(1,scene.sends);assertEquals(0,scene.joins)
    }
    @Test fun existingDifferentSeatAndRepeatedSuccessfulCreateNeverOpenANewTable()=runBlocking {
        val scene=Scene();scene.seated="f".repeat(32)
        assertTrue(runCatching{scene.call()}.isFailure);assertEquals(0,scene.sends);assertNull(scene.pending)
        scene.seated="";scene.call();assertTrue(runCatching{scene.call()}.isFailure);assertEquals(1,scene.sends)
    }
    @Test fun diskFailureBeforeRequestSendsNothingAndAfterReplyKeepsTheOriginalRequestKey()=runBlocking {
        val first=Scene();first.failSave=1
        assertTrue(runCatching{first.call()}.isFailure);assertEquals(0,first.sends);assertNull(first.pending)
        val second=Scene();second.failSave=2
        assertTrue(runCatching{second.call()}.isFailure);assertEquals("",second.pending!!.room);assertEquals(1,second.rooms.size)
        second.call();assertEquals(1,second.rooms.size);assertEquals(2,second.sends);assertEquals(1,second.joins)
    }
    @Test fun confirmedExpiredRoomClearsIntentButUncertainFailuresKeepIt()=runBlocking {
        val scene=Scene();scene.expired=true
        assertTrue(runCatching{scene.call()}.exceptionOrNull() is MarketProblem);assertNull(scene.pending)
        scene.expired=false;scene.call();assertEquals(2,scene.rooms.size)
    }
    @Test fun invalidCapacityOrCorruptIntentMakesNoNetworkRequest()=runBlocking {
        val scene=Scene();assertTrue(runCatching{scene.call(7)}.isFailure);assertEquals(0,scene.sends)
        scene.pending=UndercoverCreateIntent("bad",6)
        assertTrue(runCatching{scene.call()}.isFailure);assertEquals(0,scene.sends)
    }
}
