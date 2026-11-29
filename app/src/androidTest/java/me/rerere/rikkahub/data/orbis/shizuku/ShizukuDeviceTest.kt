package me.rerere.rikkahub.data.orbis.shizuku

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/** Requires a real Shizuku shell service in the isolated emulator, not a mocked Binder. */
@RunWith(AndroidJUnit4::class)
class ShizukuDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun connected() = runBlocking {
        check(context.packageName.endsWith(".bodylab"))
        withTimeout(15_000) { while (OrbisShizuku.status(context)["ready"]?.jsonPrimitive?.boolean != true) delay(100) }
    }
    private suspend fun exec(command: String, timeout: Long = 10000, allowed: () -> Unit = {}) =
        OrbisShizuku.request(context, buildJsonObject { put("action","exec");put("command",command);put("timeout_ms",timeout) }, allowed)
    @Test fun actualAndroidShellIdentityAndErrorExit() = runBlocking {
        val identity=exec("id -u");assertEquals(identity.toString(),2000,identity["uid"]!!.jsonPrimitive.int)
        assertEquals("2000",identity["stdout"]!!.jsonPrimitive.content.trim())
        val error=exec("printf '普通输出'; printf '真实错误' >&2; exit 7")
        assertFalse(error["ok"]!!.jsonPrimitive.boolean);assertEquals(7,error["exit_code"]!!.jsonPrimitive.int)
        assertEquals("普通输出",error["stdout"]!!.jsonPrimitive.content);assertEquals("真实错误",error["stderr"]!!.jsonPrimitive.content)
    }
    @Test fun largePipeOutputExceedsBinderTransactionSize() = runBlocking {
        val result=exec("head -c 1200000 /dev/zero | tr '\\000' x")
        assertTrue(result.toString().take(300),result["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1200000,result["stdout"]!!.jsonPrimitive.content.length)
    }
    @Test fun timeoutStopsForegroundChildBeforeDelayedWrite() = runBlocking {
        val path="/data/local/tmp/orbis-shizuku-timeout-test"
        exec("rm -f $path $path.started")
        val result=exec("echo START > $path.started; sleep 3; echo BAD > $path",300)
        assertEquals("shizuku_timeout",result["code"]!!.jsonPrimitive.content)
        assertEquals(0,exec("test -f $path.started")["exit_code"]!!.jsonPrimitive.int)
        delay(3300)
        assertEquals(1,exec("test -f $path")["exit_code"]!!.jsonPrimitive.int)
    }
    @Test fun callerCancellationStopsForegroundChild() = runBlocking {
        val path="/data/local/tmp/orbis-shizuku-cancel-test";exec("rm -f $path $path.started")
        val task=launch { exec("echo START > $path.started; sleep 3; echo BAD > $path",0) }
        withTimeout(2500) { while(exec("test -f $path.started")["exit_code"]!!.jsonPrimitive.int != 0) delay(50) }
        task.cancelAndJoin();delay(3100)
        assertEquals(1,exec("test -f $path")["exit_code"]!!.jsonPrimitive.int)
    }
    @Test fun revokedToolSelectionStopsCommandAndDisabledToolDoesNotRun() = runBlocking {
        val allowed=AtomicBoolean(true);val path="/data/local/tmp/orbis-shizuku-disabled-test";exec("rm -f $path $path.started")
        val task=async { exec("echo START > $path.started; sleep 3; echo BAD > $path",0) {check(allowed.get()) {"shizuku_disabled"}} }
        withTimeout(2500) { while(exec("test -f $path.started")["exit_code"]!!.jsonPrimitive.int != 0) delay(50) }
        allowed.set(false);val result=task.await()
        assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
        delay(3100);assertEquals(1,exec("test -f $path")["exit_code"]!!.jsonPrimitive.int)
        val tool=shizukuTool(context) {false}
        val text=tool.execute(buildJsonObject {put("action","exec");put("command","echo BAD > $path")}).toString()
        assertTrue(text,text.contains("shizuku_disabled"))
    }
    @Test fun concurrentCommandsHaveIndependentOutput() = runBlocking {
        val values=(1..4).map { n -> async {exec("printf $n; sleep 0.1; printf $n")} }.awaitAll()
        assertEquals(listOf("11","22","33","44"),values.map { it["stdout"]!!.jsonPrimitive.content })
    }
    @Test fun launchRealSystemApplication() = runBlocking {
        val result=OrbisShizuku.request(context,buildJsonObject {put("action","launch");put("package","com.android.settings")})
        assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
        assertTrue(result.toString(),result["stdout"]!!.jsonPrimitive.content.contains("Starting: Intent"))
        withTimeout(5000) {
            while (true) {
                val visible=exec("dumpsys activity activities")
                if(Regex("(?im)^.*resumed.*com\\.android\\.settings.*$").containsMatchIn(visible["stdout"]!!.jsonPrimitive.content)) break
                delay(100)
            }
        }
    }
}
