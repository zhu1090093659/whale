package dev.dsh.whale.account

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.string

object ServiceEndpoints {
    const val ACCOUNT_SERVICE_DEFAULT = "https://account.chatwithai.icu"
    const val TEAM_HUB_DEFAULT = "https://hub.chatwithai.icu"
}

sealed class ServiceAddressException(
    val stringKey: String,
    val userMessage: String,
) : Exception(userMessage) {
    data object Empty : ServiceAddressException("account_address_empty", "Enter an address, for example https://account.example.com.")
    data object Malformed : ServiceAddressException("account_address_malformed", "That isn't an address. Enter the server's origin, for example https://account.example.com.")
    data object MissingScheme : ServiceAddressException("account_address_missing_scheme", "Start the address with https://.")
    data class SchemeNotHttps(val scheme: String) : ServiceAddressException("account_address_scheme_https", "This address starts with " + scheme + "://. It has to be https://, or the sign-in would travel in the clear.")
    data object CredentialsNotAllowed : ServiceAddressException("account_address_no_credentials", "Leave a user name and password out of the address.")
    data object MissingHost : ServiceAddressException("account_address_missing_host", "That address has no server name after https://.")
    data class PathNotAllowed(val path: String) : ServiceAddressException("account_address_no_path", "Use the server's origin only: drop " + path + " from the end.")
    data object QueryNotAllowed : ServiceAddressException("account_address_no_query", "Use the server's origin only: drop the ?… query.")
    data object FragmentNotAllowed : ServiceAddressException("account_address_no_fragment", "Use the server's origin only: drop the #… fragment.")

    companion object {
        val allKeys: List<String> = listOf(
            "account_address_empty",
            "account_address_malformed",
            "account_address_missing_scheme",
            "account_address_scheme_https",
            "account_address_no_credentials",
            "account_address_missing_host",
            "account_address_no_path",
            "account_address_no_query",
            "account_address_no_fragment",
        )
    }
}

/** HTTPS-only service origin (no credentials, path, query or fragment); canonical form drops root slash and :443. */
class ServiceOrigin private constructor(private val canonicalHttpUrl: HttpUrl) {
    val host: String get() = canonicalHttpUrl.host
    val originString: String
        get() = buildString {
            append("https://")
            val h = canonicalHttpUrl.host
            if (':' in h && !h.startsWith("[")) append('[').append(h).append(']') else append(h)
            if (canonicalHttpUrl.port != 443) append(':').append(canonicalHttpUrl.port)
        }
    val url: HttpUrl get() = canonicalHttpUrl

    override fun equals(other: Any?): Boolean = other is ServiceOrigin && other.originString == originString
    override fun hashCode(): Int = originString.hashCode()
    override fun toString(): String = originString

    constructor(text: String) : this(parseCanonical(text))

    companion object {
        private fun parseCanonical(text: String): HttpUrl {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) throw ServiceAddressException.Empty
            if (trimmed.any { it.isWhitespace() }) throw ServiceAddressException.Malformed
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: throw ServiceAddressException.Malformed
            val rawScheme = uri.scheme?.takeIf { it.isNotEmpty() } ?: throw ServiceAddressException.MissingScheme
            val scheme = rawScheme.lowercase()
            if (scheme != "https") throw ServiceAddressException.SchemeNotHttps(scheme)
            if (uri.rawUserInfo != null) throw ServiceAddressException.CredentialsNotAllowed
            val httpUrl = trimmed.toHttpUrlOrNull() ?: throw ServiceAddressException.Malformed
            if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty()) throw ServiceAddressException.CredentialsNotAllowed
            if (httpUrl.host.isBlank()) throw ServiceAddressException.MissingHost
            val path = httpUrl.encodedPath
            if (path.isNotEmpty() && path != "/") throw ServiceAddressException.PathNotAllowed(path)
            if (!httpUrl.encodedQuery.isNullOrEmpty()) throw ServiceAddressException.QueryNotAllowed
            if (!httpUrl.encodedFragment.isNullOrEmpty()) throw ServiceAddressException.FragmentNotAllowed
            val builder = HttpUrl.Builder().scheme("https").host(httpUrl.host)
            if (httpUrl.port != 443) builder.port(httpUrl.port)
            return builder.build()
        }

        fun parseOrNull(text: String?): ServiceOrigin? =
            if (text == null) null else runCatching { ServiceOrigin(text) }.getOrNull()
    }
}

data class ServiceAddresses(val accountService: String, val teamHub: String) {
    val validated: ServiceAddresses?
        get() {
            val account = ServiceOrigin.parseOrNull(accountService)?.originString ?: return null
            val hub = ServiceOrigin.parseOrNull(teamHub)?.originString ?: return null
            return ServiceAddresses(account, hub)
        }

    fun replacing(accountService: String? = null, teamHub: String? = null): ServiceAddresses =
        ServiceAddresses(accountService ?: this.accountService, teamHub ?: this.teamHub)

