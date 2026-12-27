package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.orbis.avatar.AvatarCroppedResult
import me.rerere.rikkahub.data.orbis.avatar.AvatarDetectedFace
import me.rerere.rikkahub.data.orbis.avatar.AvatarGridInspectResult
import me.rerere.rikkahub.data.orbis.avatar.AvatarNormalizedBox
import me.rerere.rikkahub.data.orbis.avatar.OrbisAvatarImageProcessor
import me.rerere.rikkahub.data.orbis.spaces.OrbisCompanionSpacesStore
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.round
import kotlin.uuid.Uuid

internal const val ORBIS_AVATAR_TOOL_NAME = "orbis_avatar"
private const val AVATAR_PREVIEW_TTL_MS = 30L * 60L * 1000L
private const val AVATAR_PREVIEW_MAX_FILES = 12
private val AVATAR_PREVIEW_ID_REGEX = Regex("avp_[0-9a-f]{16}")

internal data class AvatarStatusSnapshot(
    val assistantName: String,
    val assistantAvatar: Avatar,
    val useAssistantAvatar: Boolean,
    val userNickname: String,
    val globalUserAvatar: Avatar,
    val customUserAvatar: Avatar?,
    val allowSelfChange: Boolean,
    val allowHumanChange: Boolean,
    val hasPreviousAssistantAvatar: Boolean,
    val hasPreviousCustomUserAvatar: Boolean,
    val aiPreviewJpeg: ByteArray? = null,
    val humanPreviewJpeg: ByteArray? = null,
)

internal data class AvatarApplyResult(
    val target: String,
    val applied: Boolean,
    val scope: String,
    val useAssistantAvatarEnabled: Boolean,
)

internal interface OrbisAvatarBackend {
    suspend fun readStatus(includePreviews: Boolean): AvatarStatusSnapshot
    suspend fun loadPhotoWallImage(photoId: String?, imageId: String?): Pair<String, ByteArray>
    suspend fun renderInspectGrid(bytes: ByteArray): AvatarGridInspectResult
    suspend fun cropSquare(bytes: ByteArray, box: AvatarNormalizedBox?): AvatarCroppedResult
    suspend fun savePreviewTemp(avatarJpeg: ByteArray): String
    suspend fun readPreviewTemp(previewId: String): ByteArray?
    suspend fun renderAppliedPreviewCard(avatarJpeg: ByteArray, label: String): ByteArray?
    suspend fun applyAvatar(target: String, avatarJpeg: ByteArray): AvatarApplyResult
}

