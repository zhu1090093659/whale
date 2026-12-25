package dev.dsh.whale.team

import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AccountHttpResponse
import dev.dsh.whale.account.AccountHttpTransport
import dev.dsh.whale.account.InMemoryKeyValuePrefs
import dev.dsh.whale.account.JvmTestCipher
import dev.dsh.whale.account.Pkce
import dev.dsh.whale.account.PushEnvironment
import dev.dsh.whale.core.SeqTracker
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.long

private const val T0_MS = 1_766_000_000_000L
private const val HUB_URL = "https://hub.example.com"

private suspend fun expectHubError(cls: Class<out Throwable>, block: suspend () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        assertTrue("Expected " + cls.simpleName + " but got " + e, cls.isInstance(e))
        return e
    }
    throw AssertionError("Expected " + cls.simpleName + " but nothing was thrown")
}

private fun expectLocalError(cls: Class<out Throwable>, block: () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        assertTrue("Expected " + cls.simpleName + " but got " + e, cls.isInstance(e))
        return e
    }
    throw AssertionError("Expected " + cls.simpleName + " but nothing was thrown")
}

private data class HubCall(
    val method: String,
    val url: HttpUrl,
    val headers: Map<String, String>,
    val body: String?,
)

private class FakeHubTransport(
    var handler: suspend (HubCall) -> TeamHubHttpResponse,
) : TeamHubHttpTransport {
    val calls = Collections.synchronizedList(mutableListOf<HubCall>())

    override suspend fun send(
        method: String,
        url: HttpUrl,
        headers: Map<String, String>,
        body: String?,
        timeoutMillis: Long,
    ): TeamHubHttpResponse {
        val call = HubCall(method, url, headers, body)
        calls.add(call)
        return handler(call)
    }

    fun countPath(path: String): Int = synchronized(calls) { calls.count { it.url.encodedPath == path } }
}

private class MemHubVault(initial: TeamHubTokens? = null) : TeamHubCredentialVault {
    var stored: TeamHubTokens? = initial
    var saveCount = 0
    override fun load(): TeamHubTokens? = stored
    override fun save(tokens: TeamHubTokens) { stored = tokens; saveCount += 1 }
    override fun clear() { stored = null }
}

private fun seedTokens(access: String = "at-0", refresh: String = "rt-0") =
    TeamHubTokens(access, refresh, "Bearer", 7_200L, T0_MS)

private fun grantJson(access: String, refresh: String, expiresIn: Long = 7_200L) =
    "{\"access_token\":\"" + access + "\",\"refresh_token\":\"" + refresh + "\",\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn + "}"

private fun memberJson(
    id: String = "m-me",
    accountUserId: String = "acc-1",
    mentionHandle: String = "mei",
    role: String = "member",
    githubUsername: String = "mei-gh",
) = "{\"id\":\"" + id + "\",\"team_id\":\"t1\",\"github_user_id\":4242,\"github_username\":\"" + githubUsername +
    "\",\"mention_handle\":\"" + mentionHandle + "\",\"display_name\":\"Mei Lin\",\"role\":\"" + role +
    "\",\"status\":\"active\",\"account_user_id\":" + (if (accountUserId.isEmpty()) "null" else "\"" + accountUserId + "\"") +
    ",\"created_at\":" + T0_MS + ",\"updated_at\":" + T0_MS + "}"

private fun issueJson(
    id: String,
    issueNumber: Int = 7,
    status: String = "assigned",
    assigneeType: String = "member",
    assigneeMemberId: String = "m-me",
    reviewerMemberId: String? = "m-rev",
    creatorMemberId: String = "m-other",
) = "{\"id\":\"" + id + "\",\"team_id\":\"t1\",\"issue_number\":" + issueNumber + ",\"title\":\"Issue " + id +
    "\",\"description\":\"desc\",\"status\":\"" + status + "\",\"creator_member_id\":\"" + creatorMemberId +
    "\",\"assignee_type\":\"" + assigneeType + "\",\"assignee_member_id\":" + (if (assigneeMemberId.isEmpty()) "null" else "\"" + assigneeMemberId + "\"") +
    ",\"reviewer_member_id\":" + (if (reviewerMemberId == null) "null" else "\"" + reviewerMemberId + "\"") +
    ",\"created_at\":" + T0_MS + ",\"updated_at\":" + T0_MS + "}"

private fun questionJson(id: String, issueId: String = "i1", status: String = "pending", createdAt: Long = T0_MS) =
    "{\"id\":\"" + id + "\",\"issue_id\":\"" + issueId + "\",\"text\":\"Pick?\",\"options\":[{\"label\":\"A\"},{\"label\":\"B\",\"description\":\"desc\"}],\"multi_select\":false,\"status\":\"" +
        status + "\",\"created_at\":" + createdAt + "}"

private fun inboxJson(assignedJson: String = "", reviewJson: String = "", questionsJson: String = "", mentionsJson: String = "") =
    "{\"assigned\":[" + assignedJson + "],\"review\":[" + reviewJson + "],\"questions\":[" + questionsJson + "],\"mentions\":[" + mentionsJson + "]}"

private fun identityJson(memberObj: String = memberJson()) =
    "{\"member\":" + memberObj + ",\"teams\":[{\"team_id\":\"t1\",\"role\":\"member\"}]}"

