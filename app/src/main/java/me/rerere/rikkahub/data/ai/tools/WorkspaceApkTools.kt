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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.approvalFingerprint
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkInspectionReport
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkInspector
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkScaffold
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceApkTemplate
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File

internal const val ORBIS_WORKSPACE_APK_TOOL_NAME = "orbis_workspace_apk"
internal const val ORBIS_APK_INSTALL_CARD_MARKER = "orbis_apk_install_card_v1"

private val KNOWN_WORKSPACE_APK_ERROR_CODES = setOf(
    "apk_workspace_unbound",
    "apk_invalid_action",
    "apk_invalid_parameters",
    "apk_invalid_slug",
    "apk_invalid_app_name",
    "apk_invalid_package_name",
    "apk_reserved_package_blocked",
    "apk_invalid_template",
    "apk_invalid_permission",
    "apk_too_many_permissions",
    "apk_project_already_exists",
    "apk_path_invalid",
    "apk_extension_required",
    "apk_not_found",
    "apk_empty",
    "apk_too_large",
    "apk_zip_too_many_entries",
    "apk_manifest_missing",
    "apk_manifest_too_large",
    "apk_manifest_invalid",
    "apk_manifest_not_binary_xml",
    "apk_manifest_package_missing",
    "apk_not_install_eligible",
    "apk_note_too_long",
)

internal interface WorkspaceApkHostAdapter {
    suspend fun fileExists(relPath: String): Boolean
    suspend fun writeText(relPath: String, text: String, overwrite: Boolean)
    suspend fun resolveExistingApk(relPath: String): File
}

private class RepositoryWorkspaceApkAdapter(
    private val workspaceId: String,
    private val repository: WorkspaceRepository,
) : WorkspaceApkHostAdapter {
    override suspend fun fileExists(relPath: String): Boolean =
        runCatching { repository.resolveFile(workspaceId, WorkspaceStorageArea.FILES, relPath).exists() }
            .getOrDefault(false)

    override suspend fun writeText(relPath: String, text: String, overwrite: Boolean) {
        repository.writeText(workspaceId, relPath, text, overwrite = overwrite)
    }

    override suspend fun resolveExistingApk(relPath: String): File =
        try {
            repository.resolveFile(workspaceId, WorkspaceStorageArea.FILES, relPath)
        } catch (_: Exception) {
            throw IllegalArgumentException("apk_not_found")
        }
}

/**
 * Pure-phone lightweight APK workflow tool (#9 Phase 2):
 * - `guide`: explains the lightweight `aapt2 + javac + d8 + zipalign + apksigner` workflow (no Gradle OOM).
 * - `scaffold`: creates a clean standalone `webapp` or `native_java` project under `/workspace/apps/<slug>/`.
 * - `inspect`: parses binary `AndroidManifest.xml`, verifies signature & package denylist, classifies all permissions.
 * - `offer_install`: validates the built APK and emits a host-authenticated human-only install review card into chat.
 *
 * Security invariant: AI can NEVER silently install an APK. Only the human tapping the card triggers Android's
 * official system package installer after a fresh SHA-256 re-verification.
 */
internal fun createWorkspaceApkTool(
    owner: String,
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    stillBound: () -> Boolean,
    address: HostUserAddress = HostUserAddress(),
): Tool = createWorkspaceApkTool(
    owner = owner,
    workspaceId = workspaceId,
    adapter = RepositoryWorkspaceApkAdapter(workspaceId, workspaceRepository),
    stillBound = stillBound,
    address = address,
)

