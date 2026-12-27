package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonNull
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.HostToolApproval
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceNativeFiles
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.java.KoinJavaComponent.getKoin

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_preview_html" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
    "workspace_request_write_access" to true,
)

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

internal suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    consultationReferenceOnly: Boolean = false,
    address: HostUserAddress = HostUserAddress(),
    htmlPreviewRenderer: (suspend (workspacePath: String, html: String, spec: me.rerere.rikkahub.data.orbis.visual.HtmlRenderPreviewSpec) -> List<UIMessagePart>)? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val approvalOverrides = workspaceRepository.getById(workspaceId)?.toolApprovalOverrides().orEmpty()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)

    val shellCwd = cwd?.removePrefix("/workspace/")?.removePrefix("/workspace")

    return buildList {
        add(createReadFileTool(workspaceId, ::needsApproval, workspaceRepository, consultationReferenceOnly))
        if (!consultationReferenceOnly && htmlPreviewRenderer != null) {
            add(createWorkspacePreviewHtmlTool(workspaceId, ::needsApproval, workspaceRepository, htmlPreviewRenderer))
        }
        add(createWriteFileTool(workspaceId, ::needsApproval, workspaceRepository))
        add(createEditFileTool(workspaceId, ::needsApproval, workspaceRepository))
        add(createShellTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd, address))
        add(createRequestedWriteTool(workspaceId, workspaceRepository))
    }.map { tool ->
        tool.copy(hostApproval = HostToolApproval(
            stableId = "workspace:$workspaceId:${tool.name}",
            revision = approvalFingerprint("workspace-v2-native\n$workspaceId\n${tool.parameters()}\n${approvalOverrides.toSortedMap()}"),
            label = "工作区 · ${tool.name}",
        ), execute = { arguments ->
            val live = workspaceRepository.getById(workspaceId)
            check(live != null && live.toolApprovalOverrides() == approvalOverrides) {
                "工作区或审批配置已变化，请重新发起工具调用。"
            }
            try { tool.execute(arguments) } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // No implicit retry. A file write may have committed before a receipt failed.
                val code = workspaceFailureCode(tool.name, failure)
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("status", "failed")
                    put("reason_code", code)
                    put("execution_performed", workspaceFailureExecutionPerformed(code)?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: JsonNull)
                    put("message", workspaceFailureHint(code, address))
                }.toString()))
            }
        })
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun createRequestedWriteTool(workspaceId: String, repository: WorkspaceRepository) = Tool(
    name = "workspace_request_write_access",
    description = "申请并执行本次文件修改：人类在聊天中同意后写入指定文件，包括默认只读的/upload副本。operation=write用text写入；operation=edit用old_text/new_text替换。使用真实绝对路径；技能路径可用orbis_skill_register(list)查询。",
    parameters = { InputSchema.Obj(buildJsonObject {
        putPathProperty(required = true)
        put("operation", buildJsonObject { put("type", "string"); put("description", "write 或 edit") })
        for (key in listOf("text", "old_text", "new_text", "reason")) {
            put(key, buildJsonObject { put("type", "string") })
        }
        put("overwrite", buildJsonObject { put("type", "boolean") })
        put("replace_all", buildJsonObject { put("type", "boolean") })
    }, required = listOf("path", "operation")) },
    needsApproval = { true },
    execute = { arguments ->
        val values = arguments.jsonObject
        val path = values.absolutePath("path")
        val result = when (values.string("operation")) {
            "write" -> {
                val text = requireNotNull(values.string("text")) { "workspace_write_text_required" }
                val overwrite = values.string("overwrite")?.toBooleanStrictOrNull() ?: true
                repository.writeApprovedNativeText(workspaceId, path, text, overwrite).toJson()
            }
            "edit" -> {
                val old = requireNotNull(values.string("old_text")) { "workspace_edit_old_text_required" }
                val new = requireNotNull(values.string("new_text")) { "workspace_edit_new_text_required" }
                require(old.isNotEmpty()) { "workspace_edit_old_text_required" }
                val all = values.string("replace_all")?.toBooleanStrictOrNull() ?: false
                var replacements = 0
                val changed = repository.updateApprovedNativeText(workspaceId, path) { original ->
                    replaceText(original, old, new, all).also { replacements = it.replacements }.updated
                }
                buildJsonObject {
                    put("path", path); put("replacements", replacements)
                    put("sizeBytes", changed.stat.size); put("updatedAt", changed.stat.updatedAt)
                }
            }
            else -> error("operation可选write或edit")
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("ok", true); put("permission_scope", "this_file_change")
            put("result", result)
        }.toString()))
    },
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createWorkspacePreviewHtmlTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    renderer: suspend (workspacePath: String, html: String, spec: me.rerere.rikkahub.data.orbis.visual.HtmlRenderPreviewSpec) -> List<UIMessagePart>,
) = Tool(
    name = "workspace_preview_html",
    concurrencySafe = true,
    description = "离线沙盒渲染 /workspace 下的本地 .html/.htm 文件并截屏，同时返回页面宽高、横向溢出与 JS 控制台报错（只读禁网，支持同工作区内的相对路径 .ttf/.otf/.woff/.woff2 字体、CSS、JS 与图片，适合检验字形试打页与移动端排版）。支持 mode=viewport|full_page、scroll_y、page、viewport_width_dp(280..480) 与最多8步安全交互 actions（click/input/wait_ms）。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.JsonArray(listOf("viewport", "full_page").map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    put("description", "viewport=单屏（默认），full_page=整页拼接（最多4屏）")
                })
                put("scroll_y", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 20000); put("description", "可选垂直滚动CSS像素") })
                put("page", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 20); put("description", "可选屏号(0..20)") })
                put("viewport_width_dp", buildJsonObject { put("type", "integer"); put("minimum", 280); put("maximum", 480); put("description", "模拟手机宽度dp，默认360") })
                put("viewport_height_dp", buildJsonObject { put("type", "integer"); put("minimum", 360); put("maximum", 800); put("description", "模拟视口高度dp，默认760") })
                put("actions", buildJsonObject {
                    put("type", "array")
                    put("description", "可选最多8步安全交互步骤，按顺序执行后再截屏（每步严格按下列键名）：{\"type\":\"input\",\"selector\":\"#id\",\"value\":\"文字\"} / {\"type\":\"click\",\"selector\":\"#btn\"} / {\"type\":\"wait_ms\",\"ms\":200}（wait_ms单步0..1500、总计<=3000）")
                    put("items", buildJsonObject { put("type", "object") })
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval("workspace_preview_html") },
    execute = { raw ->
        try {
            val obj = raw.jsonObject
            val allowedKeys = setOf("path", "mode", "scroll_y", "page", "viewport_width_dp", "viewport_height_dp", "actions")
            require(obj.keys.all { it in allowedKeys }) { "preview_invalid_parameters" }
            val rawPath = obj.absolutePath("path")
            val path = me.rerere.rikkahub.data.orbis.visual.WorkspaceHtmlAssetPolicy.validateWorkspaceHtmlPath(rawPath)
            val spec = me.rerere.rikkahub.data.orbis.visual.parseHtmlRenderPreviewSpec(obj)
            val bytes = workspaceRepository.readNativeBytes(
                workspaceId,
                path,
                maxBytes = me.rerere.rikkahub.data.orbis.visual.HTML_PREVIEW_MAX_WORKSPACE_HTML_BYTES,
            )
            require(bytes.size <= me.rerere.rikkahub.data.orbis.visual.HTML_PREVIEW_MAX_WORKSPACE_HTML_BYTES) {
                "workspace_html_too_large"
            }
            renderer(path, bytes.toString(Charsets.UTF_8), spec)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            formatWorkspaceHtmlPreviewFailure(error)
        }
    },
)

