package dev.dsh.whale.account

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import dev.dsh.whale.core.WireJson
import java.util.concurrent.TimeUnit

data class AccountHttpResponse(val status: Int, val body: String = "")

interface AccountHttpTransport {
    suspend fun send(
        method: String,
        url: HttpUrl,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMillis: Long = 15_000L,
    ): AccountHttpResponse
}

class OkHttpAccountTransport(
    private val client: OkHttpClient = defaultClient(),
) : AccountHttpTransport {
    override suspend fun send(
        method: String,
        url: HttpUrl,
        headers: Map<String, String>,
        body: String?,
        timeoutMillis: Long,
    ): AccountHttpResponse {
        return try {
            withTimeout(timeoutMillis) {
                suspendCancellableCoroutine { cont ->
                    val upperMethod = method.uppercase(Locale.US)
                    val requestBody = when {
                        body != null -> body.toRequestBody(JSON_MEDIA)
                        upperMethod == "POST" || upperMethod == "PATCH" || upperMethod == "PUT" ->
                            "{}".toRequestBody(JSON_MEDIA)
                        else -> null
                    }
                    val builder = Request.Builder().url(url)
                    headers.forEach { (key, value) -> builder.header(key, value) }
                    if (requestBody != null && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                        builder.header("Content-Type", "application/json")
                    }
                    builder.method(upperMethod, requestBody)
                    val call = client.newCall(builder.build())
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (!cont.isCancelled) cont.resumeWithExceptionSafe(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                val text = response.body?.string().orEmpty()
                                cont.resumeWithSafe(AccountHttpResponse(response.code, text))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                cont.resumeWithExceptionSafe(e)
                            } finally {
                                response.close()
                            }
                        }
                    })
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw AccountApiException.Unreachable("request timed out")
        }
    }

    private companion object {
        val JSON_MEDIA = "application/json".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

private fun kotlinx.coroutines.CancellableContinuation<AccountHttpResponse>.resumeWithSafe(value: AccountHttpResponse) {
    if (isActive) resumeWith(Result.success(value))
}

private fun kotlinx.coroutines.CancellableContinuation<AccountHttpResponse>.resumeWithExceptionSafe(e: Throwable) {
    if (isActive) resumeWith(Result.failure(e))
}

fun interface AccountSessionGate {
    suspend fun token(): String?
}

class SessionBoundVaultTransport(
    private val api: AccountAPI,
    private val gate: AccountSessionGate,
) : PairingVaultTransport {
    override suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String) {
        session().uploadVault(ciphertext, nonce, keyId)
    }

    override suspend fun fetchVault(): PairingVaultRecord? = session().fetchVault()

    override suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) {
        session().uploadVault(hostId, ciphertext, nonce, keyId)
    }

    override suspend fun fetchVaults(): List<PairingVaultHostRecord> = session().fetchVaults()

    override suspend fun deleteVault(hostId: String) {
        session().deleteVault(hostId)
    }

    private suspend fun session(): AccountAPI {
        val token = gate.token()?.takeIf { it.isNotBlank() } ?: throw AccountApiException.MissingSession
        return api.session(token)
    }
}

data class PushLiveActivityToken(
    val activityId: String,
    val token: String,
    val sessionId: String? = null,
) {
    init {
        require(activityId.trim().isNotEmpty() && token.trim().isNotEmpty()) { "activityId and token are required" }
        require(sessionId == null || sessionId.trim().isNotEmpty()) { "sessionId must be non-empty when present" }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("activityId", activityId.trim())
        put("token", token.trim())
        sessionId?.let { put("sessionId", it.trim()) }
    }
}

