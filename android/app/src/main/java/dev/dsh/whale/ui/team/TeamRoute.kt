package dev.dsh.whale.ui.team

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AccountUser
import dev.dsh.whale.account.Pkce
import dev.dsh.whale.account.ServiceAddressException
import dev.dsh.whale.account.ServiceAddressStore
import dev.dsh.whale.account.ServiceOrigin
import dev.dsh.whale.team.TeamHubAccount
import dev.dsh.whale.team.TeamHubAccountState
import dev.dsh.whale.team.TeamHubChannel
import dev.dsh.whale.team.TeamHubChannelUpdate
import dev.dsh.whale.team.TeamHubException
import dev.dsh.whale.team.TeamHubProtocol
import dev.dsh.whale.team.TeamHubRefreshHint
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamIdentityTeam
import dev.dsh.whale.team.TeamInbox
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamMember
import dev.dsh.whale.team.TeamQuestion
import dev.dsh.whale.team.TeamStrings
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private sealed interface TeamSocketStatus {
    data object Idle : TeamSocketStatus
    data object Disabled : TeamSocketStatus
    data class Connecting(val attempt: Int) : TeamSocketStatus
    data class Live(val sinceSeq: Long) : TeamSocketStatus
    data class Resyncing(val reason: String) : TeamSocketStatus
    data class Reconnecting(val attempt: Int, val delaySeconds: Long, val reason: String) : TeamSocketStatus
    data class Failed(val message: String) : TeamSocketStatus
}

private data class PendingHubOAuth(
    val pkce: Pkce,
    val state: String,
    val redirectUri: String,
    val authorizeUrl: String,
)