internal fun formatWorkspaceHtmlPreviewFailure(error: Exception): List<UIMessagePart> {
    val code = error.message?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{1,63}")) } ?: "workspace_html_preview_failed"
    val msg = when (code) {
        "visual_renderer_timeout" -> "离屏 HTML 渲染超时，未中断对话；可减少页面脚本耗时或改用 viewport 模式重试。"
        "workspace_html_path_invalid" -> "路径必须位于 /workspace/ 内且不能包含 .. 或控制字符。"
        "workspace_html_extension_invalid" -> "仅支持预览 .html 或 .htm 文件。"
        "workspace_html_too_large" -> "HTML 文件超过 2 MiB 预览上限。"
        "preview_invalid_parameters" -> "预览参数无效，请检查 mode、viewport 尺寸或 actions 格式。"
        else -> "HTML 离线预览失败（$code），未中断对话。"
    }
    return listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("ok", false)
                put("code", code)
                put("message", msg)
            }.toString(),
        ),
    )
}

private fun createReadFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    consultationReferenceOnly: Boolean,
) = Tool(
    name = "workspace_read_file",
    concurrencySafe = true,
    description = if (consultationReferenceOnly) "读取 /workspace/orbis-reference-v02/ 中的 UTF-8 参考章节，需 Android 10 或更新版本。支持该目录下以 ASCII 命名的 .md/.txt 文件，单个文件最多 16 KiB。" else """
        用应用内原生文件接口读取文件；工作区文件路径为 /workspace。
        UTF-8 文本按字节分块返回，默认 65536、最多 262144 字节。
        使用 next_offset_bytes 和 file_revision 续读，偏移须在 UTF-8 字符边界。
        文本块中的 JSON 可在完整读取后拼接解析。图片整张读取，最多 8 MiB。
        支持 UTF-8 文本和 png、jpg、jpeg、gif、webp、bmp、svg、heic、heif、avif、ico 图片。
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                if (!consultationReferenceOnly) {
                    put("offset_bytes", buildJsonObject { put("type", "integer"); put("description", "从0开始的字节偏移，默认0；续读使用上次返回的 next_offset_bytes。") })
                    put("max_bytes", buildJsonObject { put("type", "integer"); put("description", "文本块字节上限，范围4..262144，默认65536；为保持 UTF-8 完整字符，实际返回可少于该值。") })
                    put("file_revision", buildJsonObject { put("type", "string"); put("description", "上一个文本块的文件版本标记，用于按同一版本续读。") })
                }
            },
            required = listOf("path"),
        )
    },
    needsApproval = { needsApproval("workspace_read_file") },
    execute = {
        if (consultationReferenceOnly) {
            listOf(UIMessagePart.Text(workspaceRepository.readConsultationReference(workspaceId, it)))
        } else {
            val path = it.jsonObject.absolutePath("path")
            if (path.isImagePath()) {
                require(it.jsonObject.keys.none { key -> key in setOf("offset_bytes", "max_bytes", "file_revision") }) { "workspace_image_chunk_unsupported" }
                workspaceRepository.readImageInRootfs(workspaceId, path)
            } else {
                val offset = it.jsonObject.boundedLong("offset_bytes", 0, 0, Long.MAX_VALUE)
                val max = it.jsonObject.boundedLong("max_bytes", WorkspaceNativeFiles.DEFAULT_CHUNK_BYTES.toLong(), 4, WorkspaceNativeFiles.MAX_CHUNK_BYTES.toLong())
                val chunk = workspaceRepository.readNativeChunk(workspaceId, path, offset, max.toInt(), it.jsonObject.string("file_revision"))
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path)
                            put("text", chunk.text)
                            put("offset_bytes", chunk.offsetBytes)
                            put("bytes_read", chunk.nextOffsetBytes - chunk.offsetBytes)
                            put("next_offset_bytes", chunk.nextOffsetBytes)
                            put("total_bytes", chunk.totalBytes)
                            put("eof", chunk.eof)
                            put("file_revision", chunk.revision)
                            put("encoding", "utf-8")
                        }.toString()
                    )
                )
            }
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = """
        创建或覆盖单独的 MD、TXT、HTML、JSON 等 UTF-8 文本文件。
        path 填 /workspace/文件名.扩展名，text 填文件全文，最多 8 MiB。
        成功后，聊天会显示文件卡片，点击即可导出保存或分享。
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "要写入的 UTF-8 文本内容")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "是否覆盖现有文件，默认 true。")
                })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { needsApproval("workspace_write_file") || it.pathOutsideWritableRoots("path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val text = params.string("text") ?: error("workspace_write_text_required")
        val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, text, overwrite)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createEditFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        用应用内原生文件接口原子修改 UTF-8 文本文件，最多 8 MiB。
        工作区文件路径为 /workspace。
        提供 old_text 和 new_text；默认替换唯一匹配处，replace_all=true 时替换全部匹配。
        精确匹配失败时，会自动尝试容忍空白差异的逐行匹配。
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "待替换的原文")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "替换后的文本")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "是否替换全部匹配，默认 false。")
                })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    needsApproval = { needsApproval("workspace_edit_file") || it.pathOutsideWritableRoots("path") },
    execute = {
        val params = it.jsonObject
        val path = params.absolutePath("path")
        val oldText = params.string("old_text") ?: error("workspace_edit_old_text_required")
        val newText = params.string("new_text") ?: error("workspace_edit_new_text_required")
        val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        require(oldText.isNotEmpty()) { "workspace_edit_old_text_required" }

        var replacement: ReplaceTextResult? = null
        val update = workspaceRepository.updateNativeText(workspaceId, path) { original ->
            replaceText(original, oldText, newText, replaceAll).also { replacement = it }.updated
        }
        val result = checkNotNull(replacement)
        val entry = WorkspaceFileEntry(path, path.substringAfterLast('/'), false, update.stat.size, update.stat.updatedAt)
        val diff = generateUnifiedDiff(update.before, update.after, entry.path)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", result.replacements)
                    if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private fun createShellTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    address: HostUserAddress = HostUserAddress(),
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append("在当前助手绑定的工作区 Rootfs 中执行 Shell 命令；工作区文件挂载在 /workspace。 ")
        append("cwd 使用相对工作区文件根目录的路径。 ")
        if (!defaultCwd.isNullOrBlank()) {
            append("默认 '$defaultCwd'。 ")
        }
        append("需先安装并准备好 Rootfs。")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "要执行的 Shell 命令")
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (!defaultCwd.isNullOrBlank()) {
                            "相对工作区文件根目录的工作路径，默认 '$defaultCwd'。"
                        } else {
                            "相对工作区文件根目录的工作路径，默认根目录。"
                        }
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "命令超时秒数，默认30，最多 $SHELL_TIMEOUT_MAX_SECONDS。"
                    )
                })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval("workspace_shell") },
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("请提供 command。")
        val cwd = (params.string("cwd") ?: defaultCwd.orEmpty())
            .removePrefix("/workspace/").removePrefix("/workspace")
        val timeoutMillis = params.string("timeout")?.toLongOrNull()
            ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
            ?.times(1_000L)
            ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
        if (workspaceRepository.getById(workspaceId)?.shellStatus != WorkspaceShellStatus.READY.name) {
            return@Tool listOf(UIMessagePart.Text(workspaceShellUnavailable("请先安装并准备好 Rootfs。", false, address)))
        }
        val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("exitCode", result.exitCode)
                    put("stdout", result.stdout)
                    put("stderr", result.stderr)
                    put("timedOut", result.timedOut)
                    if (result.truncated) put("truncated", true)
                    if (result.capabilityError != null) {
                        put("status", "failed")
                        put("reason_code", "workspace_shell_unavailable")
                        put("capability_code", result.capabilityError)
                        put("execution_performed", JsonNull)
                        put("message", "当前环境无法运行工作区 Linux 命令；文件工具仍可独立使用。")
                    }
                }.toString()
            )
        )
    },
)

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private fun kotlinx.serialization.json.JsonObject.boundedLong(name: String, default: Long, min: Long, max: Long): Long =
    if (!containsKey(name)) default else requireNotNull(string(name)?.toLongOrNull()?.takeIf { it in min..max }) { "workspace_invalid_byte_range" }

