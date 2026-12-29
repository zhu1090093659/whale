package dev.dsh.whale.account

import kotlinx.coroutines.CancellationException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string

/**
 * User-facing English strings with stable resource keys.
 * Keys in [all] can be written 1:1 into res/values/strings.xml; callers showing UI text may resolve
 * them through string resources while domain and tests read [AccountApiException.userMessage].
 */
object AccountStrings {
    const val KEY_UNAUTHORIZED = "account_error_unauthorized"
    const val ERROR_UNAUTHORIZED = "Sign-in couldn't be verified. Try again."
    const val KEY_SUSPENDED = "account_error_suspended"
    const val ERROR_SUSPENDED = "This account is suspended. Contact support."
    const val KEY_MISSING_SESSION = "account_error_missing_session"
    const val ERROR_MISSING_SESSION = "You aren't signed in"
    const val KEY_SERVICE_NOT_CONFIGURED = "account_error_service_not_configured"
    const val ERROR_SERVICE_NOT_CONFIGURED = "The account service isn't configured. Set an account server address first."
    const val KEY_GITHUB_REJECTED = "account_error_github_rejected"
    const val ERROR_GITHUB_REJECTED = "GitHub refused this sign-in. Try again, or use Sign in with Apple."
    const val KEY_NOT_CONFIGURED = "account_error_not_configured"
    const val ERROR_NOT_CONFIGURED = "GitHub sign-in is switched off on this server."
    const val KEY_IDENTITY_TAKEN = "account_error_identity_taken"
    const val ERROR_IDENTITY_TAKEN = "That GitHub account already belongs to another Whale account. Sign in with it there."
    const val KEY_PROVIDER_ALREADY_LINKED = "account_error_provider_already_linked"
    const val ERROR_PROVIDER_ALREADY_LINKED = "This account already has a different GitHub login linked. Unlink that one first."
    const val KEY_LAST_IDENTITY = "account_error_last_identity"
    const val ERROR_LAST_IDENTITY = "This is the only way into your account. Add another sign-in method before unlinking it."
    const val KEY_LINK_REQUIRED = "account_error_link_required"
    const val ERROR_LINK_REQUIRED = "This email already belongs to another Whale account. Sign in with that account, then link GitHub from Settings."
    const val KEY_RATE_LIMITED = "account_error_rate_limited"
    const val ERROR_RATE_LIMITED = "Too many sign-in attempts. Wait a minute and try again."
    const val KEY_NOT_FOUND = "account_error_not_found"
    const val ERROR_NOT_FOUND = "That sign-in method isn't linked to this account."
    const val KEY_TIER_REQUIRED = "account_error_tier_required"
    const val ERROR_TIER_REQUIRED = "The private relay is part of Plus and Pro."
    const val KEY_VAULT_LIMIT = "account_error_vault_limit"
    const val ERROR_VAULT_LIMIT = "This account already has 16 hosts saved. Remove one before adding another."
    const val KEY_PAYLOAD_TOO_LARGE = "account_error_payload_too_large"
    const val ERROR_PAYLOAD_TOO_LARGE = "That saved pairing is too large to upload."
    const val KEY_HTTP = "account_error_http"
    const val ERROR_HTTP = "The account service returned an error. Try again."
    const val KEY_UNREACHABLE = "account_error_unreachable"
    const val ERROR_UNREACHABLE = "The account service couldn't be reached. Check this phone's network, then try again."
    const val KEY_TRANSPORT = "account_error_transport"
    const val ERROR_TRANSPORT = "The connection to the account service failed. Try again."
    const val KEY_TLS_REJECTED = "account_error_tls_rejected"
    const val ERROR_TLS_REJECTED = "The secure connection to the account service failed. Turn off any VPN or proxy node, then try again; if it still fails, its certificate is the problem."
    const val KEY_MALFORMED = "account_error_malformed"
    const val ERROR_MALFORMED = "The account service reply couldn't be read."
    const val KEY_SESSION_ENDED = "account_notice_session_ended"
    const val NOTICE_SESSION_ENDED = "Your session ended. Sign in again."
    const val KEY_SERVICE_CHANGED = "account_notice_service_changed"
    const val NOTICE_SERVICE_CHANGED = "The account service changed. Sign in again."
    const val KEY_HOST_QUOTA = "account_error_host_quota"
    const val ERROR_HOST_QUOTA = "Official relays support up to two hosts. Use a self-hosted relay or LAN for additional hosts."