internal fun createAndroidOrbisAvatarTool(
    context: Context,
    assistantId: Uuid,
    settingsStore: SettingsStore,
    modelSupportsImages: Boolean,
    address: HostUserAddress = HostUserAddress(),
    filesManagerProvider: () -> FilesManager? = {
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<FilesManager>()
    },
): Tool {
    val appContext = context.applicationContext
    val ownerId = assistantId.toString()
    val previewDir = File(File(appContext.cacheDir, "orbis-avatar-previews"), ownerId)
    val backend = object : OrbisAvatarBackend {
        override suspend fun readStatus(includePreviews: Boolean): AvatarStatusSnapshot {
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(assistantId) ?: error("avatar_assistant_missing")
            val effectiveUserAvatar = assistant.effectiveUserAvatar(settings.displaySetting.userAvatar)
            val aiName = assistant.name.ifBlank { "当前 AI" }
            val userName = settings.displaySetting.userNickname.ifBlank { "我" }
            val aiPreview = if (includePreviews) {
                OrbisAvatarImageProcessor.renderCurrentAvatarPreview(
                    context = appContext,
                    avatar = assistant.avatar,
                    fallbackName = aiName,
                    label = "当前 AI 头像 · $aiName",
                )
            } else null
            val humanPreview = if (includePreviews) {
                OrbisAvatarImageProcessor.renderCurrentAvatarPreview(
                    context = appContext,
                    avatar = effectiveUserAvatar,
                    fallbackName = userName,
                    label = if (assistant.customUserAvatar != null) "当前助手专属人类头像 · $userName" else "当前全局人类头像 · $userName",
                )
            } else null
            return AvatarStatusSnapshot(
                assistantName = aiName,
                assistantAvatar = assistant.avatar,
                useAssistantAvatar = assistant.useAssistantAvatar,
                userNickname = userName,
                globalUserAvatar = settings.displaySetting.userAvatar,
                customUserAvatar = assistant.customUserAvatar,
                allowSelfChange = assistant.allowAiChangeSelfAvatar,
                allowHumanChange = assistant.allowAiChangeHumanAvatar,
                hasPreviousAssistantAvatar = assistant.previousAssistantAvatar != null,
                hasPreviousCustomUserAvatar = assistant.previousCustomUserAvatar != null,
                aiPreviewJpeg = aiPreview,
                humanPreviewJpeg = humanPreview,
            )
        }

        override suspend fun loadPhotoWallImage(photoId: String?, imageId: String?): Pair<String, ByteArray> {
            val store = OrbisCompanionSpacesStore.open(appContext, ownerId)
            val snap = store.snapshot()
            val resolvedMediaId = when {
                !photoId.isNullOrBlank() -> snap.photos.firstOrNull { it.id == photoId }?.mediaId ?: error("avatar_photo_not_found")
                !imageId.isNullOrBlank() -> {
                    require(snap.photos.any { it.mediaId == imageId } || snap.posts.any { imageId in it.imageIds }) { "avatar_photo_not_found" }
                    imageId
                }
                else -> error("avatar_arguments_invalid")
            }
            val (_, bytes) = store.imageBytes(resolvedMediaId)
            return resolvedMediaId to bytes
        }

        override suspend fun renderInspectGrid(bytes: ByteArray): AvatarGridInspectResult =
            OrbisAvatarImageProcessor.renderInspectGridOverlay(bytes)

        override suspend fun cropSquare(bytes: ByteArray, box: AvatarNormalizedBox?): AvatarCroppedResult =
            OrbisAvatarImageProcessor.cropAvatarSquare(bytes, box)

        override suspend fun savePreviewTemp(avatarJpeg: ByteArray): String {
            if (!previewDir.isDirectory) previewDir.mkdirs()
            prunePreviewDir(previewDir)
            val id = "avp_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val target = File(previewDir, "$id.jpg")
            target.writeBytes(avatarJpeg)
            return id
        }

        override suspend fun readPreviewTemp(previewId: String): ByteArray? {
            if (!AVATAR_PREVIEW_ID_REGEX.matches(previewId)) return null
            val target = File(previewDir, "$previewId.jpg")
            if (!target.isFile) return null
            if (System.currentTimeMillis() - target.lastModified() > AVATAR_PREVIEW_TTL_MS) {
                target.delete()
                return null
            }
            return runCatching { target.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        override suspend fun renderAppliedPreviewCard(avatarJpeg: ByteArray, label: String): ByteArray? =
            OrbisAvatarImageProcessor.renderAvatarBytesPreviewCard(avatarJpeg, label)

        override suspend fun applyAvatar(target: String, avatarJpeg: ByteArray): AvatarApplyResult {
            require(target == "ai" || target == "human") { "avatar_arguments_invalid" }
            val currentSettings = settingsStore.settingsFlow.value
            val currentAssistant = currentSettings.getAssistantById(assistantId) ?: error("avatar_assistant_missing")
            if (target == "ai" && !currentAssistant.allowAiChangeSelfAvatar) error("avatar_permission_denied_self")
            if (target == "human" && !currentAssistant.allowAiChangeHumanAvatar) error("avatar_permission_denied_human")

            val fileName = "orbis-avatar-${target}-${System.currentTimeMillis()}.jpg"
            val filesManager = filesManagerProvider()
            val savedUri = if (filesManager != null) {
                val entity = filesManager.saveManagedFromBytes(
                    folder = FileFolders.UPLOAD,
                    bytes = avatarJpeg,
                    displayName = fileName,
                    mimeType = "image/jpeg",
                )
                filesManager.getFile(entity).toUri().toString()
            } else {
                val dir = File(appContext.filesDir, FileFolders.UPLOAD).apply { if (!isDirectory) mkdirs() }
                val file = File(dir, "${UUID.randomUUID()}.jpg")
                file.writeBytes(avatarJpeg)
                file.toUri().toString()
            }
            val newAvatar = Avatar.Image(savedUri)

            var permissionDeniedCode: String? = null
            var updated = false
            val committed = settingsStore.update { latest ->
                val live = latest.getAssistantById(assistantId) ?: return@update latest
                if (target == "ai" && !live.allowAiChangeSelfAvatar) {
                    permissionDeniedCode = "avatar_permission_denied_self"
                    return@update latest
                }
                if (target == "human" && !live.allowAiChangeHumanAvatar) {
                    permissionDeniedCode = "avatar_permission_denied_human"
                    return@update latest
                }
                updated = true
                latest.copy(
                    assistants = latest.assistants.map { item ->
                        if (item.id != assistantId) item
                        else if (target == "ai") {
                            item.copy(
                                previousAssistantAvatar = item.avatar,
                                avatar = newAvatar,
                                useAssistantAvatar = true,
                            )
                        } else {
                            item.copy(
                                previousCustomUserAvatar = item.customUserAvatar,
                                customUserAvatar = newAvatar,
                            )
                        }
                    },
                )
            }
            permissionDeniedCode?.let { error(it) }
            check(committed && updated) { "avatar_save_failed" }
            return AvatarApplyResult(
                target = target,
                applied = true,
                scope = if (target == "ai") "assistant_self" else "assistant_human_override",
                useAssistantAvatarEnabled = true,
            )
        }
    }
    return createOrbisAvatarTool(backend, modelSupportsImages, address)
}

internal fun createOrbisAvatarTool(
    backend: OrbisAvatarBackend,
    modelSupportsImages: Boolean,
    address: HostUserAddress = HostUserAddress(),
): Tool = Tool(
    name = ORBIS_AVATAR_TOOL_NAME,
    description = "查看并按需更换当前 AI 头像或当前助手下的人类专属头像（素材仅限当前助手照片墙，不读取手机外路径）。" +
        "action=status 查看双方当前头像与权限开关并附可视化预览；" +
        "action=inspect_photo(photo_id 或 image_id) 叠加 0.0–1.0 十格坐标尺和人脸参考框供构图定位（适合双人照/全身照挑头像区域）；" +
        "action=crop_preview(photo_id 或 image_id, left?, top?, right?, bottom?) 生成 1:1 裁切临时预览（返回 preview_id 与圆形/方角对比图，不满意可微调重裁）；" +
        "action=apply(target=ai|human, preview_id 或 photo_id/image_id+可选坐标) 经人类许可开关与审批后正式换头像并回传生效预览图（换人类头像仅在当前助手下生效，不影响其他助手，且双方均保留一键撤回上一头像）。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("status", "inspect_photo", "crop_preview", "apply").map(::JsonPrimitive)))
                })
                put("target", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("ai", "human").map(::JsonPrimitive)))
                    put("description", "仅 apply 使用：ai 换自己头像，human 换当前助手下的人类专属头像")
                })
                put("photo_id", buildJsonObject {
                    put("type", "string")
                    put("description", "照片墙中的照片 id（与 image_id 二选一）")
                })
                put("image_id", buildJsonObject {
                    put("type", "string")
                    put("description", "照片墙中的 image_id（与 photo_id 二选一）")
                })
                put("preview_id", buildJsonObject {
                    put("type", "string")
                    put("description", "crop_preview 返回的临时裁切预览编号，用于 apply 直接复用已确认的裁切")
                })
                listOf("left", "top", "right", "bottom").forEach { key ->
                    put(key, buildJsonObject {
                        put("type", "number")
                        put("minimum", 0)
                        put("maximum", 1)
                        put("description", "可选 0.0–1.0 归一化裁切框坐标（省略则居中最大正方形；非正方形会自动以中心扩展为 1:1 正方形）")
                    })
                }
            },
            required = listOf("action"),
        )
    },
    needsApproval = { raw ->
        val action = ((raw as? JsonObject)?.get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content
        action == "apply"
    },
    hostApproval = HostToolApproval("orbis:avatar:apply", "avatar-change-v1", "头像 · 更换头像"),
    execute = { raw ->
        try {
            withContext(Dispatchers.IO) {
                executeOrbisAvatarTool(backend, modelSupportsImages, raw, address)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("code", avatarErrorCode(failure))
                        put("message", address.template(avatarErrorMessage(failure)))
                        put("automatic_retry", false)
                    }.toString(),
                ),
            )
        }
    },
)

