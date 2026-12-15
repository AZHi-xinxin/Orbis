package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.Serializable

@Serializable data class BodyInjectionCondition(
    val dimension: String,
    val op: String,
    val value: Double? = null,
    val min: Double? = null,
    val max: Double? = null,
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class BodyInjectionRule(
    val id: String,
    val conditions: List<BodyInjectionCondition>,
    val text: String,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val description: String = "",
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class BodyInjectionConfig(
    val enabled: Boolean = false,
    val rules: List<BodyInjectionRule> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val visibleToHuman: Boolean = false,
)

/** Presentation has its own versions; changing it never republishes physical rules. */
@Serializable data class BodyInjectionVersion(
    val version: Int,
    val effectiveAt: Long,
    val config: BodyInjectionConfig,
    val bodyVersion: Int = 0,
)

/** Present only for conditional mode. A null report is an explicit frozen no-match, not numeric fallback. */
@Serializable data class BodyInjectionReceipt(
    val version: Int,
    val matchedRuleIds: List<String> = emptyList(),
    val report: String? = null,
    val previousHumanSeq: Long? = null,
)

/** The last accepted human turn in this conversation, independent of intermediate tool/auto logs. */
@Serializable data class BodyInjectionBaseline(
    val seq: Long,
    val bodyVersion: Int,
    val values: Map<String, Double>,
)

fun BodyState.injectionConfig(): BodyInjectionConfig = injectionVersions.lastOrNull()?.config ?: BodyInjectionConfig()

internal object BodyInjectionRules {
    fun validate(config: BodyInjectionConfig, definition: BodyDefinition?) {
        require(config.rules.map { it.id }.distinct().size == config.rules.size) { "body_injection_duplicate_rule" }
        val dimensions = definition?.dimensions.orEmpty().map { it.id }.toSet()
        config.rules.forEach { rule ->
            require(BodyRules.id(rule.id)) { "body_injection_rule_id" }
            require(rule.conditions.isNotEmpty()) { "body_injection_conditions_empty" }
            rule.conditions.forEach { condition ->
                require(condition.dimension in dimensions) { "body_injection_dimension_missing" }
                require(listOfNotNull(condition.value, condition.min, condition.max).all(Double::isFinite)) {
                    "body_injection_nonfinite"
                }
                when (condition.op) {
                    "gte", "lte", "delta_gte", "delta_lte" -> require(condition.value != null &&
                        condition.min == null && condition.max == null) { "body_injection_threshold_invalid" }
                    "range" -> require(condition.value == null && condition.min != null && condition.max != null &&
                        condition.min <= condition.max) { "body_injection_range_invalid" }
                    else -> error("body_injection_operator_invalid")
                }
            }
        }
    }

    fun evaluate(version: BodyInjectionVersion, values: Map<String, Double>, previous: BodyInjectionBaseline?): BodyInjectionReceipt {
        fun matches(condition: BodyInjectionCondition): Boolean {
            val current = values[condition.dimension]?.takeIf(Double::isFinite) ?: return false
            return when (condition.op) {
                "gte" -> current >= condition.value!!
                "lte" -> current <= condition.value!!
                "range" -> current in condition.min!!..condition.max!!
                "delta_gte", "delta_lte" -> {
                    val prior = previous?.values?.get(condition.dimension)?.takeIf(Double::isFinite) ?: return false
                    val delta = current - prior
                    if (condition.op == "delta_gte") delta >= condition.value!! else delta <= condition.value!!
                }
                else -> false
            }
        }
        val matched = version.config.rules.filter { rule -> rule.conditions.all(::matches) }
        return BodyInjectionReceipt(version.version, matched.map { it.id },
            matched.joinToString("\n") { it.text }.takeIf(String::isNotBlank), previous?.seq)
    }

    /** Freeze once, in the same durable commit as the final human receipt. */
    fun recordHuman(before: BodyState, after: BodyState, conversation: String): BodyState {
        val log = after.logs.last()
        check(log.conversation == conversation && log.event in setOf("host_human", "host_cooling"))
        val prior = before.injectionBaselines[conversation] ?: before.logs.lastOrNull {
            it.conversation == conversation && it.event in setOf("host_human", "host_cooling")
        }?.let { BodyInjectionBaseline(it.seq, it.version, it.values) }
        val version = before.injectionVersions.lastOrNull()?.takeIf { it.config.enabled }
        val recorded = log.copy(injection = version?.let { evaluate(it, log.values, prior) })
        return after.copy(logs = after.logs.dropLast(1) + recorded,
            injectionBaselines = after.injectionBaselines +
                (conversation to BodyInjectionBaseline(log.seq, log.version, log.values)))
    }

    fun prune(state: BodyState): BodyState {
        val keep = state.logs.mapNotNull { it.injection?.version }.toSet() +
            listOfNotNull(state.injectionVersions.lastOrNull()?.version)
        return state.copy(injectionVersions = state.injectionVersions.filter { it.version in keep })
    }

    fun validate(state: BodyState) {
        require(state.injectionVersions.size <= 2001 && state.injectionVersions.all {
            it.version > 0 && it.effectiveAt >= 0 && it.bodyVersion in 0..state.versions.size
        } && state.injectionVersions.zipWithNext().all { (a, b) -> a.version < b.version }) { "body_injection_versions_invalid" }
        state.injectionVersions.forEach { version ->
            validate(version.config, state.versions.getOrNull(version.bodyVersion - 1)?.definition)
        }
        state.logs.forEach { log -> log.injection?.let { receipt ->
            val version = state.injectionVersions.find { it.version == receipt.version }
            require(version != null && version.config.enabled && log.event in setOf("host_human", "host_cooling")) {
                "body_injection_receipt_invalid"
            }
            require(receipt.previousHumanSeq == null || receipt.previousHumanSeq in 1 until log.seq) { "body_injection_previous_invalid" }
            val matched = version.config.rules.filter { it.id in receipt.matchedRuleIds }
            require(matched.map { it.id } == receipt.matchedRuleIds &&
                matched.joinToString("\n") { it.text }.takeIf(String::isNotBlank) == receipt.report) {
                "body_injection_receipt_invalid"
            }
        } }
        require(state.injectionBaselines.size <= 128 && state.injectionBaselines.all { (conversation, baseline) ->
            val definition = state.versions.getOrNull(baseline.bodyVersion - 1)?.definition
            BodyRules.id(conversation) && baseline.seq in 1..state.revision && definition != null &&
                baseline.values.all { (id, value) -> value.isFinite() && definition.dimensions.any {
                    it.id == id && value in it.min..it.max
                } }
        }) { "body_injection_baseline_invalid" }
    }
}
