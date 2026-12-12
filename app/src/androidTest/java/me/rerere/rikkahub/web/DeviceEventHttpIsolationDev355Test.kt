package me.rerere.rikkahub.web

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.sse.SSE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.DeviceEventConnection
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ConversationSession
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.InvocationTargetException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.uuid.Uuid

/**
 * Production configureWebApi + DeviceEventRoutes + ChatService + Room, over actual loopback HTTP.
 * Reuses the existing private service fixture through a narrow test-only adapter so its verified
 * storage redirection, network fence and singleton cleanup are not copied or weakened. Reflection
 * changes no production object policy and does not mock authentication, binding or acceptance.
 * Run alone with IsolatedGenerationLoopRunner. Its answer peer permits ZERO model requests.
 */
@RunWith(AndroidJUnit4::class)
class DeviceEventHttpIsolationDev355Test {
    @get:Rule val foreground = me.rerere.rikkahub.testutil.ShellComposeActivityRule()
    @Before fun keepFixtureForeground() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            foreground.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private data class Reply(val status: Int, val body: String) {
        fun json() = Json.parseToJsonElement(body).jsonObject
    }

    private class ServiceFixture {
        init {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            check(instrumentation is IsolatedGenerationLoopRunner)
            check(instrumentation.targetContext.applicationContext.javaClass == Application::class.java)
        }
        private val type = Class.forName(
            "me.rerere.rikkahub.service.ChatServiceVoiceCancellationDeviceTest\$Fixture")
        private val delegate = type.getDeclaredConstructor(Int::class.javaPrimitiveType!!)
            .apply { isAccessible = true }.newInstance(0)
        @Suppress("UNCHECKED_CAST")
        private fun <T> field(name: String): T = type.getDeclaredField(name).apply { isAccessible = true }.get(delegate) as T
        val context: Application get() = field("context")
        val service: ChatService get() = field("service")
        val settings: SettingsStore get() = field("settings")
        val repository: ConversationRepository get() = field("repository")
        val database: AppDatabase get() = field("database")
        val files: FilesManager get() = field("files")
        val assistant: Assistant get() = field("assistant")
        val conversation: Uuid get() = field("conversationId")
        fun session(): ConversationSession = type.getDeclaredMethod("session")
            .apply { isAccessible = true }.invoke(delegate) as ConversationSession
        fun assertNoModelRequest() {
            val peer: Any = field("peer")
            val requests = peer.javaClass.getDeclaredField("requests").apply { isAccessible = true }.get(peer) as AtomicInteger
            assertEquals("Device save-only/rejected events must never call a model", 0, requests.get())
        }
        private suspend fun invokeSuspend(name: String, vararg args: Any?): Unit = suspendCoroutine { continuation ->
            val method = type.declaredMethods.single {
                it.name == name && it.parameterTypes.lastOrNull() == Continuation::class.java &&
                    it.parameterCount == args.size + 1
            }.apply { isAccessible = true }
            try {
                val result = method.invoke(delegate, *args, continuation)
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            } catch (error: InvocationTargetException) {
                continuation.resumeWithException(error.targetException)
            } catch (error: Throwable) { continuation.resumeWithException(error) }
        }
        suspend fun prepare() = invokeSuspend("prepare", false, 0L)
        suspend fun close() = invokeSuspend("close")
        suspend fun pair(name: String, target: Uuid = conversation, wake: Boolean = false): DeviceEventConnection {
            val device = withContext(Dispatchers.IO) {
                service.orbisEvents.devices.create(name, assistant.id.toString(), target.toString(), wake)
            }
            service.bindOrbisEvents(setOf(device.source), device.binding())
            return device
        }
        fun key(device: DeviceEventConnection) = service.orbisEvents.devices.credentialForHuman(device.id)
        suspend fun awaitEvent(device: DeviceEventConnection, id: String, state: String? = null): OrbisInboxEvent =
            withTimeout(10_000) {
                service.orbisEvents.inbox.state.first { inbox -> inbox.events.any {
                    it.source == device.source && it.eventId == id && (state == null || it.state == state)
                } }.events.single { it.source == device.source && it.eventId == id }
            }
    }

