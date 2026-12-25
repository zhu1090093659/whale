package dev.dsh.whale.ui.account

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountUiLogicTest {
    @Test
    fun redirectTargetMatchesOriginSchemeHostAndPath() {
        val redirect = "whale://auth/github"
        assertTrue(AccountUiLogic.isRedirectTarget("whale://auth/github?code=abc&state=s", redirect))
        assertTrue(AccountUiLogic.isRedirectTarget("whale://auth/github#code=abc", redirect))
        assertTrue(AccountUiLogic.isRedirectTarget("WHALE://AUTH/github?code=abc", redirect))
        assertFalse(AccountUiLogic.isRedirectTarget("whale://auth/apple#id_token=x", redirect))
        assertFalse(AccountUiLogic.isRedirectTarget("whale://auth/github/extra?code=abc", redirect))
        assertFalse(AccountUiLogic.isRedirectTarget("https://auth/github?code=abc", redirect))
    }

    @Test
    fun normalizedCallbackSupportsFormBodyAndFullUrl() {
        val redirect = "whale://auth/github"
        assertEquals(
            "whale://auth/github?state=abc&code=def",
            AccountUiLogic.normalizedCallbackInput(" state=abc&code=def ", redirect),
        )
        val full = "whale://auth/github?code=abc"
        assertEquals(full, AccountUiLogic.normalizedCallbackInput(full, redirect))
        assertTrue(AccountUiLogic.isAppleFormPost("state=s&id_token=tok"))
        assertFalse(AccountUiLogic.isAppleFormPost("whale://auth/apple?state=s&code=1"))
    }

    @Test
    fun vaultKeyValidationRequiresExactly32BytesBase64Url() {
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        assertTrue(AccountUiLogic.isLikelyVaultKey(key))
        assertTrue(AccountUiLogic.isLikelyVaultKey(" $key "))
        val shortKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(31) { 1 })
        assertFalse(AccountUiLogic.isLikelyVaultKey(shortKey))
        assertFalse(AccountUiLogic.isLikelyVaultKey("not base64 at all"))
        assertFalse(AccountUiLogic.isLikelyVaultKey(""))
    }

    @Test
    fun relativeTimePhrasesAreDeterministic() {
        val now = 1_700_000_000_000L
        assertEquals("just now", AccountUiLogic.relativeEpochMillis(now - 10_000L, now))
        assertEquals("2 min ago", AccountUiLogic.relativeEpochMillis(now - 125_000L, now))
        assertEquals("in 1 hr", AccountUiLogic.relativeEpochMillis(now + 3_650_000L, now))
    }
}
