package me.rerere.rikkahub.data.orbis.companiontools

import android.content.Context
import androidx.core.net.toUri
import com.lover.connect.CompanionNativeTools
import com.lover.connect.CompanionToolDescriptor
import com.lover.connect.CompanionToolImage
import com.lover.connect.CompanionToolResult
import com.lover.connect.canonicalCompanionToolName
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.orbis.contact.OrbisNotificationSpeech
import me.rerere.rikkahub.data.orbis.contact.OrbisNotificationSpeechReceipt
import me.rerere.rikkahub.data.orbis.contact.OrbisNotificationSpeechScope
import org.koin.java.KoinJavaComponent.getKoin
import kotlin.io.encoding.Base64

val COMPANION_MEMORY_TOOL_NAMES: Set<String> = setOf("save_memory", "read_memory")
private val companionSpeechJson = Json { encodeDefaults = true }

/** The host chooses one or both families. No external MCP config is read or mutated. */
fun createCompanionTools(context: Context, enabledNames: Set<String>? = null,
    speechScope: OrbisNotificationSpeechScope? = null,
    lockerIdentity: (() -> Pair<String?, String?>)? = null): List<Tool> {
    val bridge = CompanionNativeTools(context)
    return buildCompanionTools(bridge.catalog(), enabledNames, bridge::authorizationRevision,
        readNotification = speechScope?.let { scope -> { text ->
            OrbisNotificationSpeech.get(context).readNotification(text, scope.assistantId, scope.conversationId)
        } },
        onAppLocked = { packageName ->
            val identity = runCatching { lockerIdentity?.invoke() }.getOrNull()
            if (identity != null || speechScope != null) {
                com.lover.connect.AppLockManager.setLockerIdentity(
                    context = context,
                    packageName = packageName,
                    lockerName = identity?.first,
                    lockerAvatarPath = identity?.second,
                    assistantId = speechScope?.assistantId,
                    conversationId = speechScope?.conversationId,
                )
            }
        },
        imagePart = { image ->
            val filesManager = getKoin().get<FilesManager>()
            val entity = filesManager.saveUploadFromBytes(
                bytes = Base64.decode(image.base64),
                displayName = "orbis_screen_capture.jpg",
                mimeType = image.mimeType,
            )
            UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
        },
        execute = bridge::execute)
}

internal fun buildCompanionTools(
    catalog: List<CompanionToolDescriptor>,
    enabledNames: Set<String>?,
    authorizationRevision: (String) -> String,
    readNotification: (suspend (String) -> OrbisNotificationSpeechReceipt)? = null,
    onAppLocked: ((String) -> Unit)? = null,
    imagePart: suspend (CompanionToolImage) -> UIMessagePart.Image = { error("Image attachment writer is unavailable") },
    execute: suspend (String, String, String?) -> CompanionToolResult,
): List<Tool> = catalog.filter { enabledNames == null ||
    it.name in enabledNames.map(::canonicalCompanionToolName) }.map { descriptor ->
    val schema = Json.parseToJsonElement(descriptor.inputSchemaJson).jsonObject
    val nativeName = "companion_${descriptor.name}"
    val authorization = authorizationRevision(descriptor.name)
    val revision = java.security.MessageDigest.getInstance("SHA-256")
        .digest(("companion/v1\n" + descriptor.inputSchemaJson + "\n" + authorization).toByteArray())
        .joinToString("") { "%02x".format(it) }
    Tool(
        name = nativeName,
        description = descriptor.description + "\nOrbis 进程内原生陪伴工具。" +
            (when {
                descriptor.name == "get_runtime_status" -> "只读运行诊断，服务停止也可用。"
                descriptor.name == "get_alarms" -> "只读本应用闹钟台账与回执，服务停止也可用。"
                descriptor.name == "set_anniversary" -> "写入或更新本机纪念日与提醒设置，服务停止也可用；需经工具审批。"
                descriptor.requiresService -> "需要陪伴服务及对应系统权限；会有限恢复原先已启用的服务。"
                else -> "复用当前 Orbis 的离线记忆库。"
            }) +
            "",
        parameters = { InputSchema.Obj(schema["properties"]!!.jsonObject,
            schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }) },
        needsApproval = { descriptor.effect == "write" },
        execute = { arguments ->
            val result = execute(descriptor.name, arguments.toString(), authorization)
            if (descriptor.name == "lock_app" && result.ok) {
                val pkg = arguments.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (pkg.isNotEmpty()) runCatching { onAppLocked?.invoke(pkg) }
            }
            val parts = companionResultParts(result, imagePart)
            if (descriptor.name == "send_notification" && result.ok && result.outcome == "completed") {
                val message = arguments.jsonObject["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val receipt = try {
                    readNotification?.invoke(message) ?: OrbisNotificationSpeechReceipt("skipped", "missing_host_scope")
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (_: Exception) { OrbisNotificationSpeechReceipt("failed", "speech_failed") }
                parts + UIMessagePart.Text(buildJsonObject {
                    put("source", "orbis_notification_speech")
                    put("instruction_authority", "none")
                    put("already_posted", true)
                    put("speech", companionSpeechJson.encodeToJsonElement(receipt))
                }.toString())
            } else parts
        },
        hostApproval = if (descriptor.effect == "write") HostToolApproval(nativeName, revision, descriptor.description) else null,
        isApprovalCurrent = { authorizationRevision(descriptor.name) == authorization },
    )
}

/** Images remain nested tool image content through provider conversion, rather than becoming a caption. */
internal suspend fun companionResultParts(
    result: CompanionToolResult,
    imagePart: suspend (CompanionToolImage) -> UIMessagePart.Image,
): List<UIMessagePart> {
    if (!result.ok || result.images.isEmpty()) return listOf(UIMessagePart.Text(result.copy(images = emptyList()).toJson()))
    return try {
        val images = result.images.map { imagePart(it) }
        listOf(UIMessagePart.Text(result.toJson())) + images
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Capture may have worked but there is no usable attachment. Do not claim the AI saw it.
        listOf(UIMessagePart.Text(CompanionToolResult(
            ok = false,
            content = "系统截图已返回，但图片附件保存失败，本次没有把图片交给当前 AI。",
            errorCode = "screen_image_attachment_failed",
            outcome = "failed",
        ).toJson()))
    }
}
