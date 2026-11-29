package me.rerere.rikkahub.data.orbis.shizuku

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

/** External test operator revokes Shizuku permission and verifies the delayed file was never written. */
@RunWith(AndroidJUnit4::class)
class ShizukuRevocationDeviceTest {
    @Test fun holdCommandWhileExternalManagerRevokesPermission() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".bodylab"))
        withTimeout(15000) {while(OrbisShizuku.status(context)["ready"]?.jsonPrimitive?.boolean!=true) delay(100)}
        OrbisShizuku.request(context,buildJsonObject {
            put("action","exec");put("timeout_ms",0)
            put("command","echo START > /data/local/tmp/orbis-shizuku-revoke.started; sleep 30; echo BAD > /data/local/tmp/orbis-shizuku-revoke.bad")
        })
        Unit
    }
}
