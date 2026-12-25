package dev.dsh.whale.account

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.browser.customtabs.CustomTabsIntent
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl

object OAuthStrings {
    const val KEY_GH_CANCELLED = "account_github_cancelled"
    const val GH_CANCELLED = "GitHub sign-in was cancelled."
    const val KEY_GH_DENIED = "account_github_denied"
    const val GH_DENIED = "GitHub refused this sign-in. Try again, or use Sign in with Apple."
    const val KEY_GH_NOT_CONFIGURED = "account_github_not_configured"
    const val GH_NOT_CONFIGURED = "GitHub sign-in is switched off on this server."
    const val KEY_GH_NOT_SET_UP = "account_github_not_set_up"
    const val GH_NOT_SET_UP = "This build has no GitHub OAuth app. Use Sign in with Apple."
    const val KEY_GH_STATE_MISMATCH = "account_github_state_mismatch"
    const val GH_STATE_MISMATCH = "That answer wasn't for this sign-in. Try again."
    const val KEY_GH_NO_CODE = "account_github_no_code"
    const val GH_NO_CODE = "GitHub didn't send a code back. Try again."
    const val KEY_GH_LINK_REQUIRED = "account_github_link_required"
    const val GH_LINK_REQUIRED = AccountStrings.ERROR_LINK_REQUIRED
    const val KEY_GH_UNAVAILABLE = "account_github_unavailable"
    const val GH_UNAVAILABLE = "The GitHub answer couldn't be read. Try again."
    const val KEY_GH_SERVER = "account_github_server"
    const val GH_SERVER = "The account service couldn't finish this sign-in. Try again."

    const val KEY_APPLE_CANCELLED = "account_apple_cancelled"
    const val APPLE_CANCELLED = "Apple sign-in was cancelled."
    const val KEY_APPLE_DENIED = "account_apple_denied"
    const val APPLE_DENIED = "Apple refused this sign-in. Try again."
    const val KEY_APPLE_NOT_SET_UP = "account_apple_not_set_up"
    const val APPLE_NOT_SET_UP = "Apple web sign-in isn't configured for this app."
    const val KEY_APPLE_STATE_MISMATCH = "account_apple_state_mismatch"
    const val APPLE_STATE_MISMATCH = "That answer wasn't for this sign-in. Try again."
    const val KEY_APPLE_MISSING_ID_TOKEN = "account_apple_missing_id_token"
    const val APPLE_MISSING_ID_TOKEN = "Apple didn't return an identity token. Check the web sign-in response type."
    const val KEY_APPLE_UNAVAILABLE = "account_apple_unavailable"
    const val APPLE_UNAVAILABLE = "The Apple sign-in answer couldn't be read. Try again."

    val all: Map<String, String> = mapOf(
        KEY_GH_CANCELLED to GH_CANCELLED,
        KEY_GH_DENIED to GH_DENIED,
        KEY_GH_NOT_CONFIGURED to GH_NOT_CONFIGURED,
        KEY_GH_NOT_SET_UP to GH_NOT_SET_UP,
        KEY_GH_STATE_MISMATCH to GH_STATE_MISMATCH,
        KEY_GH_NO_CODE to GH_NO_CODE,
        KEY_GH_LINK_REQUIRED to GH_LINK_REQUIRED,
        KEY_GH_UNAVAILABLE to GH_UNAVAILABLE,
        KEY_GH_SERVER to GH_SERVER,
        KEY_APPLE_CANCELLED to APPLE_CANCELLED,
        KEY_APPLE_DENIED to APPLE_DENIED,
        KEY_APPLE_NOT_SET_UP to APPLE_NOT_SET_UP,
        KEY_APPLE_STATE_MISMATCH to APPLE_STATE_MISMATCH,
        KEY_APPLE_MISSING_ID_TOKEN to APPLE_MISSING_ID_TOKEN,
        KEY_APPLE_UNAVAILABLE to APPLE_UNAVAILABLE,
    )
}

/** RFC 7636 PKCE verifier with S256 challenge. */
class Pkce private constructor(val verifier: String) {
    val challenge: String
        get() = base64Url(sha256(verifier.toByteArray(Charsets.US_ASCII)))

