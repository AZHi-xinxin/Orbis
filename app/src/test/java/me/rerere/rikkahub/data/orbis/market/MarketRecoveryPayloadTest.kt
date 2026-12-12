package me.rerere.rikkahub.data.orbis.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketRecoveryPayloadTest {

    @Test
    fun inviteRecoveryClearsRecoveryCodeAndSetsInviteMode() {
        val body = buildMarketAuthBody(
            mode = "recover",
            login = "ignored_login",
            password = "new-password-1234",
            display = "",
            invite = "INVITE-CODE-123",
            recoveryCode = "stale-typed-secret",
            recoverByInvite = true,
            device = "Orbis Android",
        )
        assertEquals("invite", body.ms("recover_by"))
        assertEquals("INVITE-CODE-123", body.ms("invite"))
        assertEquals("", body.ms("recovery_code"))
        assertEquals("new-password-1234", body.ms("password"))
        assertEquals("Orbis Android", body.ms("device"))
    }

    @Test
    fun loginRecoveryPreservesRecoveryCodeAndSetsLoginMode() {
        val body = buildMarketAuthBody(
            mode = "recover",
            login = "my_account",
            password = "new-password-1234",
            display = "",
            invite = "",
            recoveryCode = "my-recovery-secret",
            recoverByInvite = false,
        )
        assertEquals("login", body.ms("recover_by"))
        assertEquals("my_account", body.ms("login"))
        assertEquals("my-recovery-secret", body.ms("recovery_code"))
        assertFalse(body.containsKey("device"))
    }

    @Test
    fun logoutSessionCleanupHandlesNormal401AndConcurrentRelogin() {
        val before = marketObject("owner" to "u1", "token" to "tok1", "login" to "alice")
        assertTrue(marketLogoutShouldClearSession(before, before))
        assertTrue(marketLogoutShouldClearSession(before, marketObject("owner" to "u1", "login" to "alice")))
        assertTrue(marketLogoutShouldClearSession(null, null))
        assertFalse(marketLogoutShouldClearSession(null, before))
        assertFalse(marketLogoutShouldClearSession(before, marketObject("owner" to "u1", "token" to "tok2", "login" to "alice")))
        assertFalse(marketLogoutShouldClearSession(before, marketObject("owner" to "u2", "token" to "tok2", "login" to "bob")))
    }
}
