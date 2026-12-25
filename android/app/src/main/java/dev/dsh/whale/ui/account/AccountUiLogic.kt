package dev.dsh.whale.ui.account

import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Base64
import dev.dsh.whale.account.AccountApiException
import dev.dsh.whale.account.AppleSignInFailure
import dev.dsh.whale.account.GitHubSignInFailure
import dev.dsh.whale.account.PairingVault
import dev.dsh.whale.account.PairingVaultException
import dev.dsh.whale.account.ServiceAddressException
import dev.dsh.whale.account.UserFacingError
import dev.dsh.whale.account.billing.BillingException

internal object AccountUiLogic {
    private val dateTimeFormatter: DateTimeFormatter =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

    fun formatEpochSeconds(epochSeconds: Long?): String? {
        if (epochSeconds == null || epochSeconds <= 0L) return null
        return runCatching {
            dateTimeFormatter.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()))
        }.getOrNull()
    }

    fun formatEpochMillis(epochMs: Long?): String? {
        if (epochMs == null || epochMs <= 0L) return null
        return runCatching {
            dateTimeFormatter.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
        }.getOrNull()
    }

    fun relativeEpochMillis(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val deltaSeconds = (epochMs - nowMs) / 1_000L
        val future = deltaSeconds >= 0L
        val seconds = kotlin.math.abs(deltaSeconds)
        val phrase = when {
            seconds < 60L -> "under a minute"
            seconds < 3_600L -> "${seconds / 60L} min"
            seconds < 86_400L -> "${seconds / 3_600L} hr"
            else -> "${seconds / 86_400L} d"
        }
        return if (future) "in $phrase" else if (seconds < 60L) "just now" else "$phrase ago"
    }

    fun normalizedCallbackInput(raw: String, redirectUri: String): String {
        val trimmed = raw.trim()
        return if (!trimmed.contains("://") && trimmed.contains("=")) {
            redirectUri + (if ("?" in redirectUri) "&" else "?") + trimmed
        } else {
            trimmed
        }
    }

    fun isRedirectTarget(raw: String, redirectUri: String): Boolean {
        val normalized = raw.trim()
        if (normalized.isEmpty()) return false
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return false
        val expected = runCatching { URI(redirectUri) }.getOrNull() ?: return false
        val schemeOk = uri.scheme?.lowercase() == expected.scheme?.lowercase()
        val hostOk = uri.host?.lowercase() == expected.host?.lowercase()
        val pathOk = (uri.path.orEmpty()) == expected.path.orEmpty()
        return schemeOk && hostOk && pathOk
    }

    fun isAppleFormPost(raw: String): Boolean =
        !raw.contains("://") && raw.contains("state=")

    fun isLikelyVaultKey(encoded: String): Boolean {
        val trimmed = encoded.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return false
        val bytes = runCatching { Base64.getUrlDecoder().decode(trimmed) }.getOrNull() ?: return false
        return bytes.size == PairingVault.KEY_BYTE_COUNT
    }

    fun errorMessage(error: Throwable): String = when (error) {
        is UserFacingError -> error.userMessage
        is AccountApiException -> error.userMessage
        is ServiceAddressException -> error.userMessage
        is PairingVaultException -> error.userMessage
        is GitHubSignInFailure -> error.userMessage
        is AppleSignInFailure -> error.userMessage
        is BillingException -> error.userMessage
        else -> error.message?.takeIf { it.isNotBlank() } ?: "The request failed. Try again."
    }

    fun linkedProviderSummary(providers: List<dev.dsh.whale.account.AccountProvider>): String {
        if (providers.isEmpty()) return "No sign-in methods linked yet"
        return providers.joinToString(" · ") { it.title }
    }
}