data class PushRelayRegistration(
    val deviceToken: String,
    val environment: PushEnvironment,
    val bundle: String,
    val fingerprint: String,
    val platform: String = "android",
    val liveActivities: List<PushLiveActivityToken> = emptyList(),
) {
    val isAndroidFcm: Boolean get() = platform.trim() == PLATFORM_ANDROID

    init {
        val normalizedPlatform = platform.trim()
        require(normalizedPlatform == PLATFORM_ANDROID || normalizedPlatform == PLATFORM_IOS) {
            "platform must be ios or android"
        }
        val tokenValid = if (normalizedPlatform == PLATFORM_ANDROID) {
            isValidFcmToken(deviceToken)
        } else {
            normalizeHex(deviceToken, 128) != null
        }
        val printValid = normalizeHex(fingerprint, 128) != null
        require(tokenValid) { "deviceToken must be a valid APNs hex token or a valid FCM opaque token" }
        require(printValid) { "fingerprint must be even-length hex up to 128 chars" }
        require(bundle.trim().isNotEmpty()) { "bundle is required" }
        if (normalizedPlatform == PLATFORM_ANDROID) {
            require(environment == PushEnvironment.PRODUCTION) { "Android FCM environment must be production" }
            require(liveActivities.isEmpty()) { "liveActivities must be omitted or empty for Android" }
        } else {
            require(liveActivities.size <= 64) { "at most 64 liveActivities are allowed" }
        }
    }

    override fun toString(): String =
        "PushRelayRegistration(deviceToken=<redacted>, platform=" + platform + ", bundle=" + bundle + ")"

    fun toJson(): JsonObject = buildJsonObject {
        put("deviceToken", if (isAndroidFcm) deviceToken else deviceToken.trim().lowercase(Locale.US))
        put("environment", environment.wire)
        put("bundle", bundle.trim())
        put("platform", platform.trim())
        put("fingerprint", fingerprint.trim().lowercase(Locale.US))
        if (liveActivities.isNotEmpty()) {
            put("liveActivities", JsonArray(liveActivities.map { it.toJson() }))
        }
    }

    companion object {
        const val PLATFORM_ANDROID = "android"
        const val PLATFORM_IOS = "ios"
        const val MAX_FCM_TOKEN_LENGTH = 4096

        /** Matches Server pushFCMTokenField (fcm.go) + push.go android branch (1..4096 UTF-8 bytes, no space/control). */
        fun isValidFcmToken(raw: String): Boolean {
            if (raw.isEmpty() || raw.toByteArray(Charsets.UTF_8).size > MAX_FCM_TOKEN_LENGTH) return false
            return raw.all { !it.isWhitespace() && !it.isISOControl() }
        }

        /** Android FCM relay registration: verbatim opaque token, production environment, applicationId bundle, SPKI sha256 fingerprint. */
        fun forAndroidFcm(
            fcmToken: String,
            applicationId: String,
            devicePublicKeySpki: ByteArray,
            environment: PushEnvironment = PushEnvironment.PRODUCTION,
            liveActivities: List<PushLiveActivityToken> = emptyList(),
        ): PushRelayRegistration = PushRelayRegistration(
            deviceToken = fcmToken,
            environment = environment,
            bundle = applicationId.trim(),
            fingerprint = fingerprint(devicePublicKeySpki),
            platform = PLATFORM_ANDROID,
            liveActivities = liveActivities,
        )
        fun normalizeHex(raw: String, maxLength: Int): String? {
            val text = raw.trim().lowercase(Locale.US)
            if (text.isEmpty() || text.length % 2 != 0 || text.length > maxLength) return null
            return if (text.all { it in '0'..'9' || it in 'a'..'f' }) text else null
        }

        fun fingerprint(spki: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(spki)
            return digest.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
        }

    }
}

data class PushRelayTicket(val relayToken: String, val expiresAtEpochMs: Long) {
    override fun toString(): String = "PushRelayTicket(relayToken=<redacted>, expiresAt=" + expiresAtEpochMs + ")"

    companion object {
        fun fromJson(obj: JsonObject): PushRelayTicket =
            PushRelayTicket(wireString(obj, "relayToken"), wireLong(obj, "expiresAt"))
    }
}