    override fun toString(): String = "Pkce(method=" + METHOD + ", verifier=<redacted>)"

    companion object {
        const val METHOD = "S256"
        private const val MIN_LENGTH = 43
        private const val MAX_LENGTH = 128

        fun make(byteCount: Int = 32): Pkce {
            val size = byteCount.coerceIn(32, 96)
            val bytes = ByteArray(size)
            SecureRandom().nextBytes(bytes)
            return Pkce(base64Url(bytes))
        }

        fun fromVerifier(verifier: String): Pkce? {
            val trimmed = verifier.trim()
            if (trimmed.length !in MIN_LENGTH..MAX_LENGTH) return null
            if (!trimmed.all(::isUnreservedAscii)) return null
            return Pkce(trimmed)
        }

        fun makeState(byteCount: Int = 32): String {
            val bytes = ByteArray(byteCount.coerceIn(32, 64))
            SecureRandom().nextBytes(bytes)
            return base64Url(bytes)
        }

        fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun sha256Hex(text: String): String = sha256(text.toByteArray(Charsets.UTF_8)).joinToString("") {
            val v = it.toInt() and 0xFF
            if (v < 16) "0" + v.toString(16) else v.toString(16)
        }

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun isUnreservedAscii(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' || c == '~'

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
    }
}

data class AppleNonce(val raw: String) {
    val hashed: String get() = Pkce.sha256Hex(raw)

    override fun toString(): String = "AppleNonce(raw=<redacted>)"

    companion object {
        fun make(byteCount: Int = 32): AppleNonce {
            val bytes = ByteArray(byteCount.coerceIn(16, 64))
            SecureRandom().nextBytes(bytes)
            return AppleNonce(bytes.joinToString("") { b -> String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF) })
        }

        fun sha256Hex(text: String): String = Pkce.sha256Hex(text)
    }
}

