package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.OrbisGatewayThreadControl
import me.rerere.ai.util.OrbisGatewayThreadState
import me.rerere.ai.util.orbisThreadRecoveryCustomizationsSafe
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.orbis.FreshHumanRecoveryStatus
import me.rerere.rikkahub.data.orbis.GatewayConflictSnapshot

private const val MOVE_BUILT_IN = "也可以用原助手新建聊天，请助手把内置哨兵迁到新窗口。"

/** Only an absent conflict is eligible for ordinary recovery. */
internal sealed interface GatewayReviewCheck {
    data object NoConflict : GatewayReviewCheck

    enum class Blocked(val message: String) : GatewayReviewCheck {
        WINDOW("找不到原会话，请检查哨兵绑定的窗口。" + MOVE_BUILT_IN),
        ASSISTANT("找不到原助手，请先核对这个窗口的助手设置。"),
        OWNER("旧连接的助手归属与当前窗口不一致，请回原助手的窗口核对。" + MOVE_BUILT_IN),
        LEGACY("旧版记录的首条连接与现有配置不匹配，请先核对原模型和网关配置。" + MOVE_BUILT_IN),
        ASSISTANT_OPTIONS("助手的自定义请求头或请求体影响连接核对，请检查原助手的请求设置。" + MOVE_BUILT_IN),
        MODEL_OPTIONS("模型的自定义请求头或请求体影响连接核对，请检查原模型的请求设置。" + MOVE_BUILT_IN),
        MODEL("找不到当前模型，请检查助手选用的模型。" + MOVE_BUILT_IN),
        ROUTE("当前连接无法核对，请检查模型服务是否启用、网关地址和密钥配置。" + MOVE_BUILT_IN),
    }
}

/** Keep providers inside the service. The settings panel only receives check. */
internal class GatewayReviewResolution(
    val check: GatewayReviewCheck,
    val routes: Map<String, ReviewRoute> = emptyMap(),
)

/** Ephemeral. A change of owner, route, record generation or displayed labels invalidates the dialog. */
internal data class GatewayConflictReview(
    val conversationId: Uuid,
    val assistantId: Uuid,
    val snapshot: GatewayConflictSnapshot,
    val current: String,
    val known: Set<String>,
    val rows: List<String>,
) : GatewayReviewCheck {
    fun fullyChecked(checked: Set<Int>) = rows.isNotEmpty() && checked == rows.indices.toSet()
    override fun toString() = "GatewayConflictReview(redacted)"
}

private fun gatewayReviewBlock(
    snapshot: GatewayConflictSnapshot,
    assistantId: Uuid,
    known: Set<String>,
    corroboratedLegacyOwner: Boolean = false,
): GatewayReviewCheck.Blocked? {
    val owner = "owner_" + assistantId.toString().replace("-", "")
    // Older stores have no separate owner. Match their original digest (which includes assistant ID),
    // or accept a matching durable first-write-wins fresh-human owner record for the same conversation.
    return when (snapshot.owner) {
        owner -> null
        null, "prior_$owner" ->
            if (snapshot.fingerprints.first() in known || corroboratedLegacyOwner) null
            else GatewayReviewCheck.Blocked.LEGACY
        else -> GatewayReviewCheck.Blocked.OWNER
    }
}

internal fun gatewayReviewRows(
    snapshot: GatewayConflictSnapshot,
    assistantId: Uuid,
    labels: Map<String, String>,
    current: String,
    corroboratedLegacyOwner: Boolean = false,
): List<String> {
    if (gatewayReviewBlock(snapshot, assistantId, labels.keys, corroboratedLegacyOwner) != null) return emptyList()
    return buildList {
        snapshot.fingerprints.forEachIndexed { i, fp ->
            val name = labels[fp] ?: "原配置已变更或移除，请自行核实"
            add("连接 ${i + 1} · " + name + if (fp == current) "（当前）" else "")
        }
        if (snapshot.legacyRemainder) add("旧版另有连接未保留明细，请逐条核实其余旧连接均已结束")
    }
}