    val all: Map<String, String> = mapOf(
        KEY_UNAUTHORIZED to ERROR_UNAUTHORIZED,
        KEY_SUSPENDED to ERROR_SUSPENDED,
        KEY_MISSING_SESSION to ERROR_MISSING_SESSION,
        KEY_SERVICE_NOT_CONFIGURED to ERROR_SERVICE_NOT_CONFIGURED,
        KEY_GITHUB_REJECTED to ERROR_GITHUB_REJECTED,
        KEY_NOT_CONFIGURED to ERROR_NOT_CONFIGURED,
        KEY_IDENTITY_TAKEN to ERROR_IDENTITY_TAKEN,
        KEY_PROVIDER_ALREADY_LINKED to ERROR_PROVIDER_ALREADY_LINKED,
        KEY_LAST_IDENTITY to ERROR_LAST_IDENTITY,
        KEY_LINK_REQUIRED to ERROR_LINK_REQUIRED,
        KEY_RATE_LIMITED to ERROR_RATE_LIMITED,
        KEY_NOT_FOUND to ERROR_NOT_FOUND,
        KEY_TIER_REQUIRED to ERROR_TIER_REQUIRED,
        KEY_VAULT_LIMIT to ERROR_VAULT_LIMIT,
        KEY_PAYLOAD_TOO_LARGE to ERROR_PAYLOAD_TOO_LARGE,
        KEY_HTTP to ERROR_HTTP,
        KEY_UNREACHABLE to ERROR_UNREACHABLE,
        KEY_TRANSPORT to ERROR_TRANSPORT,
        KEY_TLS_REJECTED to ERROR_TLS_REJECTED,
        KEY_MALFORMED to ERROR_MALFORMED,
        KEY_SESSION_ENDED to NOTICE_SESSION_ENDED,
        KEY_SERVICE_CHANGED to NOTICE_SERVICE_CHANGED,
        KEY_HOST_QUOTA to ERROR_HOST_QUOTA,
    )
}

interface UserFacingError {
    val stringKey: String
    val userMessage: String
}

sealed class AccountApiException(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause), UserFacingError {
    abstract override val stringKey: String
    abstract override val userMessage: String

    data object Unauthorized : AccountApiException("unauthorized") {
        override val stringKey = AccountStrings.KEY_UNAUTHORIZED
        override val userMessage = AccountStrings.ERROR_UNAUTHORIZED
    }

    data object Suspended : AccountApiException("suspended") {
        override val stringKey = AccountStrings.KEY_SUSPENDED
        override val userMessage = AccountStrings.ERROR_SUSPENDED
    }

    data object MissingSession : AccountApiException("missing session") {
        override val stringKey = AccountStrings.KEY_MISSING_SESSION
        override val userMessage = AccountStrings.ERROR_MISSING_SESSION
    }

    data object ServiceNotConfigured : AccountApiException("account service not configured") {
        override val stringKey = AccountStrings.KEY_SERVICE_NOT_CONFIGURED
        override val userMessage = AccountStrings.ERROR_SERVICE_NOT_CONFIGURED
    }

    data object GithubRejected : AccountApiException("github rejected") {
        override val stringKey = AccountStrings.KEY_GITHUB_REJECTED
        override val userMessage = AccountStrings.ERROR_GITHUB_REJECTED
    }

    data object NotConfigured : AccountApiException("not_configured") {
        override val stringKey = AccountStrings.KEY_NOT_CONFIGURED
        override val userMessage = AccountStrings.ERROR_NOT_CONFIGURED
    }

    data object IdentityTaken : AccountApiException("identity_taken") {
        override val stringKey = AccountStrings.KEY_IDENTITY_TAKEN
        override val userMessage = AccountStrings.ERROR_IDENTITY_TAKEN
    }

    data object ProviderAlreadyLinked : AccountApiException("provider_already_linked") {
        override val stringKey = AccountStrings.KEY_PROVIDER_ALREADY_LINKED
        override val userMessage = AccountStrings.ERROR_PROVIDER_ALREADY_LINKED
    }

    data object LastIdentity : AccountApiException("last_identity") {
        override val stringKey = AccountStrings.KEY_LAST_IDENTITY
        override val userMessage = AccountStrings.ERROR_LAST_IDENTITY
    }

