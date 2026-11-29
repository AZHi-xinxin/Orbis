package me.rerere.rikkahub.data.orbis.root

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RootLifecycleDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun exec(command: String) = OrbisRoot.request(context, buildJsonObject {
        put("action", "exec"); put("command", command); put("timeout_ms", 0)
    })
    @Test fun disconnectStopsStartedCommand() = runBlocking {
        check(context.packageName.endsWith(".bodylab"))
        val path = "/data/local/tmp/orbis-root-disconnect"
        exec("rm -f $path $path.started")
        val work = async { exec("echo START > $path.started; sleep 3; echo BAD > $path") }
        withTimeout(5000) { while (exec("test -f $path.started")["exit_code"]?.jsonPrimitive?.int != 0) delay(50) }
        OrbisRoot.disconnect()
        withTimeout(5000) { assertFalse(work.await()["ok"]!!.jsonPrimitive.boolean) }
        delay(3200)
        assertEquals(1, exec("test -f $path")["exit_code"]!!.jsonPrimitive.int)
        OrbisRoot.disconnect()
        Unit
    }
    /** The external test harness force-stops this disposable app after the started marker. */
    @Test fun appDeathProbe() = runBlocking {
        check(context.packageName.endsWith(".bodylab"))
        exec("echo START > /data/local/tmp/orbis-root-appdeath.started; sleep 15; echo BAD > /data/local/tmp/orbis-root-appdeath")
        Unit
    }
}
