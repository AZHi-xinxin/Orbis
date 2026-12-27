package me.rerere.ai.provider.chatgpt

import org.junit.Assert.*
import org.junit.Test

class ChatGptPlanAccountStorageTest {
    @Test fun quarantinedRotationIsSerializableWithoutMakingCredentialsDisplayable() {
        val pending = PlanCredential(clientId = "oaiapp_synthetic", subject = "synthetic-subject",
            accessToken = "synthetic-new-access", refreshToken = "synthetic-new-refresh", identityPending = true,
            pendingNonce = "synthetic-nonce")
        val encoded = kotlinx.serialization.json.Json.encodeToString(PlanCredential.serializer(), pending)
        assertEquals(pending, kotlinx.serialization.json.Json.decodeFromString(PlanCredential.serializer(), encoded))
        assertFalse(pending.toString().contains("synthetic-new"))
        assertFalse(pending.toString().contains("synthetic-nonce"))
    }
    @Test fun accountLabelsRemainStableWhenReauthorizationReordersRegistrations() {
        val first = PlanCredential(id = "12345678-0000-4000-8000-000000000000", clientId = "oaiapp_first", subject = "first", email = "same@example.test")
        val second = PlanCredential(id = "87654321-0000-4000-8000-000000000000", clientId = "oaiapp_second", subject = "second", email = "same@example.test")
        val before = listOf(first, second).associate { it.id to it.accountLabel }
        val after = listOf(second, first.copy(accessToken = "test-access-token", welcomeSeen = true))
            .associate { it.id to it.accountLabel }
        assertEquals(before, after)
        assertNotEquals(first.accountLabel, second.accountLabel)
        assertEquals("same@example.test · 12345678", first.accountLabel)
        assertFalse(after.values.any { it.contains("test-access-token") })
        assertEquals("ChatGPT 账号 · 12345678", first.copy(email = "").accountLabel)
    }

    @Test fun encryptedVaultWriteLimitMatchesReadableBounds() {
        requireWritablePlanVaultSize(29)
        requireWritablePlanVaultSize(1_048_576)
        listOf(-1, 0, 28, 1_048_577, Int.MAX_VALUE).forEach { size ->
            val error = assertThrows(IllegalArgumentException::class.java) { requireWritablePlanVaultSize(size) }
            assertEquals("siwc_vault_invalid", error.message)
        }
    }

    @Test fun sameEmailMultipleCardsRemovesOnlyExactFullIdAndPreservesSiblingAndHostId() {
        val idA = "12345678-0000-4000-8000-000000000001"
        val idB = "12345678-0000-4000-8000-000000000002" // Same email AND same 8-char prefix!
        val idC = "87654321-0000-4000-8000-000000000003"
        val signedOutA = PlanCredential(id = idA, clientId = "oaiapp_a", subject = "sub-a", email = "same@example.test")
        val signedOutB = PlanCredential(id = idB, clientId = "oaiapp_b", subject = "sub-b", email = "same@example.test")
        val activeC = PlanCredential(
            id = idC, clientId = "oaiapp_c", subject = "sub-c", email = "same@example.test",
            accessToken = "tok-c", refreshToken = "ref-c", scopes = setOf(ChatGptPlanProtocol.PERMISSION),
        )
        assertTrue(signedOutA.isRemovableLocalRegistration())
        assertTrue(signedOutB.isRemovableLocalRegistration())
        assertFalse(activeC.isRemovableLocalRegistration())

        val initial = PlanVault(hostId = "urn:uuid:host-fixed", accounts = listOf(signedOutA, signedOutB, activeC))
        var persisted = kotlinx.serialization.json.Json.encodeToString(PlanVault.serializer(), initial)
        var writes = 0

        removePlanRegistrationLocked(
            accountId = idA,
            hasActiveCalls = { false },
            readVault = { kotlinx.serialization.json.Json.decodeFromString(PlanVault.serializer(), persisted) },
            writeVault = { next ->
                writes++
                persisted = kotlinx.serialization.json.Json.encodeToString(PlanVault.serializer(), next)
            },
            verifyUnused = {},
        )

        assertEquals(1, writes)
        // Reopen from serialized storage to verify removal persists across restarts.
        val reopened = kotlinx.serialization.json.Json.decodeFromString(PlanVault.serializer(), persisted)
        assertEquals("urn:uuid:host-fixed", reopened.hostId)
        assertEquals(listOf(idB, idC), reopened.accounts.map { it.id })
        assertEquals("tok-c", reopened.accounts.single { it.id == idC }.accessToken)
    }

