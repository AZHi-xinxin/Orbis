package me.rerere.rikkahub.data.orbis.theme

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.ui.theme.CustomTheme
import java.security.MessageDigest

/** The same three palette seeds as the human editor; Material generates both light and dark schemes. */
@Serializable internal data class ThemeNativeDefinition(
    val name: String, val primary: String, val secondary: String? = null, val tertiary: String? = null,
    val contextFrame: ThemeDrawing? = null,
    val contextMeter: ThemeContextMeter? = null,
) {
    fun normalized(): ThemeNativeDefinition {
        require(name.isNotBlank() && name.length <= 80 && name.none { it.isISOControl() }) { "theme_name_invalid" }
        listOfNotNull(primary, secondary, tertiary).forEach(::themeArgb)
        contextFrame?.validateContextFrame(); contextMeter?.validate()
        return copy(name=name.trim(),primary=primary.uppercase(),secondary=secondary?.uppercase(),tertiary=tertiary?.uppercase())
    }
    fun theme(owner: String): CustomTheme {
        val body=normalized()
        // Keep IDs of existing designs stable when the new optional meter is absent.
        val canonical = themeJson.encodeToJsonElement(body).jsonObject.let {
            if (body.contextMeter == null) JsonObject(it - "contextMeter") else it
        }.toString()
        val hash=MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }
        fun argb(color:String)=themeArgb(color).toLong() and 0xffffffffL
        return CustomTheme(id=nativeThemePrefix(owner)+hash,name=body.name,primaryColorArgb=argb(body.primary),
            secondaryColorArgb=body.secondary?.let(::argb),tertiaryColorArgb=body.tertiary?.let(::argb),
            contextFrameJson=body.contextFrame?.let {themeJson.encodeToString(it)},
            contextMeterJson=body.contextMeter?.let {themeJson.encodeToString(it)})
    }
}
private fun nativeThemePrefix(owner:String):String {
    require(runCatching { java.util.UUID.fromString(owner).toString()==owner }.getOrDefault(false)) { "theme_native_owner_invalid" }
    return "orbis-ai:$owner:"
}
internal fun CustomTheme.isAiNativeTheme():Boolean = id.matches(Regex("orbis-ai:[a-f0-9-]{36}:[a-f0-9]{64}"))
internal fun CustomTheme.isNativeThemeOf(owner:String)=id.startsWith(nativeThemePrefix(owner)) && isAiNativeTheme()
internal fun CustomTheme.nativeContextFrame():ThemeDrawing? = contextFrameJson?.takeIf {it.toByteArray().size<=32768}?.let {
    runCatching {themeJson.decodeFromString<ThemeDrawing>(it).also { drawing -> drawing.validateContextFrame() }}.getOrNull()
}
internal fun CustomTheme.nativeContextMeter():ThemeContextMeter? = contextMeterJson?.takeIf { it.toByteArray().size <= 8192 }?.let {
    runCatching { themeJson.decodeFromString<ThemeContextMeter>(it).also { meter -> meter.validate() } }.getOrNull()
}

/** Append immutable designs only: updating a selected ID would silently recolor the entire app. */
internal fun appendNativeTheme(settings: Settings, owner: String, theme: CustomTheme): Settings {
    require(theme.isNativeThemeOf(owner)) { "theme_native_owner_invalid" }
    settings.customThemes.firstOrNull { it.id==theme.id }?.let {
        check(it==theme) { "theme_native_human_edit_conflict" }
        return settings
    }
    check(settings.customThemes.count { it.isNativeThemeOf(owner) }<32 && settings.customThemes.size<256) { "theme_native_library_full" }
    return settings.copy(customThemes=settings.customThemes+theme)
}

internal suspend fun executeNativeThemeTool(store: SettingsStore, owner: String, args: JsonObject, address: HostUserAddress = HostUserAddress()): JsonObject {
    val action=args["action"]?.jsonPrimitive?.content
    val fields=when(action) {
        "native_list" -> setOf("action")
        "native_read" -> setOf("action","id")
        "native_write" -> setOf("action","body")
        else -> error("theme_invalid_parameters")
    }
    require(args.keys==fields) { "theme_invalid_parameters" }
    fun allowed(settings: Settings) = !settings.init && settings.assistants.any {
        it.id.toString()==owner && LocalToolOption.ThemeDesign in it.localTools
    }
    val before=store.settingsFlow.value
    check(allowed(before)) { "theme_tool_disabled" }
    if(action=="native_list") return buildJsonObject {
        put("ok",true);put("themes",themeJson.encodeToJsonElement(before.customThemes.filter { it.isNativeThemeOf(owner) }))
        put("location","系统设置 → 主题 → 自定义主题（AI设计）")
    }
    val theme=if(action=="native_read") {
        val id=args["id"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: error("theme_invalid_parameters")
        before.customThemes.firstOrNull { it.id==id && it.isNativeThemeOf(owner) } ?: error("theme_native_missing")
    } else {
        val raw=args["body"]?.jsonPrimitive?.takeIf { it.isString }?.content ?: error("theme_invalid_parameters")
        require(raw.toByteArray().size<=32768) { "theme_package_too_large" }
        val candidate=themeJson.decodeFromString<ThemeNativeDefinition>(raw).theme(owner)
        check(store.update { latest ->
            check(allowed(latest)) { "theme_tool_disabled" }
            appendNativeTheme(latest,owner,candidate)
        }) { "theme_native_save_failed" }
        candidate
    }
    return buildJsonObject {
        put("ok",true);put("status",if(action=="native_read") "native_theme_read" else "native_theme_saved_not_selected")
        put("id",theme.id);put("native_theme",themeJson.encodeToJsonElement(theme))
        put("location","系统设置 → 主题 → 自定义主题（AI设计）")
        put("current_selection_changed",false)
        put("hint","已存在同一设计会复用；修改颜色或名称后native_write保存新方案。当前选中的主题、预设和其他主题保持，由${address.human}点选应用。")
    }
}
