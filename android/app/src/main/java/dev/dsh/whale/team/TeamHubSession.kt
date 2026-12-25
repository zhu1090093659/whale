package dev.dsh.whale.team

import android.content.Context
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AndroidKeystoreCipher
import dev.dsh.whale.account.KeyValuePrefs
import dev.dsh.whale.account.Pkce
import dev.dsh.whale.account.SecretCipher
import dev.dsh.whale.account.ServiceOrigin
import dev.dsh.whale.account.SharedPreferencesKeyValuePrefs
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface TeamHubCredentialVault {
    fun load(): TeamHubTokens?
    fun save(tokens: TeamHubTokens)
    fun clear()
}

/** One Keystore-wrapped encrypted record holding both access and rotating refresh tokens. */
class KeystoreTeamHubCredentialVault(
    private val prefs: KeyValuePrefs,
    private val cipher: SecretCipher,
    private val storageKey: String = "team-hub-session.enc",
) : TeamHubCredentialVault {
    override fun load(): TeamHubTokens? {
        val encoded = prefs.getString(storageKey) ?: return null
        return try {
            val plain = cipher.decrypt(Base64.getDecoder().decode(encoded))
            val obj = WireJson.parseToJsonElement(String(plain, Charsets.UTF_8)) as? JsonObject ?: return null
            val tokens = TeamHubTokens.fromJson(obj)
            if (tokens.accessToken.isBlank() || tokens.refreshToken.isBlank()) null else tokens
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun save(tokens: TeamHubTokens) {
        val json = tokens.toJson().toString().toByteArray(Charsets.UTF_8)
        prefs.putString(storageKey, Base64.getEncoder().encodeToString(cipher.encrypt(json)))
    }

    override fun clear() {
        prefs.remove(storageKey)
    }
}

sealed interface TeamHubAccountState {
    data object NotConfigured : TeamHubAccountState
    data object SignedOut : TeamHubAccountState
    data class SignedIn(val tokens: TeamHubTokens) : TeamHubAccountState
}

class TeamHubAccount(
    initialBaseUrl: HttpUrl?,
    private val vault: TeamHubCredentialVault,
    private val transport: TeamHubHttpTransport = OkHttpTeamHubTransport(),
    private val log: EventLog? = null,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    scope: CoroutineScope? = null,
    private val oauthClient: String = "android",
    private val refreshMarginMs: Long = 60_000L,
) {
    private val ownsScope: Boolean = scope == null
    private val refreshScope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

    constructor(
        baseUrl: String?,
        vault: TeamHubCredentialVault,
        transport: TeamHubHttpTransport = OkHttpTeamHubTransport(),
        log: EventLog? = null,
        nowEpochMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope? = null,
        oauthClient: String = "android",
    ) : this(
        initialBaseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull(),
        vault = vault,
        transport = transport,
        log = log,
        nowEpochMs = nowEpochMs,
        scope = scope,
        oauthClient = oauthClient,
    )

    val baseUrl: HttpUrl? get() = currentBaseUrl

    @Volatile
    private var currentBaseUrl: HttpUrl? = initialBaseUrl

    private val refreshLock = Any()
    private var refreshFlight: Deferred<TeamHubTokens>? = null
    private var sessionGeneration: Long = 0L
    private val refreshStartsCounter = AtomicInteger(0)

    private val _state = MutableStateFlow<TeamHubAccountState>(
        if (initialBaseUrl == null) TeamHubAccountState.NotConfigured else TeamHubAccountState.SignedOut,
    )
    val state: StateFlow<TeamHubAccountState> = _state.asStateFlow()

    private val _member = MutableStateFlow<TeamMember?>(null)
    val member: StateFlow<TeamMember?> = _member.asStateFlow()

    private val _teams = MutableStateFlow<List<TeamIdentityTeam>>(emptyList())
    val teams: StateFlow<List<TeamIdentityTeam>> = _teams.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _failure = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = _failure.asStateFlow()

    val isSignedIn: Boolean get() = _state.value is TeamHubAccountState.SignedIn
    val tokens: TeamHubTokens? get() = (_state.value as? TeamHubAccountState.SignedIn)?.tokens
    val refreshStarts: Int get() = refreshStartsCounter.get()

    init {
        restoreFromVault()
    }

    fun restoreFromVault() {
        val stored = runCatching { vault.load() }.getOrNull()
        synchronized(refreshLock) {
            sessionGeneration += 1L
            _state.value = when {
                currentBaseUrl == null -> TeamHubAccountState.NotConfigured
                stored != null && stored.accessToken.isNotBlank() && stored.refreshToken.isNotBlank() ->
                    TeamHubAccountState.SignedIn(stored)
                else -> TeamHubAccountState.SignedOut
            }
            if (currentBaseUrl != null && stored == null) runCatching { vault.clear() }
        }
    }

    fun anonymousClient(): TeamHubClient {
        val url = currentBaseUrl ?: throw TeamHubException.NotConfigured
        return TeamHubClient(url, null, transport, oauthClient)
    }

    fun client(): TeamHubClient {
        val url = currentBaseUrl ?: throw TeamHubException.NotConfigured
        val current = tokens ?: throw TeamHubException.MissingSession
        return TeamHubClient(url, current.accessToken, transport, oauthClient)
    }

    fun clearFailure() {
        _failure.value = null
    }

    suspend fun completeSignIn(
        code: String,
        pkce: Pkce,
        redirectUri: String = TeamHubProtocol.AUTH_CALLBACK_URL,
    ): TeamMember? {
        requireConfigured()
        _isBusy.value = true
        _failure.value = null
        try {
            val grant = anonymousClient().exchangeAuthorizationCode(code, pkce.verifier, redirectUri)
            adoptNewSession(grant)
            try {
                refreshIdentity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("TEAM", "identity read after sign-in failed: " + e.javaClass.simpleName)
            }
            return _member.value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _failure.value = sentence(e)
            log?.write("TEAM", "sign-in failed: " + e.javaClass.simpleName)
            throw e
        } finally {
            _isBusy.value = false
        }
    }

    suspend fun completeAccountSignIn(grant: TeamHubTokenGrant): TeamMember? {
        requireConfigured()
        _isBusy.value = true
        _failure.value = null
        try {
            adoptNewSession(grant)
            try {
                refreshIdentity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("TEAM", "identity read after account sign-in failed: " + e.javaClass.simpleName)
            }
            return _member.value
        } finally {
            _isBusy.value = false
        }
    }

    suspend fun signInWithWhaleAccount(accountSessionToken: String?, accountApi: AccountAPI): TeamMember? {
        val hub = anonymousClient()
        val grant = TeamHubAccountSignIn.signIn(accountSessionToken, accountApi, hub)
        return completeAccountSignIn(grant)
    }

    suspend fun refreshIdentity(): TeamMember? {
        requireConfigured()
        if (tokens == null) throw TeamHubException.MissingSession
        try {
            val identity = reauthorized { client -> client.me() }
            _member.value = identity.member
            _teams.value = identity.teams
            return identity.member
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("TEAM", "identity read failed: " + e.javaClass.simpleName)
            throw e
        }
    }

    suspend fun signOut() {
        _isBusy.value = true
        _failure.value = null
        try {
            val refreshToken = tokens?.refreshToken
            if (refreshToken != null && currentBaseUrl != null) {
                try {
                    client().revoke(refreshToken)
                } catch (e: CancellationException) {
                    clearSession(null)
                    throw e
                } catch (e: Exception) {
                    log?.write("TEAM", "session revoke failed: " + e.javaClass.simpleName)
                }
            }
            clearSession(null)
            log?.write("TEAM", "signed out")
        } finally {
            _isBusy.value = false
        }
    }

    /** Changing hub origin drops tokens minted by the previous hub so they are never sent to another host. */
    fun adoptBaseUrl(newBaseUrl: HttpUrl?): Boolean {
        val previousHadSession: Boolean
        synchronized(refreshLock) {
            if (currentBaseUrl?.toString() == newBaseUrl?.toString()) return isSignedIn
            previousHadSession = isSignedIn
            currentBaseUrl = newBaseUrl
            _member.value = null
            _teams.value = emptyList()
            clearSession(null)
            _state.value = if (newBaseUrl == null) TeamHubAccountState.NotConfigured else TeamHubAccountState.SignedOut
        }
        return previousHadSession
    }

    fun adoptBaseUrlString(rawOrigin: String?): Boolean {
        if (rawOrigin.isNullOrBlank()) return adoptBaseUrl(null)
        val origin = ServiceOrigin(rawOrigin)
        return adoptBaseUrl(origin.url)
    }

    suspend fun <T> reauthorized(body: suspend (TeamHubClient) -> T): T {
        requireConfigured()
        val initial = tokens ?: throw TeamHubException.MissingSession
        if (!initial.isValid(nowEpochMs(), refreshMarginMs)) refreshTokens()
        val attemptClient = client()
        val usedAccessToken = attemptClient.accessToken ?: throw TeamHubException.MissingSession
        try {
            return body(attemptClient)
        } catch (e: TeamHubException) {
            if (!e.isSessionGone) throw e
            log?.write("TEAM", "call refused as unauthenticated; refreshing once")
        }
        refreshAfterUnauthorized(usedAccessToken)
        val retryClient = client()
        try {
            return body(retryClient)
        } catch (retry: TeamHubException) {
            if (retry.isSessionGone) {
                if (tokens?.accessToken == retryClient.accessToken) clearSession(TeamStrings.SESSION_ENDED)
                throw TeamHubException.Unauthorized
            }
            throw retry
        }
    }

    suspend fun refreshTokens(): TeamHubTokens {
        requireConfigured()
        val toAwait: Deferred<TeamHubTokens> = synchronized(refreshLock) {
            val existing = refreshFlight
            if (existing != null) {
                existing
            } else {
                val current = tokens ?: throw TeamHubException.MissingSession
                val origin = currentBaseUrl ?: throw TeamHubException.NotConfigured
                val generationAtStart = sessionGeneration
                val flight = refreshScope.async { performRefresh(current.refreshToken, origin, generationAtStart) }
                refreshFlight = flight
                refreshStartsCounter.incrementAndGet()
                flight.invokeOnCompletion {
                    synchronized(refreshLock) {
                        if (refreshFlight === flight) refreshFlight = null
                    }
                }
                flight
            }
        }
        return toAwait.await()
    }

    /** Fresh-enough access token for callers such as channel tokenProvider. */
    suspend fun validAccessToken(): String {
        requireConfigured()
        val current = tokens ?: throw TeamHubException.MissingSession
        if (!current.isValid(nowEpochMs(), refreshMarginMs)) refreshTokens()
        return tokens?.accessToken ?: throw TeamHubException.MissingSession
    }

    /** Cancels in-flight refresh and, if this instance created its own scope, cancels it. Does not revoke server session. */
    fun close() {
        val flight = synchronized(refreshLock) {
            sessionGeneration += 1L
            val f = refreshFlight
            refreshFlight = null
            f
        }
        flight?.cancel()
        if (ownsScope) refreshScope.cancel()
    }

    private suspend fun refreshAfterUnauthorized(failedAccessToken: String): TeamHubTokens {
        val alreadyRotated: TeamHubTokens? = synchronized(refreshLock) {
            val current = tokens
            if (current != null && current.accessToken != failedAccessToken) current else null
        }
        if (alreadyRotated != null) return alreadyRotated
        return refreshTokens()
    }

    private suspend fun performRefresh(
        refreshToken: String,
        origin: HttpUrl,
        generationAtStart: Long,
    ): TeamHubTokens {
        val grant = try {
            TeamHubClient(origin, null, transport, oauthClient).refresh(refreshToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TeamHubException) {
            log?.write("TEAM", "refresh failed: " + e.javaClass.simpleName)
            if (isDeadRefreshToken(e)) {
                synchronized(refreshLock) {
                    if (sessionGeneration == generationAtStart && tokens?.refreshToken == refreshToken) {
                        clearSession(TeamStrings.SESSION_ENDED)
                    }
                }
                throw TeamHubException.Unauthorized
            }
            throw e
        }
        // Atomic generation + refreshToken + origin validation against clearSession/adopt/signOut/origin switch.
        // vault.save runs inside the same lock as clearSession/adoptNewSession so a stale flight can never
        // write a superseded token pair into vault after sign-out or after a newer login.
        return synchronized(refreshLock) {
            if (currentBaseUrl?.toString() != origin.toString() ||
                sessionGeneration != generationAtStart ||
                tokens?.refreshToken != refreshToken
            ) {
                throw TeamHubException.Transport("stale token refresh discarded")
            }
            val pair = grant.tokens(nowEpochMs())
            try {
                vault.save(pair)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("TEAM", "refreshed token pair could not be stored in vault")
            }
            _state.value = TeamHubAccountState.SignedIn(pair)
            log?.write("TEAM", "token pair refreshed; expiresInSeconds=" + pair.expiresInSeconds)
            pair
        }
    }

    private fun adoptNewSession(grant: TeamHubTokenGrant) {
        val pair = grant.tokens(nowEpochMs())
        // Memory session + generation update is authoritative; vault persistence failure only logs and never
        // blocks a valid in-memory sign-in. Holding refreshLock makes it linearizable with vault.clear() in clearSession.
        synchronized(refreshLock) {
            sessionGeneration += 1L
            _state.value = TeamHubAccountState.SignedIn(pair)
            try {
                vault.save(pair)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("TEAM", "session vault save failed; session kept in memory")
            }
        }
        grant.member?.let { _member.value = it }
        log?.write("TEAM", "token pair adopted; expiresInSeconds=" + pair.expiresInSeconds)
    }

    private fun clearSession(notice: String?) {
        synchronized(refreshLock) {
            sessionGeneration += 1L
            _state.value = if (currentBaseUrl == null) TeamHubAccountState.NotConfigured else TeamHubAccountState.SignedOut
            _member.value = null
            _teams.value = emptyList()
            _failure.value = notice
            try {
                vault.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("TEAM", "session vault clear failed")
            }
        }
    }

    private fun requireConfigured() {
        if (currentBaseUrl == null) throw TeamHubException.NotConfigured
    }

    private fun sentence(e: Throwable): String = when (e) {
        is TeamHubException -> e.userMessage
        else -> TeamStrings.GENERIC
    }

    companion object {
        fun isDeadRefreshToken(error: Throwable): Boolean = when (error) {
            is TeamHubException.MissingSession, is TeamHubException.Unauthorized -> true
            is TeamHubException.Refused -> error.status == 401 ||
                error.code == TeamHubErrorCode.INVALID_REFRESH_TOKEN ||
                error.code == TeamHubErrorCode.UNAUTHORIZED
            else -> false
        }

        fun defaultVault(context: Context): TeamHubCredentialVault {
            val prefs = context.applicationContext.getSharedPreferences("whale.team.v1", Context.MODE_PRIVATE)
            return KeystoreTeamHubCredentialVault(
                SharedPreferencesKeyValuePrefs(prefs),
                AndroidKeystoreCipher(),
            )
        }
    }
}

sealed interface TeamHubRefreshHint {
    data object Nothing : TeamHubRefreshHint
    data object Inbox : TeamHubRefreshHint
    data class Issue(val issueId: String) : TeamHubRefreshHint

    companion object {
        fun combined(lhs: TeamHubRefreshHint, rhs: TeamHubRefreshHint): TeamHubRefreshHint = when {
            lhs == Nothing -> rhs
            rhs == Nothing -> lhs
            lhs == Inbox || rhs == Inbox -> Inbox
            lhs is Issue && rhs is Issue && lhs.issueId == rhs.issueId -> lhs
            else -> Inbox
        }
    }
}

enum class TeamHubReviewOutcome(val isSettled: Boolean) {
    Accepted(true),
    AlreadyMoved(true),
    Failed(false),
}

enum class TeamIssueAction(val targetStatus: TeamIssueStatus, val title: String) {
    SubmitForReview(TeamIssueStatus.IN_REVIEW, "Submit for review"),
    Complete(TeamIssueStatus.DONE, "Complete"),
    Retry(TeamIssueStatus.ASSIGNED, "Retry"),
    Cancel(TeamIssueStatus.CANCELED, "Cancel issue");
}

class TeamHubStore(
    private val account: TeamHubAccount,
    private val log: EventLog? = null,
) {
    private val _members = MutableStateFlow<List<TeamMember>>(emptyList())
    val members: StateFlow<List<TeamMember>> = _members.asStateFlow()

    private val _agents = MutableStateFlow<List<TeamHubAgent>>(emptyList())
    val agents: StateFlow<List<TeamHubAgent>> = _agents.asStateFlow()

    private val _issues = MutableStateFlow<List<TeamIssue>>(emptyList())
    val issues: StateFlow<List<TeamIssue>> = _issues.asStateFlow()

    private val _inbox = MutableStateFlow(TeamInbox.EMPTY)
    val inbox: StateFlow<TeamInbox> = _inbox.asStateFlow()

    private val _questions = MutableStateFlow<Map<String, TeamQuestion>>(emptyMap())
    val questions: StateFlow<Map<String, TeamQuestion>> = _questions.asStateFlow()

    private val _comments = MutableStateFlow<Map<String, List<TeamComment>>>(emptyMap())
    val comments: StateFlow<Map<String, List<TeamComment>>> = _comments.asStateFlow()

    private val _activity = MutableStateFlow<Map<String, List<TeamActivity>>>(emptyMap())
    val activity: StateFlow<Map<String, List<TeamActivity>>> = _activity.asStateFlow()

    private val _activityCursors = MutableStateFlow<Map<String, String>>(emptyMap())
    val activityCursors: StateFlow<Map<String, String>> = _activityCursors.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isWriting = MutableStateFlow(false)
    val isWriting: StateFlow<Boolean> = _isWriting.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _questionNotice = MutableStateFlow<String?>(null)
    val questionNotice: StateFlow<String?> = _questionNotice.asStateFlow()

    private val _teamId = MutableStateFlow<String?>(null)
    val teamId: StateFlow<String?> = _teamId.asStateFlow()

    private val _closedQuestions = MutableStateFlow<Set<String>>(emptySet())
    val closedQuestions: StateFlow<Set<String>> = _closedQuestions.asStateFlow()

    /** Last applied team-hub event seq; never shares storage with bridge socket seq. */
    private val _lastEventSeq = MutableStateFlow(0L)
    val lastEventSeq: StateFlow<Long> = _lastEventSeq.asStateFlow()

    val currentMember: TeamMember? get() = account.member.value

    fun setTeam(teamID: String?) {
        if (_teamId.value == teamID) return
        _teamId.value = teamID
        reset()
    }

    fun pendingQuestions(): List<TeamQuestion> =
        _questions.value.values
            .filter { it.isOpen && it.id !in _closedQuestions.value }
            .sortedByDescending { it.createdAtEpochMs }

    fun pendingQuestions(issueID: String): List<TeamQuestion> =
        pendingQuestions().filter { it.issueId == issueID }

    fun issue(id: String): TeamIssue? =
        _issues.value.firstOrNull { it.id == id }
            ?: (_inbox.value.assigned + _inbox.value.review).firstOrNull { it.id == id }

    fun member(id: String): TeamMember? = _members.value.firstOrNull { it.id == id }

    fun memberName(id: String?): String? = id?.let { member(it)?.displayName }

    fun agentName(id: String?): String? =
        id?.let { value -> _agents.value.firstOrNull { it.id == value }?.name }

    fun comments(issueID: String): List<TeamComment> =
        (_comments.value[issueID] ?: emptyList()).sortedBy { it.createdAtEpochMs }

    fun activity(issueID: String): List<TeamActivity> = _activity.value[issueID] ?: emptyList()

    fun clearError() {
        _errorMessage.value = null
    }

    suspend fun refreshIdentity(): Boolean = try {
        account.refreshIdentity()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        _errorMessage.value = sentence(e)
        false
    }

    suspend fun refreshAgents(): Boolean {
        activeTeamOrReport() ?: return false
        return teamRead { c, t -> _agents.value = c.agents(t) }
    }

    suspend fun refreshMembers(): Boolean {
        activeTeamOrReport() ?: return false
        return teamRead { c, t -> _members.value = c.members(t) }
    }

    suspend fun refreshInbox(): Boolean {
        activeTeamOrReport() ?: return false
        return teamRead { c, t -> adoptInbox(c.inbox(t)) }
    }

    suspend fun refreshIssues(status: String? = null, assignee: String? = null): Boolean {
        activeTeamOrReport() ?: return false
        return teamRead { c, t -> _issues.value = c.issues(t, status, assignee) }
    }

    suspend fun loadIssue(id: String): Boolean {
        activeTeamOrReport() ?: return false
        return teamRead { c, t ->
            val fetchedIssue = c.issue(t, id)
            val fetchedComments = c.comments(t, id)
            val page = c.activity(t, id)
            val fetchedQuestions = c.questions(t, issueId = id)
            mergeIssues(listOf(fetchedIssue))
            _comments.update { it + (id to fetchedComments) }
            _activity.update { map -> putActivityPage(map, id, page.activity) }
            setCursor(id, page.nextCursor)
            _questions.update { map -> map + fetchedQuestions.associateBy { it.id } }
        }
    }

    suspend fun loadMoreActivity(issueID: String): Boolean {
        val cursor = _activityCursors.value[issueID] ?: return false
        activeTeamOrReport() ?: return false
        return teamRead { c, t ->
            val page = c.activity(t, issueID, before = cursor)
            _activity.update { map ->
                val existing = map[issueID].orEmpty()
                putActivityPage(map, issueID, existing + page.activity)
            }
            setCursor(issueID, page.nextCursor)
        }
    }

    suspend fun markMentionRead(commentID: String): Boolean {
        activeTeamOrReport() ?: return false
        return teamWrite { c, t ->
            c.markMentionRead(t, commentID)
            val current = _inbox.value
            _inbox.value = current.copy(mentions = current.mentions.filter { it.comment.id != commentID })
        }
    }

    suspend fun createIssue(draft: TeamIssueDraft): TeamIssue? {
        activeTeamOrReport() ?: return null
        var created: TeamIssue? = null
        val ok = teamWrite { c, t ->
            val issue = c.createIssue(t, draft)
            created = issue
            mergeIssues(listOf(issue))
        }
        return if (ok) created else null
    }

    suspend fun invite(email: String, role: String): TeamMember? {
        val address = email.trim()
        if (address.isEmpty()) return null
        activeTeamOrReport() ?: return null
        var invited: TeamMember? = null
        val ok = teamWrite { c, t -> invited = c.inviteMember(t, address, role) }
        if (!ok) return null
        refreshMembers()
        return invited
    }

    suspend fun postComment(issueID: String, content: String): Boolean {
        activeTeamOrReport() ?: return false
        return teamWrite { c, t -> appendComment(c.postComment(t, issueID, content)) }
    }

    suspend fun approve(issueID: String): TeamHubReviewOutcome =
        review(issueID) { c, t -> c.approve(t, issueID).status }

    suspend fun reject(issueID: String, instructions: String): TeamHubReviewOutcome {
        val text = instructions.trim()
        if (text.isEmpty()) {
            _errorMessage.value = TeamStrings.REWORK_REQUIRED
            return TeamHubReviewOutcome.Failed
        }
        return review(issueID) { c, t -> c.reject(t, issueID, text).status }
    }

    suspend fun answer(questionID: String, selected: List<String> = emptyList(), custom: String? = null): Boolean {
        if (account.state.value is TeamHubAccountState.NotConfigured) {
            _errorMessage.value = TeamStrings.NOT_CONFIGURED
            return false
        }
        val team = _teamId.value ?: return false
        val answer = TeamQuestionAnswer.create(selected, custom)
        if (answer == null) {
            _errorMessage.value = TeamStrings.CHOOSE_ANSWER
            return false
        }
        _questionNotice.value = null
        _isWriting.value = true
        _errorMessage.value = null
        return try {
            account.reauthorized { client -> client.answer(team, questionID, answer) }
            _closedQuestions.update { it + questionID }
            log?.write("TEAM", "question answered locally id=" + questionID)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: TeamHubException) {
            if (e.isQuestionAlreadyAnswered || e.isQuestionNotPending) {
                _closedQuestions.update { it + questionID }
                _questionNotice.value = e.userMessage
                log?.write("TEAM", "question already resolved id=" + questionID)
            } else {
                _errorMessage.value = e.userMessage
                log?.write("TEAM", "question answer failed id=" + questionID)
            }
            false
        } catch (e: Exception) {
            _errorMessage.value = TeamStrings.GENERIC
            false
        } finally {
            _isWriting.value = false
        }
    }

    suspend fun perform(action: TeamIssueAction, onIssueID: String): Boolean {
        activeTeamOrReport() ?: return false
        return teamWrite { c, t ->
            val updated = c.patchIssue(t, onIssueID, TeamIssuePatch(status = action.targetStatus))
            mergeIssues(listOf(updated))
        }
    }

    fun apply(update: TeamHubChannelUpdate): TeamHubRefreshHint = when (update) {
        is TeamHubChannelUpdate.Event -> {
            _lastEventSeq.update { maxOf(it, update.event.seq) }
            applyEvent(update.event)
        }
        is TeamHubChannelUpdate.ResyncRequired -> {
            _activity.value = emptyMap()
            _activityCursors.value = emptyMap()
            _comments.value = emptyMap()
            _questions.value = emptyMap()
            _closedQuestions.value = emptySet()
            log?.write("TEAM", "resync required; detail snapshots dropped")
            TeamHubRefreshHint.Inbox
        }
        is TeamHubChannelUpdate.Pong, is TeamHubChannelUpdate.Ignored -> TeamHubRefreshHint.Nothing
    }

    suspend fun applyAndRefresh(update: TeamHubChannelUpdate): TeamHubRefreshHint {
        val hint = apply(update)
        refreshForHint(hint)
        return hint
    }

    suspend fun refreshForHint(hint: TeamHubRefreshHint) {
        when (hint) {
            TeamHubRefreshHint.Nothing -> Unit
            TeamHubRefreshHint.Inbox -> {
                refreshInbox()
                refreshIssues()
            }
            is TeamHubRefreshHint.Issue -> loadIssue(hint.issueId)
        }
    }

    companion object {
        fun allows(action: TeamIssueAction, issue: TeamIssue, member: TeamMember?): Boolean {
            member ?: return false
            val isAssignee = issue.assigneeType == TeamAssigneeType.MEMBER && issue.assigneeMemberId == member.id
            val maySteer = member.role == "admin" || isAssignee || issue.creatorMemberId == member.id
            return when (action) {
                TeamIssueAction.SubmitForReview -> isAssignee && issue.statusKind == TeamIssueStatus.ASSIGNED && issue.reviewerMemberId != null
                TeamIssueAction.Complete -> isAssignee && issue.statusKind == TeamIssueStatus.ASSIGNED && issue.reviewerMemberId == null
                TeamIssueAction.Retry -> issue.statusKind == TeamIssueStatus.FAILED && maySteer
                TeamIssueAction.Cancel -> issue.statusKind?.isTerminal == false && maySteer
            }
        }

        fun allowsReview(
            issue: TeamIssue,
            member: TeamMember?,
            reviewing: TeamInbox = TeamInbox.EMPTY,
        ): Boolean {
            if (issue.statusKind != TeamIssueStatus.IN_REVIEW || member == null) return false
            return reviewing.review.any { it.id == issue.id } ||
                member.role == "admin" ||
                issue.reviewerMemberId == member.id
        }
    }

    private suspend fun teamRead(body: suspend (TeamHubClient, String) -> Unit): Boolean {
        if (account.state.value is TeamHubAccountState.NotConfigured) {
            _errorMessage.value = TeamStrings.NOT_CONFIGURED
            return false
        }
        val team = _teamId.value ?: return false
        _isLoading.value = true
        _errorMessage.value = null
        return try {
            account.reauthorized { client -> body(client, team) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _errorMessage.value = sentence(e)
            log?.write("TEAM", "team read failed: " + e.javaClass.simpleName)
            false
        } finally {
            _isLoading.value = false
        }
    }

    private suspend fun teamWrite(body: suspend (TeamHubClient, String) -> Unit): Boolean {
        if (account.state.value is TeamHubAccountState.NotConfigured) {
            _errorMessage.value = TeamStrings.NOT_CONFIGURED
            return false
        }
        val team = _teamId.value ?: return false
        _isWriting.value = true
        _errorMessage.value = null
        return try {
            account.reauthorized { client -> body(client, team) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _errorMessage.value = sentence(e)
            log?.write("TEAM", "team write failed: " + e.javaClass.simpleName)
            false
        } finally {
            _isWriting.value = false
        }
    }

    private suspend fun review(
        issueID: String,
        call: suspend (TeamHubClient, String) -> String?,
    ): TeamHubReviewOutcome {
        val team = activeTeamOrReport() ?: return TeamHubReviewOutcome.Failed
        _isWriting.value = true
        _errorMessage.value = null
        return try {
            val status = account.reauthorized { client -> call(client, team) }
            if (status != null) settleStatus(issueID, status)
            reloadAfterReview(issueID)
            TeamHubReviewOutcome.Accepted
        } catch (e: CancellationException) {
            throw e
        } catch (e: TeamHubException) {
            if (e.isInvalidStateTransition) {
                log?.write("TEAM", "review already moved on hub")
                reloadAfterReview(issueID)
                TeamHubReviewOutcome.AlreadyMoved
            } else {
                _errorMessage.value = e.userMessage
                TeamHubReviewOutcome.Failed
            }
        } catch (e: Exception) {
            _errorMessage.value = TeamStrings.GENERIC
            TeamHubReviewOutcome.Failed
        } finally {
            _isWriting.value = false
        }
    }

    private suspend fun reloadAfterReview(issueID: String) {
        val team = _teamId.value ?: return
        try {
            account.reauthorized { client ->
                val freshIssue = client.issue(team, issueID)
                val page = client.activity(team, issueID)
                val freshInbox = client.inbox(team)
                mergeIssues(listOf(freshIssue))
                _activity.update { it + (issueID to page.activity) }
                setCursor(issueID, page.nextCursor)
                adoptInbox(freshInbox)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("TEAM", "re-read after review failed: " + e.javaClass.simpleName)
        }
    }

    private fun applyEvent(event: TeamHubEvent): TeamHubRefreshHint {
        val payload = event.payload as? JsonObject ?: JsonObject(emptyMap())
        val known = event.name
        if (known == null) {
            val status = when (event.rawName) {
                "issue.approved" -> TeamIssueStatus.DONE.wire
                "issue.rejected" -> TeamIssueStatus.ASSIGNED.wire
                else -> null
            }
            val issueId = payload.string("issue_id")
            if (status != null && issueId != null) {
                settleStatus(issueId, status)
                return TeamHubRefreshHint.Issue(issueId)
            }
            return TeamHubRefreshHint.Nothing
        }
        return when (known) {
            TeamHubEventName.ISSUE_CREATED, TeamHubEventName.ISSUE_UPDATED -> {
                val obj = payload.obj("issue")
                val issue = obj?.let { runCatching { TeamIssue.fromJson(it) }.getOrNull() }
                if (issue != null) {
                    mergeIssues(listOf(issue))
                    TeamHubRefreshHint.Issue(issue.id)
                } else {
                    TeamHubRefreshHint.Inbox
                }
            }
            TeamHubEventName.ISSUE_STATUS_CHANGED -> {
                val issueId = payload.string("issue_id") ?: return TeamHubRefreshHint.Inbox
                payload.string("new_status")?.let { settleStatus(issueId, it) }
                TeamHubRefreshHint.Issue(issueId)
            }
            TeamHubEventName.ISSUE_CLAIMED, TeamHubEventName.ISSUE_REWORK -> {
                payload.string("issue_id")?.let { TeamHubRefreshHint.Issue(it) } ?: TeamHubRefreshHint.Inbox
            }
            TeamHubEventName.COMMENT_CREATED -> {
                val obj = payload.obj("comment")
                val comment = obj?.let { runCatching { TeamComment.fromJson(it) }.getOrNull() }
                if (comment != null) {
                    appendComment(comment)
                    val member = currentMember
                    if (member != null && TeamMention.mentions(member, comment.content)) TeamHubRefreshHint.Inbox
                    else TeamHubRefreshHint.Nothing
                } else {
                    TeamHubRefreshHint.Nothing
                }
            }
            TeamHubEventName.COMMENT_MENTIONED, TeamHubEventName.HOST_STATUS_CHANGED -> TeamHubRefreshHint.Nothing
            TeamHubEventName.QUESTION_CREATED -> {
                val obj = payload.obj("question")
                val question = obj?.let { runCatching { TeamQuestion.fromJson(it) }.getOrNull() }
                if (question != null) {
                    _questions.update { it + (question.id to question) }
                    _closedQuestions.update { it - question.id }
                }
                TeamHubRefreshHint.Inbox
            }
            TeamHubEventName.QUESTION_ANSWERED -> {
                payload.string("question_id")?.let { id -> _closedQuestions.update { it + id } }
                TeamHubRefreshHint.Inbox
            }
            TeamHubEventName.QUESTION_EXPIRED, TeamHubEventName.QUESTION_WITHDRAWN -> {
                payload.string("question_id")?.let { id -> _closedQuestions.update { it + id } }
                payload.string("issue_id")?.let { TeamHubRefreshHint.Issue(it) } ?: TeamHubRefreshHint.Inbox
            }
        }
    }

    private fun activeTeamOrReport(): String? {
        if (account.state.value is TeamHubAccountState.NotConfigured) {
            _errorMessage.value = TeamStrings.NOT_CONFIGURED
            return null
        }
        return _teamId.value
    }

    private fun adoptInbox(inbox: TeamInbox) {
        _inbox.value = inbox
        _questions.update { map -> map + inbox.questions.associateBy { it.id } }
        mergeIssues(inbox.assigned + inbox.review)
    }

    private fun settleStatus(issueID: String, status: String) {
        _issues.update { list ->
            val index = list.indexOfFirst { it.id == issueID }
            if (index < 0) list else list.toMutableList().also { it[index] = it[index].withStatus(status) }
        }
        if (status != TeamIssueStatus.IN_REVIEW.wire) {
            _inbox.update { current ->
                if (current.review.any { it.id == issueID }) {
                    current.copy(review = current.review.filter { it.id != issueID })
                } else current
            }
        }
    }

    private fun mergeIssues(incoming: List<TeamIssue>) {
        _issues.update { existing ->
            val merged = existing.toMutableList()
            for (issue in incoming) {
                val index = merged.indexOfFirst { it.id == issue.id }
                if (index >= 0) merged[index] = issue else merged.add(issue)
            }
            merged.sortedByDescending { it.issueNumber }
        }
    }

    private fun appendComment(comment: TeamComment) {
        _comments.update { map ->
            val thread = map[comment.issueId].orEmpty()
            if (thread.any { it.id == comment.id }) map else map + (comment.issueId to (thread + comment))
        }
    }

    private fun putActivityPage(
        map: Map<String, List<TeamActivity>>,
        issueID: String,
        items: List<TeamActivity>,
    ): Map<String, List<TeamActivity>> = map + (issueID to items)

    private fun setCursor(issueID: String, cursor: String?) {
        _activityCursors.update { map ->
            if (cursor == null) map - issueID else map + (issueID to cursor)
        }
    }

    private fun reset() {
        _members.value = emptyList()
        _agents.value = emptyList()
        _issues.value = emptyList()
        _inbox.value = TeamInbox.EMPTY
        _questions.value = emptyMap()
        _comments.value = emptyMap()
        _activity.value = emptyMap()
        _activityCursors.value = emptyMap()
        _closedQuestions.value = emptySet()
        _errorMessage.value = null
        _questionNotice.value = null
        _lastEventSeq.value = 0L
    }

    private fun sentence(e: Throwable): String = when (e) {
        is TeamHubException -> e.userMessage
        else -> TeamStrings.GENERIC
    }
}