@Composable
private fun <T> optionalTeamState(flow: StateFlow<T>?, fallback: T): T =
    if (flow == null) fallback else flow.collectAsState().value

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeamRoute(
    teamHubStore: TeamHubStore,
    onOpenDeepLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    teamHubAccount: TeamHubAccount? = null,
    accountStore: AccountStore? = null,
    serviceAddresses: ServiceAddressStore? = null,
    oauthCallback: Uri? = null,
    onOAuthCallbackConsumed: (Uri) -> Unit = {},
    onOpenOAuth: ((String) -> Unit)? = null,
    channelUpdates: Flow<TeamHubChannelUpdate>? = null,
    initialIssueId: String? = null,
    onInitialIssueConsumed: () -> Unit = {},
    issueSessionIds: Map<String, String> = emptyMap(),
    issueDeepLinks: Map<String, String> = emptyMap(),
    onOpenAccountSettings: (() -> Unit)? = null,
    isTabActive: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences("whale.team.v1", Context.MODE_PRIVATE) }

    val members by teamHubStore.members.collectAsState()
    val agents by teamHubStore.agents.collectAsState()
    val issues by teamHubStore.issues.collectAsState()
    val inbox by teamHubStore.inbox.collectAsState()
    val questions by teamHubStore.questions.collectAsState()
    val commentsMap by teamHubStore.comments.collectAsState()
    val activityMap by teamHubStore.activity.collectAsState()
    val activityCursors by teamHubStore.activityCursors.collectAsState()
    val isLoading by teamHubStore.isLoading.collectAsState()
    val isWriting by teamHubStore.isWriting.collectAsState()
    val errorMessage by teamHubStore.errorMessage.collectAsState()
    val questionNotice by teamHubStore.questionNotice.collectAsState()
    val activeTeamId by teamHubStore.teamId.collectAsState()
    val closedQuestions by teamHubStore.closedQuestions.collectAsState()
    val lastEventSeq by teamHubStore.lastEventSeq.collectAsState()

    val hubAccountState = optionalTeamState(teamHubAccount?.state, null)
    val hubMember = optionalTeamState(teamHubAccount?.member, null)
    val hubTeams = optionalTeamState(teamHubAccount?.teams, emptyList<TeamIdentityTeam>())
    val accountBusy = optionalTeamState(teamHubAccount?.isBusy, false)
    val accountFailure = optionalTeamState(teamHubAccount?.failure, null)
    val whaleAccountState = optionalTeamState<AccountState?>(accountStore?.state, null)
    val storedAddresses = optionalTeamState(serviceAddresses?.addresses, null)

    val accountUser: AccountUser? = (whaleAccountState as? AccountState.SignedIn)?.session?.user
    val whaleSignedIn = whaleAccountState is AccountState.SignedIn
    val currentMember: TeamMember? = hubMember ?: teamHubStore.currentMember

    var unmanagedConnected by remember(teamHubStore) { mutableStateOf(teamHubStore.currentMember != null) }
    val connected = if (teamHubAccount != null) hubAccountState is TeamHubAccountState.SignedIn else unmanagedConnected

    var selectedLens by remember { mutableStateOf(TeamLens.INBOX) }
    var selectedIssueId by remember(teamHubStore) { mutableStateOf<String?>(null) }
    var highlightedQuestionId by remember(teamHubStore) { mutableStateOf<String?>(null) }
    var consumedInitialIssue by remember(teamHubStore) { mutableStateOf<String?>(null) }
    var statusFilter by remember { mutableStateOf<TeamIssueStatus?>(null) }
    var onlyMine by remember { mutableStateOf(false) }
    var showCreateIssue by remember { mutableStateOf(false) }
    var showInvite by remember { mutableStateOf(false) }
    var showTeamIdDialog by remember { mutableStateOf(false) }
    var showHubSettings by remember { mutableStateOf(false) }
    var teamMenuOpen by remember { mutableStateOf(false) }
    var overflowMenuOpen by remember { mutableStateOf(false) }
    var manualBatchLoading by remember { mutableStateOf(false) }
    var autoBatchLoading by remember { mutableStateOf(false) }
    var localTeamError by remember { mutableStateOf<String?>(null) }
    var teamNotice by remember { mutableStateOf<String?>(null) }
    var teamSelectionInitialized by remember(teamHubStore) { mutableStateOf(false) }
    var lastFilterTeamId by remember { mutableStateOf<String?>(activeTeamId) }

    var socketStatus by remember { mutableStateOf<TeamSocketStatus>(TeamSocketStatus.Idle) }
    var socketRetryNonce by remember { mutableIntStateOf(0) }
    var lastResyncNotice by remember { mutableStateOf<String?>(null) }
    val seqByTeam = remember { mutableMapOf<String, Long>() }
    val selectedIssueHolder = rememberUpdatedState(selectedIssueId)

    var hubDraft by remember(teamHubAccount) {
        mutableStateOf(
            teamHubAccount?.baseUrl?.toString()?.trimEnd('/')
                ?: serviceAddresses?.teamHub
                ?: TeamHubProtocol.DEFAULT_BASE_URL,
        )
    }
    var hubAddressError by remember { mutableStateOf<String?>(null) }
    var hubAddressBusy by remember { mutableStateOf(false) }
    var signInWorking by remember { mutableStateOf(false) }
    var signInLocalError by remember { mutableStateOf<String?>(null) }
    var pendingHubOAuth by remember { mutableStateOf<PendingHubOAuth?>(null) }
    var showHubCallbackPaste by remember { mutableStateOf(false) }
    var lastHubCallback by remember { mutableStateOf<String?>(null) }
    var lastSeenStoredHub by remember(serviceAddresses) { mutableStateOf(storedAddresses?.teamHub) }

    fun launchTeam(onError: (Throwable) -> Unit = { e -> localTeamError = teamErrorText(e) }, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }

    fun selectTeam(id: String?) {
        val clean = id?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().putString("WhaleTeamID", clean).apply()
        teamHubStore.setTeam(clean)
        selectedIssueId = null
        highlightedQuestionId = null
        statusFilter = null
        onlyMine = false
    }

    fun openIssue(id: String?, questionId: String? = null) {
        selectedIssueId = id
        highlightedQuestionId = if (id != null) questionId else null
    }

    fun refreshEverything() {
        if (!connected || manualBatchLoading) return
        manualBatchLoading = true
        launchTeam(onError = { e ->
            localTeamError = teamErrorText(e)
            manualBatchLoading = false
        }) {
            try {
                teamHubStore.refreshMembers()
                teamHubStore.refreshAgents()
                teamHubStore.refreshInbox()
                teamHubStore.refreshIssues(statusFilter?.wire, if (onlyMine) currentMember?.id else null)
            } finally {
                manualBatchLoading = false
            }
        }
    }

    fun saveHubOrigin() {
        if (hubAddressBusy) return
        hubAddressBusy = true
        hubAddressError = null
        launchTeam(onError = { e ->
            hubAddressError = when (e) {
                is ServiceAddressException.SchemeNotHttps -> context.getString(R.string.account_ui_addr_err_scheme_https, e.scheme)
                is ServiceAddressException.PathNotAllowed -> context.getString(R.string.account_ui_addr_err_no_path, e.path)
                else -> localizedTeamText(context, e.message ?: teamErrorText(e))
            }
            hubAddressBusy = false
        }) {
            try {
                val origin = ServiceOrigin(hubDraft)
                serviceAddresses?.setTeamHub(origin)
                if (teamHubAccount != null) {
                    teamHubAccount.adoptBaseUrlString(origin.originString)
                } else if (serviceAddresses == null) {
                    hubAddressError = context.getString(R.string.team_ui_hub_origin_needs_store)
                    return@launchTeam
                }
                hubDraft = origin.originString
                lastSeenStoredHub = origin.originString
                teamNotice = context.getString(R.string.team_ui_hub_origin_set_format, origin.originString)
            } finally {
                hubAddressBusy = false
            }
        }
    }

    suspend fun completeHubCode(rawCallback: String, flow: PendingHubOAuth, account: TeamHubAccount): Boolean {
        return when (val parsed = TeamUiLogic.parseHubOAuthCallback(rawCallback, flow.state, flow.redirectUri)) {
            is TeamUiLogic.HubOAuthCallback.Mismatch -> {
                signInLocalError = context.getString(R.string.team_ui_callback_different_attempt)
                false
            }
            is TeamUiLogic.HubOAuthCallback.Failure -> {
                signInLocalError = parsed.message
                false
            }
            is TeamUiLogic.HubOAuthCallback.Code -> {
                signInWorking = true
                signInLocalError = null
                try {
                    account.completeSignIn(parsed.code, flow.pkce, flow.redirectUri)
                    pendingHubOAuth = null
                    teamNotice = context.getString(R.string.team_ui_connected_to_hub)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    signInLocalError = teamErrorText(e)
                    false
                } finally {
                    signInWorking = false
                }
            }
        }
    }

    SideEffect {
        if (serviceAddresses != null && teamHubAccount != null) {
            val nextHub = storedAddresses?.teamHub
            if (nextHub != lastSeenStoredHub) {
                lastSeenStoredHub = nextHub
                if (!nextHub.isNullOrBlank()) teamHubAccount.adoptBaseUrlString(nextHub)
            }
        }
        if (initialIssueId == null) consumedInitialIssue = null
        if (initialIssueId != null && initialIssueId != consumedInitialIssue) {
            consumedInitialIssue = initialIssueId
            selectedIssueId = initialIssueId
            onInitialIssueConsumed()
        }
        if (activeTeamId != lastFilterTeamId) {
            lastFilterTeamId = activeTeamId
            statusFilter = null
            onlyMine = false
        }
    }

    val incomingHubCallback = oauthCallback?.toString()
    DisposableEffect(incomingHubCallback, teamHubAccount, scope) {
        val raw = incomingHubCallback
        val flow = pendingHubOAuth
        val fresh = raw != null && raw != lastHubCallback
        if (fresh) lastHubCallback = raw
        val account = teamHubAccount
        val job = if (fresh && raw != null && flow != null && account != null &&
            TeamUiLogic.isHubCallbackTarget(raw, flow.redirectUri)
        ) {
            scope.launch {
                try { completeHubCode(raw, flow, account) }
                finally { if (raw == oauthCallback?.toString()) oauthCallback?.let(onOAuthCallbackConsumed) }
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(teamHubAccount, teamHubStore, scope) {
        val job = if (teamHubAccount == null) {
            scope.launch {
                val ok = teamHubStore.refreshIdentity()
                unmanagedConnected = ok || teamHubStore.currentMember != null
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(connected, teamHubAccount, teamHubStore, scope) {
        val job = if (connected && teamHubAccount != null) {
            scope.launch {
                val ok = teamHubStore.refreshIdentity()
                unmanagedConnected = ok
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(connected, activeTeamId, hubTeams, teamHubStore, scope) {
        val job = if (connected && activeTeamId.isNullOrBlank() && !teamSelectionInitialized &&
            (teamHubAccount == null || hubTeams.isNotEmpty())
        ) {
            scope.launch {
                teamSelectionInitialized = true
                val saved = prefs.getString("WhaleTeamID", null)?.trim()?.takeIf { it.isNotEmpty() }
                val candidate = saved?.takeIf { savedId ->
                    hubTeams.isEmpty() || hubTeams.any { it.teamId == savedId }
                } ?: hubTeams.firstOrNull()?.teamId
                if (candidate != null) selectTeam(candidate)
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(connected, activeTeamId, teamHubStore, scope) {
        val team = activeTeamId
        val job = if (connected && !team.isNullOrBlank()) {
            scope.launch {
                autoBatchLoading = true
                try {
                    teamHubStore.refreshMembers()
                    teamHubStore.refreshAgents()
                    teamHubStore.refreshInbox()
                    teamHubStore.refreshIssues()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    localTeamError = teamErrorText(e)
                } finally {
                    autoBatchLoading = false
                }
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(connected, activeTeamId, selectedIssueId, teamHubStore, scope) {
        val issueId = selectedIssueId
        val job = if (connected && !activeTeamId.isNullOrBlank() && issueId != null) {
            scope.launch {
                try { teamHubStore.loadIssue(issueId) } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    // TeamHubStore publishes loadIssue errors in errorMessage.
                }
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    DisposableEffect(connected, activeTeamId, teamHubAccount, channelUpdates, socketRetryNonce, scope) {
        val team = activeTeamId
        val socketActive = connected && !team.isNullOrBlank()
        val loopJob: Job?
        var pendingHint: TeamHubRefreshHint = TeamHubRefreshHint.Nothing
        var refreshJob: Job? = null
        val activeChannel = AtomicReference<TeamHubChannel?>(null)

        fun scheduleRefresh(hint: TeamHubRefreshHint) {
            if (hint == TeamHubRefreshHint.Nothing) return
            pendingHint = TeamHubRefreshHint.combined(pendingHint, hint)
            if (refreshJob?.isActive == true) return
            refreshJob = launchTeam(onError = { e -> localTeamError = teamErrorText(e) }) {
                delay(250L)
                val next = pendingHint
                pendingHint = TeamHubRefreshHint.Nothing
                teamHubStore.refreshForHint(next)
            }
        }

        suspend fun handleUpdate(update: TeamHubChannelUpdate, cursorAfter: Long, external: Boolean) {
            if (update is TeamHubChannelUpdate.ResyncRequired) {
                lastResyncNotice = null
                socketStatus = TeamSocketStatus.Resyncing(
                    update.reason.ifBlank { context.getString(R.string.team_ui_hub_snapshot_refresh_reason) },
                )
                teamHubStore.apply(update)
                teamHubStore.refreshMembers()
                teamHubStore.refreshAgents()
                teamHubStore.refreshInbox()
                teamHubStore.refreshIssues(statusFilter?.wire, if (onlyMine) currentMember?.id else null)
                selectedIssueHolder.value?.let { openId -> teamHubStore.loadIssue(openId) }
                socketStatus = TeamSocketStatus.Live(cursorAfter)
                lastResyncNotice = context.getString(R.string.team_ui_live_updates_resynced)
            } else {
                val hint = teamHubStore.apply(update)
                seqByTeam[team.orEmpty()] = cursorAfter
                scheduleRefresh(hint)
                if (!external || socketStatus !is TeamSocketStatus.Resyncing) {
                    socketStatus = TeamSocketStatus.Live(cursorAfter)
                }
            }
        }

        if (!socketActive) {
            socketStatus = TeamSocketStatus.Disabled
            loopJob = null
        } else if (channelUpdates != null) {
            val flow = channelUpdates
            socketStatus = TeamSocketStatus.Connecting(1)
            loopJob = scope.launch {
                try {
                    flow.collect { update ->
                        val seq = (update as? TeamHubChannelUpdate.Event)?.event?.seq
                            ?: maxOf(seqByTeam[team.orEmpty()] ?: 0L, teamHubStore.lastEventSeq.value)
                        seqByTeam[team.orEmpty()] = maxOf(seqByTeam[team.orEmpty()] ?: 0L, seq)
                        handleUpdate(update, seq, external = true)
                    }
                    socketStatus = TeamSocketStatus.Failed(context.getString(R.string.team_ui_live_stream_ended))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    socketStatus = TeamSocketStatus.Failed(teamErrorText(e))
                }
            }
        } else if (teamHubAccount != null && teamHubAccount.baseUrl != null && team != null) {
            val account = teamHubAccount
            val teamForSocket = team
            loopJob = scope.launch {
                var attempt = 0
                while (isActive) {
                    var channel: TeamHubChannel? = null
                    var pingJob: Job? = null
                    try {
                        socketStatus = TeamSocketStatus.Connecting(attempt + 1)
                        val created = TeamHubChannel(
                            client = account.anonymousClient(),
                            teamId = teamForSocket,
                            tokenProvider = {
                                account.reauthorized { client ->
                                    client.accessToken ?: throw TeamHubException.MissingSession
                                }
                            },
                            sinceSeq = seqByTeam[teamForSocket] ?: 0L,
                        )
                        channel = created
                        activeChannel.set(created)
                        created.connect()
                        pingJob = scope.launch {
                            try {
                                while (isActive) {
                                    delay(25_000L)
                                    created.ping()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                created.close()
                            }
                        }
                        var heard = false
                        while (isActive) {
                            val update = created.receive()
                            if (!heard) {
                                heard = true
                                attempt = 0
                            }
                            seqByTeam[teamForSocket] = created.sinceSeq
                            handleUpdate(update, created.sinceSeq, external = false)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val hubError = e as? TeamHubException
                        if (hubError != null && hubError.isSessionGone) {
                            socketStatus = TeamSocketStatus.Failed(hubError.userMessage)
                            break
                        }
                        attempt += 1
                        val delaySeconds = TeamUiLogic.reconnectDelaySeconds(attempt)
                        val reason = if (hubError != null) hubError.userMessage else e.message ?: context.getString(R.string.team_ui_live_socket_closed)
                        socketStatus = TeamSocketStatus.Reconnecting(attempt, delaySeconds, reason)
                        delay(delaySeconds * 1_000L)
                    } finally {
                        pingJob?.cancel()
                        val openSocket = channel
                        if (openSocket != null) {
                            activeChannel.compareAndSet(openSocket, null)
                            openSocket.close()
                        }
                    }
                }
            }
        } else {
            socketStatus = TeamSocketStatus.Failed(TeamStrings.NOT_CONFIGURED)
            loopJob = null
        }

        onDispose {
            loopJob?.cancel()
            refreshJob?.cancel()
            activeChannel.getAndSet(null)?.close()
        }
    }

    val effectiveLoading = isLoading || manualBatchLoading || autoBatchLoading
    val memberMap = members.associateBy { it.id }
    val agentNames = agents.associate { it.id to it.name }

    val memberNameLookup = members.associate { it.id to it.displayName }
    val agentNameLookup = agents.associate { it.id to it.name }

    val inboxPane: @Composable (Modifier) -> Unit = { paneModifier ->
        TeamInboxPane(
            inbox = inbox,
            issues = issues + inbox.assigned + inbox.review,
            closedQuestions = closedQuestions,
            members = members,
            accountUser = accountUser,
            currentMember = currentMember,
            isLoading = effectiveLoading,
            onOpenIssue = { id -> openIssue(id) },
            onOpenQuestion = { issueId, questionId -> openIssue(issueId, questionId) },
            onMarkMentionRead = { commentId -> launchTeam { teamHubStore.markMentionRead(commentId) } },
            onOpenInvite = { showInvite = true },
            onSeeAllPeople = { selectedLens = TeamLens.PEOPLE },
            modifier = paneModifier,
        )
    }

    val issuesPane: @Composable (Modifier) -> Unit = { paneModifier ->
        TeamIssuesPane(
            issues = issues + inbox.assigned + inbox.review,
            members = members,
            agents = agents,
            currentMemberId = currentMember?.id,
            isLoading = effectiveLoading,
            statusFilter = statusFilter,
            onlyMine = onlyMine,
            onFilterChange = { status, mine ->
                statusFilter = status
                onlyMine = mine
                launchTeam { teamHubStore.refreshIssues(status?.wire, if (mine) currentMember?.id else null) }
            },
            onOpenIssue = { id -> openIssue(id) },
            onCreateIssue = { showCreateIssue = true },
            modifier = paneModifier,
        )
    }

    val peoplePane: @Composable (Modifier) -> Unit = { paneModifier ->
        TeamPeoplePane(
            members = members,
            agents = agents,
            accountUser = accountUser,
            currentMember = currentMember,
            isLoading = effectiveLoading,
            onInvite = { showInvite = true },
            modifier = paneModifier,
        )
    }

    val lensPane: @Composable (Modifier) -> Unit = { paneModifier ->
        when (selectedLens) {
            TeamLens.INBOX -> inboxPane(paneModifier)
            TeamLens.ISSUES -> issuesPane(paneModifier)
            TeamLens.PEOPLE -> peoplePane(paneModifier)
        }
    }

    val detailPane: @Composable (String, Modifier) -> Unit = { openId, paneModifier ->
        key(openId) {
            TeamIssueDetailPane(
                issueId = openId,
                store = teamHubStore,
                issue = issues.firstOrNull { it.id == openId }
                    ?: inbox.assigned.firstOrNull { it.id == openId }
                    ?: inbox.review.firstOrNull { it.id == openId }
                    ?: teamHubStore.issue(openId),
                comments = commentsMap[openId].orEmpty(),
                activity = activityMap[openId].orEmpty(),
                hasMoreActivity = activityCursors[openId] != null,
                questions = questions,
                closedQuestions = closedQuestions,
                inbox = inbox,
                members = members,
                agents = agents,
                currentMember = currentMember,
                isLoading = effectiveLoading,
                isWriting = isWriting,
                errorMessage = errorMessage,
                questionNotice = questionNotice,
                highlightedQuestionId = highlightedQuestionId,
                sessionId = issueSessionIds[openId],
                customDeepLink = issueDeepLinks[openId],
                onOpenDeepLink = onOpenDeepLink,
                onRefresh = { launchTeam { teamHubStore.loadIssue(openId) } },
                modifier = paneModifier,
            )
        }
    }

    BoxWithConstraints(modifier = modifier) {
        val wide = maxWidth >= 840.dp
        BackHandler(enabled = isTabActive && !wide && selectedIssueId != null && connected) {
            openIssue(null)
        }

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                if (!wide && selectedIssueId != null && connected) {
                    val headerIssue = issues.firstOrNull { it.id == selectedIssueId } ?: teamHubStore.issue(selectedIssueId.orEmpty())
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { openIssue(null) }) {
                                Icon(Icons.Default.ArrowBack, contentDescription = stringResource(R.string.team_ui_back_to_team))
                            }
                        },
                        title = {
                            Text(
                                headerIssue?.let { "${it.reference} ${it.title}" } ?: stringResource(R.string.team_ui_issue_fallback_title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        actions = {
                            IconButton(
                                enabled = !isLoading,
                                onClick = {
                                    val id = selectedIssueId
                                    if (id != null) launchTeam { teamHubStore.loadIssue(id) }
                                },
                            ) { Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.team_ui_reload_issue)) }
                        },
                    )
                } else {
                    Column {
                    CenterAlignedTopAppBar(
                        title = {
                            if (connected) {
                                Box {
                                    TextButton(onClick = { teamMenuOpen = true }) {
                                        Text(activeTeamId?.let { stringResource(R.string.team_ui_team_id_title_format, it) } ?: stringResource(R.string.team_ui_choose_team), maxLines = 1)
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = stringResource(R.string.team_ui_switch_team_desc))
                                    }
                                    DropdownMenu(expanded = teamMenuOpen, onDismissRequest = { teamMenuOpen = false }) {
                                        hubTeams.forEach { identityTeam ->
                                            DropdownMenuItem(
                                                text = { Text(identityTeam.teamId + " · " + identityTeam.role) },
                                                onClick = {
                                                    teamMenuOpen = false
                                                    selectTeam(identityTeam.teamId)
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.team_ui_enter_team_id_ellipsis)) },
                                            onClick = {
                                                teamMenuOpen = false
                                                showTeamIdDialog = true
                                            },
                                        )
                                    }
                                }
                            } else {
                                Text(stringResource(R.string.team_ui_team_title), style = MaterialTheme.typography.titleLarge)
                            }
                        },
                        actions = {
                            if (connected) {
                                IconButton(onClick = { showCreateIssue = true }) {
                                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.team_ui_new_issue))
                                }
                                IconButton(enabled = !manualBatchLoading, onClick = { refreshEverything() }) {
                                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.team_ui_refresh_team_desc))
                                }
                            }
                            Box {
                                IconButton(onClick = { overflowMenuOpen = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.team_ui_team_options_desc))
                                }
                                DropdownMenu(expanded = overflowMenuOpen, onDismissRequest = { overflowMenuOpen = false }) {
                                    if (connected) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.team_ui_hub_and_connection_settings)) },
                                            onClick = { overflowMenuOpen = false; showHubSettings = true },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.team_ui_reconnect_live_updates)) },
                                            onClick = { overflowMenuOpen = false; socketRetryNonce++ },
                                        )
                                        if (teamHubAccount != null) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.team_ui_sign_out_of_team_hub)) },
                                                onClick = {
                                                    overflowMenuOpen = false
                                                    launchTeam {
                                                        val account = teamHubAccount
                                                        account.signOut()
                                                        teamHubStore.clearError()
                                                    }
                                                },
                                            )
                                        }
                                    } else {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.team_ui_hub_connection_settings)) },
                                            onClick = { overflowMenuOpen = false; showHubSettings = true },
                                        )
                                    }
                                }
                            }
                        },
                    )
                    if (!wide && connected && selectedIssueId == null) {
                        TeamLensTabs(selected = selectedLens, onSelect = { selectedLens = it })
                    }
                    }
                }
            },
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).background(MaterialTheme.colorScheme.background)) {
                if (!connected) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        TeamConnectCard(
                            hubDraft = hubDraft,
                            onHubDraftChange = { hubDraft = it },
                            hubAddressBusy = hubAddressBusy,
                            hubAddressError = hubAddressError,
                            onSaveHubOrigin = { saveHubOrigin() },
                            accountState = hubAccountState,
                            teamHubAccountAvailable = teamHubAccount != null,
                            whaleSignedIn = whaleSignedIn,
                            accountBusy = accountBusy || signInWorking,
                            canUseHubOAuth = teamHubAccount != null && onOpenOAuth != null,
                            onConnectWhaleAccount = {
                                val account = teamHubAccount
                                val api = accountStore?.api
                                if (account != null) {
                                    signInWorking = true
                                    signInLocalError = null
                                    launchTeam(onError = { e ->
                                        signInLocalError = teamErrorText(e)
                                        signInWorking = false
                                    }) {
                                        try {
                                            val sessionApi = api ?: throw IllegalStateException(context.getString(R.string.team_ui_connect_account_service_first))
                                            account.signInWithWhaleAccount(accountStore.sessionToken, sessionApi)
                                            teamNotice = context.getString(R.string.team_ui_connected_with_whale_account)
                                        } finally {
                                            signInWorking = false
                                        }
                                    }
                                }
                            },
                            onConnectHubGitHub = {
                                val account = teamHubAccount
                                val openOAuth = onOpenOAuth
                                if (account != null && openOAuth != null && !signInWorking) {
                                    signInLocalError = null
                                    try {
                                        val pkce = Pkce.make()
                                        val state = Pkce.makeState()
                                        val redirect = TeamHubProtocol.AUTH_CALLBACK_URL
                                        val url = account.anonymousClient().authorizeUrl(state, pkce.challenge, redirect)
                                        pendingHubOAuth = PendingHubOAuth(pkce, state, redirect, url)
                                        openOAuth(url)
                                    } catch (e: Exception) {
                                        pendingHubOAuth = null
                                        signInLocalError = teamErrorText(e)
                                    }
                                }
                            },
                            pendingHubOAuthUrl = pendingHubOAuth?.authorizeUrl,
                            signInWorking = signInWorking,
                            signInError = signInLocalError ?: accountFailure,
                            onCancelHubOAuth = { pendingHubOAuth = null; signInLocalError = null },
                            onPasteHubCallback = { showHubCallbackPaste = true },
                            storeError = errorMessage ?: localTeamError,
                            teamNotice = teamNotice,
                            onDismissNotice = { teamNotice = null; localTeamError = null; teamHubStore.clearError() },
                            onRetrySession = {
                                launchTeam {
                                    val ok = teamHubStore.refreshIdentity()
                                    unmanagedConnected = ok || teamHubStore.currentMember != null
                                }
                            },
                            onOpenAccountSettings = onOpenAccountSettings,
                        )
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (effectiveLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when {
                                errorMessage != null -> TeamBanner(errorMessage.orEmpty(), error = true, onDismiss = { teamHubStore.clearError() })
                                accountFailure != null -> TeamBanner(accountFailure.orEmpty(), error = true, onDismiss = { teamHubAccount?.clearFailure() })
                                localTeamError != null -> TeamBanner(localTeamError.orEmpty(), error = true, onDismiss = { localTeamError = null })
                            }
                            if (teamNotice != null && errorMessage == null && accountFailure == null) {
                                TeamBanner(teamNotice.orEmpty(), error = false, onDismiss = { teamNotice = null })
                            }
                            TeamSocketStrip(
                                status = socketStatus,
                                hasTeam = !activeTeamId.isNullOrBlank(),
                                onReconnect = { socketRetryNonce++ },
                                onManualSync = { refreshEverything() },
                            )
                            lastResyncNotice?.let { resyncText ->
                                TeamBanner(resyncText, error = false, onDismiss = { lastResyncNotice = null })
                            }
                            if (activeTeamId.isNullOrBlank()) {
                                SectionCard {
                                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(stringResource(R.string.team_ui_choose_a_team_title), style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            if (hubTeams.isEmpty()) stringResource(R.string.team_ui_pick_team_hint)
                                            else stringResource(R.string.team_ui_identity_belongs_format, hubTeams.size),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (hubTeams.isNotEmpty()) {
                                                OutlinedButton(onClick = { selectTeam(hubTeams.first().teamId) }) { Text(stringResource(R.string.team_ui_use_first_team)) }
                                            }
                                            TextButton(onClick = { showTeamIdDialog = true }) { Text(stringResource(R.string.team_ui_enter_team_id)) }
                                        }
                                    }
                                }
                            }
                        }

                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            val contentModifier = Modifier.fillMaxSize()
                            if (wide) {
                                Row(Modifier.fillMaxSize()) {
                                    Column(Modifier.width(360.dp).fillMaxHeight()) {
                                        TeamLensTabs(selected = selectedLens, onSelect = { selectedLens = it })
                                        Box(Modifier.fillMaxWidth().weight(1f)) {
                                            lensPane(Modifier.fillMaxSize())
                                        }
                                    }
                                    Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
                                    Box(Modifier.weight(1f).fillMaxHeight()) {
                                        val wideOpenId = selectedIssueId
                                        if (wideOpenId != null) {
                                            detailPane(wideOpenId, Modifier.fillMaxSize())
                                        } else {
                                            TeamWideOverviewPane(
                                                teamId = activeTeamId,
                                                currentMember = currentMember,
                                                inbox = inbox,
                                                issues = issues + inbox.assigned + inbox.review,
                                                memberNames = memberNameLookup,
                                                agentNames = agentNameLookup,
                                                questions = questions,
                                                closedQuestions = closedQuestions,
                                                store = teamHubStore,
                                                isWriting = isWriting,
                                                questionNotice = questionNotice,
                                                lastEventSeq = lastEventSeq,
                                                onOpenIssue = { id -> openIssue(id) },
                                            )
                                        }
                                    }
                                }
                            } else {
                                val narrowOpenId = selectedIssueId
                                if (narrowOpenId != null) {
                                    detailPane(narrowOpenId, contentModifier)
                                } else {
                                    lensPane(contentModifier)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateIssue) {
        TeamCreateIssueDialog(
            store = teamHubStore,
            members = members,
            agents = agents,
            isWriting = isWriting,
            errorMessage = errorMessage,
            onDismiss = {
                showCreateIssue = false
                teamHubStore.clearError()
            },
            onCreated = { createdId ->
                showCreateIssue = false
                openIssue(createdId)
            },
        )
    }

    if (showInvite) {
        TeamInviteDialog(
            store = teamHubStore,
            isWriting = isWriting,
            errorMessage = errorMessage,
            onDismiss = {
                showInvite = false
                teamHubStore.clearError()
            },
        )
    }

    if (showTeamIdDialog) {
        var inputTeam by remember { mutableStateOf(activeTeamId.orEmpty()) }
        AlertDialog(
            onDismissRequest = { showTeamIdDialog = false },
            title = { Text(stringResource(R.string.team_ui_select_team_title)) },
            text = {
                OutlinedTextField(
                    value = inputTeam,
                    onValueChange = { inputTeam = it },
                    label = { Text(stringResource(R.string.team_ui_team_id_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = inputTeam.trim().isNotEmpty(),
                    onClick = {
                        selectTeam(inputTeam.trim())
                        showTeamIdDialog = false
                    },
                ) { Text(stringResource(R.string.team_ui_switch)) }
            },
            dismissButton = { TextButton(onClick = { showTeamIdDialog = false }) { Text(stringResource(R.string.team_ui_cancel)) } },
        )
    }

    if (showHubSettings) {
        AlertDialog(
            onDismissRequest = { showHubSettings = false },
            title = { Text(stringResource(R.string.team_ui_team_hub_settings_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.team_ui_current_hub_format, teamHubAccount?.baseUrl?.toString() ?: storedAddresses?.teamHub ?: stringResource(R.string.team_ui_not_reported)), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = hubDraft,
                        onValueChange = { hubDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.team_ui_hub_origin_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    )
                    hubAddressError?.let { Text(localizedTeamText(it) ?: it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Button(enabled = !hubAddressBusy, onClick = { saveHubOrigin() }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (hubAddressBusy) R.string.team_ui_applying else R.string.team_ui_apply_hub_origin))
                    }
                    if (teamHubAccount != null && connected) {
                        OutlinedButton(
                            onClick = {
                                showHubSettings = false
                                launchTeam { teamHubAccount.signOut() }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.team_ui_sign_out_of_team_hub)) }
                    }
                    if (teamHubAccount == null) {
                        Text(
                            stringResource(R.string.team_ui_hub_persistence_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showHubSettings = false }) { Text(stringResource(R.string.team_ui_close)) } },
        )
    }

    if (showHubCallbackPaste) {
        var pasted by remember { mutableStateOf("") }
        val flow = pendingHubOAuth
        val account = teamHubAccount
        AlertDialog(
            onDismissRequest = { showHubCallbackPaste = false },
            title = { Text(stringResource(R.string.team_ui_paste_hub_callback_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (flow == null) stringResource(R.string.team_ui_start_github_team_sign_in)
                        else stringResource(R.string.team_ui_paste_hub_redirect_hint_format, flow.redirectUri),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = pasted,
                        onValueChange = { pasted = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        enabled = flow != null && account != null,
                    )
                    signInLocalError?.let { Text(localizedTeamText(it) ?: it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = flow != null && account != null && pasted.isNotBlank() && !signInWorking,
                    onClick = {
                        if (flow != null && account != null) {
                            val raw = pasted
                            launchTeam(onError = { e -> signInLocalError = teamErrorText(e) }) {
                                val completed = completeHubCode(raw, flow, account)
                                if (completed) showHubCallbackPaste = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.team_ui_verify_code)) }
            },
            dismissButton = { TextButton(onClick = { showHubCallbackPaste = false }) { Text(stringResource(R.string.team_ui_cancel)) } },
        )
    }
}

@Composable
private fun TeamSocketStrip(
    status: TeamSocketStatus,
    hasTeam: Boolean,
    onReconnect: () -> Unit,
    onManualSync: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (status) {
                is TeamSocketStatus.Live -> {
                    StatusPill(stringResource(R.string.team_ui_socket_live), MaterialTheme.colorScheme.primary)
                    Text(
                        stringResource(R.string.team_ui_realtime_cursor_format, status.sinceSeq),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is TeamSocketStatus.Connecting -> {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.team_ui_connecting_live_updates), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                }
                is TeamSocketStatus.Resyncing -> {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.team_ui_resyncing_reason_format, status.reason),
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                is TeamSocketStatus.Reconnecting -> {
                    StatusPill(stringResource(R.string.team_ui_offline), MaterialTheme.colorScheme.error)
                    Text(
                        stringResource(R.string.team_ui_retry_in_seconds_format, status.attempt, status.delaySeconds, localizedTeamText(status.reason) ?: status.reason),
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(onClick = onReconnect) { Text(stringResource(R.string.team_ui_now)) }
                }
                is TeamSocketStatus.Failed -> {
                    StatusPill(stringResource(R.string.team_ui_socket_off), MaterialTheme.colorScheme.error)
                    Text(
                        localizedTeamText(status.message) ?: status.message,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(onClick = onReconnect) { Text(stringResource(R.string.team_ui_retry)) }
                }
                TeamSocketStatus.Idle, TeamSocketStatus.Disabled -> {
                    StatusPill(stringResource(R.string.team_ui_sync_pill), MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        stringResource(if (!hasTeam) R.string.team_ui_select_team_for_updates else R.string.team_ui_manual_sync_mode),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(onClick = onManualSync) { Text(stringResource(R.string.team_ui_sync_button)) }
                }
            }
        }
    }
}

@Composable
private fun TeamConnectCard(
    hubDraft: String,
    onHubDraftChange: (String) -> Unit,
    hubAddressBusy: Boolean,
    hubAddressError: String?,
    onSaveHubOrigin: () -> Unit,
    accountState: TeamHubAccountState?,
    teamHubAccountAvailable: Boolean,
    whaleSignedIn: Boolean,
    accountBusy: Boolean,
    canUseHubOAuth: Boolean,
    onConnectWhaleAccount: () -> Unit,
    onConnectHubGitHub: () -> Unit,
    pendingHubOAuthUrl: String?,
    signInWorking: Boolean,
    signInError: String?,
    onCancelHubOAuth: () -> Unit,
    onPasteHubCallback: () -> Unit,
    storeError: String?,
    teamNotice: String?,
    onDismissNotice: () -> Unit,
    onRetrySession: () -> Unit,
    onOpenAccountSettings: (() -> Unit)?,
) {
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.team_ui_connect_team_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(R.string.team_ui_connect_team_subtitle),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )

            when (accountState) {
                is TeamHubAccountState.NotConfigured -> Text(
                    stringResource(R.string.team_ui_hub_origin_not_configured_hint),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> Unit
            }

            OutlinedTextField(
                value = hubDraft,
                onValueChange = onHubDraftChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.team_ui_team_hub_origin)) },
                placeholder = { Text(stringResource(R.string.team_ui_hub_origin_placeholder)) },
                singleLine = true,
                enabled = !hubAddressBusy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            )
            hubAddressError?.let { Text(localizedTeamText(it) ?: it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(enabled = !hubAddressBusy, onClick = onSaveHubOrigin, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (hubAddressBusy) R.string.team_ui_applying else R.string.team_ui_save_hub_origin))
            }

            HorizontalDividerForTeam()

            if (teamHubAccountAvailable) {
                Button(
                    enabled = whaleSignedIn && !accountBusy,
                    onClick = onConnectWhaleAccount,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (signInWorking && pendingHubOAuthUrl == null) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.team_ui_connect_with_whale_account))
                    }
                }
                if (!whaleSignedIn) {
                    Text(
                        stringResource(R.string.team_ui_sign_in_whale_first_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onOpenAccountSettings != null) {
                        OutlinedButton(onClick = onOpenAccountSettings, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.team_ui_open_whale_account_settings))
                        }
                    }
                }
                Text(
                    stringResource(R.string.team_ui_whale_account_proves_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                OutlinedButton(
                    enabled = !accountBusy,
                    onClick = onRetrySession,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.team_ui_restore_stored_team_session)) }
            }

            if (canUseHubOAuth) {
                OutlinedButton(
                    enabled = !accountBusy && pendingHubOAuthUrl == null,
                    onClick = onConnectHubGitHub,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.team_ui_continue_github_via_hub)) }
            }

            if (pendingHubOAuthUrl != null) {
                val clipboard = LocalClipboardManager.current
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.team_ui_finish_github_in_browser), style = MaterialTheme.typography.titleSmall)
                        if (signInWorking) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { clipboard.setText(AnnotatedString(pendingHubOAuthUrl)) },
                            ) { Text(stringResource(R.string.team_ui_copy_link)) }
                            TextButton(onClick = onPasteHubCallback) { Text(stringResource(R.string.team_ui_paste_callback)) }
                        }
                        TextButton(onClick = onCancelHubOAuth) { Text(stringResource(R.string.team_ui_cancel)) }
                    }
                }
            }

            signInError?.let { TeamBanner(it, error = true) }
            storeError?.let { message ->
                if (message != signInError) TeamBanner(message, error = true)
            }
            teamNotice?.let { TeamBanner(it, error = false, onDismiss = onDismissNotice) }
        }
    }
}