    private class HttpPeer(val port: Int) : AutoCloseable {
        private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                check(chain.request().url.host == "127.0.0.1" && chain.request().url.port == port)
                chain.proceed(chain.request())
            }.build()
        fun request(path: String, key: String? = null, body: String? = null): Reply {
            val request = Request.Builder().url("http://127.0.0.1:$port/api$path")
            key?.let { request.header("Authorization", "Bearer $it") }
            body?.let { request.post(it.toRequestBody("application/json".toMediaType())) }
            return http.newCall(request.build()).execute().use { Reply(it.code, it.body?.string().orEmpty()) }
        }
        override fun close() {
            http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdownNow()
        }
    }

    private suspend fun fixture(block: suspend (ServiceFixture, HttpPeer) -> Unit) {
        val f = ServiceFixture()
        try {
            withTimeout(40_000) {
                f.prepare()
                f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(
                    webServerJwtEnabled = true, webServerAccessPassword = "synthetic-device-route-password")
                val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                    install(SSE)
                    configureWebApi(f.context, f.service, f.repository,
                        FolderRepository(f.database.folderDao(), f.database.conversationDao()), f.settings, f.files)
                }.start(wait = false)
                try {
                    HttpPeer(server.engine.resolvedConnectors().single().port).use { http -> block(f, http) }
                    f.assertNoModelRequest()
                } finally { server.stop(0, 1000) }
            }
        } finally { withContext(NonCancellable) { withTimeout(30_000) { f.close() } } }
    }

    private fun event(id: String, text: String = "Synthetic device event", wake: Boolean = false) = buildJsonObject {
        put("event_id", id); put("text", text); put("wake", wake)
    }.toString()

    @Test fun deviceKeysAreIndependentAndCannotReadChatsOrOtherDevicesReceipts() = runBlocking {
        fixture { f, http ->
            val other = Uuid.random()
            f.repository.insertConversation(Conversation.ofId(other, f.assistant.id).copy(title = "Synthetic other target"))
            val a = f.pair("Synthetic A")
            val b = f.pair("Synthetic B", other)
            assertEquals(401, http.request("/orbis/devices/events/status").status)
            assertEquals(401, http.request("/orbis/devices/events/status", "f".repeat(64)).status)
            val status = http.request("/orbis/devices/events/status", f.key(a))
            assertEquals(200, status.status)
            assertTrue(status.json().getValue("target_available").jsonPrimitive.boolean)
            assertFalse(status.body.contains(f.key(a)))
            assertEquals(401, http.request("/conversations", f.key(a)).status)
            assertEquals(401, http.request("/conversations/${f.conversation}", f.key(a)).status)

            assertEquals(202, http.request("/orbis/devices/events", f.key(a), event("same-id", "Original A")).status)
            assertEquals(404, http.request("/orbis/devices/events/receipt?event_id=same-id", f.key(b)).status)
            assertEquals(202, http.request("/orbis/devices/events", f.key(b), event("same-id", "Original B")).status)
            val first = f.awaitEvent(a, "same-id", "displayed")
            val second = f.awaitEvent(b, "same-id", "displayed")
            assertEquals(f.conversation.toString(), first.conversationId)
            assertEquals(other.toString(), second.conversationId)
            val receipt = http.request("/orbis/devices/events/receipt?event_id=same-id", f.key(a))
            assertEquals(200, receipt.status)
            for (privateValue in listOf(f.key(a), first.text, first.assistantId, first.conversationId)) {
                assertFalse("Receipt must not expose credentials, body or target", receipt.body.contains(privateValue))
            }
        }
    }

    @Test fun sourceAndTargetCannotBeOverriddenAndChangedBindingRejectsDelivery() = runBlocking {
        fixture { f, http ->
            val device = f.pair("Fixed target")
            val key = f.key(device)
            val other = Uuid.random()
            f.repository.insertConversation(Conversation.ofId(other, f.assistant.id))
            for ((field, value) in listOf("source" to "self_reminder", "conversation_id" to other.toString(),
                "assistant_id" to Uuid.random().toString(), "callback_url" to "https://invalid.example")) {
                val body = Json.parseToJsonElement(event("forged-$field")).jsonObject.toMutableMap()
                body[field] = JsonPrimitive(value)
                assertEquals(400, http.request("/orbis/devices/events", key, JsonObject(body).toString()).status)
            }
            assertTrue(f.service.orbisEvents.inbox.state.value.events.isEmpty())
            f.service.bindOrbisEvents(setOf(device.source), device.binding().copy(conversationId = other.toString()))
            val status = http.request("/orbis/devices/events/status", key)
            assertEquals(200, status.status)
            assertFalse(status.json().getValue("target_available").jsonPrimitive.boolean)
            assertEquals(409, http.request("/orbis/devices/events", key, event("must-not-retarget")).status)
            assertTrue(f.service.orbisEvents.inbox.state.value.events.isEmpty())
        }
    }

    @Test fun wakeGrantRotationAndRevocationApplyBeforeActualDispatch() = runBlocking {
        fixture { f, http ->
            val quiet = f.pair("Save only")
            assertEquals(403, http.request("/orbis/devices/events", f.key(quiet), event("forbidden-wake", wake = true)).status)
            val oldQuiet = f.key(quiet)
            withContext(Dispatchers.IO) { f.service.orbisEvents.devices.rotateForHuman(quiet.id) }
            assertEquals(401, http.request("/orbis/devices/events/status", oldQuiet).status)
            assertEquals(200, http.request("/orbis/devices/events/status", f.key(quiet)).status)

            val allowed = f.pair("Revoked while queued", wake = true)
            val oldKey = f.key(allowed)
            // Existing real service serialization gate: admission is durable, dispatch is waiting.
            withContext(Dispatchers.Main) { f.session().manualContextWriteInProgress = true }
            try {
                assertEquals(202, http.request("/orbis/devices/events", oldKey, event("pending-wake", wake = true)).status)
                assertFalse(f.awaitEvent(allowed, "pending-wake").attemptStarted)
                withContext(Dispatchers.IO) { f.service.orbisEvents.devices.revoke(allowed.id) }
                assertEquals(401, http.request("/orbis/devices/events/status", oldKey).status)
                assertEquals(401, http.request("/orbis/devices/events", oldKey, event("after-revoke", wake = true)).status)
                assertEquals(401, http.request("/orbis/devices/events/receipt?event_id=pending-wake", oldKey).status)
            } finally { withContext(Dispatchers.Main) { f.session().manualContextWriteInProgress = false } }
            val stopped = f.awaitEvent(allowed, "pending-wake", "suppressed")
            assertFalse(stopped.attemptStarted)
            assertFalse(stopped.historyCommitted)
            assertNull(f.service.orbisEvents.inbox.receipt(allowed.source, "after-revoke"))
            assertEquals(200, http.request("/orbis/devices/events/status", f.key(quiet)).status)
        }
    }

    @Test fun unreadPostResponseIsReconciledByOriginalIdWithoutReplayOrAnotherMessage() = runBlocking {
        fixture { f, http ->
            val device = f.pair("Unknown response")
            val key = f.key(device)
            val id = "synthetic-unread-response"
            assertEquals(404, http.request("/orbis/devices/events/receipt?event_id=$id", key).status)
            assertTrue(f.service.orbisEvents.inbox.state.value.events.isEmpty())
            val body = event(id, "Keep exact synthetic event")
            // Send the real request, deliberately never consume the HTTP response, and prove
            // durable acceptance separately before closing this socket. No synthetic receipt.
            Socket(Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", http.port), 5000)
                val bytes = body.toByteArray(Charsets.UTF_8)
                val headers = "POST /api/orbis/devices/events HTTP/1.1\r\nHost: 127.0.0.1:${http.port}\r\n" +
                    "Authorization: Bearer $key\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
                f.awaitEvent(device, id, "displayed")
            }
            val receipt = http.request("/orbis/devices/events/receipt?event_id=$id", key)
            assertEquals(200, receipt.status)
            assertEquals(id, receipt.json().getValue("event_id").jsonPrimitive.content)
            assertEquals("displayed", receipt.json().getValue("state").jsonPrimitive.content)
            assertEquals(200, http.request("/orbis/devices/events", key, body).status)
            assertEquals(409, http.request("/orbis/devices/events", key, event(id, "Changed payload")).status)
            assertEquals(1, f.service.orbisEvents.inbox.state.value.events.count { it.source == device.source && it.eventId == id })
            assertEquals(1, f.repository.getConversationById(f.conversation)!!.currentMessages.count {
                it.orbisEvent?.source == device.source && it.orbisEvent?.eventId == id
            })
        }
    }
}
