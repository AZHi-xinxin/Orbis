package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint
import me.rerere.rikkahub.data.orbis.workspace.AssistantSafWorkspaceGrants
import me.rerere.rikkahub.data.orbis.workspace.SafGrantLevel
import me.rerere.rikkahub.data.orbis.workspace.SafTreeAccess
import me.rerere.rikkahub.data.orbis.workspace.SafWorkspacePolicy

private val KNOWN_SAF_ERROR_CODES = setOf(
    "saf_assistant_unavailable",
    "saf_invalid_action",
    "saf_invalid_parameters",
    "saf_invalid_grant_id",
    "saf_grant_not_found",
    "saf_grant_revision_changed",
    "saf_permission_revoked",
    "saf_write_requires_l2",
    "saf_write_permission_missing",
    "saf_path_required",
    "saf_path_invalid",
    "saf_not_found",
    "saf_not_a_directory",
    "saf_is_directory",
    "saf_file_exists",
    "saf_file_too_large",
    "saf_file_unreadable",
    "saf_directory_unreadable",
    "saf_write_failed",
    "saf_ambiguous_name",
    "saf_invalid_byte_range",
    "saf_write_text_required",
    "saf_edit_old_text_required",
    "saf_edit_new_text_required",
    "saf_edit_not_found",
)

private fun SafGrantLevel.wireName(): String = when (this) {
    SafGrantLevel.L1_READ_ONLY -> "L1_read_only"
    SafGrantLevel.L2_READ_WRITE -> "L2_read_write"
}

/**
 * Private in-process host bridge for per-assistant L1/L2 SAF folder access (#9 Phase 1).
 *
 * - Isolated strictly to [owner]'s own persisted grants.
 * - Never exposes raw Android `content://` URIs to the model.
 * - Re-verifies live grant level & OS persisted URI permission on EVERY invocation.
 * - L2 write/edit always requires human tool approval.
 */