@Composable
private fun HorizontalDividerForTeam() {
    androidx.compose.material3.HorizontalDivider()
}

@Composable
private fun TeamWideOverviewPane(
    teamId: String?,
    currentMember: TeamMember?,
    inbox: TeamInbox,
    issues: List<TeamIssue>,
    memberNames: Map<String, String>,
    agentNames: Map<String, String>,
    questions: Map<String, TeamQuestion>,
    closedQuestions: Set<String>,
    store: TeamHubStore,
    isWriting: Boolean,
    questionNotice: String?,
    lastEventSeq: Long,
    onOpenIssue: (String) -> Unit,
) {
    val pending = questions.values
        .filter { it.isOpen && it.id !in closedQuestions }
        .sortedByDescending { it.createdAtEpochMs }
        .take(3)
    val recent = issues.distinctBy { it.id }.sortedByDescending { it.updatedAtEpochMs }.take(5)
    val unassignedText = stringResource(R.string.team_ui_unassigned)
    val anAgentText = stringResource(R.string.team_ui_an_agent)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    currentMember?.let { stringResource(R.string.team_ui_signed_in_as_format, it.label) } ?: stringResource(R.string.team_ui_team_overview),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    stringResource(R.string.team_ui_overview_summary_format, teamId ?: "-", lastEventSeq),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusPill(stringResource(R.string.team_ui_review_count_pill_format, inbox.review.size), MaterialTheme.colorScheme.primary)
                    StatusPill(stringResource(R.string.team_ui_questions_count_pill_format, pending.size), MaterialTheme.colorScheme.primary)
                    StatusPill(stringResource(R.string.team_ui_mentions_count_pill_format, inbox.mentions.size), MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        if (pending.isNotEmpty()) {
            TeamSectionLabel(stringResource(R.string.team_ui_answerable_questions))
            pending.forEach { question ->
                key(question.id) {
                    TeamQuestionCard(
                        question = question,
                        store = store,
                        isWriting = isWriting,
                        questionNotice = questionNotice,
                    )
                }
            }
        }

        if (recent.isNotEmpty()) {
            TeamSectionLabel(stringResource(R.string.team_ui_recent_issues))
            recent.forEach { issue ->
                TeamIssueCardRow(
                    issue = issue,
                    assigneeText = teamAssigneeDisplay(issue, { id -> memberNames[id] }, { id -> agentNames[id] }, unassignedText, anAgentText),
                    onClick = { onOpenIssue(issue.id) },
                )
            }
        }
    }
}