    @Test fun reauthorizationOrPendingCredentialsDuringConfirmRejectsRemovalWithoutWriting() {
        val targetId = "aaaaaaaa-0000-4000-8000-000000000001"
        val siblingId = "bbbbbbbb-0000-4000-8000-000000000002"
        val signedOutTarget = PlanCredential(id = targetId, clientId = "oaiapp_t", subject = "sub-t", email = "same@example.test")
        val sibling = PlanCredential(id = siblingId, clientId = "oaiapp_s", subject = "sub-s", email = "same@example.test")

        // Case 1: Re-authorized with active tokens while confirmation dialog was open.
        val reauthorizedVault = PlanVault(
            hostId = "urn:uuid:host-1",
            accounts = listOf(
                signedOutTarget.copy(accessToken = "fresh-access", refreshToken = "fresh-refresh", scopes = setOf(ChatGptPlanProtocol.PERMISSION)),
                sibling,
            ),
        )
        var writes = 0
        val activeErr = assertThrows(IllegalStateException::class.java) {
            removePlanRegistrationLocked(
                accountId = targetId,
                hasActiveCalls = { false },
                readVault = { reauthorizedVault },
                writeVault = { writes++ },
                verifyUnused = {},
            )
        }
        assertEquals("siwc_registration_active", activeErr.message)
        assertEquals(0, writes)
        assertTrue(ChatGptPlanProtocol.safeMessage(activeErr).contains("未移除本机登记"))

        // Case 2: Identity verification pending (tokens encrypted & quarantined) while dialog was open.
        val pendingVault = PlanVault(
            hostId = "urn:uuid:host-1",
            accounts = listOf(
                signedOutTarget.copy(accessToken = "quarantined", refreshToken = "quarantined-ref", idToken = "jwt", identityPending = true, pendingNonce = "n"),
                sibling,
            ),
        )
        val pendingErr = assertThrows(IllegalStateException::class.java) {
            removePlanRegistrationLocked(
                accountId = targetId,
                hasActiveCalls = { false },
                readVault = { pendingVault },
                writeVault = { writes++ },
                verifyUnused = {},
            )
        }
        assertEquals("siwc_registration_active", pendingErr.message)
        assertEquals(0, writes)

        // Case 3: Active in-flight HTTP call tracked for targetId.
        val callErr = assertThrows(IllegalStateException::class.java) {
            removePlanRegistrationLocked(
                accountId = targetId,
                hasActiveCalls = { true },
                readVault = { PlanVault(accounts = listOf(signedOutTarget, sibling)) },
                writeVault = { writes++ },
                verifyUnused = {},
            )
        }
        assertEquals("siwc_registration_active", callErr.message)
        assertEquals(0, writes)

        // Case 4: verifyUnused rejects because a reference appeared during confirmation.
        val inUseErr = assertThrows(IllegalStateException::class.java) {
            removePlanRegistrationLocked(
                accountId = targetId,
                hasActiveCalls = { false },
                readVault = { PlanVault(accounts = listOf(signedOutTarget, sibling)) },
                writeVault = { writes++ },
                verifyUnused = { error("siwc_registration_in_use") },
            )
        }
        assertEquals("siwc_registration_in_use", inUseErr.message)
        assertEquals(0, writes)
        assertTrue(ChatGptPlanProtocol.safeMessage(inUseErr).contains("请先切换助手"))
    }
}