internal fun createWorkspaceApkTool(
    owner: String,
    workspaceId: String,
    adapter: WorkspaceApkHostAdapter,
    stillBound: () -> Boolean,
    address: HostUserAddress = HostUserAddress(),
): Tool = Tool(
    name = ORBIS_WORKSPACE_APK_TOOL_NAME,
    description = "在当前工作区用轻量链（aapt2+javac+d8+zipalign+apksigner，免重型Gradle）开发并审查独立 Android 小 APP。action=guide 看手机打包指南；scaffold 生成 webapp 或 native_java 项目骨架与 build_apk.sh；inspect 解析二进制 AndroidManifest 权限与签名；offer_install 经宿主机安全核验后向聊天递出人工审查安装卡（AI 绝不能静默安装，必须由人类核对权限后亲手点安装）。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("guide", "scaffold", "inspect", "offer_install").map(::JsonPrimitive)))
                })
                put("slug", buildJsonObject {
                    put("type", "string")
                    put("description", "仅 scaffold：项目目录名（2..32位小写字母/数字/-/_，如 habit_timer）")
                })
                put("app_name", buildJsonObject {
                    put("type", "string")
                    put("description", "仅 scaffold：手机桌面显示的应用名称（1..40字）")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "仅 scaffold 可选：Android 包名，默认 org.orbis.miniapp.<slug>，严禁冒充 Orbis 或系统包名")
                })
                put("template", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("webapp", "native_java").map(::JsonPrimitive)))
                    put("description", "仅 scaffold 可选：webapp（推荐，WebView 载入本地 assets/index.html）或 native_java（纯原生 Activity），默认 webapp")
                })
                put("permissions", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "仅 scaffold 可选：声明的 Android 权限列表，默认空数组（纯离线零敏感权限）")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "仅 scaffold 可选：目录已有项目时是否覆盖，默认 false；设为 true 时须人类确认")
                })
                put("apk_path", buildJsonObject {
                    put("type", "string")
                    put("description", "仅 inspect / offer_install：工作区内的 .apk 相对路径（如 apps/habit_timer/dist/habit_timer-signed.apk）")
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put("description", "仅 offer_install 可选：附给人类看的一句话说明（最多 120 字）")
                })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { input ->
        val obj = input as? JsonObject
        val action = obj?.get("action")?.jsonPrimitive?.contentOrNull
        val overwrite = (obj?.get("overwrite") as? JsonPrimitive)?.booleanOrNull == true
        action == "scaffold" && overwrite
    },
    hostApproval = HostToolApproval(
        stableId = "$ORBIS_WORKSPACE_APK_TOOL_NAME:$owner:$workspaceId",
        revision = approvalFingerprint("workspace-apk-v1\n$owner\n$workspaceId"),
        label = "工作区轻量 APK 项目覆盖",
    ),
    isApprovalCurrent = stillBound,
    execute = { input ->
        withContext(Dispatchers.IO) {
            try {
                check(stillBound()) { "apk_workspace_unbound" }
                val args = input as? JsonObject ?: error("apk_invalid_parameters")
                val action = args["action"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
                    ?: error("apk_invalid_action")
                val allowedKeys = when (action) {
                    "guide" -> setOf("action")
                    "scaffold" -> setOf("action", "slug", "app_name", "package_name", "template", "permissions", "overwrite")
                    "inspect" -> setOf("action", "apk_path")
                    "offer_install" -> setOf("action", "apk_path", "note")
                    else -> error("apk_invalid_action")
                }
                require(args.keys.all { it in allowedKeys }) { "apk_invalid_parameters" }

                val response = when (action) {
                    "guide" -> buildGuideResponse(workspaceId)
                    "scaffold" -> executeScaffold(args, adapter)
                    "inspect" -> executeInspect(args, adapter)
                    "offer_install" -> executeOfferInstall(args, owner, workspaceId, adapter)
                    else -> error("apk_invalid_action")
                }
                listOf(UIMessagePart.Text(response.toString()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                listOf(UIMessagePart.Text(workspaceApkErrorJson(e, address).toString()))
            }
        }
    },
)

private fun buildGuideResponse(workspaceId: String): JsonObject = buildJsonObject {
    put("ok", true)
    put("workspace_id", workspaceId)
    put("workflow", buildJsonArray {
        add(JsonPrimitive("1. 调用 orbis_workspace_apk(action=\"scaffold\", slug=..., app_name=..., template=\"webapp\"|\"native_java\") 生成轻量项目骨架与 build_apk.sh。"))
        add(JsonPrimitive("2. 用 workspace_write_file / workspace_edit_file 修改 assets/index.html 或 MainActivity.java 实现功能。"))
        add(JsonPrimitive("3. 用 workspace_shell 运行 bash /workspace/apps/<slug>/build_apk.sh（走 aapt2+javac+d8+zipalign+apksigner，免重型 Gradle 爆内存；缺工具时脚本会报精确安装命令）。"))
        add(JsonPrimitive("4. 打包成功后调用 orbis_workspace_apk(action=\"inspect\", apk_path=\"apps/<slug>/dist/<slug>-signed.apk\") 核对签名、包名与权限清单。"))
        add(JsonPrimitive("5. 核对无误后调用 orbis_workspace_apk(action=\"offer_install\", apk_path=...) 向聊天递出人工审查安装卡，由人类查看权限后亲手点击交由系统安装器安装。"))
    })
    put("security_rules", buildJsonArray {
        add(JsonPrimitive("AI 绝不能静默安装 APK，也无法绕过系统安装器。"))
        add(JsonPrimitive("安装包必须已签名、含 classes.dex、体积 <= 64 MiB，且严禁冒充 Orbis、Android 系统或常见核心软件包名。"))
        add(JsonPrimitive("人类点击安装卡时，宿主会重新校验文件 SHA-256 与二进制 AndroidManifest，防止篡改。"))
    })
}

private suspend fun executeScaffold(args: JsonObject, adapter: WorkspaceApkHostAdapter): JsonObject {
    val slug = args["slug"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        ?: error("apk_invalid_slug")
    val appName = args["app_name"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        ?: error("apk_invalid_app_name")
    val packageName = args["package_name"]?.let { el ->
        val p = el as? JsonPrimitive ?: error("apk_invalid_package_name")
        if (!p.isString) error("apk_invalid_package_name")
        p.contentOrNull
    }
    val templateRaw = args["template"]?.let { el ->
        val p = el as? JsonPrimitive ?: error("apk_invalid_template")
        if (!p.isString) error("apk_invalid_template")
        p.contentOrNull
    }
    val template = if (templateRaw.isNullOrBlank()) {
        WorkspaceApkTemplate.WEBAPP
    } else {
        WorkspaceApkTemplate.fromWire(templateRaw) ?: error("apk_invalid_template")
    }
    val permissions = args["permissions"]?.let { el ->
        val arr = runCatching { el.jsonArray }.getOrNull() ?: error("apk_invalid_permission")
        arr.map { item ->
            val p = item as? JsonPrimitive ?: error("apk_invalid_permission")
            if (!p.isString) error("apk_invalid_permission")
            p.content
        }
    }.orEmpty()
    val overwrite = args["overwrite"]?.let { el ->
        val p = el as? JsonPrimitive ?: error("apk_invalid_parameters")
        if (p.isString) error("apk_invalid_parameters")
        p.booleanOrNull ?: error("apk_invalid_parameters")
    } ?: false

    val (spec, project) = WorkspaceApkScaffold.validateAndBuild(
        rawSlug = slug,
        rawAppName = appName,
        rawPackageName = packageName,
        template = template,
        rawPermissions = permissions,
    )

    if (!overwrite && project.files.keys.any { adapter.fileExists(it) }) {
        error("apk_project_already_exists")
    }

    for ((relPath, content) in project.files) {
        adapter.writeText(relPath, content, overwrite = overwrite)
    }

    return buildJsonObject {
        put("ok", true)
        put("action", "scaffold")
        put("slug", spec.slug)
        put("app_name", spec.appName)
        put("package_name", spec.packageName)
        put("template", spec.template.wireName)
        put("project_dir", "/workspace/${project.projectRelDir}")
        put("build_script", "/workspace/${project.buildScriptRelPath}")
        put("expected_apk_path", project.expectedApkRelPath)
        put("files_written", JsonArray(project.files.keys.map(::JsonPrimitive)))
        put("next_step", "按需修改源码后，在 workspace_shell 执行 bash /workspace/${project.buildScriptRelPath}，再用 inspect 与 offer_install 递出安装审查卡。")
    }
}

private suspend fun executeInspect(args: JsonObject, adapter: WorkspaceApkHostAdapter): JsonObject {
    val rawPath = args["apk_path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        ?: error("apk_path_invalid")
    val relPath = WorkspaceApkInspector.normalizeApkRelativePath(rawPath)
    val apkFile = adapter.resolveExistingApk(relPath)
    val report = WorkspaceApkInspector.inspect(apkFile)
    return buildJsonObject {
        put("ok", true)
        put("action", "inspect")
        put("apk_path", relPath)
        putInspectionFields(report)
    }
}

private suspend fun executeOfferInstall(
    args: JsonObject,
    owner: String,
    workspaceId: String,
    adapter: WorkspaceApkHostAdapter,
): JsonObject {
    val rawPath = args["apk_path"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        ?: error("apk_path_invalid")
    val note = args["note"]?.let { el ->
        val p = el as? JsonPrimitive ?: error("apk_invalid_parameters")
        if (!p.isString) error("apk_invalid_parameters")
        p.content.trim()
    }.orEmpty()
    require(note.length <= 120) { "apk_note_too_long" }

    val relPath = WorkspaceApkInspector.normalizeApkRelativePath(rawPath)
    val apkFile = adapter.resolveExistingApk(relPath)
    val report = WorkspaceApkInspector.inspect(apkFile)
    if (!report.installEligible) {
        return buildJsonObject {
            put("ok", false)
            put("code", "apk_not_install_eligible")
            put("apk_path", relPath)
            put("blockers", JsonArray(report.blockers.map(::JsonPrimitive)))
            put("message", describeApkBlockers(report.blockers))
            putInspectionFields(report)
        }
    }

    return buildJsonObject {
        put("ok", true)
        put("action", "offer_install")
        put("marker", ORBIS_APK_INSTALL_CARD_MARKER)
        put("owner_assistant_id", owner)
        put("workspace_id", workspaceId)
        put("apk_path", relPath)
        if (note.isNotEmpty()) put("note", note)
        putInspectionFields(report)
        put("host_note", "已向聊天发送「独立 APK 人工审查安装卡」。须由人类核对包名与权限列表后亲手点击，再由 Android 系统安装器最终确认；AI 无法静默安装。")
    }
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putInspectionFields(report: WorkspaceApkInspectionReport) {
    put("package_name", report.packageName)
    put("app_label", report.appLabel)
    put("version_name", report.versionName)
    report.versionCode?.let { put("version_code", it) }
    report.minSdkVersion?.let { put("min_sdk", it) }
    report.targetSdkVersion?.let { put("target_sdk", it) }
    put("size_bytes", report.sizeBytes)
    put("sha256", report.sha256)
    put("has_classes_dex", report.hasClassesDex)
    put("is_signed", report.isSigned)
    put("signature_schemes", JsonArray(report.signatureSchemes.map(::JsonPrimitive)))
    put("activity_count", report.activityCount)
    put("high_risk_permission_count", report.highRiskPermissionCount)
    put("permissions", buildJsonArray {
        for (perm in report.permissions) {
            add(buildJsonObject {
                put("name", perm.name)
                put("label_zh", perm.labelZh)
                put("risk", perm.risk.wireName)
            })
        }
    })
    put("install_eligible", report.installEligible)
    put("blockers", JsonArray(report.blockers.map(::JsonPrimitive)))
}

internal fun describeApkBlockers(blockers: List<String>): String = blockers.joinToString("；") { code ->
    when (code) {
        "apk_duplicate_manifest" -> "安装包内包含多个重复的 AndroidManifest.xml（疑似审查绕过），已拦截"
        "apk_unsafe_zip_entry" -> "安装包内包含非法路径穿越条目，已拦截"
        "apk_invalid_package_name" -> "AndroidManifest 包名格式不合法"
        "apk_reserved_package_blocked" -> "禁止冒充 Orbis、Android 系统或受保护应用包名"
        "apk_missing_classes_dex" -> "安装包缺少 classes.dex，无法运行"
        "apk_unsigned" -> "安装包尚未签名（请先用 apksigner / build_apk.sh 签名）"
        else -> code
    }
}

private fun workspaceApkErrorJson(error: Exception, address: HostUserAddress): JsonObject {
    val raw = error.message.orEmpty()
    val code = when {
        raw in KNOWN_WORKSPACE_APK_ERROR_CODES -> raw
        error is java.util.zip.ZipException -> "apk_manifest_invalid"
        error is IllegalArgumentException -> "apk_invalid_parameters"
        else -> "apk_invalid_parameters"
    }
    val msg = when (code) {
        "apk_workspace_unbound" -> "当前助手未绑定可用工作区，请先绑定工作区后再构建或审查 APK。"
        "apk_invalid_action" -> "action 仅支持 guide、scaffold、inspect、offer_install。"
        "apk_invalid_slug" -> "slug 须为 2..32 位小写字母、数字、下划线或短横线，且以字母或数字开头。"
        "apk_invalid_app_name" -> "app_name 须为 1..40 字单行名称。"
        "apk_invalid_package_name" -> "package_name 须为合法的 Java/Android 包名（至少两段，如 org.orbis.miniapp.demo）。"
        "apk_reserved_package_blocked" -> "出于安全隔离，禁止使用 Orbis、Android 系统或受保护软件的保留包名。"
        "apk_invalid_template" -> "template 仅支持 webapp 或 native_java。"
        "apk_invalid_permission" -> "permissions 每项须为合法 Android 权限名（如 android.permission.INTERNET）。"
        "apk_too_many_permissions" -> "单次脚手架最多声明 16 项权限，请按最小权限原则精简。"
        "apk_project_already_exists" -> "该 slug 目录下已存在项目；如需覆盖请传 overwrite=true 并经人类确认。"
        "apk_path_invalid" -> "apk_path 须为当前工作区内的有效相对路径（禁止 .. 或工作区外路径）。"
        "apk_extension_required" -> "apk_path 必须指向 .apk 文件。"
        "apk_not_found" -> "在当前工作区未找到指定 .apk 文件，请先确认打包是否成功。"
        "apk_empty" -> "目标 .apk 为空文件。"
        "apk_too_large" -> "安装包体积超过 64 MiB 安全上限。"
        "apk_manifest_missing" -> "安装包缺少 AndroidManifest.xml，不是合法 APK。"
        "apk_manifest_not_binary_xml", "apk_manifest_invalid", "apk_manifest_package_missing" ->
            "无法解析二进制 AndroidManifest.xml，请确认该文件经 aapt2 正确编译打包。"
        "apk_note_too_long" -> "note 最多 120 字。"
        else -> "工作区 APK 工具参数不合法或文件无法读取，请核对路径与参数后重试。"
    }
    return buildJsonObject {
        put("ok", false)
        put("code", code)
        put("message", address.template(msg))
    }
}