    val hostLine: String
        get() = listOf(accountService, teamHub).joinToString(" · ") {
            ServiceOrigin.parseOrNull(it)?.host ?: it
        }

    fun toJson(): JsonObject = buildJsonObject {
        put("accountService", accountService)
        put("teamHub", teamHub)
    }

    companion object {
        val DEPLOYMENT = ServiceAddresses(
            accountService = ServiceEndpoints.ACCOUNT_SERVICE_DEFAULT,
            teamHub = ServiceEndpoints.TEAM_HUB_DEFAULT,
        )

        fun fromJson(obj: JsonObject): ServiceAddresses = ServiceAddresses(
            accountService = obj.string("accountService") ?: "",
            teamHub = obj.string("teamHub") ?: "",
        )
    }
}

class ServiceAddressDraft(
    accountService: String,
    teamHub: String,
    isOpen: Boolean = false,
    failure: String? = null,
    private var stored: ServiceAddresses,
) {
    var accountService: String = accountService
        private set
    var teamHub: String = teamHub
        private set
    var isOpen: Boolean = isOpen
        private set
    var failure: String? = failure
        private set

    constructor(addresses: ServiceAddresses = ServiceAddresses.DEPLOYMENT) : this(
        accountService = ServiceOrigin(addresses.accountService).originString,
        teamHub = ServiceOrigin(addresses.teamHub).originString,
        stored = addresses,
    )

    val isDirty: Boolean
        get() = synchronized(this) {
            accountService.trim() != stored.accountService || teamHub.trim() != stored.teamHub
        }

    val summary: String get() = synchronized(this) { stored.hostLine }

    @Synchronized
    fun edit(accountService: String? = null, teamHub: String? = null) {
        accountService?.let { this.accountService = it }
        teamHub?.let { this.teamHub = it }
    }

    @Synchronized
    fun saved(addresses: ServiceAddresses) {
        accountService = ServiceOrigin(addresses.accountService).originString
        teamHub = ServiceOrigin(addresses.teamHub).originString
        stored = addresses
        failure = null
        isOpen = false
    }

    @Synchronized
    fun refused(error: Throwable) {
        failure = when (error) {
            is ServiceAddressException -> error.userMessage
            is AccountApiException -> error.userMessage
            else -> error.message ?: "The server address couldn't be saved."
        }
        isOpen = true
    }

    @Synchronized
    fun reload(addresses: ServiceAddresses) {
        accountService = addresses.accountService
        teamHub = addresses.teamHub
        stored = addresses
    }
}