internal suspend fun executeOrbisAvatarTool(
    backend: OrbisAvatarBackend,
    modelSupportsImages: Boolean,
    raw: JsonElement,
    address: HostUserAddress = HostUserAddress(),
): List<UIMessagePart> {
    val args = raw as? JsonObject ?: error("avatar_arguments_invalid")
    fun optStr(key: String): String? {
        if (key !in args || args[key] is JsonNull) return null
        return (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: error("avatar_arguments_invalid")
    }
    fun optDouble(key: String): Double? {
        if (key !in args || args[key] is JsonNull) return null
        return (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: error("avatar_arguments_invalid")
    }
    fun parseOptionalBox(): AvatarNormalizedBox? {
        val l = optDouble("left")
        val t = optDouble("top")
        val r = optDouble("right")
        val b = optDouble("bottom")
        val provided = listOf(l, t, r, b).count { it != null }
        if (provided == 0) return null
        require(provided == 4) { "avatar_crop_invalid" }
        return AvatarNormalizedBox(l!!, t!!, r!!, b!!)
    }

    val action = optStr("action") ?: error("avatar_arguments_invalid")
    val allowedKeys = when (action) {
        "status" -> setOf("action")
        "inspect_photo" -> setOf("action", "photo_id", "image_id")
        "crop_preview" -> setOf("action", "photo_id", "image_id", "left", "top", "right", "bottom")
        "apply" -> setOf("action", "target", "preview_id", "photo_id", "image_id", "left", "top", "right", "bottom")
        else -> error("avatar_arguments_invalid")
    }
    require(args.keys.all { it in allowedKeys }) { "avatar_arguments_invalid" }

    val images = mutableListOf<UIMessagePart.Image>()
    fun attachJpeg(bytes: ByteArray?) {
        if (modelSupportsImages && bytes != null && bytes.isNotEmpty()) {
            images.add(UIMessagePart.Image(url = "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(bytes)}"))
        }
    }

    val result = buildJsonObject {
        put("ok", true)
        put("action", action)
        put("vision_supported", modelSupportsImages)
        when (action) {
            "status" -> {
                val snap = backend.readStatus(includePreviews = modelSupportsImages)
                put("assistant_name", snap.assistantName)
                put("ai_avatar", avatarDescriptorJson(snap.assistantAvatar))
                put("use_assistant_avatar", snap.useAssistantAvatar)
                put("human_nickname", snap.userNickname)
                put("human_avatar", avatarDescriptorJson(snap.customUserAvatar ?: snap.globalUserAvatar))
                put("human_avatar_scope", if (snap.customUserAvatar != null) "assistant_override" else "global_default")
                put("permissions", buildJsonObject {
                    put("allow_ai_change_self_avatar", snap.allowSelfChange)
                    put("allow_ai_change_human_avatar", snap.allowHumanChange)
                })
                if (!snap.allowSelfChange || !snap.allowHumanChange) {
                    put(
                        "quick_enable_hint",
                        "若需要人类打开未开启的换头像开关，可直接调用 orbis_offer_action(kind=\"quick_fix\", fix_kind=\"enable_ai_change_self_avatar\" 或 \"enable_ai_change_human_avatar\") 在聊天里递出一键开启卡，或 kind=\"portal\", destination_id=\"appearance_avatar\" 直达头像设置（若工具已折叠可用 orbis_tool_call 代调）。",
                    )
                }
                put("rollback_available", buildJsonObject {
                    put("ai", snap.hasPreviousAssistantAvatar)
                    put("human", snap.hasPreviousCustomUserAvatar || snap.customUserAvatar != null)
                })
                attachJpeg(snap.aiPreviewJpeg)
                attachJpeg(snap.humanPreviewJpeg)
                put("attached_preview_count", images.size)
                if (images.size == 2) {
                    put("attached_preview_order", buildJsonArray {
                        add(JsonPrimitive("ai_avatar"))
                        add(JsonPrimitive("human_avatar"))
                    })
                } else if (!modelSupportsImages) {
                    put("note", "当前模型不支持看图，已仅返回文本状态；如需视觉确认构图请切换支持图片的模型。")
                }
            }
            "inspect_photo" -> {
                val photoId = optStr("photo_id")?.takeIf { it.isNotEmpty() }
                val imageId = optStr("image_id")?.takeIf { it.isNotEmpty() }
                require((photoId != null) xor (imageId != null)) { "avatar_arguments_invalid" }
                val (resolvedImageId, rawBytes) = backend.loadPhotoWallImage(photoId, imageId)
                val grid = backend.renderInspectGrid(rawBytes)
                put("image_id", resolvedImageId)
                put("width", grid.width)
                put("height", grid.height)
                put("grid", "10x10 normalized 0.0..1.0")
                put("detected_faces", buildJsonArray {
                    grid.detectedFaces.forEachIndexed { idx, face ->
                        add(faceToJson(idx + 1, face))
                    }
                })
                attachJpeg(grid.previewJpeg)
                put("guide", if (modelSupportsImages) {
                    "坐标尺按 0.0–1.0 标注（左到右、上到下）。挑好主体区域后调用 crop_preview(image_id, left, top, right, bottom) 查看 1:1 圆形/方角裁切效果。"
                } else {
                    "当前模型不支持看图，未附带网格图；可参考 detected_faces 坐标或省略坐标居中裁切。"
                })
            }
            "crop_preview" -> {
                val photoId = optStr("photo_id")?.takeIf { it.isNotEmpty() }
                val imageId = optStr("image_id")?.takeIf { it.isNotEmpty() }
                require((photoId != null) xor (imageId != null)) { "avatar_arguments_invalid" }
                val box = parseOptionalBox()
                val (resolvedImageId, rawBytes) = backend.loadPhotoWallImage(photoId, imageId)
                val cropped = backend.cropSquare(rawBytes, box)
                val previewId = backend.savePreviewTemp(cropped.avatarJpeg)
                put("preview_id", previewId)
                put("image_id", resolvedImageId)
                put("source_width", cropped.sourceWidth)
                put("source_height", cropped.sourceHeight)
                put("crop_pixels", buildJsonObject {
                    put("left", cropped.crop.left)
                    put("top", cropped.crop.top)
                    put("size", cropped.crop.size)
                })
                put("crop_normalized", boxToJson(cropped.crop.normalized))
                put("preview_ttl_minutes", 30)
                attachJpeg(cropped.previewCardJpeg)
                put("next_step", "确认圆形与方角构图合适后，调用 action=apply 传 target（ai 或 human）与 preview_id=$previewId 正式生效；如需微调可调整 left/top/right/bottom 重新 crop_preview。")
            }
            "apply" -> {
                val target = optStr("target") ?: error("avatar_arguments_invalid")
                require(target == "ai" || target == "human") { "avatar_arguments_invalid" }
                val previewId = optStr("preview_id")?.takeIf { it.isNotEmpty() }
                val photoId = optStr("photo_id")?.takeIf { it.isNotEmpty() }
                val imageId = optStr("image_id")?.takeIf { it.isNotEmpty() }
                val box = parseOptionalBox()

                val avatarJpeg: ByteArray
                var appliedBox: AvatarNormalizedBox? = null
                if (previewId != null) {
                    require(photoId == null && imageId == null && box == null) { "avatar_arguments_invalid" }
                    avatarJpeg = backend.readPreviewTemp(previewId) ?: error("avatar_preview_expired")
                } else {
                    require((photoId != null) xor (imageId != null)) { "avatar_arguments_invalid" }
                    val (_, rawBytes) = backend.loadPhotoWallImage(photoId, imageId)
                    val cropped = backend.cropSquare(rawBytes, box)
                    avatarJpeg = cropped.avatarJpeg
                    appliedBox = cropped.crop.normalized
                }

                val applied = backend.applyAvatar(target, avatarJpeg)
                put("applied", applied.applied)
                put("target", applied.target)
                put("scope", applied.scope)
                put("use_assistant_avatar_enabled", applied.useAssistantAvatarEnabled)
                appliedBox?.let { put("crop_normalized", boxToJson(it)) }
                val cardLabel = if (target == "ai") "已生效 · AI 新头像" else "已生效 · 本助手人类专属头像"
                attachJpeg(backend.renderAppliedPreviewCard(avatarJpeg, cardLabel))
                put("message", address.template(
                    if (target == "ai") "已更换当前 AI 的头像并开启助手头像显示；人类可在外观或助手设置中一键恢复上一头像。"
                    else "已更换当前助手下的人类专属头像（不影响其他助手与全局默认头像）；人类可随时一键恢复。"
                ))
            }
        }
    }
    return listOf(UIMessagePart.Text(result.toString())) + images
}

private fun avatarDescriptorJson(avatar: Avatar): JsonObject = buildJsonObject {
    when (avatar) {
        is Avatar.Image -> {
            put("type", "image")
            put("has_image", avatar.url.isNotBlank())
        }
        is Avatar.Emoji -> {
            put("type", "emoji")
            put("emoji", avatar.content)
        }
        is Avatar.Dummy -> {
            put("type", "default_initial")
        }
    }
}

private fun boxToJson(box: AvatarNormalizedBox): JsonObject = buildJsonObject {
    put("left", round3(box.left))
    put("top", round3(box.top))
    put("right", round3(box.right))
    put("bottom", round3(box.bottom))
}

private fun faceToJson(index: Int, face: AvatarDetectedFace): JsonObject = buildJsonObject {
    put("tag", "F$index")
    put("left", round3(face.left))
    put("top", round3(face.top))
    put("right", round3(face.right))
    put("bottom", round3(face.bottom))
    put("confidence", round3(face.confidence.toDouble()))
}

private fun round3(value: Double): Double = round(value * 1000.0) / 1000.0

private fun prunePreviewDir(dir: File) {
    val files = dir.listFiles()?.filter { it.isFile } ?: return
    val cutoff = System.currentTimeMillis() - AVATAR_PREVIEW_TTL_MS
    val fresh = mutableListOf<File>()
    for (f in files) {
        if (f.lastModified() < cutoff) f.delete() else fresh.add(f)
    }
    if (fresh.size >= AVATAR_PREVIEW_MAX_FILES) {
        fresh.sortedBy { it.lastModified() }
            .take(fresh.size - AVATAR_PREVIEW_MAX_FILES + 1)
            .forEach { it.delete() }
    }
}

private fun avatarErrorCode(failure: Exception): String = when (val msg = failure.message.orEmpty()) {
    "avatar_arguments_invalid",
    "avatar_crop_invalid",
    "avatar_photo_not_found",
    "avatar_preview_expired",
    "avatar_permission_denied_self",
    "avatar_permission_denied_human",
    "avatar_assistant_missing",
    "avatar_image_invalid",
    "avatar_image_too_small",
    "avatar_save_failed",
    "space_not_found",
    "space_image_missing",
    "space_image_invalid",
    -> msg
    else -> "avatar_operation_failed"
}

private fun avatarErrorMessage(failure: Exception): String = when (avatarErrorCode(failure)) {
    "avatar_arguments_invalid" -> "头像工具参数不合法，请检查 action、target、photo_id/image_id 或 preview_id。"
    "avatar_crop_invalid" -> "裁切坐标无效：left/top/right/bottom 需全部提供且位于 0.0..1.0，宽高均不少于 0.04。"
    "avatar_photo_not_found", "space_not_found", "space_image_missing" -> "在当前助手的照片墙中找不到该照片，请先用 orbis_photo_wall list 核对 id 或 image_id。"
    "avatar_preview_expired" -> "临时裁切预览已过期或不存在，请重新调用 crop_preview 后再 apply。"
    "avatar_permission_denied_self" -> "人类尚未开启「允许 AI 更换它自己的头像」。建议直接调用 orbis_offer_action(kind=\"quick_fix\", fix_kind=\"enable_ai_change_self_avatar\") 递出一键开启卡，或 kind=\"portal\", destination_id=\"appearance_avatar\" 直达头像设置页让人类一键开启。"
    "avatar_permission_denied_human" -> "人类尚未开启「允许 AI 更换我的头像（仅当前 AI 生效）」。建议直接调用 orbis_offer_action(kind=\"quick_fix\", fix_kind=\"enable_ai_change_human_avatar\") 递出一键开启卡，或 kind=\"portal\", destination_id=\"appearance_avatar\" 直达头像设置页让人类一键开启。"
    "avatar_assistant_missing" -> "未找到当前助手配置，无法更新头像。"
    "avatar_image_invalid", "avatar_image_too_small", "space_image_invalid" -> "该照片无法解码或分辨率过小，无法制作头像。"
    "avatar_save_failed" -> "保存头像设置失败，请稍后重试。"
    else -> "头像操作失败：${failure.message ?: "未知错误"}"
}