class TeamHubClientRoutesTest {
    @Test
    fun everyRouteSetsVersionHeaderAndExactStatusAndPaths() = runBlocking {
        val transport = FakeHubTransport { call ->
            val path = call.url.encodedPath
            val resp: Pair<Int, String> = when {
                path == "/auth/token" -> 200 to grantJson("a1", "r1")
                path == "/auth/refresh" -> 200 to grantJson("a2", "r2")
                path == "/auth/revoke" -> 200 to "{}"
                path == "/auth/account" -> 200 to grantJson("a3", "r3")
                path == "/api/v1/me" -> 200 to identityJson()
                path.endsWith("/members/invite") -> 201 to "{\"member\":" + memberJson() + "}"
                path.endsWith("/members") -> 200 to "{\"members\":[" + memberJson() + "]}"
                path.endsWith("/agents") -> 200 to "{\"agents\":[{\"id\":\"ag1\",\"name\":\"Bot\",\"host_id\":\"h1\",\"owner_member_id\":\"m1\",\"host_status\":\"online\"}]}"
                path.endsWith("/inbox") -> 200 to inboxJson()
                path.contains("/inbox/mentions/") -> 200 to "{}"
                path.endsWith("/issues") && call.method == "POST" -> 201 to "{\"issue\":" + issueJson("i-new") + "}"
                path.endsWith("/issues") -> 200 to "{\"issues\":[" + issueJson("i1") + "]}"
                path.contains("/issues/") && path.endsWith("/review/approve") -> 200 to "{\"status\":\"done\"}"
                path.contains("/issues/") && path.endsWith("/review/reject") -> 200 to "{\"status\":\"assigned\"}"
                path.contains("/issues/") && path.endsWith("/comments") && call.method == "POST" -> 201 to "{\"comment\":" + commentJson() + "}"
                path.contains("/issues/") && path.endsWith("/comments") -> 200 to "{\"comments\":[" + commentJson() + "]}"
                path.contains("/issues/") && path.endsWith("/activity") -> 200 to "{\"activity\":[{\"id\":\"act1\",\"issue_id\":\"i1\",\"actor_type\":\"member\",\"actor_id\":\"m-me\",\"activity_type\":\"issue.settled_in_review\",\"payload\":{\"ok\":true},\"created_at\":" + T0_MS + "}],\"next_cursor\":\"cur-2\"}"
                path.endsWith("/questions") && call.method == "GET" -> 200 to "{\"questions\":[" + questionJson("q1") + "]}"
                path.contains("/questions/") && path.endsWith("/answer") -> 200 to "{}"
                path.contains("/issues/") && call.method == "PATCH" -> 200 to "{\"issue\":" + issueJson("i1", status = "canceled") + "}"
                path.contains("/issues/") -> 200 to "{\"issue\":" + issueJson("i1") + "}"
                path == "/api/v1/push-tokens" -> 200 to "{}"
                path.startsWith("/api/v1/push-tokens/") -> 200 to "{}"
                else -> 404 to "{\"error\":{\"code\":\"NOT_FOUND\"}}"
            }
            TeamHubHttpResponse(resp.first, resp.second)
        }
        val client = TeamHubClient(HUB_URL, token = "hub-at", transport = transport, oauthClient = "android").session("hub-at")

        val url = client.authorizeUrl("st", Pkce.make().challenge, client = "android")
        val hu = url.toHttpUrl()
        assertEquals("/auth/github/authorize", hu.encodedPath)
        assertEquals("android", hu.queryParameter("client"))
        assertEquals("whale://auth/callback", hu.queryParameter("redirect_uri"))
        assertEquals("S256", hu.queryParameter("code_challenge_method"))
        assertNotNull(hu.queryParameter("code_challenge"))
        assertEquals("st", hu.queryParameter("state"))

        client.exchangeAuthorizationCode("code", "verifier")
        client.refresh("r1")
        client.revoke("r1")
        client.signInWithAccount("assertion-xyz")
        client.me()
        client.members("t1")
        client.inviteMember("t1", "a@b.co", "member")
        client.agents("t1")
        client.inbox("t1")
        client.markMentionRead("t1", "c1")
        client.issues("t1", status = "assigned", assignee = "m-me")
        client.issue("t1", "i1")
        client.createIssue("t1", TeamIssueDraft("Title", assigneeType = TeamAssigneeType.AGENT, assigneeId = "ag1"))
        client.patchIssue("t1", "i1", TeamIssuePatch(status = TeamIssueStatus.CANCELED))
        client.approve("t1", "i1")
        client.reject("t1", "i1", "Add tests")
        client.comments("t1", "i1")
        client.postComment("t1", "i1", "Looks good")
        client.questions("t1", status = "pending", issueId = "i1")
        client.answer("t1", "q1", TeamQuestionAnswer.create(listOf("A"))!!)
        val page = client.activity("t1", "i1", before = "cur-1", limit = 500)
        assertEquals("cur-2", page.nextCursor)
        client.registerPushToken(TeamPushRegistration("android", "fcm-opaque-token", "dev.dsh.whale", PushEnvironment.PRODUCTION))
        client.deletePushToken("fcm:tok/with/slash?and=chars")

        // Version header on EVERY HTTP call, and bearer only on authenticated calls.
        val recorded = transport.calls.toList()
        assertTrue(recorded.isNotEmpty())
        for (c in recorded) {
            assertEquals("version header on " + c.url.encodedPath, TeamHubProtocol.VERSION, c.headers[TeamHubProtocol.VERSION_HEADER])
            assertEquals("application/json", c.headers["Accept"])
            if (c.url.encodedPath.startsWith("/auth/token") || c.url.encodedPath.startsWith("/auth/refresh") || c.url.encodedPath.startsWith("/auth/account")) {
                assertNull(c.headers["Authorization"])
            } else {
                assertEquals("Bearer hub-at", c.headers["Authorization"])
            }
        }

        // Specific assertions on request body shapes and exact path/query encoding.
        val acctCall = recorded.first { it.url.encodedPath == "/auth/account" }
        val acctBody = WireJson.parseToJsonElement(acctCall.body!!) as JsonObject
        assertEquals(setOf("assertion"), acctBody.keys)
        assertEquals("assertion-xyz", acctBody.string("assertion"))

        val createCall = recorded.first { it.url.encodedPath.endsWith("/issues") && it.method == "POST" }
        val createBody = WireJson.parseToJsonElement(createCall.body!!) as JsonObject
        assertFalse(createBody.containsKey("reviewer_member_id"))
        assertFalse(createBody.containsKey("description"))

        val patchCall = recorded.first { it.method == "PATCH" }
        val patchBody = WireJson.parseToJsonElement(patchCall.body!!) as JsonObject
        assertEquals(setOf("status"), patchBody.keys)
        assertEquals("canceled", patchBody.string("status"))

        val answerCall = recorded.first { it.url.encodedPath.endsWith("/answer") }
        val answerBody = WireJson.parseToJsonElement(answerCall.body!!) as JsonObject
        assertFalse(answerBody.containsKey("custom"))

        val actCall = recorded.first { it.url.encodedPath.endsWith("/activity") }
        assertEquals("100", actCall.url.queryParameter("limit"))
        assertEquals("cur-1", actCall.url.queryParameter("before"))

        val delPush = recorded.last()
        assertEquals("DELETE", delPush.method)
        assertEquals("fcm:tok/with/slash?and=chars", delPush.url.pathSegments.last())
        assertEquals(4, delPush.url.pathSegments.size)

        // Invalid inputs rejected locally without HTTP calls.
        val n = transport.calls.size
        val rejectBlank = expectHubError(TeamHubException.InvalidRequest::class.java) { client.reject("t1", "i1", "   ") }
        assertEquals(TeamStrings.REWORK_REQUIRED, (rejectBlank as TeamHubException.InvalidRequest).userMessage)
        expectHubError(TeamHubException.InvalidRequest::class.java) { client.postComment("t1", "i1", " ") }
        expectHubError(TeamHubException.InvalidRequest::class.java) { client.signInWithAccount(" ") }
        assertEquals(n, transport.calls.size)

        // Wrong expected status (200 instead of 201 for createIssue, 204 instead of 200 for answer/revoke) is refused.
        val wrongStatus = FakeHubTransport { TeamHubHttpResponse(200, "{\"issue\":" + issueJson("x") + "}") }
        val client2 = TeamHubClient(HUB_URL, token = "t", transport = wrongStatus)
        expectHubError(TeamHubException.Refused::class.java) { client2.createIssue("t1", TeamIssueDraft("t")) }

        val noTokenClient = TeamHubClient(HUB_URL, transport = transport)
        val before = transport.calls.size
        expectHubError(TeamHubException.MissingSession::class.java) { noTokenClient.me() }
        assertEquals(before, transport.calls.size)
    }