    data object LinkRequired : AccountApiException("link_required") {
        override val stringKey = AccountStrings.KEY_LINK_REQUIRED
        override val userMessage = AccountStrings.ERROR_LINK_REQUIRED
    }

    data object RateLimited : AccountApiException("rate_limited") {
        override val stringKey = AccountStrings.KEY_RATE_LIMITED
        override val userMessage = AccountStrings.ERROR_RATE_LIMITED
    }

    data object NotFound : AccountApiException("not_found") {
        override val stringKey = AccountStrings.KEY_NOT_FOUND
        override val userMessage = AccountStrings.ERROR_NOT_FOUND
    }

    data object TierRequired : AccountApiException("tier-required") {
        override val stringKey = AccountStrings.KEY_TIER_REQUIRED
        override val userMessage = AccountStrings.ERROR_TIER_REQUIRED
    }

    data object VaultLimit : AccountApiException("vault_limit") {
        override val stringKey = AccountStrings.KEY_VAULT_LIMIT
        override val userMessage = AccountStrings.ERROR_VAULT_LIMIT
    }

    data object PayloadTooLarge : AccountApiException("payload_too_large") {
        override val stringKey = AccountStrings.KEY_PAYLOAD_TOO_LARGE
        override val userMessage = AccountStrings.ERROR_PAYLOAD_TOO_LARGE
    }

    data class Http(val status: Int, val errorCode: String?) : AccountApiException("http $status" + (errorCode?.let { ": " + it } ?: "")) {
        override val stringKey = AccountStrings.KEY_HTTP
        override val userMessage = AccountStrings.ERROR_HTTP
    }

    data class Unreachable(val detail: String) : AccountApiException("unreachable: $detail") {
        override val stringKey = AccountStrings.KEY_UNREACHABLE
        override val userMessage = AccountStrings.ERROR_UNREACHABLE
    }

    data class Transport(val detail: String) : AccountApiException("transport: $detail") {
        override val stringKey = AccountStrings.KEY_TRANSPORT
        override val userMessage = AccountStrings.ERROR_TRANSPORT
    }

    data class TlsRejected(val detail: String) : AccountApiException("tls rejected: $detail") {
        override val stringKey = AccountStrings.KEY_TLS_REJECTED
        override val userMessage = AccountStrings.ERROR_TLS_REJECTED
    }

    data class Malformed(val detail: String) : AccountApiException("malformed: $detail") {
        override val stringKey = AccountStrings.KEY_MALFORMED
        override val userMessage = AccountStrings.ERROR_MALFORMED
    }
}

internal fun wireString(obj: JsonObject, key: String): String =
    obj.string(key)?.takeIf { it.isNotEmpty() } ?: throw AccountApiException.Malformed("missing string field " + key)

internal fun wireLong(obj: JsonObject, key: String): Long =
    obj.long(key) ?: throw AccountApiException.Malformed("missing integer field " + key)

internal fun wireObject(obj: JsonObject, key: String): JsonObject =
    obj.obj(key) ?: throw AccountApiException.Malformed("missing object field " + key)

internal fun parseWireObject(text: String): JsonObject = try {
    WireJson.parseToJsonElement(text) as? JsonObject ?: throw AccountApiException.Malformed("reply is not a JSON object")
} catch (e: AccountApiException) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw AccountApiException.Malformed("reply is not valid JSON")
}

enum class AccountProvider(val wire: String, val title: String) {
    APPLE("apple", "Apple"),
    GITHUB("github", "GitHub");

    companion object {
        fun fromWire(raw: String?): AccountProvider? = entries.firstOrNull { it.wire == raw }
    }
}

enum class AccountTier(val wire: String, val title: String, val rank: Int) {
    FREE("free", "Free", 0),
    PLUS("plus", "Plus", 1),
    PRO("pro", "Pro", 2);

    companion object {
        fun fromWire(raw: String?): AccountTier = entries.firstOrNull { it.wire == (raw ?: "").lowercase() } ?: FREE
    }
}

