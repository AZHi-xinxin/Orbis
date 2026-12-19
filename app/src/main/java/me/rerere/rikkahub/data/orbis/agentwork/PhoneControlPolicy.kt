package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

@Serializable internal data class PhoneElement(
    val id: Int, val path: List<Int>, val text: String, val description: String, val viewId: String,
    val bounds: String, val clickable: Boolean, val editable: Boolean, val scrollable: Boolean,
    val enabled: Boolean, val checked: Boolean, val selected: Boolean,
)
@Serializable internal data class PhonePage(val token: String, val packageName: String,
    val at: Long, val elements: List<PhoneElement>, val truncated: Boolean = false,
    val snapshotHash: String = "") {
    /** Public tool payload omits internal snapshotHash so models never confuse it with token. */
    fun toPublicJson(): JsonObject = buildJsonObject {
        put("token", token)
        put("packageName", packageName)
        put("at", at)
        put("elements", Json.encodeToJsonElement(elements))
        if (truncated) put("truncated", true)
    }
}

internal data class PhoneWindowCandidate(
    val index: Int,
    val displayId: Int,
    val type: Int,
    val layer: Int,
    val isActive: Boolean,
    val isFocused: Boolean,
    val hasRoot: Boolean,
)

internal class PhoneAppNotAllowed(val actualPackage:String,val phase:String,val restricted:Boolean):IllegalStateException("phone_app_not_allowed")

internal object PhoneControlPolicy {
    private const val WINDOW_TYPE_APPLICATION = 1
    private const val WINDOW_TYPE_INPUT_METHOD = 2
    private const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4
    private const val WINDOW_TYPE_SPLIT_SCREEN_DIVIDER = 5
    private const val WINDOW_TYPE_MAGNIFICATION_OVERLAY = 6

    fun requireAllowedPackage(pkg:String,allowed:Set<String>,host:String,phase:String) {
        val restricted=!allowedPackage(pkg,host)
        if(restricted || pkg !in allowed)throw PhoneAppNotAllowed(pkg.take(180),phase,restricted)
    }
    const val MAX_AGE_MS = 30_000L
    fun validate(page: PhonePage, token: String, current: PhonePage, allowed: Set<String>, now: Long) {
        check(token == page.token) { "phone_token_mismatch" }
        check(page.packageName in allowed && current.packageName == page.packageName &&
            now >= page.at && now - page.at <= MAX_AGE_MS && current.elements == page.elements &&
            current.truncated == page.truncated && current.snapshotHash == page.snapshotHash) { "phone_page_changed_read_again" }
    }
    /**
     * Picks the foreground window strictly on [defaultDisplayId] (ignoring rear/secondary displays
     * such as subscreens) without ever bypassing allowlist checks on the primary display.
     */
    fun selectPrimaryDisplayWindowIndex(
        candidates: List<PhoneWindowCandidate>,
        defaultDisplayId: Int = 0,
    ): Int? {
        val mainDisplay = candidates.filter {
            it.displayId == defaultDisplayId && it.hasRoot &&
                it.type != WINDOW_TYPE_INPUT_METHOD &&
                it.type != WINDOW_TYPE_ACCESSIBILITY_OVERLAY &&
                it.type != WINDOW_TYPE_SPLIT_SCREEN_DIVIDER &&
                it.type != WINDOW_TYPE_MAGNIFICATION_OVERLAY
        }
        val activeOrFocused = mainDisplay
            .filter { it.isActive || it.isFocused }
            .maxWithOrNull(compareBy<PhoneWindowCandidate> { it.isActive }.thenBy { it.layer })
        if (activeOrFocused != null) return activeOrFocused.index
        return mainDisplay
            .filter { it.type == WINDOW_TYPE_APPLICATION }
            .maxByOrNull { it.layer }
            ?.index
    }
    fun allowedPackage(pkg: String, host: String) = pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) &&
        pkg != host && pkg !in setOf("com.android.settings", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.miui.securitycenter", "com.google.android.gms") &&
        !pkg.contains("packageinstaller", true) && !pkg.contains("permissioncontroller", true)
}
