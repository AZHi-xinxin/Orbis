package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisSettingsDiagnosticsTest {

    @Before
    fun resetBuffer() {
        OrbisSettingsDiagnostics.clearForTests()
    }

    @Test
    fun ringBufferEnforcesCapAndRedactsSecretsAndUrls() {
        for (i in 1..40) {
            OrbisSettingsDiagnostics.record(
                action = "save_provider",
                outcome = if (i % 5 == 0) "error" else "ok",
                elapsedMs = i.toLong(),
                revBefore = i.toLong(),
                revAfter = (i + 1).toLong(),
                unavailable = false,
                detail = "url=https://secret-relay.example.com/v1 key=sk-live1234567890abcd",
                nowMillis = 1_767_052_800_000L + i * 1000L,
            )
        }
        val events = OrbisSettingsDiagnostics.recentEvents()
        assertEquals(OrbisSettingsDiagnostics.MAX_EVENTS, events.size)
        assertEquals(11L, events.first().elapsedMs)
        assertEquals(40L, events.last().elapsedMs)
        assertTrue(events.all { !it.detail.contains("secret-relay.example.com") })
        assertTrue(events.all { !it.detail.contains("sk-live1234567890abcd") })
        assertTrue(events.first().detail.contains("<url-redacted>"))
        assertTrue(events.first().detail.contains("<secret-redacted>"))
    }

    @Test
    fun formatReportContainsStructuralCountsAndZeroPrivateStrings() {
        val secretProvider = ProviderSetting.OpenAI(
            id = Uuid.random(),
            name = "MY_SUPER_PRIVATE_RELAY_NAME",
            apiKey = "sk-secret-key-do-not-leak-99999",
            baseUrl = "https://private-proxy.internal.invalid/v1",
            models = listOf(
                Model(modelId = "secret-custom-model-xyz", displayName = "Secret Display Name"),
                Model(modelId = "secret-custom-model-2", displayName = "Secret Display 2"),
            ),
        )
        val settings = Settings.dummy().copy(
            init = false,
            readRevision = 12L,
            providers = listOf(secretProvider),
        )
        OrbisSettingsDiagnostics.record(
            action = "fetch_models",
            outcome = "error",
            elapsedMs = 15_001L,
            errorCode = "TimeoutCancellationException:timeout_15s",
            nowMillis = 1_767_052_800_000L,
        )
        val report = OrbisSettingsDiagnostics.formatReport(
            env = OrbisSettingsDiagEnvironment(
                appVersion = "3.0.11-test",
                versionCode = 357,
                sdkInt = 35,
                deviceSummary = "TestBrand TestModel",
                dataStoreFileExists = true,
                dataStoreFileBytes = 12_345L,
                freeStorageMiB = 8192L,
            ),
            settings = settings,
            protection = SettingsReadProtectionSnapshot(unavailable = false, hasSnapshot = true, lastRevision = 12L),
            events = OrbisSettingsDiagnostics.recentEvents(),
            nowMillis = 1_767_052_800_000L,
        )
        assertTrue(report.contains("providers_total=1 (enabled=1, openai=1, google=0, claude=0)"))
        assertTrue(report.contains("models_total=2 (max_in_single_provider=2)"))
        assertTrue(report.contains("datastore_file_bytes=12345"))
        assertTrue(report.contains("TimeoutCancellationException:timeout_15s"))
        assertFalse("Must never leak API key", report.contains("sk-secret-key"))
        assertFalse("Must never leak baseUrl", report.contains("private-proxy.internal.invalid"))
        assertFalse("Must never leak provider name", report.contains("MY_SUPER_PRIVATE_RELAY_NAME"))
        assertFalse("Must never leak model name", report.contains("secret-custom-model-xyz"))
    }
}