data class Entitlement(
    val tier: AccountTier,
    val source: String? = null,
    val trialEndsAtEpochSeconds: Long? = null,
    val expiresAtEpochSeconds: Long? = null,
) {
    val isPaid: Boolean get() = tier != AccountTier.FREE

    fun trialDaysRemaining(nowEpochSeconds: Long): Int? {
        val end = trialEndsAtEpochSeconds ?: return null
        val seconds = end - nowEpochSeconds
        if (seconds <= 0L) return 0
        return ((seconds + 86_399L) / 86_400L).toInt()
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("tier", tier.wire)
        source?.let { put("source", it) }
        trialEndsAtEpochSeconds?.let { put("trialEndsAt", it) }
        expiresAtEpochSeconds?.let { put("expiresAt", it) }
    }

    companion object {
        fun fromJson(obj: JsonObject): Entitlement = Entitlement(
            tier = AccountTier.fromWire(obj.string("tier")),
            source = obj.string("source"),
            trialEndsAtEpochSeconds = obj.long("trialEndsAt"),
            expiresAtEpochSeconds = obj.long("expiresAt"),
        )
    }
}

data class AccountUser(
    val id: String,
    val email: String? = null,
    val emailIsPrivate: Boolean = false,
    val displayName: String? = null,
    val createdAtEpochSeconds: Long,
    val appAccountToken: String? = null,
) {
    val resolvedAppAccountToken: String
        get() {
            val explicit = appAccountToken?.trim()
            if (!explicit.isNullOrEmpty()) return explicit.lowercase()
            val direct = runCatching { UUID.fromString(id) }.getOrNull()
            if (direct != null) return direct.toString()
            val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            val b = digest.copyOf(16)
            b[6] = ((b[6].toInt() and 0x0F) or 0x40).toByte()
            b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
            val buf = ByteBuffer.wrap(b)
            return UUID(buf.long, buf.long).toString()
        }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        email?.let { put("email", it) }
        put("emailIsPrivate", emailIsPrivate)
        displayName?.let { put("displayName", it) }
        put("createdAt", createdAtEpochSeconds)
        appAccountToken?.let { put("appAccountToken", it) }
    }

    companion object {
        const val UNCLAIMED_APP_ACCOUNT_TOKEN = "00000000-0000-0000-0000-000000000000"

        fun fromJson(obj: JsonObject): AccountUser = AccountUser(
            id = wireString(obj, "id"),
            email = obj.string("email"),
            emailIsPrivate = obj.bool("emailIsPrivate") ?: false,
            displayName = obj.string("displayName"),
            createdAtEpochSeconds = wireLong(obj, "createdAt"),
            appAccountToken = obj.string("appAccountToken"),
        )
    }
}

data class PairingVaultStamp(val updatedAtEpochSeconds: Long) {
    fun toJson(): JsonObject = buildJsonObject { put("updatedAt", updatedAtEpochSeconds) }

    companion object {
        fun fromJson(obj: JsonObject): PairingVaultStamp =
            PairingVaultStamp(wireLong(obj, "updatedAt"))
    }
}

data class PairingVaultRecord(
    val ciphertext: String,
    val nonce: String,
    val keyId: String,
    val updatedAtEpochSeconds: Long,
) {
    companion object {
        fun fromJson(obj: JsonObject): PairingVaultRecord = PairingVaultRecord(
            ciphertext = wireString(obj, "ciphertext"),
            nonce = wireString(obj, "nonce"),
            keyId = wireString(obj, "keyId"),
            updatedAtEpochSeconds = wireLong(obj, "updatedAt"),
        )
    }
}

data class PairingVaultHostRecord(
    val hostId: String,
    val ciphertext: String,
    val nonce: String,
    val keyId: String,
    val updatedAtEpochSeconds: Long,
) {
    companion object {
        fun fromJson(obj: JsonObject): PairingVaultHostRecord = PairingVaultHostRecord(
            hostId = obj.string("hostId") ?: "",
            ciphertext = wireString(obj, "ciphertext"),
            nonce = wireString(obj, "nonce"),
            keyId = wireString(obj, "keyId"),
            updatedAtEpochSeconds = wireLong(obj, "updatedAt"),
        )
    }
}

data class AuthProviders(val apple: Boolean, val github: Boolean) {
    companion object {
        val APPLE_ONLY = AuthProviders(apple = true, github = false)

        fun fromJson(obj: JsonObject): AuthProviders = AuthProviders(
            apple = obj.bool("apple") ?: false,
            github = obj.bool("github") ?: false,
        )
    }
}

data class AccountIdentity(val provider: AccountProvider, val createdAtEpochSeconds: Long) {
    fun toJson(): JsonObject = buildJsonObject {
        put("provider", provider.wire)
        put("createdAt", createdAtEpochSeconds)
    }

