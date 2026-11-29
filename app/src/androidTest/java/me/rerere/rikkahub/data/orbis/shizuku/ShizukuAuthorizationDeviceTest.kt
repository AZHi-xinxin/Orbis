package me.rerere.rikkahub.data.orbis.shizuku

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated bootstrap: the test operator accepts the actual Shizuku prompt on an isolated emulator. */
@RunWith(AndroidJUnit4::class)
class ShizukuAuthorizationDeviceTest {
    @Test fun requestActualManagerPermission() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        check(context.packageName.endsWith(".bodylab"))
        withTimeout(15000) { while(OrbisShizuku.status(context)["running"]?.jsonPrimitive?.boolean!=true) delay(100) }
        instrumentation.runOnMainSync {OrbisShizuku.requestPermission()}
        withTimeout(60000) { while(OrbisShizuku.status(context)["authorized"]?.jsonPrimitive?.boolean!=true) delay(200) }
    }
}
