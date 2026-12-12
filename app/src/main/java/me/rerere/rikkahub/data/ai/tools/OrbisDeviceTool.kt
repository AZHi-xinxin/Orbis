package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisDeviceSnapshot
import me.rerere.rikkahub.data.orbis.OrbisObservationState
import me.rerere.rikkahub.data.orbis.OrbisObservationSummary
import me.rerere.rikkahub.data.orbis.OrbisObservationArchive
import me.rerere.rikkahub.data.orbis.OrbisPhoneObservation

internal fun createOrbisDeviceTool(
    readDevice: suspend () -> OrbisDeviceSnapshot,
    readObservation: suspend () -> OrbisObservationState,
): Tool = Tool(
    name = "orbis_device",
    description = "读取本机基础系统信息和最近一次本地观察摘要。section可选all/device/observation。",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("section", buildJsonObject {
            put("type", "string"); put("enum", buildJsonArray { add("all"); add("device"); add("observation") })
            put("default", "all")
        })
    }) },
    needsApproval = { false },
    execute = { arguments ->
        val section = deviceSection(arguments)
        val result = if (section == null) deviceError("orbis_device_invalid_parameters") else try {
            buildJsonObject {
                put("ok", true); put("version", 1); put("source", "device_local"); put("read_only", true)
                if (section != "observation") {
                    val device = readDevice().also { require(it.isValid()) }
                    put("device", buildJsonObject {
                        put("manufacturer", device.manufacturer); put("model", device.model)
                        put("android_release", device.androidRelease); put("api_level", device.apiLevel)
                        put("battery_percent", device.batteryPercent?.let(::JsonPrimitive) ?: JsonNull)
                        put("charging", device.charging?.let(::JsonPrimitive) ?: JsonNull)
                        put("usage_access_permission", device.usageAccess)
                    })
                    put("capabilities", buildJsonObject {
                        put("basic_device_facts", "implemented_read_only")
                        put("usage_access_permission_check", "implemented_read_only")
                        put("location", "not_implemented"); put("accessibility_control", "not_implemented")
                        put("screen_capture", "not_implemented"); put("notification_reading", "not_implemented")
                    })
                }
                if (section != "device") {
                    val state = readObservation()
                    val summaries = listOfNotNull(state.active) + state.history
                    val next = (summaries.maxOfOrNull { it.number } ?: 0) + 1
                    OrbisPhoneObservation.validateArchive(OrbisObservationArchive(nextNumber = next,
                        active = state.active, history = state.history))
                    require(!state.storageBlocked || state.active == null)
                    put("observation", buildJsonObject {
                        put("phase", "foreground_local_observation_only")
                        put("observer_model_requests", 0)
                        put("storage_available", !state.storageBlocked)
                        put("running", state.active != null && !state.storageBlocked)
                        put("restart_policy", "never_auto_resume")
                        put("summary", (state.active ?: state.history.firstOrNull())?.deviceJson() ?: JsonNull)
                        if (state.storageBlocked) put("error", "phone_observation_storage_unavailable")
                    })
                }
                put("note", "当前为本地观察结果。")
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { deviceError("orbis_device_unavailable") }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun deviceSection(arguments: JsonElement): String? {
    val obj = arguments as? JsonObject ?: return null
    if (obj.keys.any { it != "section" }) return null
    if ("section" !in obj) return "all"
    return (obj["section"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it in setOf("all", "device", "observation") }
}
private fun deviceError(code: String) = buildJsonObject { put("ok", false); put("error", code) }
private fun OrbisObservationSummary.deviceJson() = buildJsonObject {
    put("run_number", number); put("started_at_ms", startedAtMs); put("status", status)
    put("elapsed_ms", elapsedMs); put("samples", samples); put("changes", changes)
}