    @Test
    fun strictInboxDecodeErrorTableAndChannelRequest() {
        // Inbox missing mentions array must be malformed, never decoded as empty inbox.
        val badInbox = runCatching {
            TeamInbox.fromJson(WireJson.parseToJsonElement("{\"assigned\":[],\"review\":[],\"questions\":[]}") as JsonObject)
        }
        assertTrue(badInbox.exceptionOrNull() is TeamHubException.Malformed)

        assertEquals(27, TeamHubErrorCode.entries.size)
        val messages = mutableSetOf<String>()
        for (code in TeamHubErrorCode.entries) {
            val e = TeamHubException.Refused(400, code)
            assertTrue(code.name, e.userMessage.isNotBlank())
            assertNotEquals(TeamStrings.GENERIC, e.userMessage)
            messages.add(e.userMessage)
        }
        assertEquals(27, messages.size) // every code has its own distinct sentence

        val a4Codes = listOf(
            "ISSUE_NOT_FOUND", "HOST_NOT_FOUND", "MEMBER_NOT_FOUND", "USER_NOT_FOUND",
            "ALREADY_MEMBER", "NOT_CONFIGURED", "RATE_LIMITED", "PAYLOAD_TOO_LARGE",
        )
        for (name in a4Codes) {
            val code = TeamHubErrorCode.valueOf(name)
            assertTrue(TeamHubException.Refused(404, code).userMessage.length > 12)
        }
        assertEquals("Someone answered this question first.", TeamHubException.Refused(409, TeamHubErrorCode.QUESTION_ALREADY_ANSWERED).userMessage)
        assertTrue(TeamHubException.Refused(401, null).isSessionGone)
        assertTrue(TeamHubException.Refused(400, TeamHubErrorCode.INVALID_REFRESH_TOKEN).isSessionGone)
        assertFalse(TeamHubException.Refused(400, TeamHubErrorCode.CONFLICT).isSessionGone)
        assertFalse(TeamHubException.Transport("down").isSessionGone)
        assertFalse(TeamHubException.NotConfigured.isSessionGone)
        assertTrue(TeamHubException.Refused(422, null).isInvalidStateTransition)
        assertTrue(TeamHubException.Refused(400, TeamHubErrorCode.INVALID_STATE_TRANSITION).isInvalidStateTransition)

        val client = TeamHubClient(HUB_URL, token = "tok-secret")
        val req = client.channelRequest("t/1", "tok-secret", -4)
        assertEquals("Bearer tok-secret", req.header("Authorization"))
        assertEquals(TeamHubProtocol.VERSION, req.header(TeamHubProtocol.VERSION_HEADER))
        assertEquals("0", req.url.queryParameter("since_seq"))
        assertEquals(TeamHubProtocol.VERSION, req.url.queryParameter("protocol_version"))
        assertEquals("t/1", req.url.pathSegments[3])
        assertFalse(req.url.encodedPath.contains("t/1"))
        assertFalse(req.url.toString().contains("tok-secret"))
        assertTrue(client.channelWebSocketUrl("t1", 42).startsWith("wss://"))
        assertTrue(client.channelWebSocketUrl("t1", 42).contains("since_seq=42"))
        val wsHttp = TeamHubClient("http://127.0.0.1:8080")
        assertTrue(wsHttp.channelWebSocketUrl("t1", 1).startsWith("ws://"))
    }

    private fun commentJson() =
        "{\"id\":\"c1\",\"team_id\":\"t1\",\"issue_id\":\"i1\",\"author_type\":\"member\",\"author_member_id\":\"m-me\",\"content\":\"hi @mei\",\"created_at\":" + T0_MS + ",\"updated_at\":" + T0_MS + "}"

    @Test
    fun okHttpTransportRealRoundTripAndNetworkFailure() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(201).setBody("{\"issue\":" + issueJson("i-real", issueNumber = 99) + "}")
                    .addHeader("Content-Type", "application/json"),
            )
            val client = TeamHubClient(server.url("/"), token = "real-at", transport = OkHttpTeamHubTransport())
            val created = client.createIssue("t1", TeamIssueDraft("Real"))
            assertEquals("i-real", created.id)
            assertEquals(99, created.issueNumber)
            assertEquals(T0_MS, created.createdAtEpochMs)
            val req = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals(TeamHubProtocol.VERSION, req.getHeader(TeamHubProtocol.VERSION_HEADER))
            assertEquals("Bearer real-at", req.getHeader("Authorization"))
            assertEquals("POST", req.method)
        } finally {
            server.shutdown()
        }
        // Closed port -> transport failure, not fake success.
        val deadUrl = "http://127.0.0.1:" + server.port + "/"
        val deadHttpUrl = deadUrl.toHttpUrl()
        val offlineClient = TeamHubClient(deadHttpUrl, token = "t", transport = OkHttpTeamHubTransport())
        val err = expectHubError(TeamHubException.Transport::class.java) { offlineClient.me() }
        assertTrue(err is TeamHubException.Transport)
    }
}

class TeamHubRefreshAndSessionTest {
    @Test
    fun explicitNotConfiguredStateBlocksAndReportsClearly() = runBlocking {
        val vault = MemHubVault(seedTokens())
        val account = TeamHubAccount(initialBaseUrl = null, vault = vault, transport = FakeHubTransport { TeamHubHttpResponse(500, "") })
        assertEquals(TeamHubAccountState.NotConfigured, account.state.value)
        expectHubError(TeamHubException.NotConfigured::class.java) { account.client() }
        expectHubError(TeamHubException.NotConfigured::class.java) { account.reauthorized { it.me() } }

        val store = TeamHubStore(account)
        store.setTeam("t1")
        assertFalse(store.refreshInbox())
        assertEquals(TeamStrings.NOT_CONFIGURED, store.errorMessage.value)
        assertFalse(store.answer("q1", listOf("A")))
        assertEquals(TeamStrings.NOT_CONFIGURED, store.errorMessage.value)
    }

    @Test
    fun concurrentExpiryRefreshIsSingleFlight() = runBlocking {
        withTimeout(15_000) {
            val vault = MemHubVault(seedTokens("expired-at", "r0").copy(issuedAtEpochMs = T0_MS - 7_200_001L))
            var refreshCalls = 0
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val transport = FakeHubTransport { call ->
                when (call.url.encodedPath) {
                    "/auth/refresh" -> {
                        refreshCalls += 1
                        entered.complete(Unit)
                        gate.await()
                        TeamHubHttpResponse(200, grantJson("at-1", "rt-1"))
                    }
                    "/api/v1/me" -> {
                        assertEquals("Bearer at-1", call.headers["Authorization"])
                        TeamHubHttpResponse(200, identityJson())
                    }
                    else -> TeamHubHttpResponse(404, "{}")
                }
            }
            val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val account = TeamHubAccount(
                baseUrl = HUB_URL,
                vault = vault,
                transport = transport,
                nowEpochMs = { T0_MS },
                scope = accountScope,
            )
            assertTrue(account.isSignedIn)

            val first = accountScope.async { account.reauthorized { it.me() } }
            entered.await()
            val others = (1 until 12).map {
                accountScope.async { account.reauthorized { it.me() } }
            }
            delay(150)
            gate.complete(Unit)
            first.await()
            others.forEach { it.await() }
            assertEquals(1, refreshCalls)
            assertEquals(1, account.refreshStarts)
            assertEquals("at-1", account.tokens?.accessToken)
            assertEquals("rt-1", account.tokens?.refreshToken)
            assertEquals("at-1", vault.stored?.accessToken)
        }
    }

    @Test
    fun concurrent401RefreshSingleFlightAndAlreadyRotatedGuard() = runBlocking {
        withTimeout(15_000) {
            val vault = MemHubVault(seedTokens("at-0", "r0"))
            var refreshCalls = 0
            val refreshEntered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val transport = FakeHubTransport { call ->
                when (call.url.encodedPath) {
                    "/auth/refresh" -> {
                        refreshCalls += 1
                        val tokenInBody = call.body.orEmpty()
                        assertTrue(tokenInBody.contains("r0"))
                        refreshEntered.complete(Unit)
                        gate.await()
                        TeamHubHttpResponse(200, grantJson("at-1", "r1"))
                    }
                    "/api/v1/me" -> {
                        val bearer = call.headers["Authorization"]
                        if (bearer == "Bearer at-0") {
                            TeamHubHttpResponse(401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}")
                        } else {
                            assertEquals("Bearer at-1", bearer)
                            TeamHubHttpResponse(200, identityJson())
                        }
                    }
                    else -> TeamHubHttpResponse(404, "{}")
                }
            }
            val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val account = TeamHubAccount(
                baseUrl = HUB_URL,
                vault = vault,
                transport = transport,
                nowEpochMs = { T0_MS },
                scope = accountScope,
            )
            // Launch 16 concurrent business calls while access token is still time-valid (401 triggered).
            val jobs = (1..16).map {
                accountScope.async { account.reauthorized { c -> c.me() } }
            }
            refreshEntered.await()
            delay(150)
            gate.complete(Unit)
            jobs.forEach { it.await() }
            assertEquals(1, refreshCalls)
            assertEquals(1, account.refreshStarts)
            assertEquals("at-1", account.tokens?.accessToken)
            assertEquals("r1", account.tokens?.refreshToken)
            assertTrue(account.isSignedIn)
        }
    }

