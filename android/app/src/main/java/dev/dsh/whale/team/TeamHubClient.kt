package dev.dsh.whale.team

import java.io.IOException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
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
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AccountApiException
import dev.dsh.whale.account.Pkce
import dev.dsh.whale.account.UserFacingError
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import java.util.concurrent.TimeUnit

data class TeamHubHttpResponse(val status: Int, val body: String = "")

interface TeamHubHttpTransport {
    suspend fun send(
        method: String,
        url: HttpUrl,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMillis: Long = 15_000L,
    ): TeamHubHttpResponse
}

class OkHttpTeamHubTransport(
    private val client: OkHttpClient = defaultClient(),
) : TeamHubHttpTransport {
    override suspend fun send(
        method: String,
        url: HttpUrl,
        headers: Map<String, String>,
        body: String?,
        timeoutMillis: Long,
    ): TeamHubHttpResponse {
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
                            if (cont.isActive) cont.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                val text = response.body?.string().orEmpty()
                                if (cont.isActive) cont.resumeWith(Result.success(TeamHubHttpResponse(response.code, text)))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (cont.isActive) cont.resumeWith(Result.failure(e))
                            } finally {
                                response.close()
                            }
                        }
                    })
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw TeamHubException.Transport("request timed out")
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

class TeamHubClient(
    val baseUrl: HttpUrl,
    private val token: String? = null,
    val transport: TeamHubHttpTransport = OkHttpTeamHubTransport(),
    val oauthClient: String = "android",
    private val requestTimeoutMillis: Long = 15_000L,
) {
    constructor(
        baseUrl: String,
        token: String? = null,
        transport: TeamHubHttpTransport = OkHttpTeamHubTransport(),
        oauthClient: String = "android",
    ) : this(
        baseUrl.trim().toHttpUrlOrNull() ?: throw TeamHubException.Malformed("invalid hub base url"),
        token,
        transport,
        oauthClient,
    )

    override fun toString(): String = "TeamHubClient(baseUrl=" + baseUrl.toString() + ", authenticated=" + (token != null) + ")"

    val accessToken: String? get() = token

    fun session(token: String): TeamHubClient =
        TeamHubClient(baseUrl, token, transport, oauthClient, requestTimeoutMillis)

    // MARK: OAuth and account assertion

    fun authorizeUrl(
        state: String,
        codeChallenge: String,
        redirectUri: String = TeamHubProtocol.AUTH_CALLBACK_URL,
        client: String = oauthClient,
    ): String = pathUrl(
        "auth", "github", "authorize",
        query = listOf(
            "client" to client,
            "redirect_uri" to redirectUri,
            "state" to state,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to Pkce.METHOD,
        ),
    ).toString()

    suspend fun exchangeAuthorizationCode(
        code: String,
        codeVerifier: String,
        redirectUri: String = TeamHubProtocol.AUTH_CALLBACK_URL,
    ): TeamHubTokenGrant {
        val body = buildJsonObject {
            put("code", code)
            put("code_verifier", codeVerifier)
            put("redirect_uri", redirectUri)
        }
        val response = send("POST", pathUrl("auth", "token"), body, authenticated = false)
        expect(response, 200)
        return TeamHubTokenGrant.fromJson(parseObj(response.body))
    }

    suspend fun refresh(refreshToken: String): TeamHubTokenGrant {
        val body = buildJsonObject { put("refresh_token", refreshToken) }
        val response = send("POST", pathUrl("auth", "refresh"), body, authenticated = false)
        expect(response, 200)
        return TeamHubTokenGrant.fromJson(parseObj(response.body))
    }

    suspend fun revoke(refreshToken: String) {
        val body = buildJsonObject { put("refresh_token", refreshToken) }
        expect(send("POST", pathUrl("auth", "revoke"), body, authenticated = true), 200)
    }

    suspend fun signInWithAccount(assertion: String): TeamHubTokenGrant {
        val text = assertion.trim()
        if (text.isEmpty()) throw TeamHubException.InvalidRequest(TeamStrings.EMPTY_ASSERTION)
        val body = buildJsonObject { put("assertion", text) }
        val response = send("POST", pathUrl("auth", "account"), body, authenticated = false)
        expect(response, 200)
        return TeamHubTokenGrant.fromJson(parseObj(response.body))
    }

    // MARK: Identity, members, agents, inbox

    suspend fun me(): TeamIdentity {
        val response = send("GET", pathUrl("api", "v1", "me"))
        expect(response, 200)
        return TeamIdentity.fromJson(parseObj(response.body))
    }

    suspend fun members(teamId: String): List<TeamMember> {
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "members"))
        expect(response, 200)
        return reqArr(parseObj(response.body), "members").map { TeamMember.fromJson(it as JsonObject) }
    }

    suspend fun inviteMember(teamId: String, email: String, role: String): TeamMember {
        val body = buildJsonObject {
            put("email", email)
            put("role", role)
        }
        val response = send("POST", pathUrl("api", "v1", "teams", teamId, "members", "invite"), body)
        expect(response, 201)
        return TeamMember.fromJson(reqObj(parseObj(response.body), "member"))
    }

    suspend fun agents(teamId: String): List<TeamHubAgent> {
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "agents"))
        expect(response, 200)
        return reqArr(parseObj(response.body), "agents").map { TeamHubAgent.fromJson(it as JsonObject) }
    }

    suspend fun inbox(teamId: String): TeamInbox {
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "inbox"))
        expect(response, 200)
        return TeamInbox.fromJson(parseObj(response.body))
    }

    suspend fun markMentionRead(teamId: String, commentId: String) {
        expect(send("POST", pathUrl("api", "v1", "teams", teamId, "inbox", "mentions", commentId, "read")), 200)
    }

    // MARK: Issues, review, comments, questions, activity, push tokens

    suspend fun issues(teamId: String, status: String? = null, assignee: String? = null): List<TeamIssue> {
        val query = mutableListOf<Pair<String, String>>()
        status?.takeIf { it.isNotEmpty() }?.let { query.add("status" to it) }
        assignee?.takeIf { it.isNotEmpty() }?.let { query.add("assignee" to it) }
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "issues", query = query))
        expect(response, 200)
        return reqArr(parseObj(response.body), "issues").map { TeamIssue.fromJson(it as JsonObject) }
    }

    suspend fun issue(teamId: String, issueId: String): TeamIssue {
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "issues", issueId))
        expect(response, 200)
        return TeamIssue.fromJson(reqObj(parseObj(response.body), "issue"))
    }

    suspend fun createIssue(teamId: String, draft: TeamIssueDraft): TeamIssue {
        val response = send("POST", pathUrl("api", "v1", "teams", teamId, "issues"), draft.toJson())
        expect(response, 201)
        return TeamIssue.fromJson(reqObj(parseObj(response.body), "issue"))
    }

    suspend fun patchIssue(teamId: String, issueId: String, patch: TeamIssuePatch): TeamIssue {
        val response = send("PATCH", pathUrl("api", "v1", "teams", teamId, "issues", issueId), patch.toJson())
        expect(response, 200)
        return TeamIssue.fromJson(reqObj(parseObj(response.body), "issue"))
    }

    suspend fun approve(teamId: String, issueId: String): TeamHubReviewReceipt {
        val response = send("POST", pathUrl("api", "v1", "teams", teamId, "issues", issueId, "review", "approve"))
        expect(response, 200)
        return TeamHubReviewReceipt.fromBody(response.body)
    }

    suspend fun reject(teamId: String, issueId: String, instructions: String): TeamHubReviewReceipt {
        val text = instructions.trim()
        if (text.isEmpty()) throw TeamHubException.InvalidRequest(TeamStrings.REWORK_REQUIRED)
        val body = buildJsonObject { put("instructions", text) }
        val response = send("POST", pathUrl("api", "v1", "teams", teamId, "issues", issueId, "review", "reject"), body)
        expect(response, 200)
        return TeamHubReviewReceipt.fromBody(response.body)
    }

    suspend fun comments(teamId: String, issueId: String): List<TeamComment> {
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "issues", issueId, "comments"))
        expect(response, 200)
        return reqArr(parseObj(response.body), "comments").map { TeamComment.fromJson(it as JsonObject) }
    }

    suspend fun postComment(teamId: String, issueId: String, content: String): TeamComment {
        val text = content.trim()
        if (text.isEmpty()) throw TeamHubException.InvalidRequest(TeamStrings.WRITE_COMMENT)
        val body = buildJsonObject { put("content", text) }
        val response = send("POST", pathUrl("api", "v1", "teams", teamId, "issues", issueId, "comments"), body)
        expect(response, 201)
        return TeamComment.fromJson(reqObj(parseObj(response.body), "comment"))
    }

    suspend fun questions(teamId: String, status: String? = null, issueId: String? = null): List<TeamQuestion> {
        val query = mutableListOf<Pair<String, String>>()
        status?.takeIf { it.isNotEmpty() }?.let { query.add("status" to it) }
        issueId?.takeIf { it.isNotEmpty() }?.let { query.add("issue_id" to it) }
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "questions", query = query))
        expect(response, 200)
        return reqArr(parseObj(response.body), "questions").map { TeamQuestion.fromJson(it as JsonObject) }
    }

    suspend fun answer(teamId: String, questionId: String, answer: TeamQuestionAnswer) {
        expect(send("POST", pathUrl("api", "v1", "teams", teamId, "questions", questionId, "answer"), answer.toJson()), 200)
    }

    suspend fun activity(
        teamId: String,
        issueId: String,
        before: String? = null,
        limit: Int = TeamActivityPage.DEFAULT_LIMIT,
    ): TeamActivityPage {
        val query = mutableListOf("limit" to TeamActivityPage.clampedLimit(limit).toString())
        if (!before.isNullOrEmpty()) query.add("before" to before)
        val response = send("GET", pathUrl("api", "v1", "teams", teamId, "issues", issueId, "activity", query = query))
        expect(response, 200)
        return TeamActivityPage.fromJson(parseObj(response.body))
    }

    suspend fun registerPushToken(registration: TeamPushRegistration) {
        if (registration.deviceToken.isBlank() || registration.bundleId.isBlank() || registration.platform.isBlank()) {
            throw TeamHubException.InvalidRequest("Push token, bundle id and platform must be non-empty.")
        }
        expect(send("POST", pathUrl("api", "v1", "push-tokens"), registration.toJson()), 200)
    }

    suspend fun deletePushToken(token: String) {
        if (token.isBlank()) throw TeamHubException.InvalidRequest("Push token must be non-empty.")
        expect(send("DELETE", pathUrl("api", "v1", "push-tokens", token)), 200)
    }

    // MARK: Channel handshake (bearer in header, never in URL query)

    fun channelWebSocketUrl(teamId: String, sinceSeq: Long): String {
        val http = pathUrl(
            "api", "v1", "teams", teamId, "ws",
            query = listOf(
                "protocol_version" to TeamHubProtocol.VERSION,
                "since_seq" to maxOf(sinceSeq, 0L).toString(),
            ),
        )
        val raw = http.toString()
        return if (raw.startsWith("https://")) "wss://" + raw.removePrefix("https://")
        else "ws://" + raw.removePrefix("http://")
    }

    fun channelRequest(teamId: String, token: String, sinceSeq: Long): Request {
        if (token.isBlank()) throw TeamHubException.MissingSession
        return Request.Builder()
            .url(channelWebSocketUrl(teamId, sinceSeq))
            .header("Authorization", "Bearer " + token)
            .header(TeamHubProtocol.VERSION_HEADER, TeamHubProtocol.VERSION)
            .build()
    }

    // MARK: Wire plumbing

    private suspend fun send(
        method: String,
        url: HttpUrl,
        body: JsonObject? = null,
        authenticated: Boolean = true,
    ): TeamHubHttpResponse {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers[TeamHubProtocol.VERSION_HEADER] = TeamHubProtocol.VERSION
        if (authenticated) {
            val bearer = token?.takeIf { it.isNotBlank() } ?: throw TeamHubException.MissingSession
            headers["Authorization"] = "Bearer " + bearer
        }
        if (body != null) headers["Content-Type"] = "application/json"
        return try {
            transport.send(method, url, headers, body?.toString(), requestTimeoutMillis)
        } catch (e: TeamHubException) {
            throw e
        } catch (e: TimeoutCancellationException) {
            throw TeamHubException.Transport("request timed out")
        } catch (e: CancellationException) {
            throw e
        } catch (e: SSLException) {
            throw TeamHubException.TlsRejected(e.javaClass.simpleName)
        } catch (e: IOException) {
            throw TeamHubException.Transport(e.javaClass.simpleName)
        }
    }

    private fun expect(response: TeamHubHttpResponse, expectedStatus: Int) {
        if (response.status == expectedStatus) return
        val root = runCatching { parseObj(response.body) }.getOrNull()
        val errorObj = root?.obj("error")
        val code = TeamHubErrorCode.fromWire(errorObj?.string("code"))
        val message = errorObj?.string("message")
        throw TeamHubException.Refused(
            status = response.status,
            code = if (response.status == 401) (code ?: TeamHubErrorCode.UNAUTHORIZED) else code,
            serverMessage = message,
        )
    }

    private fun pathUrl(vararg segments: String, query: List<Pair<String, String>> = emptyList()): HttpUrl {
        val root = baseUrl.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val url = segments.fold(root) { acc, seg -> acc.newBuilder().addPathSegment(seg).build() }
        if (query.isEmpty()) return url
        return url.newBuilder().apply {
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}

enum class HubSignInService { ACCOUNT_SERVICE, TEAM_HUB }

sealed class TeamHubAccountSignInException(
    override val stringKey: String,
    override val userMessage: String,
) : Exception(userMessage), UserFacingError {
    data object AccountSignedOut : TeamHubAccountSignInException("team_signin_account_signed_out", "Sign in to Whale first, then connect your team.")
    data object AccountSessionEnded : TeamHubAccountSignInException("team_signin_account_session_ended", "Your Whale account session ended. Sign in again.")
    data object AccountSuspended : TeamHubAccountSignInException("team_signin_account_suspended", "This Whale account is suspended. Contact support.")
    data object AccountServiceNotReady : TeamHubAccountSignInException("team_signin_account_not_ready", "This account server has not been set up for team sign-in. Ask an admin to finish that.")
    data class AccountServiceRefused(val statusCode: Int) : TeamHubAccountSignInException("team_signin_account_refused", "The account service refused the sign-in. Try again.")
    data object NotLinked : TeamHubAccountSignInException("team_signin_not_linked", "No member of this hub is bound to your Whale account. Ask an admin on that server to link it.")
    data object MembershipInactive : TeamHubAccountSignInException("team_signin_membership_inactive", "The membership bound to your account is not active. Ask an admin on that hub.")
    data object AssertionRejected : TeamHubAccountSignInException("team_signin_assertion_rejected", "The hub refused the sign-in twice. Try again in a moment.")
    data class HubRefused(val statusCode: Int, val code: TeamHubErrorCode?, val serverText: String? = null) :
        TeamHubAccountSignInException(
            "team_signin_hub_refused",
            TeamHubException.Refused(statusCode, code, serverText).userMessage,
        )
    data class Unreachable(val service: HubSignInService, val detail: String) : TeamHubAccountSignInException(
        "team_signin_unreachable",
        if (service == HubSignInService.ACCOUNT_SERVICE) {
            "The account service could not be reached. Check the connection and try again."
        } else {
            "The team hub could not be reached. Check the connection and try again."
        },
    )
    data class AccountServiceTlsIntercepted(val detail: String) : TeamHubAccountSignInException(
        "team_signin_account_tls",
        "The secure connection to the account service failed. Turn off any VPN or proxy node, then try again; if it still fails, its certificate is the problem.",
    )
    data class Malformed(val detail: String) : TeamHubAccountSignInException("team_signin_malformed", "The sign-in reply could not be read.")

    companion object {
        val extraKeys: List<String> = listOf(
            "team_signin_account_signed_out",
            "team_signin_account_session_ended",
            "team_signin_account_suspended",
            "team_signin_account_not_ready",
            "team_signin_account_refused",
            "team_signin_not_linked",
            "team_signin_membership_inactive",
            "team_signin_assertion_rejected",
            "team_signin_hub_refused",
            "team_signin_unreachable",
            "team_signin_account_tls",
            "team_signin_malformed",
        )
    }
}

/**
 * Stateless two-step Whale account -> TeamHub sign-in (assertion 300s, hub issues its own session).
 * Addresses come from the AccountAPI/TeamHubClient instances passed in at call time (never cached here).
 * 401 from hub gets ONE fresh assertion retry; 409 NOT_LINKED is never retried.
 */
object TeamHubAccountSignIn {
    suspend fun signIn(
        accountSessionToken: String?,
        accountApi: AccountAPI,
        hubClient: TeamHubClient,
    ): TeamHubTokenGrant {
        val token = accountSessionToken?.trim().orEmpty()
        if (token.isEmpty()) throw TeamHubAccountSignInException.AccountSignedOut
        for (attempt in 0 until 2) {
            val assertion = fetchAssertion(accountApi.session(token))
            try {
                return hubClient.signInWithAccount(assertion.assertion)
            } catch (e: TeamHubException) {
                if (e.isSessionGone) {
                    if (attempt == 1) throw TeamHubAccountSignInException.AssertionRejected
                    continue
                }
                throw translateHub(e)
            }
        }
        throw TeamHubAccountSignInException.AssertionRejected
    }

    private suspend fun fetchAssertion(sessionApi: AccountAPI) = try {
        sessionApi.assertion()
    } catch (e: AccountApiException) {
        throw when (e) {
            AccountApiException.Unauthorized -> TeamHubAccountSignInException.AccountSessionEnded
            AccountApiException.Suspended -> TeamHubAccountSignInException.AccountSuspended
            is AccountApiException.TlsRejected -> TeamHubAccountSignInException.AccountServiceTlsIntercepted(e.detail)
            is AccountApiException.Unreachable -> TeamHubAccountSignInException.Unreachable(HubSignInService.ACCOUNT_SERVICE, e.detail)
            is AccountApiException.Transport -> TeamHubAccountSignInException.Unreachable(HubSignInService.ACCOUNT_SERVICE, e.detail)
            is AccountApiException.Http -> if (e.status == 503) TeamHubAccountSignInException.AccountServiceNotReady
                else TeamHubAccountSignInException.AccountServiceRefused(e.status)
            AccountApiException.NotConfigured -> TeamHubAccountSignInException.AccountServiceNotReady
            else -> TeamHubAccountSignInException.Malformed(e.javaClass.simpleName)
        }
    }

    private fun translateHub(error: TeamHubException): TeamHubAccountSignInException = when (error) {
        is TeamHubException.Refused -> when {
            error.status == 409 && (error.code == TeamHubErrorCode.NOT_LINKED || error.code == null) ->
                TeamHubAccountSignInException.NotLinked
            error.status == 403 -> TeamHubAccountSignInException.MembershipInactive
            else -> TeamHubAccountSignInException.HubRefused(error.status, error.code, error.serverMessage)
        }
        is TeamHubException.Transport -> TeamHubAccountSignInException.Unreachable(HubSignInService.TEAM_HUB, error.detail)
        is TeamHubException.TlsRejected -> TeamHubAccountSignInException.Unreachable(HubSignInService.TEAM_HUB, error.detail)
        else -> TeamHubAccountSignInException.Malformed(error.javaClass.simpleName)
    }
}