internal fun decodeFormParams(raw: String?): Map<String, String> {
    if (raw.isNullOrEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (piece in raw.split('&')) {
        if (piece.isEmpty()) continue
        val idx = piece.indexOf('=')
        val key = if (idx >= 0) piece.substring(0, idx) else piece
        val value = if (idx >= 0) piece.substring(idx + 1) else ""
        try {
            result[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            // Ignore malformed escape sequences rather than crashing the callback handler.
        }
    }
    return result
}

sealed class GitHubSignInFailure(
    val stringKey: String,
    val userMessage: String,
) : Exception(userMessage) {
    data object Cancelled : GitHubSignInFailure(OAuthStrings.KEY_GH_CANCELLED, OAuthStrings.GH_CANCELLED)
    data object Denied : GitHubSignInFailure(OAuthStrings.KEY_GH_DENIED, OAuthStrings.GH_DENIED)
    data object NotConfigured : GitHubSignInFailure(OAuthStrings.KEY_GH_NOT_CONFIGURED, OAuthStrings.GH_NOT_CONFIGURED)
    data object NotSetUp : GitHubSignInFailure(OAuthStrings.KEY_GH_NOT_SET_UP, OAuthStrings.GH_NOT_SET_UP)
    data object StateMismatch : GitHubSignInFailure(OAuthStrings.KEY_GH_STATE_MISMATCH, OAuthStrings.GH_STATE_MISMATCH)
    data object NoCode : GitHubSignInFailure(OAuthStrings.KEY_GH_NO_CODE, OAuthStrings.GH_NO_CODE)
    data object LinkRequired : GitHubSignInFailure(OAuthStrings.KEY_GH_LINK_REQUIRED, OAuthStrings.GH_LINK_REQUIRED)
    data class Unavailable(val detailMessage: String) : GitHubSignInFailure(OAuthStrings.KEY_GH_UNAVAILABLE, detailMessage)
    data class Server(val detailMessage: String) : GitHubSignInFailure(OAuthStrings.KEY_GH_SERVER, detailMessage)
}

data class GitHubOAuthRequest(
    val authorizeUrl: String,
    val state: String,
    val redirectUri: String,
    val pkce: Pkce?,
) {
    override fun toString(): String = "GitHubOAuthRequest(pkce=" + (pkce != null) + ", redirectUri=" + redirectUri + ")"
}

object GitHubOAuth {
    const val AUTHORIZE_ENDPOINT = "https://github.com/login/oauth/authorize"
    const val REDIRECT_URI = "whale://auth/github"
    const val DEFAULT_CLIENT_ID = "Ov23limo3C7Q3LAUmO7U"
    const val SCOPE = "read:user user:email"

    fun isConfigured(clientId: String = DEFAULT_CLIENT_ID): Boolean = clientId.trim().isNotEmpty()

    /**
     * PKCE S256 challenge is attached when [pkce] is non-null. Server /v1/auth/github now forwards
     * code_verifier to GitHub token exchange, so begin() enables S256 PKCE by default (usePkce = true).
     */
    fun authorizeUrl(
        state: String,
        pkce: Pkce? = null,
        clientId: String = DEFAULT_CLIENT_ID,
        redirectUri: String = REDIRECT_URI,
    ): String {
        val id = clientId.trim()
        if (!isConfigured(id)) throw GitHubSignInFailure.NotSetUp
        val nonce = state.trim()
        if (nonce.isEmpty()) throw GitHubSignInFailure.Unavailable(OAuthStrings.GH_UNAVAILABLE)
        val builder = AUTHORIZE_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", id)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("scope", SCOPE)
            .addQueryParameter("state", nonce)
            .addQueryParameter("allow_signup", "true")
        if (pkce != null) {
            builder.addQueryParameter("code_challenge", pkce.challenge)
                .addQueryParameter("code_challenge_method", Pkce.METHOD)
        }
        return builder.build().toString()
    }

    fun begin(
        clientId: String = DEFAULT_CLIENT_ID,
        redirectUri: String = REDIRECT_URI,
        usePkce: Boolean = true,
    ): GitHubOAuthRequest {
        val state = Pkce.makeState()
        val pkce = if (usePkce) Pkce.make() else null
        return GitHubOAuthRequest(
            authorizeUrl = authorizeUrl(state, pkce, clientId, redirectUri),
            state = state,
            redirectUri = redirectUri,
            pkce = pkce,
        )
    }

    fun codeFromCallback(
        callback: String,
        expectedState: String,
        redirectUri: String = REDIRECT_URI,
    ): String {
        val uri = runCatching { java.net.URI(callback) }.getOrNull()
            ?: throw GitHubSignInFailure.Unavailable(OAuthStrings.GH_UNAVAILABLE)
        val registered = runCatching { java.net.URI(redirectUri) }.getOrNull()
            ?: throw GitHubSignInFailure.Unavailable(OAuthStrings.GH_UNAVAILABLE)
        val schemeOk = uri.scheme?.lowercase() == registered.scheme?.lowercase()
        val hostOk = uri.host?.lowercase() == registered.host?.lowercase()
        val pathOk = (uri.path ?: "") == (registered.path ?: "")
        if (!schemeOk || !hostOk || !pathOk || expectedState.isEmpty()) {
            throw GitHubSignInFailure.Unavailable("That wasn't the reply to this sign-in. Try again.")
        }
        val queryParams = decodeFormParams(uri.rawQuery)
        val fragmentParams = decodeFormParams(uri.rawFragment)
        val stateValue = fragmentParams["state"] ?: queryParams["state"]
        if (stateValue == null || !Pkce.constantTimeEquals(stateValue, expectedState)) {
            throw GitHubSignInFailure.StateMismatch
        }
        if (fragmentParams.containsKey("error") || queryParams.containsKey("error")) {
            throw GitHubSignInFailure.Denied
        }
        val code = (fragmentParams["code"] ?: queryParams["code"])?.trim().orEmpty()
        if (code.isEmpty()) throw GitHubSignInFailure.NoCode
        return code
    }

    fun failure(forError: Throwable): GitHubSignInFailure = when (forError) {
        is GitHubSignInFailure -> forError
        is AccountApiException -> when (forError) {
            AccountApiException.GithubRejected -> GitHubSignInFailure.Denied
            AccountApiException.NotConfigured -> GitHubSignInFailure.NotConfigured
            AccountApiException.Suspended -> GitHubSignInFailure.Server(AccountStrings.ERROR_SUSPENDED)
            AccountApiException.LinkRequired -> GitHubSignInFailure.LinkRequired
            AccountApiException.RateLimited -> GitHubSignInFailure.Server(AccountStrings.ERROR_RATE_LIMITED)
            is AccountApiException.Http -> when {
                forError.status == 503 || forError.errorCode == "not_configured" -> GitHubSignInFailure.NotConfigured
                forError.status == 401 -> GitHubSignInFailure.Denied
                forError.status == 409 && forError.errorCode == "link_required" -> GitHubSignInFailure.LinkRequired
                forError.status == 429 -> GitHubSignInFailure.Server(AccountStrings.ERROR_RATE_LIMITED)
                else -> GitHubSignInFailure.Server(OAuthStrings.GH_SERVER)
            }
            else -> GitHubSignInFailure.Server(forError.userMessage)
        }
        else -> GitHubSignInFailure.Server(OAuthStrings.GH_SERVER)
    }
}

sealed class AppleSignInFailure(
    val stringKey: String,
    val userMessage: String,
) : Exception(userMessage) {
    data object Cancelled : AppleSignInFailure(OAuthStrings.KEY_APPLE_CANCELLED, OAuthStrings.APPLE_CANCELLED)
    data object Denied : AppleSignInFailure(OAuthStrings.KEY_APPLE_DENIED, OAuthStrings.APPLE_DENIED)
    data object NotSetUp : AppleSignInFailure(OAuthStrings.KEY_APPLE_NOT_SET_UP, OAuthStrings.APPLE_NOT_SET_UP)
    data object StateMismatch : AppleSignInFailure(OAuthStrings.KEY_APPLE_STATE_MISMATCH, OAuthStrings.APPLE_STATE_MISMATCH)
    data object MissingIdentityToken : AppleSignInFailure(OAuthStrings.KEY_APPLE_MISSING_ID_TOKEN, OAuthStrings.APPLE_MISSING_ID_TOKEN)
    data class Unavailable(val detailMessage: String) : AppleSignInFailure(OAuthStrings.KEY_APPLE_UNAVAILABLE, detailMessage)
}

/**
 * Sign in with Apple web authorization config for Android.
 * Default is response_type=id_token with response_mode=fragment so Custom Tabs receives id_token directly
 * on a custom-scheme URI without code exchange; id_token is bound to this attempt by Apple nonce (SHA-256).
 * response_mode=form_post is supported for explicit HTTPS redirectUri configurations, but Apple POSTs the
 * body to that HTTPS endpoint rather than to a custom scheme, so delivery to the app requires an external
 * HTTPS receiver/bridge; feed that POST body into AppleWebOAuth.parseFormPost.
 */
data class AppleWebOAuthConfig(
    /** Apple Services ID or App ID; must match server accepted aud (APPLE_BUNDLE_ID) for id_token to verify. */
    val clientId: String = "dev.dsh.Whale",
    /** Redirect URI registered in Apple Developer console; custom scheme uses fragment mode. */
    val redirectUri: String = "whale://auth/apple",
    /** Optional scopes (Apple requires form_post when scopes include name/email; keep default empty for fragment). */
    val scope: String = "",
    val responseType: String = "id_token",
    val responseMode: String = "fragment",
) {
    val effectiveResponseMode: String get() = responseMode
}

data class AppleOAuthRequest(
    val authorizeUrl: String,
    val state: String,
    val rawNonce: String,
    val redirectUri: String,
) {
    override fun toString(): String = "AppleOAuthRequest(redirectUri=" + redirectUri + ", rawNonce=<redacted>)"
}

data class AppleOAuthCallback(
    val identityToken: String,
    val code: String?,
    val rawNonce: String,
    val state: String,
) {
    override fun toString(): String = "AppleOAuthCallback(identityToken=<redacted>)"
}

/** Sign in with Apple web authorization flow for Android (Custom Tabs + id_token + SHA-256 nonce binding). */
object AppleWebOAuth {
    const val AUTHORIZE_ENDPOINT = "https://appleid.apple.com/auth/authorize"

    fun isConfigured(config: AppleWebOAuthConfig): Boolean =
        config.clientId.trim().isNotEmpty() && config.redirectUri.trim().isNotEmpty()

    /**
     * Builds the Apple web authorize URL. No code_challenge is attached: for the default id_token flow there
     * is no client/server code exchange to verify a PKCE verifier (nonce SHA-256 binds the identity token).
     */
    fun begin(config: AppleWebOAuthConfig = AppleWebOAuthConfig()): AppleOAuthRequest {
        if (!isConfigured(config)) throw AppleSignInFailure.NotSetUp
        val state = Pkce.makeState()
        val nonce = AppleNonce.make()
        val builder = AUTHORIZE_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", config.clientId.trim())
            .addQueryParameter("redirect_uri", config.redirectUri.trim())
            .addQueryParameter("response_type", config.responseType)
            .addQueryParameter("response_mode", config.effectiveResponseMode)
            .addQueryParameter("state", state)
            .addQueryParameter("nonce", nonce.hashed)
        if (config.scope.isNotBlank()) builder.addQueryParameter("scope", config.scope.trim())
        return AppleOAuthRequest(
            authorizeUrl = builder.build().toString(),
            state = state,
            rawNonce = nonce.raw,
            redirectUri = config.redirectUri,
        )
    }

    /** Parses Custom Tab redirect URIs; handles both query and fragment values (fragment wins). */
    fun parseCallback(callback: String, request: AppleOAuthRequest): AppleOAuthCallback {
        val uri = runCatching { java.net.URI(callback) }.getOrNull()
            ?: throw AppleSignInFailure.Unavailable(OAuthStrings.APPLE_UNAVAILABLE)
        val expected = runCatching { java.net.URI(request.redirectUri) }.getOrNull()
            ?: throw AppleSignInFailure.Unavailable(OAuthStrings.APPLE_UNAVAILABLE)
        if (uri.scheme?.lowercase() != expected.scheme?.lowercase()) throw AppleSignInFailure.Unavailable(OAuthStrings.APPLE_UNAVAILABLE)
        if (!expected.host.isNullOrEmpty() && uri.host?.lowercase() != expected.host.lowercase()) {
            throw AppleSignInFailure.Unavailable(OAuthStrings.APPLE_UNAVAILABLE)
        }
        val query = decodeFormParams(uri.rawQuery)
        val fragment = decodeFormParams(uri.rawFragment)
        return verifyAndExtract(query + fragment, request)
    }

    /** Parses application/x-www-form-urlencoded POST bodies when response_mode=form_post is used. */
    fun parseFormPost(body: String, request: AppleOAuthRequest): AppleOAuthCallback =
        verifyAndExtract(decodeFormParams(body), request)

    private fun verifyAndExtract(params: Map<String, String>, request: AppleOAuthRequest): AppleOAuthCallback {
        val returnedState = params["state"]
        if (returnedState.isNullOrEmpty() || request.state.isEmpty() ||
            !Pkce.constantTimeEquals(returnedState, request.state)
        ) {
            throw AppleSignInFailure.StateMismatch
        }
        val error = params["error"]
        if (error != null) {
            if (error == "user_cancelled_authorize") throw AppleSignInFailure.Cancelled
            throw AppleSignInFailure.Denied
        }
        val idToken = params["id_token"]?.trim().orEmpty()
        if (idToken.isEmpty()) throw AppleSignInFailure.MissingIdentityToken
        val code = params["code"]?.trim()?.takeIf { it.isNotEmpty() }
        return AppleOAuthCallback(
            identityToken = idToken,
            code = code,
            rawNonce = request.rawNonce,
            state = request.state,
        )
    }
}

/** Opens an OAuth authorization URL in a Chrome Custom Tab; returns false if no browser can handle it. */
class CustomTabsWebOAuthLauncher(private val context: Context) {
    fun open(authorizeUrl: String): Boolean = try {
        val intent = CustomTabsIntent.Builder().setShowTitle(true).build()
        intent.launchUrl(context, android.net.Uri.parse(authorizeUrl))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
