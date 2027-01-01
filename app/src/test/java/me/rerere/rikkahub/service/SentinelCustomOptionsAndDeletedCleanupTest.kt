package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.util.orbisThreadRecoveryCustomizationsSafe
import me.rerere.ai.util.orbisThreadRecoveryUnsafeCustomFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentinelCustomOptionsAndDeletedCleanupTest {
    @Test
    fun harmlessGenerationAndCacheTuningParametersAreAllowed() {
        val headers = listOf(CustomHeader("X-Custom-Tag", "ok"))
        val bodies = listOf(
            CustomBody("temperature", JsonPrimitive(0.7)),
            CustomBody("top_p", JsonPrimitive(0.95)),
            CustomBody("service_tier", JsonPrimitive("flex")),
            CustomBody("reasoning", JsonPrimitive("high")),
            CustomBody("verbosity", JsonPrimitive("medium")),
            CustomBody("enable_thinking", JsonPrimitive(true)),
            CustomBody("thinking_budget", JsonPrimitive(2048)),
            CustomBody("prompt_cache_retention", JsonPrimitive("12h")),
            CustomBody("prompt_cache_options", JsonPrimitive("30m")),
            CustomBody("parallel_tool_calls", JsonPrimitive(true)),
        )
        assertTrue(orbisThreadRecoveryCustomizationsSafe(headers, bodies))
        assertTrue(orbisThreadRecoveryUnsafeCustomFields(headers, bodies).isEmpty())
    }

    @Test
    fun routingIdentityAndMessageOverridesRemainBlockedAndNamedWithoutValues() {
        val headers = listOf(
            CustomHeader("Authorization", "Bearer super-secret-token"),
            CustomHeader("X-ST-Thread-ID", "hijack-thread"),
        )
        val bodies = listOf(
            CustomBody("service_tier", JsonPrimitive("flex")),
            CustomBody("model", JsonPrimitive("hijack-model")),
            CustomBody("store", JsonPrimitive(true)),
        )
        assertFalse(orbisThreadRecoveryCustomizationsSafe(headers, bodies))
        val bad = orbisThreadRecoveryUnsafeCustomFields(headers, bodies)
        assertEquals(
            listOf("请求头: Authorization", "请求头: X-ST-Thread-ID", "请求体: model", "请求体: store"),
            bad,
        )
        val notice = gatewaySingleLaneRecoveryNotice(
            failure = SingleGatewayRecoveryFailure.CUSTOM_OPTIONS_UNSAFE,
            routeLabel = "ST-Gateway",
            unsafeCustomFields = bad,
        )
        assertTrue(notice.contains("请求头: Authorization"))
        assertTrue(notice.contains("请求体: model"))
        assertFalse(notice.contains("super-secret-token"))
        assertFalse(notice.contains("hijack-model"))
    }
}