data class ServiceProbeVerdict(
    val origin: String,
    val answer: Answer,
    val healthStatus: Int? = null,
) {
    sealed interface Answer {
        data class Service(val apple: Boolean, val github: Boolean) : Answer
        data class Status(val code: Int) : Answer
        data object NotJson : Answer
        data object NoProviderKeys : Answer
        data class Unreachable(val detail: String) : Answer
    }

    val isAccountService: Boolean get() = answer is Answer.Service

    val reason: String?
        get() {
            val label = hostLabel(origin)
            val health = healthClause()
            return when (val a = answer) {
                is Answer.Service -> null
                is Answer.Status -> label + " answered /v1/auth/providers with " + a.code + ", so it isn't an account service." + health
                is Answer.NotJson -> label + " answered /v1/auth/providers with something that isn't JSON." + health
                is Answer.NoProviderKeys -> label + " answered /v1/auth/providers without an apple or github entry." + health
                is Answer.Unreachable -> label + " didn't answer: " + a.detail
            }
        }

    fun withHealth(status: Int?): ServiceProbeVerdict = copy(healthStatus = status)

    private fun healthClause(): String =
        if (healthStatus == 200) " Its /healthz answers, so the host is up and serving something else." else ""

    companion object {
        private fun hostLabel(origin: String): String =
            runCatching { URI(origin).host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: origin

        fun judge(origin: String, providers: AccountHttpResponse): ServiceProbeVerdict =
            ServiceProbeVerdict(origin = origin, answer = answerOf(providers.body, providers.status))

        fun unreachable(origin: String, detail: String): ServiceProbeVerdict =
            ServiceProbeVerdict(origin = origin, answer = Answer.Unreachable(detail))

        private fun answerOf(body: String, status: Int): Answer {
            if (status != 200) return Answer.Status(status)
            val obj = runCatching {
                WireJson.parseToJsonElement(body) as? JsonObject
            }.getOrNull() ?: return Answer.NotJson
            val apple = obj.bool("apple")
            val github = obj.bool("github")
            if (apple == null && github == null) return Answer.NoProviderKeys
            return Answer.Service(apple = apple ?: false, github = github ?: false)
        }
    }
}

class ServiceProbeRefusal(val verdict: ServiceProbeVerdict, val canForce: Boolean = true) :
    Exception(verdict.reason ?: "The server address probe failed") {
    val userMessage: String get() = verdict.reason ?: "The server address probe failed"
}

sealed interface ServiceSaveOutcome {
    data object Write : ServiceSaveOutcome
    data class Forced(val line: String) : ServiceSaveOutcome
    data class Refuse(val refusal: ServiceProbeRefusal) : ServiceSaveOutcome
}

class ServiceSaveGate(val candidate: ServiceAddresses, val probes: Boolean) {
    constructor(before: ServiceAddresses, candidate: ServiceAddresses) : this(
        candidate = candidate,
        probes = candidate.accountService != before.accountService,
    )

    fun outcome(verdict: ServiceProbeVerdict, force: Boolean): ServiceSaveOutcome {
        if (verdict.isAccountService) return ServiceSaveOutcome.Write
        val refusal = ServiceProbeRefusal(verdict)
        if (!force) return ServiceSaveOutcome.Refuse(refusal)
        val host = runCatching { URI(verdict.origin).host }.getOrNull() ?: verdict.origin
        return ServiceSaveOutcome.Forced("forced: account service set to " + host + ", which the probe refused")
    }
}

interface ServiceAddressVault {
    fun load(): ServiceAddresses?
    fun save(addresses: ServiceAddresses)
}

class PrefsServiceAddressVault(
    private val prefs: KeyValuePrefs,
    private val key: String = "service-addresses.v1",
) : ServiceAddressVault {
    override fun load(): ServiceAddresses? {
        val raw = prefs.getString(key) ?: return null
        return runCatching {
            val obj = WireJson.parseToJsonElement(raw) as? JsonObject ?: return null
            ServiceAddresses.fromJson(obj)
        }.getOrNull()
    }

    override fun save(addresses: ServiceAddresses) {
        prefs.putString(key, addresses.toJson().toString())
    }
}

/** Probes a candidate account origin against /v1/auth/providers (and /healthz) without saving anything. */
class ServiceProbe(
    private val origin: HttpUrl,
    private val transport: AccountHttpTransport = OkHttpAccountTransport(),
    private val timeoutMillis: Long = 15_000L,
) {
    suspend fun run(): ServiceProbeVerdict {
        val cleanOrigin = origin.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val label = cleanOrigin.toString().removeSuffix("/")
        val providersUrl = cleanOrigin.resolve("/v1/auth/providers")
            ?: return ServiceProbeVerdict.unreachable(label, "invalid address")
        var lastDetail = "no answer"
        repeat(ATTEMPTS) { attempt ->
            try {
                val response = transport.send(
                    "GET",
                    providersUrl,
                    mapOf("Accept" to "application/json"),
                    null,
                    timeoutMillis,
                )
                val verdict = ServiceProbeVerdict.judge(label, response)
                if (verdict.isAccountService) return verdict
                return verdict.withHealth(health(cleanOrigin))
            } catch (e: CancellationException) {
                throw e
            } catch (e: AccountApiException.TlsRejected) {
                lastDetail = "TLS certificate check failed"
            } catch (e: AccountApiException) {
                lastDetail = e.userMessage
            } catch (e: Exception) {
                lastDetail = e.javaClass.simpleName
            }
        }
        return ServiceProbeVerdict.unreachable(label, lastDetail)
    }

    private suspend fun health(origin: HttpUrl): Int? {
        val url = origin.resolve("/healthz") ?: return null
        return try {
            transport.send("GET", url, mapOf("Accept" to "application/json"), null, timeoutMillis).status
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        const val ATTEMPTS = 2
    }
}

class ServiceAddressStore(
    private val vault: ServiceAddressVault,
    private val log: EventLog? = null,
    defaultAddresses: ServiceAddresses = ServiceAddresses.DEPLOYMENT,
) {
    private val mutex = Mutex()
    private val _addresses = MutableStateFlow(vault.load()?.validated ?: defaultAddresses)
    val addresses: StateFlow<ServiceAddresses> = _addresses

    val accountService: String get() = _addresses.value.accountService
    val teamHub: String get() = _addresses.value.teamHub

    suspend fun save(accountService: String, teamHub: String): ServiceAddresses = mutex.withLock {
        val account = ServiceOrigin(accountService).originString
        val hub = ServiceOrigin(teamHub).originString
        val next = ServiceAddresses(account, hub)
        if (next != _addresses.value) {
            vault.save(next)
            _addresses.value = next
            log?.write("ACCOUNT", "servers set: account=" + account + " hub=" + hub)
        }
        next
    }

    suspend fun setTeamHub(origin: ServiceOrigin): ServiceAddresses =
        save(accountService, origin.originString)

    suspend fun replaceAll(next: ServiceAddresses): ServiceAddresses {
        val validated = next.validated ?: throw ServiceAddressException.Malformed
        return save(validated.accountService, validated.teamHub)
    }
}
