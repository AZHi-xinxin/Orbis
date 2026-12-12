package me.rerere.rikkahub.data.orbis

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DeviceEventRegistryTest {
    private val assistant = "11111111-1111-4111-8111-111111111111"
    private val conversation = "22222222-2222-4222-8222-222222222222"
    private var stored: String? = null
    private fun registry() = DeviceEventRegistry({ stored }, { stored = it })
    private fun create(r: DeviceEventRegistry, wake: Boolean = false) = r.create("客厅设备", assistant, conversation, wake, 1000)

    @Test fun openingListDoesNotCreateCredential() {
        assertTrue(registry().list().isEmpty()); assertNull(stored)
        assertNull(registry().authenticate("a".repeat(64))); assertNull(stored)
    }
    @Test fun keysSurviveRegistryReopenButAreNotInPublicList() {
        val r = registry(); val device = create(r); val token = r.credentialForHuman(device.id)
        assertEquals(device, registry().authenticate(token))
        assertFalse(Json.encodeToString(r.list()).contains(token))
    }
    @Test fun eachDeviceHasIndependentSourceAndCredential() {
        val r = registry(); val first = create(r); val second = create(r)
        assertNotEquals(first.source, second.source)
        assertNotEquals(r.credentialForHuman(first.id), r.credentialForHuman(second.id))
        assertEquals(first, r.authenticate(r.credentialForHuman(first.id)))
    }
    @Test fun rotateInvalidatesOnlyOneCredential() {
        val r = registry(); val first = create(r); val second = create(r)
        val old = r.credentialForHuman(first.id); val other = r.credentialForHuman(second.id)
        r.rotateForHuman(first.id)
        assertNull(r.authenticate(old)); assertEquals(second, r.authenticate(other))
        assertEquals(first, r.authenticate(r.credentialForHuman(first.id)))
    }
    @Test fun revokePersistsAndCannotCopyOrRotateRevokedKey() {
        val r = registry(); val d = create(r); val token = r.credentialForHuman(d.id)
        r.revoke(d.id)
        assertNull(registry().authenticate(token)); assertFalse(registry().find(d.id)!!.enabled)
        assertTrue(runCatching { r.credentialForHuman(d.id) }.isFailure)
        assertTrue(runCatching { r.rotateForHuman(d.id) }.isFailure)
        assertFalse(r.permits(d.source, d.binding(), false))
    }
    @Test fun sourceAndTargetAreBoundByHost() {
        val r = registry(); val d = create(r)
        assertTrue(r.permits(d.source, d.binding(), false))
        assertFalse(r.permits("self_reminder", d.binding(), false))
        assertFalse(r.permits(d.source, d.binding().copy(conversationId = assistant), false))
        val input = d.incoming(DeviceEventInput("sensor-1", "门已打开", 1500))
        assertEquals(d.source, input.source); assertFalse(input.wake)
        assertNull(input.externalChat); assertNull(input.localImage); assertTrue(input.workshopImages.isEmpty())
    }
    @Test fun wakeRequiresSeparateHumanGrant() {
        val r = registry(); val d = create(r)
        assertFalse(r.permits(d.source, d.binding(), true))
        assertTrue(runCatching { d.incoming(DeviceEventInput("sensor-1", "有人进门", wake = true)) }.isFailure)
        val enabled = create(r, true)
        assertTrue(r.permits(enabled.source, enabled.binding(), true))
        assertTrue(enabled.incoming(DeviceEventInput("sensor-1", "有人进门", wake = true)).wake)
    }
    @Test fun callerCannotSpecifySourceTargetOrAttachments() {
        for (extra in listOf("\"source\":\"self_reminder\"", "\"conversation_id\":\"$conversation\"",
            "\"localImage\":\"private.jpg\"", "\"externalChat\":{}", "\"callback_url\":\"https://example.test\"")) {
            assertTrue(runCatching { Json.decodeFromString<DeviceEventInput>("{\"event_id\":\"x\",\"text\":\"hi\",$extra}") }.isFailure)
        }
    }
    @Test fun duplicateReceiptIsDurableAndScopedToDevice() {
        val r = registry(); val a = create(r); val b = create(r)
        var inboxText: String? = null
        fun inbox() = OrbisEventInbox({ inboxText }, { inboxText = it })
        val box = inbox(); box.bind(setOf(a.source), a.binding()); box.bind(setOf(b.source), b.binding())
        val input = DeviceEventInput("same-event-id", "真实事件", 1500)
        val first = box.accept(a.incoming(input), a.binding(), 2000)
        assertFalse(first.second)
        assertTrue(inbox().accept(a.incoming(input), a.binding(), 3000).second)
        assertNull(inbox().receipt(b.source, input.event_id))
        assertTrue(runCatching { inbox().accept(a.incoming(input.copy(text = "changed")), a.binding(), 3000) }.isFailure)
    }
    @Test fun malformedStateIsNeverReplacedByEmptyState() {
        stored = "broken-json"
        assertTrue(runCatching { create(registry()) }.isFailure)
        assertEquals("broken-json", stored)
    }
    @Test fun failedReadbackDoesNotReportSuccessfulCreation() {
        val r = DeviceEventRegistry({ null }, { stored = it })
        assertTrue(runCatching { create(r) }.isFailure)
        assertNotNull(stored)
    }
    @Test fun validatesNamesAndTargetIdentifiersBeforeMutation() {
        val r = registry()
        for (name in listOf("", "a".repeat(81), "bad\nname")) {
            assertTrue(runCatching { r.create(name, assistant, conversation, false) }.isFailure)
        }
        assertTrue(runCatching { r.create("device", "not-uuid", conversation, false) }.isFailure)
        assertNull(stored)
    }
    @Test fun deviceSourceMustHaveCanonicalUuid() {
        assertTrue(isDeviceEventSource("device_event.$assistant"))
        assertFalse(isDeviceEventSource("device_event.fake"))
        assertFalse(isDeviceEventSource("self_reminder"))
        assertFalse(isDeviceEventSource("device_event.$assistant.more"))
    }
}