    @Test
    fun one401RefreshesOnceAndSecond401EndsSession() = runBlocking {
        val vault = MemHubVault(seedTokens("at-0", "r0"))
        var meCalls = 0
        var refreshCalls = 0
        val transport = FakeHubTransport { call ->
            when (call.url.encodedPath) {
                "/auth/refresh" -> { refreshCalls += 1; TeamHubHttpResponse(200, grantJson("at-1", "r1")) }
                "/api/v1/me" -> { meCalls += 1; TeamHubHttpResponse(401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}") }
                else -> TeamHubHttpResponse(404, "{}")
            }
        }
        val account = TeamHubAccount("https://hub.example.com", vault, transport, nowEpochMs = { T0_MS })
        expectHubError(TeamHubException.Unauthorized::class.java) {
            account.reauthorized { it.me() }
        }
        assertEquals(1, refreshCalls)
        assertEquals(2, meCalls)
        assertFalse(account.isSignedIn)
        assertNull(vault.stored)
        assertEquals(TeamStrings.SESSION_ENDED, account.failure.value)
    }

    @Test
    fun refreshNetworkFailureKeepsSessionAndDeadRefreshTokenClearsIt() = runBlocking {
        val vault = MemHubVault(seedTokens("at-0", "r0"))
        val transport = FakeHubTransport { call ->
            if (call.url.encodedPath == "/auth/refresh") {
                throw TeamHubException.Transport("offline")
            }
            TeamHubHttpResponse(401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}")
        }
        val account = TeamHubAccount("https://hub.example.com", vault, transport, nowEpochMs = { T0_MS })
        // 401 on me -> refresh network failure -> Transport propagates, session KEPT (never cleared on network error).
        expectHubError(TeamHubException.Transport::class.java) {
            account.reauthorized { it.me() }
        }
        assertTrue(account.isSignedIn)
        assertNotNull(vault.stored)

        // INVALID_REFRESH_TOKEN code (even with 400) is a dead refresh token -> clears session.
        val transport2 = FakeHubTransport {
            TeamHubHttpResponse(400, "{\"error\":{\"code\":\"INVALID_REFRESH_TOKEN\"}}")
        }
        val account2 = TeamHubAccount("https://hub.example.com", MemHubVault(seedTokens()), transport2, nowEpochMs = { T0_MS })
        expectHubError(TeamHubException.Unauthorized::class.java) { account2.refreshTokens() }
        assertFalse(account2.isSignedIn)
    }

    @Test
    fun completeSignInUsesPkceVerifierAndNeverFakesOnNetworkFailure() = runBlocking {
        var offline = true
        var seenVerifier: String? = null
        val transport = FakeHubTransport { call ->
            when (call.url.encodedPath) {
                "/auth/token" -> {
                    if (offline) throw TeamHubException.Transport("offline")
                    val body = WireJson.parseToJsonElement(call.body!!) as JsonObject
                    seenVerifier = body.string("code_verifier")
                    TeamHubHttpResponse(200, grantJson("access-new", "refresh-new", 7_200L))
                }
                "/api/v1/me" -> TeamHubHttpResponse(200, identityJson())
                else -> TeamHubHttpResponse(404, "{}")
            }
        }
        val account = TeamHubAccount("https://hub.example.com", MemHubVault(), transport, nowEpochMs = { T0_MS })
        val pkce = Pkce.make()
        expectHubError(TeamHubException.Transport::class.java) {
            account.completeSignIn("code-1", pkce)
        }
        assertFalse(account.isSignedIn)
        assertNull(account.tokens)

        offline = false
        account.completeSignIn("code-1", pkce)
        assertEquals(pkce.verifier, seenVerifier)
        assertTrue(account.isSignedIn)
        assertEquals("Mei Lin", account.member.value?.displayName)
        assertEquals(7200 * 1000L, account.tokens!!.expiresAtEpochMs - account.tokens!!.issuedAtEpochMs)

        // Changing origin to null drops session and switches to explicit NotConfigured.
        assertTrue(account.adoptBaseUrl(null))
        assertEquals(TeamHubAccountState.NotConfigured, account.state.value)
        assertNull(account.tokens)

        // Encrypted vault storage never persists plaintext tokens.
        val prefs = InMemoryKeyValuePrefs()
        val kvVault = KeystoreTeamHubCredentialVault(prefs, JvmTestCipher())
        val secretPair = TeamHubTokens("access-plaintext-xyz", "refresh-plaintext-abc", "Bearer", 7200, T0_MS)
        kvVault.save(secretPair)
        val raw = prefs.getString("team-hub-session.enc").orEmpty()
        assertFalse(raw.contains("access-plaintext-xyz"))
        assertFalse(raw.contains("refresh-plaintext-abc"))
        assertEquals(secretPair, kvVault.load())
        kvVault.clear()
        assertNull(kvVault.load())
    }
}

class TeamHubAccountSignInFlowTest {
    @Test
    fun assertion401RefreshesAssertionOnceAnd409DoesNotRetry() = runBlocking {
        var assertionCounter = 0
        val accountTransport = object : AccountHttpTransport {
            val paths = mutableListOf<String>()
            override suspend fun send(method: String, url: HttpUrl, headers: Map<String, String>, body: String?, timeoutMillis: Long): AccountHttpResponse {
                paths.add(method + " " + url.encodedPath)
                assertEquals("Bearer whale-session", headers["Authorization"])
                if (url.encodedPath == "/v1/auth/assertion") {
                    assertionCounter += 1
                    return AccountHttpResponse(200, "{\"assertion\":\"assertion-" + assertionCounter + "\",\"expiresAt\":1766000300}")
                }
                return AccountHttpResponse(404, "{\"error\":\"not_found\"}")
            }
        }
        val accountApi = AccountAPI("https://account.example.com", transport = accountTransport)

        val hubCalls = mutableListOf<String>()
        val hubTransport = FakeHubTransport { call ->
            val body = WireJson.parseToJsonElement(call.body!!) as JsonObject
            assertEquals(setOf("assertion"), body.keys)
            assertNull(call.headers["Authorization"]) // account bearer never sent to hub
            hubCalls.add(body.string("assertion")!!)
            when (hubCalls.size) {
                1 -> TeamHubHttpResponse(401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}")
                else -> TeamHubHttpResponse(200, grantJson("hub-at", "hub-rt"))
            }
        }
        val hubClient = TeamHubClient("https://hub.example.com", transport = hubTransport)
        val grant = TeamHubAccountSignIn.signIn("whale-session", accountApi, hubClient)
        assertEquals("hub-at", grant.accessToken)
        assertEquals(listOf("assertion-1", "assertion-2"), hubCalls) // fresh assertion on retry
        assertEquals(2, assertionCounter)

        // Two 401s -> AssertionRejected, exactly 2 hub attempts, no third.
        val hub401 = FakeHubTransport { TeamHubHttpResponse(401, "{\"error\":{\"code\":\"UNAUTHORIZED\"}}") }
        expectHubError(TeamHubAccountSignInException.AssertionRejected::class.java) {
            TeamHubAccountSignIn.signIn("whale-session", accountApi, TeamHubClient("https://hub.example.com", transport = hub401))
        }
        assertEquals(2, hub401.countPath("/auth/account"))

        // 409 NOT_LINKED never retries assertion.
        val hub409 = FakeHubTransport { TeamHubHttpResponse(409, "{\"error\":{\"code\":\"NOT_LINKED\"}}") }
        expectHubError(TeamHubAccountSignInException.NotLinked::class.java) {
            TeamHubAccountSignIn.signIn("whale-session", accountApi, TeamHubClient("https://hub.example.com", transport = hub409))
        }
        assertEquals(1, hub409.countPath("/auth/account"))

        // Error taxonomy from account service.
        val noSessionTransport = object : AccountHttpTransport {
            override suspend fun send(method: String, url: HttpUrl, headers: Map<String, String>, body: String?, timeoutMillis: Long): AccountHttpResponse =
                AccountHttpResponse(401, "{\"error\":\"unauthorized\"}")
        }
        expectHubError(TeamHubAccountSignInException.AccountSessionEnded::class.java) {
            TeamHubAccountSignIn.signIn("expired", AccountAPI("https://account.example.com", transport = noSessionTransport), hubClient)
        }
        expectHubError(TeamHubAccountSignInException.AccountSignedOut::class.java) {
            TeamHubAccountSignIn.signIn("  ", accountApi, hubClient)
        }

        // End-to-end adoption into TeamHubAccount via signInWithWhaleAccount.
        val vault = MemHubVault()
        val okHub = FakeHubTransport { call ->
            when (call.url.encodedPath) {
                "/auth/account" -> TeamHubHttpResponse(200, grantJson("hub-at2", "hub-rt2"))
                "/api/v1/me" -> TeamHubHttpResponse(200, identityJson())
                else -> TeamHubHttpResponse(404, "{}")
            }
        }
        val hubAccount = TeamHubAccount("https://hub.example.com", vault, okHub, nowEpochMs = { T0_MS })
        val member = hubAccount.signInWithWhaleAccount("whale-session", accountApi)
        assertEquals("m-me", member?.id)
        assertTrue(hubAccount.isSignedIn)
        assertEquals("hub-at2", hubAccount.tokens?.accessToken)
    }
}

private class FakeSocket : TeamHubSocket {
    val incoming = ArrayDeque<TeamHubSocketMessage>()
    val sent = mutableListOf<String>()
    var closed = false