internal fun createWorkspaceSafTool(
    owner: String,
    grants: AssistantSafWorkspaceGrants,
    access: SafTreeAccess,
    assistantStillValid: () -> Boolean,
    address: HostUserAddress = HostUserAddress(),
): Tool {
    val initialRevision = grants.revisionToken()
    return Tool(
        name = "orbis_workspace_saf",
        description = "通过应用内私有宿主桥访问当前助手已获人类单独授权的手机外部目录（SAF 权限闸门）。list_grants 查询已授权目录与权限级别（L1_read_only 仅只读 / L2_read_write 可读写）；list 列出子目录；read 分块读取 UTF-8 文本；write/edit 需该目录已由人类显式升级为 L2 读写且走工具确认。仅使用相对路径与 grant_id，撤销授权立即生效。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf("list_grants", "list", "read", "write", "edit").map(::JsonPrimitive)))
                    })
                    put("grant_id", buildJsonObject {
                        put("type", "string")
                        put("description", "list_grants 返回的目录授权 ID（saf_ 开头）")
                    })
                    put("path", buildJsonObject {
                        put("type", "string")
                        put("description", "相对该授权目录的路径（不含前导 / 或 ..；list 留空表示目录根）")
                    })
                    put("offset_bytes", buildJsonObject {
                        put("type", "integer")
                        put("description", "仅 read：起始字节偏移，默认 0")
                    })
                    put("max_bytes", buildJsonObject {
                        put("type", "integer")
                        put("description", "仅 read：单次读取字节上限（4..262144，默认 65536）")
                    })
                    put("text", buildJsonObject {
                        put("type", "string")
                        put("description", "仅 write：要写入的 UTF-8 文本（最多 2 MiB）")
                    })
                    put("overwrite", buildJsonObject {
                        put("type", "boolean")
                        put("description", "仅 write：文件已存在时是否覆盖，默认 true")
                    })
                    put("old_text", buildJsonObject {
                        put("type", "string")
                        put("description", "仅 edit：待替换的原文")
                    })
                    put("new_text", buildJsonObject {
                        put("type", "string")
                        put("description", "仅 edit：替换后的文本")
                    })
                    put("replace_all", buildJsonObject {
                        put("type", "boolean")
                        put("description", "仅 edit：是否替换全部匹配，默认 false")
                    })
                },
                required = listOf("action"),
            )
        },
        needsApproval = { input ->
            val action = (input as? JsonObject)?.get("action")?.jsonPrimitive?.contentOrNull
            action in setOf("write", "edit")
        },
        hostApproval = HostToolApproval(
            stableId = "orbis_workspace_saf:$owner",
            revision = approvalFingerprint("saf-v1\n$owner\n$initialRevision"),
            label = "外部目录授权（SAF）",
        ),
        isApprovalCurrent = {
            assistantStillValid() &&
                grants.list().isNotEmpty() &&
                grants.revisionToken() == initialRevision
        },
        execute = { input ->
            withContext(Dispatchers.IO) {
                try {
                    check(assistantStillValid()) { "saf_assistant_unavailable" }
                    check(grants.revisionToken() == initialRevision) { "saf_grant_revision_changed" }
                    val args = input as? JsonObject ?: error("saf_invalid_parameters")
                    val action = args["action"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                        ?: error("saf_invalid_action")
                    val allowedKeys = when (action) {
                        "list_grants" -> setOf("action")
                        "list" -> setOf("action", "grant_id", "path")
                        "read" -> setOf("action", "grant_id", "path", "offset_bytes", "max_bytes")
                        "write" -> setOf("action", "grant_id", "path", "text", "overwrite")
                        "edit" -> setOf("action", "grant_id", "path", "old_text", "new_text", "replace_all")
                        else -> error("saf_invalid_action")
                    }
                    require(args.keys.all { it in allowedKeys }) { "saf_invalid_parameters" }

                    fun requireGrant(requireWrite: Boolean) = run {
                        val rawId = args["grant_id"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                            ?: error("saf_invalid_grant_id")
                        val grantId = SafWorkspacePolicy.requireValidGrantId(rawId)
                        val grant = grants.find(grantId) ?: error("saf_grant_not_found")
                        if (requireWrite) {
                            check(grant.level == SafGrantLevel.L2_READ_WRITE) { "saf_write_requires_l2" }
                        }
                        check(access.verifyPermission(grant.treeUri, requireWrite = requireWrite)) {
                            if (requireWrite) "saf_write_permission_missing" else "saf_permission_revoked"
                        }
                        grant
                    }

                    val data = when (action) {
                        "list_grants" -> buildJsonObject {
                            put("grants", buildJsonArray {
                                for (g in grants.list()) {
                                    add(buildJsonObject {
                                        put("grant_id", g.id)
                                        put("label", g.displayName)
                                        put("level", g.level.wireName())
                                        put("read_permission_active", access.verifyPermission(g.treeUri, requireWrite = false))
                                        put("write_permission_active", g.level == SafGrantLevel.L2_READ_WRITE && access.verifyPermission(g.treeUri, requireWrite = true))
                                        put("granted_at", g.grantedAt)
                                    })
                                }
                            })
                        }
                        "list" -> {
                            val grant = requireGrant(requireWrite = false)
                            val segments = SafWorkspacePolicy.normalizeRelativePath(
                                args["path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull,
                                allowRoot = true,
                            )
                            val (entries, truncated) = access.list(grant.treeUri, segments)
                            buildJsonObject {
                                put("grant_id", grant.id)
                                put("label", grant.displayName)
                                put("level", grant.level.wireName())
                                put("path", segments.joinToString("/"))
                                put("truncated", truncated)
                                put("entries", buildJsonArray {
                                    for (entry in entries) {
                                        add(buildJsonObject {
                                            put("name", entry.name)
                                            put("path", entry.relativePath)
                                            put("is_dir", entry.isDirectory)
                                            if (entry.sizeBytes != null) put("size_bytes", entry.sizeBytes)
                                            put("mime_type", entry.mimeType)
                                            if (entry.lastModified != null) put("last_modified", entry.lastModified)
                                        })
                                    }
                                })
                            }
                        }
                        "read" -> {
                            val grant = requireGrant(requireWrite = false)
                            val segments = SafWorkspacePolicy.normalizeRelativePath(
                                args["path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull,
                                allowRoot = false,
                            )
                            val offset = args["offset_bytes"]?.jsonPrimitive?.longOrNull ?: 0L
                            val maxBytes = args["max_bytes"]?.jsonPrimitive?.intOrNull ?: SafWorkspacePolicy.DEFAULT_READ_BYTES
                            val chunk = access.readTextChunk(grant.treeUri, segments, offset, maxBytes)
                            buildJsonObject {
                                put("grant_id", grant.id)
                                put("path", chunk.relativePath)
                                put("text", chunk.text)
                                put("offset_bytes", chunk.offsetBytes)
                                put("bytes_read", chunk.bytesRead)
                                put("next_offset_bytes", chunk.nextOffsetBytes)
                                put("total_bytes", chunk.totalBytes)
                                put("eof", chunk.eof)
                                put("encoding", "utf-8")
                            }
                        }
                        "write" -> {
                            val grant = requireGrant(requireWrite = true)
                            val segments = SafWorkspacePolicy.normalizeRelativePath(
                                args["path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull,
                                allowRoot = false,
                            )
                            val text = args["text"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                                ?: error("saf_write_text_required")
                            val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true
                            val receipt = access.writeText(
                                treeUri = grant.treeUri,
                                segments = segments,
                                text = text,
                                overwrite = overwrite,
                                executeMutation = { writeBlock ->
                                    grants.withWriteMutationGuard(
                                        verifyStillAllowed = {
                                            check(assistantStillValid()) { "saf_assistant_unavailable" }
                                            check(grants.revisionToken() == initialRevision) { "saf_grant_revision_changed" }
                                            val liveGrant = grants.find(grant.id) ?: error("saf_grant_not_found")
                                            check(liveGrant.level == SafGrantLevel.L2_READ_WRITE) { "saf_write_requires_l2" }
                                            check(access.verifyPermission(liveGrant.treeUri, requireWrite = true)) { "saf_write_permission_missing" }
                                        },
                                        block = writeBlock,
                                    )
                                },
                            )
                            buildJsonObject {
                                put("grant_id", grant.id)
                                put("path", receipt.relativePath)
                                put("size_bytes", receipt.sizeBytes)
                                put("created", receipt.created)
                                put("level", grant.level.wireName())
                            }
                        }
                        "edit" -> {
                            val grant = requireGrant(requireWrite = true)
                            val segments = SafWorkspacePolicy.normalizeRelativePath(
                                args["path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull,
                                allowRoot = false,
                            )
                            val oldText = args["old_text"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                                ?.takeIf { it.isNotEmpty() } ?: error("saf_edit_old_text_required")
                            val newText = args["new_text"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                                ?: error("saf_edit_new_text_required")
                            val replaceAll = args["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
                            val (receipt, replacements) = access.editText(
                                treeUri = grant.treeUri,
                                segments = segments,
                                oldText = oldText,
                                newText = newText,
                                replaceAll = replaceAll,
                                executeMutation = { writeBlock ->
                                    grants.withWriteMutationGuard(
                                        verifyStillAllowed = {
                                            check(assistantStillValid()) { "saf_assistant_unavailable" }
                                            check(grants.revisionToken() == initialRevision) { "saf_grant_revision_changed" }
                                            val liveGrant = grants.find(grant.id) ?: error("saf_grant_not_found")
                                            check(liveGrant.level == SafGrantLevel.L2_READ_WRITE) { "saf_write_requires_l2" }
                                            check(access.verifyPermission(liveGrant.treeUri, requireWrite = true)) { "saf_write_permission_missing" }
                                        },
                                        block = writeBlock,
                                    )
                                },
                            ) { original, old, replacement, all ->
                                val res = runCatching { replaceText(original, old, replacement, all) }
                                    .getOrElse { error("saf_edit_not_found") }
                                res.updated to res.replacements
                            }
                            buildJsonObject {
                                put("grant_id", grant.id)
                                put("path", receipt.relativePath)
                                put("replacements", replacements)
                                put("size_bytes", receipt.sizeBytes)
                                put("level", grant.level.wireName())
                            }
                        }
                        else -> error("saf_invalid_action")
                    }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("data", data)
                    }.toString()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val code = e.message?.takeIf { it in KNOWN_SAF_ERROR_CODES } ?: "saf_operation_failed"
                    val hint = when (code) {
                        "saf_write_requires_l2" -> address.template("该外部目录当前为 L1 只读权限；如需写入，请人类到工作区页将该目录升至 L2 读写。")
                        "saf_grant_revision_changed" -> "外部目录授权列表或权限档位刚刚变更，旧审批已失效，请重新发起调用。"
                        "saf_grant_not_found", "saf_permission_revoked" -> address.template("该目录授权已撤销或失效，请人类在工作区页重新授权。")
                        "saf_path_invalid" -> "path 必须是授权目录内的相对路径，不能含前导 /、反斜杠或 ..。"
                        else -> "请核对 grant_id、相对路径和当前目录权限级别。"
                    }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", false)
                        put("code", code)
                        put("message", hint)
                    }.toString()))
                }
            }
        },
    )
}
