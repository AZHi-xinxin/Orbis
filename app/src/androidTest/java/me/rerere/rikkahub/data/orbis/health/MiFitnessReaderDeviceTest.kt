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
    @Test fun corruptSourceIsReportedWithoutDefaultHandlerDeletingOrChangingIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "mi-corrupt-fixture-${System.nanoTime()}.sqlite")
        val original = ByteArray(4096) { 0x58.toByte() }
        try {
            file.writeBytes(original)
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                MiFitnessRootReader.readDatabase(file, "2026-11-25", "2026-11-25", "a".repeat(64))
            }.message)
            assertTrue(file.isFile)
            assertArrayEquals(original, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun bothPackageLayoutsUseTheSameKnownProjectionButKeepSeparateBindings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "mi-packages-fixture-${System.nanoTime()}")
        val date = LocalDate.parse("2026-11-25")
        val roots = miFitnessPackages.map { MiFitnessSourceRoot(it, File(dir, "$it/databases")) }
        try {
            roots.forEachIndexed { index, root ->
                val file = File(root.directory, "123/cn/fitness_summary")
                check(file.parentFile!!.mkdirs())
                SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                    db.execSQL("CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,updateTime INTEGER,value TEXT,viewTag TEXT,isDeleted INTEGER)")
                    db.execSQL("INSERT INTO daily_report VALUES (?,?,?,?,?,?)", arrayOf<Any>(
                        "STEP", date.atStartOfDay().toEpochSecond(ZoneOffset.UTC), 1795613700000L,
                        "{\"steps\":${1234 + index},\"private\":\"must-not-cross\"}", "days", 0,
                    ))
                }
            }
            val candidates = discoverMiFitnessSources(roots)
            assertEquals(2, candidates.size)
            assertNotEquals(candidates[0].binding, candidates[1].binding)
            assertEquals("health_mi_multiple_accounts", assertThrows(IllegalStateException::class.java) {
                selectMiFitnessSource(candidates)
            }.message)
            candidates.forEach { source ->
                val selected = selectMiFitnessSource(candidates, source.binding)
                val raw = MiFitnessRootReader.readDatabase(selected.file, date.toString(), date.toString(), selected.binding)
                val parsed = parseMiFitnessData(raw, date, date, ZoneId.of("Asia/Shanghai"), Instant.parse("2026-11-25T14:00:00Z"))
                assertEquals(source.binding, parsed.binding)
                assertEquals(if (source.packageName == "com.xiaomi.wearable") "1234" else "1235",
                    parsed.days.getValue(date.toString()).getValue("steps").value.content)
                assertFalse(raw.contains("must-not-cross"))
                SQLiteDatabase.openDatabase(source.file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    assertEquals(1, db.rawQuery("SELECT count(*) FROM daily_report", null).use { it.moveToFirst(); it.getInt(0) })
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun unknownEmptySchemasAndViewsFailInsteadOfLookingSuccessfullyConnected() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "mi-schema-fixture-${System.nanoTime()}").apply { mkdirs() }
        val date = "2026-11-25"
        try {
            listOf(
                "CREATE TABLE other_summary(value TEXT)",
                "CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,value TEXT)",
                "CREATE VIEW daily_report AS SELECT 'STEP' AS dataType,0 AS timeInZero,0 AS updateTime,'{}' AS value,'days' AS viewTag,0 AS isDeleted",
            ).forEachIndexed { index, schema ->
                val file = File(dir, "unknown-$index.sqlite")
                SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL(schema) }
                assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                    MiFitnessRootReader.readDatabase(file, date, date, "a".repeat(64))
                }.message)
            }
            val file = File(dir, "known-empty.sqlite")
            SQLiteDatabase.openOrCreateDatabase(file, null).use {
                it.execSQL("CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,updateTime INTEGER,value TEXT,viewTag TEXT,isDeleted INTEGER)")
            }
            assertEquals(0, JSONObject(MiFitnessRootReader.readDatabase(file, date, date, "a".repeat(64))).getJSONArray("rows").length())
        } finally { dir.deleteRecursively() }
    }

    @Test fun malformedSelectedJsonReportsFormatWithoutChangingSourceRows() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "mi-json-fixture-${System.nanoTime()}.sqlite")
        val date = LocalDate.parse("2026-11-25")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL("CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,updateTime INTEGER,value TEXT,viewTag TEXT,isDeleted INTEGER)")
            db.execSQL("INSERT INTO daily_report VALUES (?,?,?,?,?,?)", arrayOf<Any>(
                "STEP", date.atStartOfDay().toEpochSecond(ZoneOffset.UTC), 1795613700000L, "{invalid", "days", 0,
            ))
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                MiFitnessRootReader.readDatabase(file, date.toString(), date.toString(), "a".repeat(64))
            }.message)
            assertEquals("{invalid", db.rawQuery("SELECT value FROM daily_report", null).use { it.moveToFirst(); it.getString(0) })
        } finally { db.close(); SQLiteDatabase.deleteDatabase(file) }
    }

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

    @Test fun optionalHeartFieldsAndNapFirstSleepKeepUtcDateThroughDatabaseRead() {
        withSummaryDatabase { file, db ->
            val day = LocalDate.parse("2026-11-25")
            val epoch = day.atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            fun insert(kind: String, value: String) = db.execSQL(
                "INSERT INTO daily_report VALUES (?,?,?,?,?,?)",
                arrayOf<Any>(kind, epoch, 1795647540000L, value, "days", 0),
            )
            insert("HR", """{"avgHr":79,"maxHr":104,"private":"must-not-cross"}""")
            insert("SLEEP", """{"total_duration":390,"segment_details":[
                {"bedtime":1795636800,"wake_up_time":1795638600,"duration":30,"is_uncomplete":false},
                {"bedtime":1795593600,"wake_up_time":1795615200,"duration":360,"is_uncomplete":false,
                 "avg_hr":65,"items":[{"state":"must-not-cross"}]}
            ]}""")
            val raw = MiFitnessRootReader.readDatabase(file, day.toString(), day.toString(), "a".repeat(64))
            assertFalse(raw.contains("must-not-cross"))
            val batch = parseMiFitnessData(raw, day, day, ZoneId.of("America/Los_Angeles"), Instant.parse("2026-11-25T23:00:00Z"))
            assertEquals(setOf(day.toString()), batch.days.keys)
            val values = batch.days.getValue(day.toString())
            assertEquals("79", values.getValue("averageHeart").value.content)
            assertFalse(values.containsKey("heartRate"))
            assertFalse(values.containsKey("restingHeart"))
            assertEquals("390", values.getValue("sleepMinutes").value.content)
            assertEquals("00:00", values.getValue("bedtime").value.content)
            assertEquals("06:00", values.getValue("wakeTime").value.content)
        }
    }

    @Test fun selectedRawValueIsBoundedBeforeEnteringCursorWindow() {
        withSummaryDatabase { file, db ->
            val epoch = LocalDate.parse("2026-11-25").atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            val oversized = "{\"steps\":12,\"unused\":\"" + "x".repeat(4 * MI_FITNESS_MAX_RAW_VALUE_BYTES) + "\"}"
            fun insert(kind: String, date: Long, view: String, deleted: Int, value: String) = db.execSQL(
                "INSERT INTO daily_report VALUES (?,?,?,?,?,?)",
                arrayOf<Any>(kind, date, 1795647540000L, value, view, deleted),
            )
            insert("SPO2", epoch, "days", 0, oversized)
            insert("STEP", epoch - 86400, "days", 0, oversized)
            insert("STEP", epoch + 86400, "days", 0, oversized)
            insert("STEP", epoch, "weeks", 0, oversized)
            insert("STEP", epoch, "days", 1, oversized)
            insert("STEP", epoch, "days", 0, "{\"steps\":1234}")
            val raw = MiFitnessRootReader.readDatabase(file, "2026-11-25", "2026-11-25", "a".repeat(64))
            assertEquals(1, JSONObject(raw).getJSONArray("rows").length())
            insert("STEP", epoch, "days", 0, oversized)
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                MiFitnessRootReader.readDatabase(file, "2026-11-25", "2026-11-25", "a".repeat(64))
            }.message)
            // The producer's source row is still present and has its original byte count.
            assertEquals(oversized.toByteArray(Charsets.UTF_8).size,
                db.rawQuery("SELECT max(length(CAST(value AS BLOB))) FROM daily_report", null).use { it.moveToFirst(); it.getInt(0) })
        }
    }

    @Test fun rowAndSevenDayLimitsRemainEnforced() {
        withSummaryDatabase { file, db ->
            val epoch = LocalDate.parse("2026-11-25").atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            fun insert() = db.execSQL("INSERT INTO daily_report VALUES (?,?,?,?,?,?)",
                arrayOf<Any>("STEP", epoch, 1795647540000L, "{\"steps\":1234}", "days", 0))
            repeat(100) { insert() }
            assertEquals(100, JSONObject(MiFitnessRootReader.readDatabase(file, "2026-11-19", "2026-11-25", "a".repeat(64))).getJSONArray("rows").length())
            insert()
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                MiFitnessRootReader.readDatabase(file, "2026-11-19", "2026-11-25", "a".repeat(64))
            }.message)
            assertEquals("health_mi_format", assertThrows(IllegalArgumentException::class.java) {
                MiFitnessRootReader.readDatabase(file, "2026-11-18", "2026-11-25", "a".repeat(64))
            }.message)
        }
    }

    @Test fun projectedOutputLimitCountsUtf8Bytes() {
        withSummaryDatabase { file, db ->
            val epoch = LocalDate.parse("2026-11-25").atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            val value = "{\"steps\":\"" + "中".repeat(90 * 1024) + "\"}"
            assertTrue(value.length < MI_FITNESS_MAX_OUTPUT_BYTES)
            assertTrue(value.toByteArray(Charsets.UTF_8).size < MI_FITNESS_MAX_RAW_VALUE_BYTES)
            db.execSQL("INSERT INTO daily_report VALUES (?,?,?,?,?,?)",
                arrayOf<Any>("STEP", epoch, 1795647540000L, value, "days", 0))
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                MiFitnessRootReader.readDatabase(file, "2026-11-25", "2026-11-25", "a".repeat(64))
            }.message)
        }
    }

    private fun withSummaryDatabase(action: (File, SQLiteDatabase) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "mi-json-compat-fixture-${System.nanoTime()}.sqlite")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL("CREATE TABLE daily_report(dataType TEXT,timeInZero INTEGER,updateTime INTEGER,value TEXT,viewTag TEXT,isDeleted INTEGER)")
            action(file, db)
        } finally {
            db.close()
            SQLiteDatabase.deleteDatabase(file)
        }
    }
}
