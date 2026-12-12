package me.rerere.rikkahub.data.orbis.health

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.time.*

class MiFitnessDataTest {
    @Test fun privateLocalReadOnlyProbeWhenProvided(){
        val path=System.getenv("ORBIS_MI_FITNESS_PROBE")
        org.junit.Assume.assumeTrue("Optional private device probe",!path.isNullOrBlank())
        val today=LocalDate.now(ZoneId.of("Asia/Shanghai"))
        val batch=parseMiFitnessData(java.io.File(path!!).readText(),today.minusDays(6),today,ZoneId.of("Asia/Shanghai"),Instant.now())
        assertTrue(batch.days.isNotEmpty())
        assertTrue(batch.days.getValue(today.toString()).keys.containsAll(setOf("steps","sleepMinutes","heartRate")))
        val storage=object:HealthStorage{var value:String?=null;override fun read()=value;override fun write(value:String){this.value=value}}
        val repo=HealthRepository(storage)
        for((date,values) in batch.days){
            repo.write(date,0,values.mapValues{it.value.value},"device","device:mi_fitness","private local verification",
                measuredAt=values.mapValues{it.value.measuredAt},sourceUpdatedAt=values.mapValues{it.value.sourceUpdatedAt})
            assertTrue(deviceHealthPatch(repo.day(date),values).isEmpty())
        }
    }
    private val zone=ZoneId.of("Asia/Shanghai")
    private val day=LocalDate.parse("2026-11-25")
    private val now=Instant.parse("2026-11-25T14:00:00Z")
    private val sample=Instant.parse("2026-11-25T13:35:00Z").epochSecond
    private val updated=now.minusSeconds(60).toEpochMilli()
    private fun row(kind:String,data:JsonObject,updatedValue:Long=updated)=buildJsonObject {
        put("kind",kind);put("date",day.atStartOfDay().toEpochSecond(ZoneOffset.UTC));put("updated",updatedValue);put("data",data)
    }
    private fun parse(vararg rows:JsonObject)=parseMiFitnessData(buildJsonObject{
        put("binding","a".repeat(64));put("rows",JsonArray(rows.toList()))
    }.toString(),day.minusDays(6),day,zone,now)
    @Test fun calendarAndMeasurementUseDifferentTimeBases(){
        val x=parse(row("HR",buildJsonObject{put("bpm",82);put("sample",sample);put("resting",0);put("minimum",61);put("maximum",108)})).days.getValue(day.toString())
        assertEquals(82,x.getValue("heartRate").value.intOrNull)
        assertEquals(sample*1000,x.getValue("heartRate").measuredAt)
        assertEquals(21,Instant.ofEpochMilli(x.getValue("heartRate").measuredAt!!).atZone(zone).hour)
        assertFalse(x.containsKey("restingHeart"))
    }
    @Test fun usesMergedStepTotalWithoutInventingSampleTime(){
        val v=parse(row("STEP",buildJsonObject{put("steps",4123)})).days.getValue(day.toString()).getValue("steps")
        assertEquals(4123,v.value.intOrNull);assertNull(v.measuredAt);assertEquals(updated,v.sourceUpdatedAt)
    }
    @Test fun sleepUsesCompletedSegmentsAndMainSession(){
        fun segment(start:String,end:String,minutes:Int)=buildJsonObject{
            put("start",Instant.parse(start).epochSecond);put("end",Instant.parse(end).epochSecond);put("minutes",minutes);put("incomplete",0)
        }
        val v=parse(row("SLEEP",buildJsonObject{
            put("minutes",390);put("segments",JsonArray(listOf(segment("2026-11-24T17:00:00Z","2026-11-24T23:00:00Z",360),segment("2026-11-25T05:00:00Z","2026-11-25T05:30:00Z",30))))
        })).days.getValue(day.toString())
        assertEquals(390,v.getValue("sleepMinutes").value.intOrNull)
        assertEquals("01:00",v.getValue("bedtime").value.content);assertEquals("07:00",v.getValue("wakeTime").value.content)
    }
    @Test fun conflictingDailySummariesFailInsteadOfDoubleCounting(){
        val r=row("STEP",buildJsonObject{put("steps",100)})
        assertThrows(IllegalArgumentException::class.java){parse(r,r)}
    }
    @Test fun futureMeasurementIsRejected(){
        assertThrows(IllegalArgumentException::class.java){parse(row("HR",buildJsonObject{put("bpm",80);put("sample",now.plusSeconds(3600).epochSecond)}))}
    }
    @Test fun repeatedDataIsIdempotentButNewMeasurementWithSameValueIsKept(){
        val cell=HealthCell(JsonPrimitive(80),"device","device:mi_fitness",1,"source",measuredAt=100,sourceUpdatedAt=200)
        val old=HealthDay(day.toString(),1,mapOf("heartRate" to cell))
        assertTrue(deviceHealthPatch(old,mapOf("heartRate" to DeviceHealthValue(JsonPrimitive(80),100,200))).isEmpty())
        assertEquals(1,deviceHealthPatch(old,mapOf("heartRate" to DeviceHealthValue(JsonPrimitive(80),110,210))).size)
        val human=old.copy(fields=mapOf("heartRate" to cell.copy(actor="human",source="manual")))
        assertTrue(deviceHealthPatch(human,mapOf("heartRate" to DeviceHealthValue(JsonPrimitive(90),110,210))).isEmpty())
    }
    @Test fun deviceWritesKeepTimestampsAndCannotImpersonateHumanOrAi(){
        val storage=object:HealthStorage{var text:String?=null;override fun read()=text;override fun write(value:String){text=value}}
        val repo=HealthRepository(storage){1000}
        val x=repo.write(day.toString(),0,mapOf("steps" to JsonPrimitive(400)),"device","device:mi_fitness","Xiaomi local",sourceUpdatedAt=mapOf("steps" to 900L))
        assertEquals(900L,x.fields.getValue("steps").sourceUpdatedAt);assertEquals(1000L,x.updatedAt)
        assertThrows(IllegalArgumentException::class.java){repo.write(day.toString(),1,mapOf("steps" to JsonPrimitive(500)),"device","ai:test","fake")}
        repo.write(day.toString(),1,mapOf("steps" to JsonPrimitive(450)),"manual","human","correction")
        assertThrows(HealthHumanConflict::class.java){repo.write(day.toString(),2,mapOf("steps" to JsonPrimitive(600)),"device","device:mi_fitness","source")}
    }
    @Test fun revokedOrReconfiguredGrantDoesNotWrite(){
        val g=MiFitnessSyncSettings(true,"source","generation")
        assertTrue(miFitnessGrantCurrent(g,g));assertFalse(miFitnessGrantCurrent(g.copy(enabled=false),g));assertFalse(miFitnessGrantCurrent(g.copy(binding="other"),g));assertFalse(miFitnessGrantCurrent(g.copy(generation="new"),g))
    }
    @Test fun updateTimeAcceptsBothTenDigitSecondsAndThirteenDigitMillis(){
        val updatedSec=now.minusSeconds(60).epochSecond
        val updatedMs=updatedSec*1000L
        val fromSec=parse(row("STEP",buildJsonObject{put("steps",2345)},updatedValue=updatedSec)).days.getValue(day.toString()).getValue("steps")
        val fromMs=parse(row("STEP",buildJsonObject{put("steps",2345)},updatedValue=updatedMs)).days.getValue(day.toString()).getValue("steps")
        assertEquals(updatedMs,fromSec.sourceUpdatedAt)
        assertEquals(updatedMs,fromMs.sourceUpdatedAt)
        // Within +300s clock skew tolerance is still accepted for both seconds and millis.
        assertEquals(now.plusSeconds(300).epochSecond*1000L,normalizeMiFitnessUpdatedMillis(now.plusSeconds(300).epochSecond,now))
        assertEquals(now.plusSeconds(300).toEpochMilli(),normalizeMiFitnessUpdatedMillis(now.plusSeconds(300).toEpochMilli(),now))
    }
    @Test fun updateTimeRejectsInvalidAndFutureAnomalies(){
        val badValues=listOf(
            0L,
            -1L,
            100L,
            999_999_999L,
            50_000_000_000L,
            now.plusSeconds(301).epochSecond,
            now.plusSeconds(3600).epochSecond,
            now.plusSeconds(301).toEpochMilli(),
            now.toEpochMilli()*1000L,
            Long.MAX_VALUE,
        )
        for (bad in badValues) {
            val ex=assertThrows(IllegalArgumentException::class.java){
                parse(row("STEP",buildJsonObject{put("steps",100)},updatedValue=bad))
            }
            assertEquals("Expected health_mi_clock for updated=$bad","health_mi_clock",ex.message)
        }
    }
}