class AccountAPI(
    val baseUrl: HttpUrl,
    private val token: String? = null,
    val transport: AccountHttpTransport = OkHttpAccountTransport(),
    private val requestTimeoutMillis: Long = 15_000L,
) : PairingVaultTransport {
    constructor(
        baseUrl: String,
        token: String? = null,
        transport: AccountHttpTransport = OkHttpAccountTransport(),
    ) : this(parseBaseUrl(baseUrl), token, transport)

    constructor(
        origin: ServiceOrigin,
        transport: AccountHttpTransport = OkHttpAccountTransport(),
    ) : this(origin.url, null, transport)

    override fun toString(): String = "AccountAPI(baseUrl=" + baseUrl.toString() + ", authenticated=" + (token != null) + ")"

    fun session(token: String): AccountAPI =
        AccountAPI(baseUrl = baseUrl, token = token, transport = transport, requestTimeoutMillis = requestTimeoutMillis)

    suspend fun providers(): AuthProviders {
        val response = send("GET", url("/v1/auth/providers"), authenticated = false)
        expect(response, 200)
        return AuthProviders.fromJson(parseWireObject(response.body))
    }

    suspend fun healthz(): Int = send("GET", url("/healthz"), authenticated = false).status

    suspend fun signInWithApple(identityToken: String, nonce: String): AccountBootstrap {
        val body = buildJsonObject {
            put("identityToken", identityToken)
            put("nonce", nonce)
        }
        return fetchBootstrap("POST", url("/v1/auth/apple"), body, authenticated = false)
    }

    suspend fun signInWithGitHub(
        code: String,
        redirectURI: String,
        codeVerifier: String? = null,
    ): AccountBootstrap {
        val body = buildJsonObject {
            put("code", code)
            put("redirectUri", redirectURI)
            codeVerifier?.let { put("code_verifier", it) }
        }
        val response = send("POST", url("/v1/auth/github"), body, authenticated = false)
        return when (response.status) {
            200 -> AccountBootstrap.fromJson(parseWireObject(response.body))
            401 -> throw AccountApiException.GithubRejected
            403 -> throw AccountApiException.Suspended
            409 -> {
                val err = errorText(response.body)
                if (err == "link_required") throw AccountApiException.LinkRequired else throw AccountApiException.Http(409, err)
            }
            429 -> throw AccountApiException.RateLimited
            503 -> throw AccountApiException.NotConfigured
            else -> throw AccountApiException.Http(response.status, errorText(response.body))
        }
    }

    suspend fun link(
        provider: AccountProvider,
        code: String,
        redirectURI: String,
        codeVerifier: String? = null,
    ): AccountProfile? {
        if (provider != AccountProvider.GITHUB) {
            throw AccountApiException.Malformed("POST /v1/auth/link (github takes a code, apple a token)")
        }
        val body = buildJsonObject {
            put("provider", provider.wire)
            put("code", code)
            put("redirectUri", redirectURI)
            codeVerifier?.let { put("code_verifier", it) }
        }
        return identityAnswer(send("POST", url("/v1/auth/link"), body))
    }

    suspend fun linkApple(identityToken: String, nonce: String): AccountProfile? {
        val body = buildJsonObject {
            put("provider", AccountProvider.APPLE.wire)
            put("identityToken", identityToken)
            put("nonce", nonce)
        }
        return identityAnswer(send("POST", url("/v1/auth/link"), body))
    }

    suspend fun unlink(provider: AccountProvider): AccountProfile? {
        val response = send("DELETE", url("/v1/auth/link/" + provider.wire))
        return identityAnswer(response)
    }

    suspend fun assertion(): AccountAssertion {
        val response = send("POST", url("/v1/auth/assertion"), buildJsonObject {})
        expect(response, 200)
        return AccountAssertion.fromJson(parseWireObject(response.body))
    }

    suspend fun me(): AccountProfile {
        val response = send("GET", url("/v1/me"))
        expect(response, 200)
        return AccountProfile.fromJson(parseWireObject(response.body))
    }

    suspend fun fetchEntitlement(): Entitlement = me().entitlement

    /** Only used with an explicit server-supported path (never called with an invented route). */
    suspend fun syncPlayPurchase(path: String, productId: String, purchaseToken: String): Entitlement {
        if (path.isBlank() || !path.startsWith("/")) throw AccountApiException.ServiceNotConfigured
        val body = buildJsonObject {
            put("productId", productId)
            put("purchaseToken", purchaseToken)
        }
        val response = send("POST", url(path), body)
        expect(response, 200)
        return Entitlement.fromJson(wireObject(parseWireObject(response.body), "entitlement"))
    }

    suspend fun syncAppStoreTransaction(signedTransactionInfo: String): Entitlement {
        val body = buildJsonObject { put("signedTransactionInfo", signedTransactionInfo) }
        val response = send("POST", url("/v1/billing/appstore/sync"), body)
        expect(response, 200)
        return Entitlement.fromJson(wireObject(parseWireObject(response.body), "entitlement"))
    }

    suspend fun signOut() {
        expect(send("POST", url("/v1/auth/signout"), buildJsonObject {}), 204)
    }

    suspend fun deleteAccount() {
        expect(send("DELETE", url("/v1/account")), 204)
    }

    override suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String) {
        val body = buildJsonObject {
            put("ciphertext", ciphertext)
            put("nonce", nonce)
            put("keyId", keyId)
        }
        val response = send("POST", url("/v1/pairing/vault"), body)
        expectVaultStatus(response, 204)
    }

    override suspend fun fetchVault(): PairingVaultRecord? {
        val response = send("GET", url("/v1/pairing/vault"))
        if (response.status == 404) return null
        expect(response, 200)
        return PairingVaultRecord.fromJson(parseWireObject(response.body))
    }

    override suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) {
        val body = buildJsonObject {
            put("hostId", hostId)
            put("ciphertext", ciphertext)
            put("nonce", nonce)
            put("keyId", keyId)
        }
        val response = send("POST", url("/v1/pairing/vaults"), body)
        expectVaultStatus(response, 204)
    }

    override suspend fun fetchVaults(): List<PairingVaultHostRecord> {
        val response = send("GET", url("/v1/pairing/vaults"))
        expect(response, 200)
        val arr = wireObjectOrSelfArray(parseWireObject(response.body), "vaults")
        return arr.map { element ->
            val obj = element as? JsonObject ?: throw AccountApiException.Malformed("vault row is not an object")
            PairingVaultHostRecord.fromJson(obj)
        }
    }

    override suspend fun deleteVault(hostId: String) {
        val trimmed = hostId.trim()
        if (trimmed.isEmpty()) throw AccountApiException.Malformed("DELETE /v1/pairing/vaults/(no host id)")
        val response = send("DELETE", tailUrl("/v1/pairing/vaults", trimmed))
        expectVaultStatus(response, 204)
    }

    suspend fun registerPushDevice(registration: PushRelayRegistration): PushRelayTicket {
        val response = send("POST", url("/v1/push/devices"), registration.toJson())
        expect(response, 200)
        return PushRelayTicket.fromJson(parseWireObject(response.body))
    }

    suspend fun unregisterPushDevice(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) throw AccountApiException.Malformed("DELETE /v1/push/devices/(no device token)")
        expect(send("DELETE", tailUrl("/v1/push/devices", trimmed)), 200)
    }

    suspend fun relayGrant(): RelayGrant {
        val response = send("POST", url("/v1/relay/grant"), buildJsonObject {})
        return when (response.status) {
            200 -> RelayGrant.fromJson(parseWireObject(response.body))
            401 -> throw AccountApiException.Unauthorized
            403 -> {
                if (errorText(response.body) == "tier-required") throw AccountApiException.TierRequired
                throw AccountApiException.Suspended
            }
            else -> throw AccountApiException.Http(response.status, errorText(response.body))
        }
    }

    private suspend fun fetchBootstrap(method: String, url: HttpUrl, body: JsonObject, authenticated: Boolean): AccountBootstrap {
        val response = send(method, url, body, authenticated)
        expect(response, 200)
        return AccountBootstrap.fromJson(parseWireObject(response.body))
    }

    private fun wireObjectOrSelfArray(obj: JsonObject, key: String): List<JsonElement> {
        val arr = obj[key] as? JsonArray ?: throw AccountApiException.Malformed("missing array field " + key)
        return arr.toList()
    }

    private suspend fun send(
        method: String,
        url: HttpUrl,
        body: JsonObject? = null,
        authenticated: Boolean = true,
    ): AccountHttpResponse {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        if (authenticated) {
            val bearer = token?.takeIf { it.isNotBlank() } ?: throw AccountApiException.MissingSession
            headers["Authorization"] = "Bearer " + bearer
        }
        if (body != null) headers["Content-Type"] = "application/json"
        return try {
            transport.send(method, url, headers, body?.toString(), requestTimeoutMillis)
        } catch (e: AccountApiException) {
            throw e
        } catch (e: TimeoutCancellationException) {
            throw AccountApiException.Unreachable("request timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: SSLHandshakeException) {
            throw AccountApiException.TlsRejected(e.javaClass.simpleName)
        } catch (e: SSLException) {
            throw AccountApiException.TlsRejected(e.javaClass.simpleName)
        } catch (e: UnknownHostException) {
            throw AccountApiException.Unreachable("UnknownHostException")
        } catch (e: ConnectException) {
            throw AccountApiException.Unreachable("ConnectException")
        } catch (e: SocketTimeoutException) {
            throw AccountApiException.Unreachable("SocketTimeoutException")
        } catch (e: NoRouteToHostException) {
            throw AccountApiException.Unreachable("NoRouteToHostException")
        } catch (e: IOException) {
            throw AccountApiException.Transport(e.javaClass.simpleName)
        }
    }

    private fun expect(response: AccountHttpResponse, expectedStatus: Int) {
        if (response.status == expectedStatus) return
        throw when (response.status) {
            401 -> AccountApiException.Unauthorized
            403 -> AccountApiException.Suspended
            413 -> AccountApiException.PayloadTooLarge
            else -> AccountApiException.Http(response.status, errorText(response.body))
        }
    }

    private fun expectVaultStatus(response: AccountHttpResponse, expectedStatus: Int) {
        if (response.status == expectedStatus) return
        if (response.status == 409 && errorText(response.body) == "vault_limit") throw AccountApiException.VaultLimit
        if (response.status == 400) throw AccountApiException.Http(400, errorText(response.body))
        expect(response, expectedStatus)
    }

    private fun identityAnswer(response: AccountHttpResponse): AccountProfile? {
        return when (response.status) {
            200 -> if (response.body.isBlank()) null else runCatching {
                AccountProfile.fromJson(parseWireObject(response.body))
            }.getOrNull()
            401 -> throw AccountApiException.Unauthorized
            403 -> throw AccountApiException.Suspended
            404 -> throw AccountApiException.NotFound
            409 -> when (errorText(response.body)) {
                "identity_taken" -> throw AccountApiException.IdentityTaken
                "provider_already_linked" -> throw AccountApiException.ProviderAlreadyLinked
                "last_identity" -> throw AccountApiException.LastIdentity
                "link_required" -> throw AccountApiException.LinkRequired
                else -> throw AccountApiException.Http(409, errorText(response.body))
            }
            503 -> throw AccountApiException.NotConfigured
            else -> throw AccountApiException.Http(response.status, errorText(response.body))
        }
    }

    private fun errorText(body: String): String? = runCatching {
        (WireJson.parseToJsonElement(body) as? JsonObject)?.string("error")
    }.getOrNull()

    private fun JsonObject.string(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)
        ?.takeIf { it.isString }?.content

    private fun url(path: String, query: List<Pair<String, String>> = emptyList()): HttpUrl {
        val root = baseUrl.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val resolved = root.resolve(path) ?: throw AccountApiException.Malformed("cannot resolve " + path)
        if (query.isEmpty()) return resolved
        return resolved.newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
    }

    private fun tailUrl(collectionPath: String, segment: String): HttpUrl {
        val base = url(collectionPath)
        return base.newBuilder().addPathSegment(segment).build()
    }

    companion object {
        val DEFAULT_BASE_URL: HttpUrl = (ServiceEndpoints.ACCOUNT_SERVICE_DEFAULT).toHttpUrlOrNull()!!

        private fun parseBaseUrl(raw: String): HttpUrl =
            raw.trim().toHttpUrlOrNull() ?: throw AccountApiException.Malformed("invalid account base url")
    }
}
