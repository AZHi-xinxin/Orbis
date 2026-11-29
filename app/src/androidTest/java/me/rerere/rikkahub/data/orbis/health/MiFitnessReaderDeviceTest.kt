package me.rerere.rikkahub.data.orbis.health

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.File
import java.time.*

@RunWith(AndroidJUnit4::class)
class MiFitnessReaderDeviceTest {
    @Test fun committedWalReadIsBoundedAndExcludesUnrequestedHealthCategories(){
        val context=ApplicationProvider.getApplicationContext<Context>()
        val f=File(context.cacheDir,"mi-fitness-fixture-${System.nanoTime()}.sqlite")
        val db=SQLiteDatabase.openOrCreateDatabase(f,null)
        try {
            db.enableWriteAheadLogging()
            db.execSQL("CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,updateTime INTEGER,value TEXT,viewTag TEXT,isDeleted INTEGER)")
            val date=LocalDate.parse("2026-11-25");val epoch=date.atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            fun add(kind:String,value:String,deleted:Int=0){db.execSQL("INSERT INTO daily_report VALUES (?,?,?,?,?,?)",arrayOf<Any>(kind,epoch,1795613700000L,value,"days",deleted))}
            add("STEP","""{"steps":1234,"sid":"must-not-cross","calories":123}""")
            add("HR","""{"latestHrRecord":{"bpm":81,"dbTime":1795613700,"time":1795642500},"avgHr":79,"minHr":62,"maxHr":104,"restHr":0,"abnormalFibRecords":["must-not-cross"]}""")
            add("SLEEP","""{"total_duration":60,"avg_spo2":99,"segment_details":[{"bedtime":1795550400,"wake_up_time":1795554000,"duration":60,"is_uncomplete":false,"sid":"must-not-cross"}]}""")
            add("SPO2","""{"private":"must-not-cross"}""")
            add("STEP","""{"steps":99999}""",1)
            val raw=MiFitnessRootReader.readDatabase(f,date.toString(),date.toString(),"a".repeat(64))
            assertFalse(raw.contains("must-not-cross"));assertFalse(raw.contains("spo2"));assertFalse(raw.contains("99999"))
            assertEquals(3,JSONObject(raw).getJSONArray("rows").length())
            val parsed=parseMiFitnessData(raw,date,date,ZoneId.of("Asia/Shanghai"),Instant.parse("2026-11-25T14:00:00Z"))
            assertEquals("1234",parsed.days.getValue(date.toString()).getValue("steps").value.content)
            assertEquals(5,db.rawQuery("SELECT count(*) FROM daily_report",null).use{it.moveToFirst();it.getInt(0)})
        } finally {db.close();SQLiteDatabase.deleteDatabase(f)}
    }
}
