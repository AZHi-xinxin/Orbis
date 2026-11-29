package me.rerere.rikkahub.data.orbis.health

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import android.content.Context
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Fixed, read-only source. No arbitrary SQL/path or account tokens cross the Binder boundary. */
internal object MiFitnessRootReader {
    /** libsu services retain the app mount namespace. SQLite canonicalizes /proc/1/root
     * paths back to /data, so use a short-lived child in init's mount namespace instead
     * of copying live WAL files or changing the shared root service's namespace. */
    fun readFromService(context: Context, from: String, through: String): String {
        check(android.os.Process.myUid() == 0) { "health_mi_root_required" }
        val start=LocalDate.parse(from);val end=LocalDate.parse(through)
        require(start<=end&&end.toEpochDay()-start.toEpochDay()<=6){"health_mi_format"}
        val process=ProcessBuilder("/system/bin/nsenter","-t","1","-m","/system/bin/app_process",
            "/system/bin",MiFitnessReadProcess::class.java.name,from,through)
            .apply { environment()["CLASSPATH"]=context.applicationInfo.sourceDir;redirectError(File("/dev/null")) }.start()
        val executor=Executors.newSingleThreadExecutor()
        try {
            val output=executor.submit<String>{process.inputStream.use { input ->
                val bytes=ByteArrayOutputStream();val buffer=ByteArray(4096)
                while(true){val n=input.read(buffer);if(n<0)break;check(bytes.size()+n<=256*1024){"health_mi_format"};bytes.write(buffer,0,n)}
                bytes.toString("UTF-8")
            }}.get(20,TimeUnit.SECONDS)
            check(process.waitFor(1,TimeUnit.SECONDS)&&process.exitValue()==0){"health_mi_unavailable"}
            val error=JSONObject(output).optString("error")
            check(error.isEmpty()){error.takeIf{it.matches(Regex("health_mi_[a-z_]+"))}?:"health_mi_unavailable"}
            return output
        } catch(e:java.util.concurrent.TimeoutException){throw IllegalStateException("health_mi_timeout")}
        finally {if(process.isAlive)process.destroyForcibly();process.inputStream.close();executor.shutdownNow()}
    }

    fun read(from: String, through: String): String {
        check(android.os.Process.myUid() == 0) { "health_mi_root_required" }
        val roots = listOf("/proc/1/root/data/data/com.xiaomi.wearable/databases", "/data/data/com.xiaomi.wearable/databases")
        val root = roots.map(::File).firstOrNull { it.isDirectory && it.canRead() } ?: error("health_mi_source_missing")
        val files = root.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("[0-9]{1,24}")) }
            .flatMap { account -> account.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("[A-Za-z0-9_-]{1,16}")) }.map { File(it, "fitness_summary") } }
            .filter { it.isFile }
        check(files.size == 1) { if (files.isEmpty()) "health_mi_source_missing" else "health_mi_multiple_accounts" }
        val file = files.single()
        val identity = "com.xiaomi.wearable/${file.parentFile!!.parentFile!!.name}/${file.parentFile!!.name}"
        val binding = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        return readDatabase(file, from, through, binding)
    }

    internal fun readDatabase(file: File, from: String, through: String, binding: String): String {
        val start = LocalDate.parse(from); val end = LocalDate.parse(through)
        require(start <= end && end.toEpochDay() - start.toEpochDay() <= 6) { "health_mi_format" }
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        try {
            // Extract only the three requested categories and their timestamps. Exclude device IDs,
            // oxygen, stress, menstruation, diagnoses and the unneeded raw time series.
            val sql = """SELECT dataType,timeInZero,updateTime,
                CASE dataType
                WHEN 'STEP' THEN json_object('steps',json_extract(value,'$.steps'))
                WHEN 'HR' THEN json_object('bpm',json_extract(value,'$.latestHrRecord.bpm'),
                  'sample',json_extract(value,'$.latestHrRecord.dbTime'),
                  'average',json_extract(value,'$.avgHr'),'minimum',json_extract(value,'$.minHr'),
                  'maximum',json_extract(value,'$.maxHr'),'resting',json_extract(value,'$.restHr'))
                WHEN 'SLEEP' THEN json_object('minutes',json_extract(value,'$.total_duration'),
                  'segments',json((SELECT json_group_array(json_object(
                    'start',json_extract(s.value,'$.bedtime'),'end',json_extract(s.value,'$.wake_up_time'),
                    'minutes',json_extract(s.value,'$.duration'),'incomplete',json_extract(s.value,'$.is_uncomplete')))
                    FROM json_each(daily_report.value,'$.segment_details') AS s))) END
                FROM daily_report WHERE dataType IN ('STEP','HR','SLEEP') AND viewTag='days' AND isDeleted=0
                  AND timeInZero>=? AND timeInZero<? ORDER BY timeInZero,dataType LIMIT 101""".trimIndent()
            val rows = JSONArray()
            db.rawQuery(sql, arrayOf(start.atStartOfDay().toEpochSecond(ZoneOffset.UTC).toString(), end.plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC).toString())).use { c ->
                while (c.moveToNext()) {
                    check(rows.length() < 100) { "health_mi_format" }
                    rows.put(JSONObject().put("kind", c.getString(0)).put("date", c.getLong(1)).put("updated", c.getLong(2)).put("data", JSONObject(c.getString(3))))
                }
            }
            return JSONObject().put("binding", binding).put("rows", rows).toString().also { check(it.length <= 256 * 1024) { "health_mi_format" } }
        } finally { db.close() }
    }
}

/** Fixed entry point only for the root service's read-only helper; no exported Android component. */
@androidx.annotation.Keep
internal object MiFitnessReadProcess {
    @JvmStatic fun main(args:Array<String>){
        val output=try {
            require(args.size==2){"health_mi_format"}
            MiFitnessRootReader.read(args[0],args[1])
        }catch(e:Exception){JSONObject().put("error",e.message?.takeIf{it.matches(Regex("health_mi_[a-z_]+"))}?:"health_mi_unavailable").toString()}
        System.out.print(output)
    }
}
