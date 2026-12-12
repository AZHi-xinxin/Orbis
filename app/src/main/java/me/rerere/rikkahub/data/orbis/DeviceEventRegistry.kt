package me.rerere.rikkahub.data.orbis

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.UUID

fun isDeviceEventSource(source: String): Boolean = source.startsWith("device_event.") && runCatching {
    UUID.fromString(source.removePrefix("device_event.")).toString() == source.removePrefix("device_event.")
}.getOrDefault(false)

@Serializable
data class DeviceEventConnection(
    val id: String,
    val name: String,
    val assistantId: String,
    val conversationId: String,
    val allowWake: Boolean = false,
    val createdAt: Long,
    val enabled: Boolean = true,
) {
    val source: String get() = "device_event.$id"
    fun binding() = OrbisEventBinding(assistantId, conversationId, enabled)
}

@Serializable
private data class DeviceEventCredential(val connection: DeviceEventConnection, val token: String)

@Serializable
private data class DeviceEventRegistryState(val version: Int = 1, val devices: List<DeviceEventCredential> = emptyList())

/** Device-local human provisioning. The public list and network receipts never contain a key. */
class DeviceEventRegistry(private val read: () -> String?, private val write: (String) -> Unit) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun load(): DeviceEventRegistryState = read()?.let { raw ->
        require(raw.toByteArray().size <= 1024 * 1024) { "device_registry_too_large" }
        json.decodeFromString<DeviceEventRegistryState>(raw).also { state ->
            require(state.version == 1) { "device_registry_version" }
            require(state.devices.map { it.connection.id }.distinct().size == state.devices.size) { "device_registry_invalid" }
            state.devices.forEach {
                require(isDeviceEventSource(it.connection.source) && it.token.matches(Regex("[a-f0-9]{64}"))) { "device_registry_invalid" }
                UUID.fromString(it.connection.assistantId); UUID.fromString(it.connection.conversationId)
            }
        }
    } ?: DeviceEventRegistryState()

    private fun save(state: DeviceEventRegistryState) {
        val raw = json.encodeToString(state)
        require(raw.toByteArray().size <= 1024 * 1024) { "device_registry_too_large" }
        write(raw)
        check(load() == state) { "device_registry_write_unverified" }
    }

    @Synchronized fun list(): List<DeviceEventConnection> = load().devices.map { it.connection }

    @Synchronized fun create(name: String, assistantId: String, conversationId: String, allowWake: Boolean,
        now: Long = System.currentTimeMillis()): DeviceEventConnection {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 80 && clean.none { it.isISOControl() }) { "device_name_invalid" }
        UUID.fromString(assistantId); UUID.fromString(conversationId)
        val state = load()
        val connection = DeviceEventConnection(UUID.randomUUID().toString(), clean, assistantId, conversationId, allowWake, now)
        save(state.copy(devices = state.devices + DeviceEventCredential(connection, newToken())))
        return connection
    }

    @Synchronized fun find(id: String): DeviceEventConnection? = load().devices.firstOrNull { it.connection.id == id }?.connection

    @Synchronized fun credentialForHuman(id: String): String = load().devices.firstOrNull {
        it.connection.id == id && it.connection.enabled
    }?.token ?: error("device_connection_unavailable")

    @Synchronized fun authenticate(token: String?): DeviceEventConnection? {
        if (token == null || !token.matches(Regex("[a-f0-9]{64}"))) return null
        return load().devices.firstOrNull { it.connection.enabled && OrbisEventInbox.tokenMatches(it.token, token) }?.connection
    }

    @Synchronized fun rotateForHuman(id: String) {
        val state = load()
        check(state.devices.any { it.connection.id == id && it.connection.enabled }) { "device_connection_unavailable" }
        save(state.copy(devices = state.devices.map { if (it.connection.id == id) it.copy(token = newToken()) else it }))
    }

    @Synchronized fun revoke(id: String) {
        val state = load()
        check(state.devices.any { it.connection.id == id }) { "device_connection_unavailable" }
        save(state.copy(devices = state.devices.map {
            if (it.connection.id == id) it.copy(connection = it.connection.copy(enabled = false), token = newToken()) else it
        }))
    }

    @Synchronized fun permits(source: String, binding: OrbisEventBinding, wake: Boolean): Boolean {
        val connection = load().devices.firstOrNull { it.connection.source == source }?.connection ?: return false
        return connection.enabled && connection.binding() == binding && (!wake || connection.allowWake)
    }

    private fun newToken() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}

@Serializable
data class DeviceEventInput(val event_id: String, val text: String, val occurred_at: Long? = null, val wake: Boolean = false)

fun DeviceEventConnection.incoming(input: DeviceEventInput): OrbisIncomingEvent {
    check(enabled && (!input.wake || allowWake)) { "device_event_wake_not_allowed" }
    return OrbisIncomingEvent(input.event_id, source, input.text, input.wake, input.occurred_at)
}
