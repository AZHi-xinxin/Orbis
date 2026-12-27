package me.rerere.rikkahub.data.orbis.visual

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal val visualPreviewToolNames = setOf("orbis_theme", "orbis_gallery_read", "orbis_gallery_patch",
    "orbis_gallery_publish", "orbis_character")
internal data class VisualPreviewRequest(val tool: String, val arguments: JsonObject, val receipt: JsonObject, val page: Int)

internal fun wantsVisualPreview(tool: String, args: JsonObject): Boolean {
    // Catalog images are already supplied by the public-asset handler; they are not theme revisions.
    if (tool == "orbis_theme" && args["action"]?.jsonPrimitive?.content in
        me.rerere.rikkahub.data.orbis.theme.themePublicAssetActions) return false
    (args["preview"] as? JsonPrimitive)?.booleanOrNull?.let { return it }
    return when (tool) {
    "orbis_theme" -> args["action"]?.jsonPrimitive?.content in setOf("write", "patch", "publish", "apply", "express", "native_write")
    "orbis_gallery_patch", "orbis_gallery_publish" -> true
    "orbis_character" -> args["action"]?.jsonPrimitive?.content in setOf("set_lines", "set_greeting", "set_expression_policy", "clear_expression_policy", "set_sprite")
    else -> false
    }
}
/** Preserve the original receipt even if rendering fails: never turn a successful write into a retry invitation. */
internal fun withVisualPreview(tool: Tool, supportsImages: Boolean,
    render: suspend (VisualPreviewRequest) -> List<UIMessagePart>): Tool {
    if (tool.name !in visualPreviewToolNames) return tool
    fun clean(args: JsonElement): JsonObject {
        val obj = args as? JsonObject ?: error("visual_preview_arguments_invalid")
        require("preview" !in obj || (obj["preview"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull != null)
        require("preview_page" !in obj || (obj["preview_page"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull in 0..20)
        return JsonObject(obj.filterKeys { it !in setOf("preview", "preview_page") })
    }
    return tool.copy(
        description = tool.description + " 可视设计写入/应用后自动返回实际渲染预览供本轮看图修改；仅预览，不自动再次调用模型。已有作品可在原读取参数加preview=true；preview_page=0..20指定后续屏或问卷页。回图失败不代表写入失败，不要重复写入。无图片输入能力时明确告知不能看图。",
        parameters = {
            val schema = tool.parameters() as? InputSchema.Obj
            schema?.copy(properties = JsonObject(schema.properties + buildJsonObject {
                put("preview", buildJsonObject { put("type", "boolean"); put("description", "在本次操作后返回可视预览；读已有作品时可显式请求。false只跳过本次回图，适用于刚看过同一设计时。") })
                put("preview_page", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 20); put("description", "预览页，0为首屏；不操作真实页面或提交表单。") })
            }))
        },
        needsApproval = { tool.needsApproval(clean(it)) },
        requiresFreshApproval = { tool.requiresFreshApproval(clean(it)) },
        execute = { raw ->
            val original = clean(raw)
            val parts = tool.execute(original)
            val receipt = parts.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull {
                runCatching { Json.parseToJsonElement(it.text) as? JsonObject }.getOrNull()
            }
            if (receipt == null || receipt["ok"] == JsonPrimitive(false) || !wantsVisualPreview(tool.name, raw.jsonObject)) parts
            else if (!tool.isSelected() || !tool.isApprovalCurrent()) parts + UIMessagePart.Text("可视预览已停止：工具授权或选择状态已改变；原操作以上方回执为准。")
            else if (!supportsImages) parts + UIMessagePart.Text("可视预览未回传：当前模型未配置图片输入，不能判断颜色、布局或宣称已经看过。操作结果以上方原回执为准；改用支持图片输入的模型后，用原读取工具加preview=true查看，不要重做写入。")
            else {
                val request = VisualPreviewRequest(tool.name, original, receipt,
                    (raw.jsonObject["preview_page"] as? JsonPrimitive)?.intOrNull ?: 0)
                val preview = try { render(request) }
                catch (timeout: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); listOf(UIMessagePart.Text("可视预览超时，原操作回执仍有效。未验证显示效果；可用原读取工具加preview=true再看，不要重复写入。")) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    if (error.message == "visual_renderer_timeout") {
                        listOf(UIMessagePart.Text("可视预览超时，原操作回执仍有效。未验证显示效果；可用原读取工具加preview=true再看，不要重复写入。"))
                    } else {
                        listOf(UIMessagePart.Text("可视预览未完成，原操作回执仍有效。未验证显示效果；可用原读取工具加preview=true重取预览，不要重复写入。"))
                    }
                }
                if (tool.isSelected() && tool.isApprovalCurrent()) parts + preview
                else parts + UIMessagePart.Text("显示自检回图已取消：工具选择或授权已改变；原操作以上方回执为准。")
            }
        },
    )
}