internal class ReviewRoute(val provider: ProviderSetting, val model: Model) {
    fun label(): String = listOf(provider.name, model.displayName.ifBlank { model.modelId })
        .map { s -> s.filterNot(Char::isISOControl).trim().take(48) }.filter { it.isNotBlank() }
        .joinToString(" · ").ifBlank { "已保存的连接" }
}

/** Only probe a stored route that exactly matches a still enabled local configuration. */
internal fun resolveGatewayReview(
    snapshot: GatewayConflictSnapshot?,
    assistantId: Uuid?,
    settings: Settings,
    freshHumanStatus: FreshHumanRecoveryStatus = FreshHumanRecoveryStatus.NONE,
): GatewayReviewResolution {
    if (snapshot == null) return GatewayReviewResolution(GatewayReviewCheck.NoConflict)
    if (assistantId == null) return GatewayReviewResolution(GatewayReviewCheck.Blocked.WINDOW)
    if (freshHumanStatus == FreshHumanRecoveryStatus.OWNER_CHANGED) {
        return GatewayReviewResolution(GatewayReviewCheck.Blocked.OWNER)
    }
    val corroboratedLegacyOwner = freshHumanStatus == FreshHumanRecoveryStatus.ACTIVE ||
        freshHumanStatus == FreshHumanRecoveryStatus.DETACHED
    val assistant = settings.getAssistantById(assistantId)
        ?: return GatewayReviewResolution(GatewayReviewCheck.Blocked.ASSISTANT)
    if (!orbisThreadRecoveryCustomizationsSafe(assistant.customHeaders, assistant.customBodies))
        return GatewayReviewResolution(GatewayReviewCheck.Blocked.ASSISTANT_OPTIONS)
    val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        ?: return GatewayReviewResolution(GatewayReviewCheck.Blocked.MODEL)
    if (!orbisThreadRecoveryCustomizationsSafe(model.customHeaders, model.customBodies))
        return GatewayReviewResolution(GatewayReviewCheck.Blocked.MODEL_OPTIONS)
    val routes = linkedMapOf<String, ReviewRoute>()
    fun resolve(m: Model): String? {
        val p = m.findProvider(settings.providers)?.copyProvider(models = emptyList()) ?: return null
        val fp = OrbisGatewayThreadControl.scopeFingerprint(p, m, snapshot.conversationId, assistantId.toString())
            ?: return null
        if (fp in snapshot.fingerprints) routes[fp] = ReviewRoute(p, m)
        return fp
    }
    val current = resolve(model) ?: return GatewayReviewResolution(GatewayReviewCheck.Blocked.ROUTE)
    for (p in settings.providers) {
        if (routes.size == snapshot.fingerprints.size) break
        for (m in p.models) if (m.id != model.id) resolve(m)
    }
    val rows = gatewayReviewRows(
        snapshot,
        assistantId,
        routes.mapValues { it.value.label() },
        current,
        corroboratedLegacyOwner = corroboratedLegacyOwner,
    )
    if (rows.isEmpty()) return GatewayReviewResolution(
        gatewayReviewBlock(snapshot, assistantId, routes.keys, corroboratedLegacyOwner = corroboratedLegacyOwner)
            ?: GatewayReviewCheck.Blocked.ROUTE
    )
    val review = GatewayConflictReview(Uuid.parse(snapshot.conversationId), assistantId, snapshot, current,
        routes.keys.toSet(), rows)
    return GatewayReviewResolution(review, routes)
}

internal sealed interface ReviewedGatewayProbeOutcome {
    data object AllIdle : ReviewedGatewayProbeOutcome
    data object OwnerChanged : ReviewedGatewayProbeOutcome
    data class RouteNotIdle(
        val fingerprint: String,
        val label: String?,
        val isCurrent: Boolean,
        val state: OrbisGatewayThreadState?,
    ) : ReviewedGatewayProbeOutcome
    data class UnsupportedRoutes(
        val routes: List<UnsupportedGatewayRoute>,
    ) : ReviewedGatewayProbeOutcome
}

