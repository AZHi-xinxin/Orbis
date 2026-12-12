package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.executeGenerationTool
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/** Uses the host's live catalogue. New host tools need no additional plugin-specific allowlist. */
internal suspend fun pluginToolBridge(context: Context, owner: String, conversationId: String?, operationId: String,
    method: String, args: JsonObject, onDispatch: () -> Unit = {}, check: ()->Unit): JsonObject {
    check()
    val koin=GlobalContext.get()
    val settings=koin.get<SettingsStore>().settingsFlow.value
    val assistant=settings.assistants.firstOrNull {it.id.toString()==owner} ?: error("plugin_disabled")
    val conversation=conversationId?.let {koin.get<ConversationRepository>().getConversationById(Uuid.parse(it))}
    kotlin.check(conversationId==null || conversation?.assistantId?.toString()==owner) {"plugin_conversation_required"}
    val model=settings.findModelById(assistant.chatModelId,settings.chatModelId) ?: error("plugin_model_missing")
    val tools=koin.get<ChatToolFactory>().createTools(settings,assistant,model,
        workspaceCwd=conversation?.workspaceCwd,conversationId=conversationId,
        allowAmbientCallBinding=false,readActiveConversation={conversation},includePersonalPlugins=false)
        .filter {it.isSelected() && it.isApprovalCurrent()}
    if(method=="tools.list") {
        val query=args["query"]?.jsonPrimitive?.content.orEmpty()
        val offset=(args["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
        val limit=(args["limit"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1,20)
        val found=tools.filter {query.isBlank() || it.name.contains(query,true) || it.description.contains(query,true)}
        return buildJsonObject {
            put("total",found.size)
            put("tools",JsonArray(found.drop(offset).take(limit).map { tool -> buildJsonObject {
                put("name",tool.name);put("description",tool.description)
                (tool.parameters() as? InputSchema.Obj)?.let {schema ->
                    put("parameters",buildJsonObject {put("type","object");put("properties",schema.properties)
                        schema.required?.let {put("required",JsonArray(it.map(::JsonPrimitive)))} })
                }
            }}))
            if(offset+limit<found.size) put("next_offset",offset+limit)
        }
    }
    val name=args["name"]?.jsonPrimitive?.content ?: error("plugin_host_arguments_invalid")
    val tool=tools.firstOrNull {it.name==name} ?: error("plugin_tool_unavailable")
    val arguments=args["arguments"] as? JsonObject ?: JsonObject(emptyMap())
    check()
    // tools.call is an explicit human delegation, independent of model-generated tool approval.
    // The real tool still enforces ownership, module selection and Android permissions.
    onDispatch()
    val parts=executeGenerationTool(tool,arguments,operationId,operationId,conversationId)
    return buildJsonObject {put("parts",pluginJson.encodeToJsonElement(parts))}
}