    companion object {
        fun fromJsonOrNull(element: JsonElement?): AccountIdentity? {
            val obj = element as? JsonObject ?: return null
            val provider = AccountProvider.fromWire(obj.string("provider")) ?: return null
            val createdAt = obj.long("createdAt") ?: return null
            return AccountIdentity(provider, createdAt)
        }

        fun decodeList(value: JsonElement?): List<AccountIdentity> {
            val arr = value as? kotlinx.serialization.json.JsonArray ?: return emptyList()
            return arr.mapNotNull(::fromJsonOrNull)
                .sortedWith(compareBy({ it.createdAtEpochSeconds }, { it.provider.wire }))
        }
    }
}

data class AccountBootstrap(
    val sessionToken: String,
    val expiresAtEpochSeconds: Long,
    val user: AccountUser,
    val entitlement: Entitlement,
    val pairingVault: PairingVaultStamp?,
    val identities: List<AccountIdentity>,
) {
    override fun toString(): String =
        "AccountBootstrap(sessionToken=<redacted>, expiresAt=" + expiresAtEpochSeconds + ", user=" + user.id + ", tier=" + entitlement.tier.wire + ")"

    companion object {
        fun fromJson(obj: JsonObject): AccountBootstrap = AccountBootstrap(
            sessionToken = wireString(obj, "sessionToken"),
            expiresAtEpochSeconds = wireLong(obj, "expiresAt"),
            user = AccountUser.fromJson(wireObject(obj, "user")),
            entitlement = Entitlement.fromJson(wireObject(obj, "entitlement")),
            pairingVault = obj.obj("pairingVault")?.let(PairingVaultStamp::fromJson),
            identities = AccountIdentity.decodeList(obj["identities"]),
        )
    }
}

data class AccountProfile(
    val user: AccountUser,
    val entitlement: Entitlement,
    val pairingVault: PairingVaultStamp?,
    val identities: List<AccountIdentity>,
) {
    companion object {
        fun fromJson(obj: JsonObject): AccountProfile = AccountProfile(
            user = AccountUser.fromJson(wireObject(obj, "user")),
            entitlement = Entitlement.fromJson(wireObject(obj, "entitlement")),
            pairingVault = obj.obj("pairingVault")?.let(PairingVaultStamp::fromJson),
            identities = AccountIdentity.decodeList(obj["identities"]),
        )
    }
}

data class AccountAssertion(val assertion: String, val expiresAtEpochSeconds: Long) {
    override fun toString(): String = "AccountAssertion(assertion=<redacted>, expiresAt=" + expiresAtEpochSeconds + ")"

    companion object {
        fun fromJson(obj: JsonObject): AccountAssertion =
            AccountAssertion(wireString(obj, "assertion"), wireLong(obj, "expiresAt"))
    }
}

data class RelayGrant(val grant: String, val expiresAtEpochSeconds: Long, val tier: AccountTier) {
    override fun toString(): String = "RelayGrant(grant=<redacted>, expiresAt=" + expiresAtEpochSeconds + ", tier=" + tier.wire + ")"

    companion object {
        fun fromJson(obj: JsonObject): RelayGrant = RelayGrant(
            grant = wireString(obj, "grant"),
            expiresAtEpochSeconds = wireLong(obj, "expiresAt"),
            tier = AccountTier.fromWire(obj.string("tier")),
        )
    }
}

data class AccountSession(
    val token: String,
    val expiresAtEpochSeconds: Long,
    val user: AccountUser,
) {
    override fun toString(): String =
        "AccountSession(token=<redacted>, expiresAt=" + expiresAtEpochSeconds + ", userId=" + user.id + ")"

    fun toJson(): JsonObject = buildJsonObject {
        put("token", token)
        put("expiresAt", expiresAtEpochSeconds)
        put("user", user.toJson())
    }

    companion object {
        fun fromBootstrap(bootstrap: AccountBootstrap) =
            AccountSession(bootstrap.sessionToken, bootstrap.expiresAtEpochSeconds, bootstrap.user)

        fun fromJson(obj: JsonObject): AccountSession = AccountSession(
            token = wireString(obj, "token"),
            expiresAtEpochSeconds = wireLong(obj, "expiresAt"),
            user = AccountUser.fromJson(wireObject(obj, "user")),
        )
    }
}

enum class PushEnvironment(val wire: String) {
    SANDBOX("sandbox"),
    PRODUCTION("production");
}