/**
 * Query each known historical destination once, then recheck the current lane last.
 *
 * When a route returns [OrbisGatewayThreadState.UNSUPPORTED] (e.g. a non-ST direct/relay provider):
 * - If its exact fingerprint is present in [acknowledgedUnsupportedFingerprints] (supplied ONLY after
 *   explicit human confirmation), it passes; if that same route instead returns BUSY/OWNED_BUSY/UNCONFIRMED
 *   or times out, it STILL fails closed.
 * - Otherwise it is collected while remaining routes continue to be probed so any real ST gateway
 *   BUSY/OWNED_BUSY/UNCONFIRMED blocker always takes precedence over [ReviewedGatewayProbeOutcome.UnsupportedRoutes].
 */
internal suspend fun reviewedGatewaysProbeOutcome(
    review: GatewayConflictReview,
    labels: Map<String, String> = emptyMap(),
    stillOwner: () -> Boolean,
    acknowledgedUnsupportedFingerprints: Set<String> = emptySet(),
    probe: suspend (String) -> OrbisGatewayThreadState,
): ReviewedGatewayProbeOutcome {
    var activeFp = review.current
    val unackedUnsupported = mutableListOf<UnsupportedGatewayRoute>()
    return withTimeoutOrNull(25_000) {
        for (fp in (review.known - review.current) + review.current) {
            activeFp = fp
            if (!stillOwner()) return@withTimeoutOrNull ReviewedGatewayProbeOutcome.OwnerChanged
            val state = withTimeoutOrNull(5_000) { probe(fp) }
            when (state) {
                OrbisGatewayThreadState.IDLE -> Unit
                OrbisGatewayThreadState.UNSUPPORTED -> {
                    if (fp !in acknowledgedUnsupportedFingerprints) {
                        unackedUnsupported += UnsupportedGatewayRoute(
                            fingerprint = fp,
                            label = labels[fp],
                            isCurrent = fp == review.current,
                        )
                    }
                }
                else -> {
                    return@withTimeoutOrNull ReviewedGatewayProbeOutcome.RouteNotIdle(
                        fingerprint = fp,
                        label = labels[fp],
                        isCurrent = fp == review.current,
                        state = state,
                    )
                }
            }
        }
        if (!stillOwner()) {
            ReviewedGatewayProbeOutcome.OwnerChanged
        } else if (unackedUnsupported.isNotEmpty()) {
            ReviewedGatewayProbeOutcome.UnsupportedRoutes(unackedUnsupported.toList())
        } else {
            ReviewedGatewayProbeOutcome.AllIdle
        }
    } ?: ReviewedGatewayProbeOutcome.RouteNotIdle(
        fingerprint = activeFp,
        label = labels[activeFp],
        isCurrent = activeFp == review.current,
        state = null,
    )
}

/** Query each known historical destination once, then recheck the current lane last. */
internal suspend fun reviewedGatewaysIdle(
    review: GatewayConflictReview,
    stillOwner: () -> Boolean,
    probe: suspend (String) -> OrbisGatewayThreadState,
): Boolean = reviewedGatewaysProbeOutcome(review, emptyMap(), stillOwner, emptySet(), probe) == ReviewedGatewayProbeOutcome.AllIdle