private fun workspaceShellUnavailable(message: String, performed: Boolean, address: HostUserAddress = HostUserAddress()): String = buildJsonObject {
    put("status", "failed"); put("reason_code", "workspace_shell_unavailable")
    put("execution_performed", performed)
    put("message", "$message. Use native file tools; no host shell fallback.")
    put("next_step", "先调用 orbis_configure(action=workspace_status) 核对当前助手的工作区；缺Rootfs时请${address.human}点右下角北斗导航 → 工具娱乐 → 工作区 → 对应工作区 → 安装 Rootfs。等待Shell状态为就绪。按需查orbis_help guide/workspace_setup，不要尝试宿主shell。")
}.toString()

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readNativeBytes(workspaceId, path)

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private suspend fun WorkspaceRepository.writeTextInRootfs(
    workspaceId: String,
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry = writeNativeText(workspaceId, path, text, overwrite)

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val path = string(name)?.replace('\\', '/')?.trim() ?: error("$name is required")
    require(path.isNotBlank()) { "$name is required" }
    require(path.startsWith("/")) { "$name must be an absolute path inside Rootfs" }
    require(!path.contains('\u0000')) { "$name contains invalid character" }
    return path
}

// 免强制审批的可写安全区: 工作区文件目录, 以及临时目录 /tmp
private val WRITABLE_ROOT_PREFIXES = listOf("/workspace", "/tmp")

private fun kotlinx.serialization.json.JsonElement.pathOutsideWritableRoots(name: String): Boolean =
    runCatching {
        jsonObject.absolutePath(name).isOutsideWritableRoots()
    }.getOrDefault(true)

internal fun String.isOutsideWritableRoots(): Boolean {
    // A prefix check must not treat /workspace/../etc as a workspace write.
    // Be conservative rather than resolving paths through a possibly changed symlink.
    if (!startsWith('/') || split('/').any { it == ".." } || contains('\\') || contains('\u0000')) return true
    val normalized = trimEnd('/').ifBlank { "/" }
    return WRITABLE_ROOT_PREFIXES.none { prefix ->
        normalized == prefix || normalized.startsWith("$prefix/")
    }
}

private fun JsonObjectBuilder.putPathProperty(required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use /workspace for the workspace files area."
            } else {
                "Optional absolute path inside Rootfs. Use /workspace for the workspace files area."
            }
        )
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
