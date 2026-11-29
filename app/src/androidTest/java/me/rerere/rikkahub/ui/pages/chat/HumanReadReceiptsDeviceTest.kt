package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore
import me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class HumanReadReceiptsDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun optInForegroundVisibleFinalReplyOnlyAndReopenPersistsWithoutCrossChatLeak() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        check(instrumentation.targetContext.applicationContext.javaClass == Application::class.java)
        val root = File(instrumentation.targetContext.cacheDir, "read-receipt-test-${Uuid.random()}").apply { mkdirs() }
        val context = object : ContextWrapper(instrumentation.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val assistant = Uuid.random(); val chat = Uuid.random()
        val store = HumanReadReceiptStore(context, assistant, chat)
        val displayed = UIMessage.assistant("Displayed reply")
        val offscreen = UIMessage.assistant("Offscreen reply")
        val enabled = mutableStateOf(false); val visible = mutableStateOf(false)
        val unfinished = mutableStateOf<Uuid?>(displayed.id)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context, LocalOrbisChatAnimationVisible provides visible.value) {
                    val state = rememberLazyListState()
                    ObserveHumanReadReceipts(enabled.value, assistant, chat, state,
                        mapOf(displayed.id to displayed, offscreen.id to offscreen), unfinished.value)
                    LazyColumn(state = state, modifier = Modifier.height(80.dp)) {
                        items(listOf(displayed, offscreen), key = { it.id }) {
                            Text(it.toText(), Modifier.height(160.dp))
                        }
                    }
                }
            }
            fun settledEmpty() {
                compose.waitForIdle(); Thread.sleep(450)
                assertTrue(store.snapshot().isEmpty())
            }
            settledEmpty()
            compose.runOnIdle { enabled.value = true }
            settledEmpty() // A retained composition behind another page is not a read.
            compose.runOnIdle { visible.value = true }
            settledEmpty() // Streaming text must not claim that its final version was displayed.
            compose.runOnIdle { unfinished.value = null }
            compose.waitUntil(5_000) { store.snapshot().containsKey(displayed.id.toString()) }
            assertEquals(setOf(displayed.id.toString()), store.snapshot().keys)
            assertEquals(store.snapshot(), HumanReadReceiptStore(context, assistant, chat).snapshot())
            assertTrue(HumanReadReceiptStore(context, assistant, Uuid.random()).snapshot().isEmpty())
            assertTrue(HumanReadReceiptStore(context, Uuid.random(), chat).snapshot().isEmpty())
            val first = store.snapshot().getValue(displayed.id.toString())
            store.record(listOf(humanReadReceipt(displayed, first.displayedAt + 1_000)!!))
            assertEquals(first, store.snapshot().getValue(displayed.id.toString()))
            compose.runOnIdle { enabled.value = false }
            compose.waitForIdle()
        } finally { root.deleteRecursively() }
    }
}