internal fun reviewedGatewayFailureNotice(outcome: ReviewedGatewayProbeOutcome): String = when (outcome) {
    ReviewedGatewayProbeOutcome.AllIdle ->
        "连接或窗口状态在保存前发生变化，请重新核对。"
    ReviewedGatewayProbeOutcome.OwnerChanged ->
        "核对期间连接或窗口状态发生变化，请等待当前任务结束后重新核对。"
    is ReviewedGatewayProbeOutcome.UnsupportedRoutes -> {
        if (outcome.routes.size == 1) {
            val single = outcome.routes.single()
            val name = single.label?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
            if (single.isCurrent) {
                "当前连接$name 不支持 ST 网关空闲核对（可能是普通直连/中转或旧版网关）。如确认其为非 ST 直连/中转且当前无未结束任务，可在弹窗中勾选确认后直接恢复；如实为 ST 网关，请先核对网关地址、密钥与兼容性，保留当前及旧版归属核对所需配置；如需继续使用「拍一拍回复 / 可以拒绝」，也可用同一助手新建聊天并迁移哨兵。"
            } else {
                "历史连接$name 不支持 ST 网关空闲核对（可能是普通直连/中转或旧版网关）。其余可核对连接已确认为空闲；如确认该历史连接为非 ST 直连/中转且已无未结束任务，可在弹窗中勾选确认后直接恢复；如实为 ST 网关，请先核对对应网关地址、密钥与兼容性，并保留当前模型及旧版归属核对所需的服务商配置，或用同一助手新建聊天并迁移哨兵。"
            }
        } else {
            val names = outcome.routes.joinToString("、") { "「${it.displayLabel()}」" }
            "连接$names 不支持 ST 网关空闲核对（可能是普通直连/中转或旧版网关）。其余可核对连接已确认为空闲；如确认上述非 ST 连接当前均无未结束任务，可在弹窗中勾选确认后直接恢复；如实为 ST 网关，请先保留当前模型配置核对对应网关，或用同一助手新建聊天并迁移哨兵。"
        }
    }
    is ReviewedGatewayProbeOutcome.RouteNotIdle -> {
        val name = outcome.label?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
        when (outcome.state) {
            OrbisGatewayThreadState.BUSY, OrbisGatewayThreadState.OWNED_BUSY ->
                "连接$name 当前仍有任务正在生成或收尾，请等待结束后再重新核对。"
            OrbisGatewayThreadState.UNSUPPORTED -> if (outcome.isCurrent) {
                "当前连接$name 不支持 ST 网关空闲核对（可能是普通直连/中转或旧版网关）。请先核对网关地址、密钥与兼容性，保留当前及旧版归属核对所需配置；如需继续使用「拍一拍回复 / 可以拒绝」，可用同一助手新建聊天并迁移哨兵。"
            } else {
                "历史连接$name 不支持 ST 网关空闲核对（可能是普通直连/中转或旧版网关）。请先核对对应网关地址、密钥与兼容性，并保留当前模型及旧版归属核对所需的服务商配置；如该旧网关已不再使用，可用同一助手新建聊天并迁移哨兵。"
            }
            OrbisGatewayThreadState.UNCONFIRMED, null -> if (outcome.isCurrent) {
                "当前连接$name 暂时无法连上网关确认空闲，请检查网关网络、地址与密钥后再重新核对。"
            } else {
                "历史连接$name 暂时无法连上确认空闲。请先检查对应网关的网络、地址、密钥与兼容状态（请保留当前模型及旧版归属核对所需的服务商配置，勿随意删除）；如该旧网关已停用或不再使用，可用同一助手新建聊天并迁移哨兵。"
            }
            OrbisGatewayThreadState.IDLE ->
                "连接或窗口状态有变化，请重新核对。"
        }
    }
}

internal fun reviewedConflictResult(queuePaused: Boolean, automaticHeld: Boolean): QueueRecoveryResult {
    val notices = buildList {
        add("旧连接冲突已解除。")
        if (automaticHeld) add("旧工具结果仍待确认，请再点「恢复后续哨兵」单独核对。")
        if (queuePaused) add("消息队列仍暂停，请回原会话核对队列后再继续。")
        if (!queuePaused && !automaticHeld) add("后续哨兵按原规则运行。")
    }
    return QueueRecoveryState(if (automaticHeld) QueueRecoveryPhase.PENDING else QueueRecoveryPhase.SUCCESS,
        notices.joinToString(""))
}