    override suspend fun send(text: String) {
        sent.add(text)
    }

    override suspend fun receive(): TeamHubSocketMessage {
        if (incoming.isNotEmpty()) return incoming.removeFirst()
        throw TeamHubException.Transport("no more scripted messages")
    }

    override fun close() {
        closed = true
    }
}

class TeamHubReworkRegressionTest {
    private class ThrowingSaveVault : TeamHubCredentialVault {
        var clearCalls = 0
        override fun load(): TeamHubTokens? = null
        override fun save(tokens: TeamHubTokens) { throw IllegalStateException("simulated disk write failure") }
        override fun clear() { clearCalls += 1 }
    }

    @Test
    fun staleRefreshCannotResurrectAfterSignOutOrOverwriteNewSession() = runBlocking {
        withTimeout(15_000) {
            // Case A: sign out while refresh in flight -> old refresh must not resurrect vault or memory.
            val gateA = CompletableDeferred<Unit>()
            val enteredA = CompletableDeferred<Unit>()
            val vaultA = MemHubVault(seedTokens("at-old", "rt-old"))
            val transportA = FakeHubTransport { call ->
                when (call.url.encodedPath) {
                    "/auth/refresh" -> {
                        enteredA.complete(Unit)
                        gateA.await()
                        TeamHubHttpResponse(200, grantJson("at-stale", "rt-stale"))
                    }
                    "/auth/revoke" -> TeamHubHttpResponse(200, "{}")
                    else -> TeamHubHttpResponse(200, identityJson())
                }
            }
            val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val accountA = TeamHubAccount("https://hub.example.com", vaultA, transportA, nowEpochMs = { T0_MS }, scope = scopeA)
            val jobA = scopeA.async {
                try { accountA.refreshTokens() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            }
            enteredA.await()
            accountA.signOut()
            gateA.complete(Unit)
            jobA.await()
            assertFalse(accountA.isSignedIn)
            assertNull(vaultA.stored)
            assertNull(accountA.tokens)
            scopeA.cancel()

            // Case B: new sign-in while old refresh in flight -> old refresh must not overwrite new pair.
            val gateB = CompletableDeferred<Unit>()
            val enteredB = CompletableDeferred<Unit>()
            val vaultB = MemHubVault(seedTokens("at-old", "rt-old"))
            val transportB = FakeHubTransport { call ->
                when (call.url.encodedPath) {
                    "/auth/refresh" -> {
                        enteredB.complete(Unit)
                        gateB.await()
                        TeamHubHttpResponse(200, grantJson("at-stale", "rt-stale"))
                    }
                    else -> TeamHubHttpResponse(200, identityJson())
                }
            }
            val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val accountB = TeamHubAccount("https://hub.example.com", vaultB, transportB, nowEpochMs = { T0_MS }, scope = scopeB)
            val jobB = scopeB.async {
                try { accountB.refreshTokens() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            }
            enteredB.await()
            accountB.completeAccountSignIn(TeamHubTokenGrant("at-new", "rt-new", "Bearer", 7_200L, null))
            gateB.complete(Unit)
            jobB.await()
            assertTrue(accountB.isSignedIn)
            assertEquals("rt-new", accountB.tokens?.refreshToken)
            assertEquals("at-new", accountB.tokens?.accessToken)
            assertEquals("rt-new", vaultB.stored?.refreshToken)
            scopeB.cancel()

            // Case C: change origin while refresh in flight -> old hub token never adopted into new origin.
            val gateC = CompletableDeferred<Unit>()
            val enteredC = CompletableDeferred<Unit>()
            val vaultC = MemHubVault(seedTokens("at-old", "rt-old"))
            val transportC = FakeHubTransport { call ->
                when (call.url.encodedPath) {
                    "/auth/refresh" -> {
                        enteredC.complete(Unit)
                        gateC.await()
                        TeamHubHttpResponse(200, grantJson("at-stale", "rt-stale"))
                    }
                    else -> TeamHubHttpResponse(200, identityJson())
                }
            }
            val scopeC = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val accountC = TeamHubAccount("https://hub1.example.com", vaultC, transportC, nowEpochMs = { T0_MS }, scope = scopeC)
            val jobC = scopeC.async {
                try { accountC.refreshTokens() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            }
            enteredC.await()
            accountC.adoptBaseUrlString("https://hub2.example.com")
            gateC.complete(Unit)
            jobC.await()
            assertFalse(accountC.isSignedIn)
            assertNull(vaultC.stored)
            scopeC.cancel()
        }
    }

    @Test
    fun vaultSaveFailureKeepsMemorySessionAndCloseCancelsOnlyOwnedScope() = runBlocking {
        val transport = FakeHubTransport { call ->
            if (call.url.encodedPath == "/api/v1/me") TeamHubHttpResponse(200, identityJson())
            else TeamHubHttpResponse(200, grantJson("at-x", "rt-x"))
        }
        val vault = ThrowingSaveVault()
        val account = TeamHubAccount("https://hub.example.com", vault, transport, nowEpochMs = { T0_MS })
        val member = account.completeAccountSignIn(TeamHubTokenGrant("at-v", "rt-v", "Bearer", 7_200L, null))
        assertTrue(account.isSignedIn)
        assertEquals("at-v", account.tokens?.accessToken)
        assertEquals("Mei Lin", member?.displayName)

        val ownedAccount = TeamHubAccount("https://hub.example.com", MemHubVault(seedTokens("at-0", "rt-0")), transport, nowEpochMs = { T0_MS })
        ownedAccount.close()
        ownedAccount.close()
        var cancelled = false
        try {
            ownedAccount.refreshTokens()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(ownedAccount.isSignedIn)

        val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val extAccount = TeamHubAccount("https://hub.example.com", MemHubVault(seedTokens("at-0", "rt-0")), transport, nowEpochMs = { T0_MS }, scope = externalScope)
        extAccount.close()
        val stillWorks = withTimeout(5_000) { externalScope.async { 42 }.await() }
        assertEquals(42, stillWorks)
        externalScope.cancel()
    }

    @Test
    fun channel401UpgradeMapsToSessionGoneRefusedAndTriggersReauthorizedRefresh() = runBlocking {
        val refreshCount = AtomicInteger(0)
        val hubTransport = FakeHubTransport { call ->
            when (call.url.encodedPath) {
                "/auth/refresh" -> {
                    refreshCount.incrementAndGet()
                    TeamHubHttpResponse(200, grantJson("at-refreshed", "rt-refreshed"))
                }
                else -> TeamHubHttpResponse(200, "{}")
            }
        }
        val account = TeamHubAccount("https://hub.example.com", MemHubVault(seedTokens("at-0", "rt-0")), hubTransport, nowEpochMs = { T0_MS })
        val requestsSeen = mutableListOf<okhttp3.Request>()
        val eventJson = """{"t":"event","seq":1,"event":"issue.created","payload":{}}"""
        val factory = TeamHubSocketFactory { req ->
            requestsSeen.add(req)
            val s = FakeSocket()
            if (requestsSeen.size == 1) {
                s.incoming.add(TeamHubSocketMessage.HttpUpgradeFailure(401, "Unauthorized"))
            } else {
                s.incoming.add(TeamHubSocketMessage.Text(eventJson))
            }
            s
        }
        val hubClient = account.anonymousClient()
        val channel = TeamHubChannel(
            client = hubClient,
            teamId = "t1",
            tokenProvider = { account.validAccessToken() },
            socketFactory = factory,
        )
        val result = account.reauthorized {
            channel.connect()
            channel.receive()
        }
        assertTrue(result is TeamHubChannelUpdate.Event)
        assertEquals(1, refreshCount.get())
        assertEquals(2, requestsSeen.size)
        assertEquals("Bearer at-0", requestsSeen[0].header("Authorization"))
        assertEquals("Bearer at-refreshed", requestsSeen[1].header("Authorization"))
        assertEquals("at-refreshed", account.tokens?.accessToken)

        val fail403 = TeamHubChannel(hubClient, "t1", "tok", socketFactory = TeamHubSocketFactory {
            val s = FakeSocket()
            s.incoming.add(TeamHubSocketMessage.HttpUpgradeFailure(403, "Forbidden"))
            s
        })
        fail403.connect()
        val e403 = expectHubError(TeamHubException.Transport::class.java) { fail403.receive() }
        assertTrue(e403 is TeamHubException.Transport)
        assertFalse((e403 as TeamHubException).isSessionGone)
        fail403.close()

        val factoryOpenCount = requestsSeen.size
        channel.close()
        assertTrue(channel.isClosed)
        expectHubError(TeamHubException.Transport::class.java) { channel.connect() }
        expectHubError(TeamHubException.Transport::class.java) { channel.reconnect() }
        assertEquals(factoryOpenCount, requestsSeen.size)
    }
}

class TeamHubChannelAndCursorTest {
    @Test
    fun frameCodecAndCursorSemantics() {
        val pingObj = WireJson.parseToJsonElement(TeamHubFrameCodec.ping(123L)) as JsonObject
        assertEquals("ping", pingObj.string("t"))
        val resObj = WireJson.parseToJsonElement(TeamHubFrameCodec.resume(-5)) as JsonObject
        assertEquals("resume", resObj.string("t"))
        assertEquals(0L, resObj.long("since_seq"))

        val eventFrame = "{\"t\":\"event\",\"seq\":3,\"event\":\"issue.created\",\"payload\":{\"issue_id\":\"i1\"},\"ts\":99}"
        val decoded = TeamHubFrameCodec.decode(eventFrame) as TeamHubChannelUpdate.Event
        assertEquals(3L, decoded.event.seq)
        assertEquals(TeamHubEventName.ISSUE_CREATED, decoded.event.name)

        assertTrue(TeamHubFrameCodec.decode("{\"t\":\"future\"}") is TeamHubChannelUpdate.Ignored)
        expectLocalError(TeamHubException.Malformed::class.java) { TeamHubFrameCodec.decode("not json") }

        val cursor = TeamHubCursor()
        assertEquals(TeamHubCursor.Outcome.Applied, cursor.accept(1))
        val gap = cursor.accept(5) as TeamHubCursor.Outcome.Gap
        assertEquals(2L, gap.expected)
        assertEquals(5L, cursor.lastSeq)
        assertEquals(TeamHubCursor.Outcome.Duplicate, cursor.accept(4))
        assertEquals(5L, cursor.lastSeq)
        cursor.requireResync()
        assertEquals(0L, cursor.lastSeq)
        assertEquals(1, cursor.resyncCount)
    }

    @Test
    fun channelSeqIndependentFromBridgeSeqAndResumesCorrectly() = runBlocking {
        val bridgeTracker = SeqTracker()
        assertTrue(bridgeTracker.observe(1) is SeqTracker.Verdict.Opened)
        assertTrue(bridgeTracker.observe(2) is SeqTracker.Verdict.Contiguous)

        val fakeSocket = FakeSocket()
        val openedRequests = mutableListOf<okhttp3.Request>()
        val factory = TeamHubSocketFactory { request ->
            openedRequests.add(request)
            fakeSocket
        }
        val hubClient = TeamHubClient("https://hub.example.com")
        val channel = TeamHubChannel(
            client = hubClient,
            teamId = "t1",
            token = "bearer-secret-token",
            sinceSeq = 10L,
            socketFactory = factory,
        )

        val url = channel.connect()
        assertTrue(url.startsWith("wss://"))
        assertFalse(url.contains("bearer-secret-token"))
        assertEquals("Bearer bearer-secret-token", openedRequests[0].header("Authorization"))
        assertEquals(TeamHubProtocol.VERSION, openedRequests[0].header(TeamHubProtocol.VERSION_HEADER))
        assertEquals("10", openedRequests[0].url.queryParameter("since_seq"))
        assertEquals(TeamHubProtocol.VERSION, openedRequests[0].url.queryParameter("protocol_version"))
        assertFalse(openedRequests[0].url.toString().contains("bearer-secret-token"))

        // seq 11 applied, seq 11 duplicate ignored, seq 15 gap delivered + cursor advanced to 15.
        fakeSocket.incoming.add(TeamHubSocketMessage.Text("{\"t\":\"event\",\"seq\":11,\"event\":\"comment.created\",\"payload\":{}}"))
        assertTrue(channel.receive() is TeamHubChannelUpdate.Event)
        assertEquals(11L, channel.sinceSeq)

        fakeSocket.incoming.add(TeamHubSocketMessage.Text("{\"t\":\"event\",\"seq\":11,\"event\":\"comment.created\",\"payload\":{}}"))
        assertTrue(channel.receive() is TeamHubChannelUpdate.Ignored)
        assertEquals(11L, channel.sinceSeq)

        fakeSocket.incoming.add(TeamHubSocketMessage.Text("{\"t\":\"event\",\"seq\":15,\"event\":\"comment.created\",\"payload\":{}}"))
        assertTrue(channel.receive() is TeamHubChannelUpdate.Event)
        assertEquals(15L, channel.sinceSeq)
        assertTrue(channel.lastAcceptOutcome is TeamHubCursor.Outcome.Gap)

        // Reconnect resumes from since_seq=15 in URL query.
        channel.reconnect()
        assertEquals("15", openedRequests.last().url.queryParameter("since_seq"))

        // Resume frame carries cursor lastSeq; ping carries ts.
        channel.resume()
        channel.ping(1_000L)
        assertEquals(2, fakeSocket.sent.size)
        val resumeFrame = WireJson.parseToJsonElement(fakeSocket.sent[0]) as JsonObject
        assertEquals("resume", resumeFrame.string("t"))
        assertEquals(15L, resumeFrame.long("since_seq"))

        // resync_required resets team cursor to zero.
        fakeSocket.incoming.add(TeamHubSocketMessage.Text("{\"t\":\"resync_required\",\"reason\":\"cursor_too_old\",\"latest_seq\":500}"))
        assertTrue(channel.receive() is TeamHubChannelUpdate.ResyncRequired)
        assertEquals(0L, channel.sinceSeq)
        assertEquals(1, channel.resyncCount)

        fakeSocket.incoming.add(TeamHubSocketMessage.Text("{\"t\":\"event\",\"seq\":1,\"event\":\"issue.created\",\"payload\":{}}"))
        assertTrue(channel.receive() is TeamHubChannelUpdate.Event)
        assertEquals(1L, channel.sinceSeq)

        // Close 1008 surfaced explicitly.
        val closedSocket = FakeSocket()
        closedSocket.incoming.add(TeamHubSocketMessage.Closed(1008, "rate limited"))
        val ch2 = TeamHubChannel(hubClient, "t1", "tok", socketFactory = TeamHubSocketFactory { closedSocket })
        ch2.connect()
        val closeErr = expectHubError(TeamHubException.Transport::class.java) { ch2.receive() }
        assertTrue(closeErr.message.orEmpty().contains("rate limited"))

        // Bridge socket seq tracker completely untouched by team seq activity.
        assertEquals(3L, bridgeTracker.nextExpected)
        channel.close()
    }
}

class TeamHubStoreRulesTest {
    private fun hubFixtureTransport(
        questionAnswerStatus: (String) -> Pair<Int, String> = { 200 to "{}" },
        reviewStatus: Int = 200,
        inboxBody: String = inboxJson(
            assignedJson = issueJson("i-assigned", 5, "assigned", reviewerMemberId = null),
            reviewJson = issueJson("i-review", 9, "in_review", assigneeMemberId = "m-dev", reviewerMemberId = "m-me"),
            questionsJson = questionJson("q1") + "," + questionJson("q2") + "," + questionJson("q3"),
        ),
    ): FakeHubTransport = FakeHubTransport { call ->
        val p = call.url.encodedPath
        when {
            p == "/api/v1/me" -> TeamHubHttpResponse(200, identityJson(memberJson()))
            p.endsWith("/inbox") -> TeamHubHttpResponse(200, inboxBody)
            p.endsWith("/questions") -> TeamHubHttpResponse(200, "{\"questions\":[" + questionJson("q1") + "]}")
            p.contains("/questions/") && p.endsWith("/answer") -> {
                val qid = call.url.pathSegments[call.url.pathSegments.size - 2]
                val (code, body) = questionAnswerStatus(qid)
                TeamHubHttpResponse(code, body)
            }
            p.endsWith("/review/approve") -> TeamHubHttpResponse(reviewStatus, if (reviewStatus == 200) "{\"status\":\"done\"}" else "{\"error\":{\"code\":\"INVALID_STATE_TRANSITION\"}}")
            p.endsWith("/review/reject") -> TeamHubHttpResponse(200, "{\"status\":\"assigned\"}")
            p.endsWith("/comments") && call.method == "GET" -> TeamHubHttpResponse(200, "{\"comments\":[]}")
            p.endsWith("/comments") && call.method == "POST" -> {
                TeamHubHttpResponse(201, "{\"comment\":{\"id\":\"c-new\",\"team_id\":\"t1\",\"issue_id\":\"i-review\",\"author_type\":\"member\",\"author_member_id\":\"m-me\",\"content\":\"posted\",\"created_at\":" + T0_MS + ",\"updated_at\":" + T0_MS + "}}")
            }
            p.endsWith("/activity") -> TeamHubHttpResponse(200, "{\"activity\":[],\"next_cursor\":null}")
            call.method == "PATCH" -> TeamHubHttpResponse(200, "{\"issue\":" + issueJson("i-review", 9, "assigned") + "}")
            p.contains("/issues/") && call.method == "GET" -> TeamHubHttpResponse(200, "{\"issue\":" + issueJson("i-review", 9, "assigned") + "}")
            p.endsWith("/issues") -> TeamHubHttpResponse(200, "{\"issues\":[" + issueJson("i-assigned", 5) + "]}")
            p.endsWith("/members/invite") -> TeamHubHttpResponse(201, "{\"member\":" + memberJson("m-new", "", "newbie") + "}")
            p.endsWith("/members") -> TeamHubHttpResponse(200, "{\"members\":[" + memberJson() + "]}")
            p.contains("/inbox/mentions/") -> TeamHubHttpResponse(200, "{}")
            else -> TeamHubHttpResponse(404, "{\"error\":{\"code\":\"NOT_FOUND\"}}")
        }
    }

    private fun newAccount(transport: TeamHubHttpTransport): TeamHubAccount =
        TeamHubAccount("https://hub.example.com", MemHubVault(seedTokens()), transport, nowEpochMs = { T0_MS })

    @Test
    fun firstResponseWinsQuestionsAndConflictClosesLocally() = runBlocking {
        val transport = hubFixtureTransport(questionAnswerStatus = { qid ->
            when (qid) {
                "q1" -> 200 to "{}"
                "q2" -> 409 to "{\"error\":{\"code\":\"QUESTION_ALREADY_ANSWERED\",\"message\":\"first\"}}"
                else -> 409 to "{\"error\":{\"code\":\"QUESTION_NOT_PENDING\"}}"
            }
        })
        val store = TeamHubStore(newAccount(transport))
        store.setTeam("t1")
        assertTrue(store.refreshIdentity())
        assertTrue(store.refreshInbox())
        assertEquals(3, store.pendingQuestions().size)

        // Success answer closes q1.
        assertTrue(store.answer("q1", selected = listOf("A")))
        assertTrue("q1" in store.closedQuestions.value)
        assertEquals(2, store.pendingQuestions().size)

        // Already-answered conflict closes q2 and sets notice with exact sentence.
        assertFalse(store.answer("q2", selected = listOf("A")))
        assertTrue("q2" in store.closedQuestions.value)
        assertEquals("Someone answered this question first.", store.questionNotice.value)

        // Not-pending closes q3 too; expired/withdrawn socket event also closes.
        assertFalse(store.answer("q3", custom = "Custom reply"))
        assertTrue("q3" in store.closedQuestions.value)
        assertEquals("This question is no longer open.", store.questionNotice.value)
        assertTrue(store.pendingQuestions().isEmpty())

        // Blank answer rejected locally without HTTP call.
        val n = transport.calls.size
        assertFalse(store.answer("q1"))
        assertEquals(n, transport.calls.size)
        assertEquals(TeamStrings.CHOOSE_ANSWER, store.errorMessage.value)
    }

    @Test
    fun reviewRulesMatrixAndOutcomesAndInstructionsRequired() = runBlocking {
        val transport = hubFixtureTransport()
        val store = TeamHubStore(newAccount(transport))
        store.setTeam("t1")
        store.refreshIdentity()
        store.refreshInbox()
        store.refreshIssues()
        assertTrue(store.issues.value.isNotEmpty())

        val me = TeamMember("m-me", "t1", 1L, "mei", "mei", "Mei", role = "member", createdAtEpochMs = T0_MS, updatedAtEpochMs = T0_MS)
        val admin = me.copy(id = "m-admin", role = "admin")
        val withRev = TeamIssue("i", "t1", 1, "t", status = "assigned", creatorMemberId = "other", assigneeType = TeamAssigneeType.MEMBER, assigneeMemberId = "m-me", reviewerMemberId = "m-rev", createdAtEpochMs = T0_MS, updatedAtEpochMs = T0_MS)
        val noRev = withRev.copy(reviewerMemberId = null)
        assertTrue(TeamHubStore.allows(TeamIssueAction.SubmitForReview, withRev, me))
        assertFalse(TeamHubStore.allows(TeamIssueAction.SubmitForReview, noRev, me))
        assertFalse(TeamHubStore.allows(TeamIssueAction.Complete, withRev, me))
        assertTrue(TeamHubStore.allows(TeamIssueAction.Complete, noRev, me))
        assertFalse(TeamHubStore.allows(TeamIssueAction.Cancel, withRev, me.copy(id = "stranger")))

        val failed = withRev.copy(status = "failed", creatorMemberId = "m-me")
        assertTrue(TeamHubStore.allows(TeamIssueAction.Retry, failed, me))
        assertFalse(TeamHubStore.allows(TeamIssueAction.Cancel, failed, admin))
        assertFalse(TeamHubStore.allows(TeamIssueAction.Cancel, failed, me))
        assertTrue(TeamIssueStatus.FAILED.isTerminal)
        val done = failed.copy(status = "done")
        assertFalse(TeamHubStore.allows(TeamIssueAction.Cancel, done, admin))

        val inReview = withRev.copy(status = "in_review")
        assertTrue(TeamHubStore.allowsReview(inReview, me, TeamInbox(review = listOf(inReview))))
        assertTrue(TeamHubStore.allowsReview(inReview, admin))
        assertFalse(TeamHubStore.allowsReview(inReview, me))

        // Empty reject instructions never hit hub.
        assertEquals(TeamHubReviewOutcome.Failed, store.reject("i-review", "  "))
        assertEquals(TeamStrings.REWORK_REQUIRED, store.errorMessage.value)
        assertEquals(0, transport.calls.count { it.url.encodedPath.endsWith("/review/reject") })

        assertEquals(TeamHubReviewOutcome.Accepted, store.reject("i-review", "Please add tests"))
        assertTrue(transport.calls.any { it.url.encodedPath.endsWith("/review/reject") })

        // INVALID_STATE_TRANSITION (422) -> AlreadyMoved and reloads facts rather than reporting hard failure.
        val movedTransport = hubFixtureTransport(reviewStatus = 422)
        val store2 = TeamHubStore(newAccount(movedTransport))
        store2.setTeam("t1")
        store2.refreshIdentity()
        store2.refreshInbox()
        val movedOutcome = store2.approve("i-review")
        assertEquals(TeamHubReviewOutcome.AlreadyMoved, movedOutcome)
    }

    @Test
    fun eventsHintsResyncAndSocketIndependentLastEventSeq() = runBlocking {
        val store = TeamHubStore(newAccount(hubFixtureTransport()))
        store.setTeam("t1")
        store.refreshIdentity()
        store.refreshInbox()
        assertEquals(1, store.inbox.value.review.size)

        val statusEvent = TeamHubChannelUpdate.Event(
            TeamHubEvent(TeamHubEventName.ISSUE_STATUS_CHANGED, "issue.status_changed", 101L, buildJsonObject {
                put("issue_id", "i-review")
                put("new_status", "done")
            }, T0_MS),
        )
        val hint = store.apply(statusEvent)
        assertEquals(TeamHubRefreshHint.Issue("i-review"), hint)
        assertEquals(101L, store.lastEventSeq.value)
        assertEquals(0, store.inbox.value.review.size)

        assertEquals(TeamHubRefreshHint.Inbox, TeamHubRefreshHint.combined(TeamHubRefreshHint.Issue("a"), TeamHubRefreshHint.Issue("b")))
        assertEquals(TeamHubRefreshHint.Issue("a"), TeamHubRefreshHint.combined(TeamHubRefreshHint.Issue("a"), TeamHubRefreshHint.Nothing))

        val question = TeamQuestion.fromJson(WireJson.parseToJsonElement(questionJson("q-new")) as JsonObject)
        assertTrue(question.isOpen)
        store.apply(
            TeamHubChannelUpdate.Event(
                TeamHubEvent(TeamHubEventName.QUESTION_CREATED, "question.created", 102L, buildJsonObject {
                    put("question", WireJson.parseToJsonElement(questionJson("q-new")) as JsonObject)
                }, T0_MS),
            ),
        )
        assertTrue(store.pendingQuestions().any { it.id == "q-new" })
        // Expired event stops offering it immediately.
        store.apply(
            TeamHubChannelUpdate.Event(
                TeamHubEvent(TeamHubEventName.QUESTION_EXPIRED, "question.expired", 103L, buildJsonObject {
                    put("question_id", "q-new")
                    put("issue_id", "i1")
                }, T0_MS),
            ),
        )
        assertFalse(store.pendingQuestions().any { it.id == "q-new" })

        // Resync clears cached detail and asks for inbox re-read.
        assertEquals(TeamHubRefreshHint.Inbox, store.apply(TeamHubChannelUpdate.ResyncRequired("gap", 200L)))
        assertTrue(store.questions.value.isEmpty())
        assertTrue(store.comments.value.isEmpty())
    }

    @Test
    fun peopleMentionPushTargetAndTokenRedaction() {
        val member = TeamMember("m-row", "t1", 42L, "gh-user", "mei_mention", "Display", role = "member", accountUserId = "acc-9", createdAtEpochMs = 1, updatedAtEpochMs = 2)
        val accountUser = dev.dsh.whale.account.AccountUser("acc-9", email = "mei@example.com", displayName = null, createdAtEpochSeconds = 1)
        assertTrue(TeamPeopleRow.isMe(member, accountUser))
        assertFalse(TeamPeopleRow.isMe(member.copy(accountUserId = "other"), accountUser))
        assertEquals(TeamStrings.UNBOUND_NOTICE, TeamPeopleRow.unboundAccountNotice(listOf(member), accountUser.copy(id = "acc-other")))
        assertNull(TeamPeopleRow.unboundAccountNotice(listOf(member), accountUser))
        assertEquals("mei_mention", TeamPeopleRow.handleOf(member))
        assertEquals("Display (@" + "mei_mention)", TeamPeopleRow.label(member))

        assertEquals(listOf("mei", "a_b-c"), TeamMention.handles("Hi @Mei and @a_b-c, email a@b not a mention"))
        assertTrue(TeamMention.mentions("MEI", "ping @mei here"))
        assertFalse(TeamMention.mentions("mei", "ping@mei.com"))

        for (event in TeamPushEvent.entries) {
            val target = TeamPushTarget.fromData(mapOf("event_type" to event.wire, "issue_id" to "iss", "question_id" to "qq", "team_id" to "tt"))
            assertNotNull(target)
            assertEquals(event, target!!.event)
        }
        assertNull(TeamPushTarget.fromData(mapOf("event_type" to "assigned")))
        assertNull(TeamPushTarget.fromData(mapOf("event_type" to "unknown", "issue_id" to "iss")))

        val pair = TeamHubTokens("super-access-secret", "super-refresh-secret", "Bearer", 7200, T0_MS)
        assertFalse(pair.toString().contains("super-access-secret"))
        assertFalse(pair.toString().contains("super-refresh-secret"))
        val grant = TeamHubTokenGrant("grant-access-secret", "grant-refresh-secret")
        assertFalse(grant.toString().contains("grant-access-secret"))
        assertFalse(TeamStrings.all.isEmpty())
        assertFalse(dev.dsh.whale.account.AccountStrings.all.isEmpty())
    }

}
