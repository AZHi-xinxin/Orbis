package me.rerere.rikkahub.data.orbis.root
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import com.topjohnwu.superuser.Shell
@RunWith(AndroidJUnit4::class)
class RootUnavailableDeviceTest {
    @Test fun statusNeverStartsSuAndDeniedRootDoesNotRunCommand() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        assertNull(Shell.getCachedShell())
        assertFalse(OrbisRoot.status()["ready"]!!.jsonPrimitive.boolean)
        assertNull(Shell.getCachedShell())
        val path=java.io.File(context.cacheDir,"root-must-not-run");path.delete()
        val result=OrbisRoot.request(context,buildJsonObject {put("action","exec");put("command","touch ${path.absolutePath}")})
        assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
        assertFalse(path.exists())
        OrbisRoot.disconnect()
        Unit
    }
}
