package dev.dsh.whale.ui

import android.app.Activity
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dsh.whale.AndroidServices
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.HostQuota
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.orchestration.TeamMirrorLink
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.account.AccountSettingsRoute
import dev.dsh.whale.ui.components.NavEntry
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.NavIcon
import dev.dsh.whale.ui.components.WhaleBottomBar
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.orchestration.BoardRoute
import dev.dsh.whale.ui.orchestration.SquadsRoute
import dev.dsh.whale.ui.session.HostSwitcherSheet
import dev.dsh.whale.ui.session.SessionsRoute
import dev.dsh.whale.ui.session.linkColor
import dev.dsh.whale.ui.session.linkLabel
import dev.dsh.whale.ui.settings.FrameLogDialog
import dev.dsh.whale.ui.settings.MultiHostOverviewSettingsScreen
import dev.dsh.whale.ui.settings.SettingsHome
import dev.dsh.whale.ui.settings.SettingsHomeState
import dev.dsh.whale.ui.settings.SettingsOpsDestination
import dev.dsh.whale.ui.settings.SettingsOpsDestinationContent
import dev.dsh.whale.ui.settings.SettingsPage
import dev.dsh.whale.ui.team.TeamRoute
import dev.dsh.whale.ui.theme.WhaleTheme
import dev.dsh.whale.ui.update.UpdateSheet
import dev.dsh.whale.update.UpdateDownloadState
import dev.dsh.whale.update.UpdateUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private enum class WhaleTab(val titleRes: Int, val icon: ImageVector) {
    SESSIONS(R.string.tab_sessions, WhaleIcons.Sessions),
    TASKS(R.string.tab_tasks, WhaleIcons.Tasks),
    SQUADS(R.string.tab_squads, WhaleIcons.Agents),
    TEAM(R.string.tab_team, WhaleIcons.Team),
    SETTINGS(R.string.tab_settings, WhaleIcons.Settings),
}

@Composable
fun WhaleAppRoot(
    services: AndroidServices,
    deepLinks: StateFlow<Uri?>,
    sharedDraftIds: StateFlow<String?>,
    onConsumeDeepLink: (Uri) -> Unit,
    onConsumeSharedDraft: (String) -> Unit,
) {
    WhaleTheme {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var tabName by rememberSaveable { mutableStateOf(WhaleTab.SESSIONS.name) }
        val tab = runCatching { WhaleTab.valueOf(tabName) }.getOrDefault(WhaleTab.SESSIONS)
        var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.HOME) }
        var opsPage by rememberSaveable { mutableStateOf<SettingsOpsDestination?>(null) }
        var switching by remember { mutableStateOf(false) }
        var showFrameLog by remember { mutableStateOf(false) }
        var returnToRoster by rememberSaveable { mutableStateOf(false) }
        var hostParents by rememberSaveable { mutableStateOf(emptyList<SettingsPage>()) }
        val homeScroll = rememberScrollState()
        val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        val externalUri by deepLinks.collectAsState()
        val sharedDraft by sharedDraftIds.collectAsState()
        var localUri by remember { mutableStateOf<Uri?>(null) }
        var oauthUri by remember { mutableStateOf<Uri?>(null) }
        var teamIssueId by remember { mutableStateOf<String?>(null) }
        // Tabs whose page currently covers its root. Such a page owns the bottom edge, so the bar steps aside.
        var covered by remember { mutableStateOf<Set<WhaleTab>>(emptySet()) }
        fun cover(which: WhaleTab, open: Boolean) { covered = if (open) covered + which else covered - which }
        fun openHostShortcut(page: SettingsPage, ops: SettingsOpsDestination? = null) {
            hostParents = emptyList()
            returnToRoster = true
            settingsPage = page
            opsPage = ops
            tabName = WhaleTab.SETTINGS.name
        }
        fun openHostChild(page: SettingsPage) {
            hostParents = hostParents + settingsPage
            settingsPage = page
        }
        fun closeSettingsPage() {
            opsPage = null
            if (hostParents.isNotEmpty()) {
                settingsPage = hostParents.last()
                hostParents = hostParents.dropLast(1)
            } else {
                settingsPage = SettingsPage.HOME
                if (returnToRoster) tabName = WhaleTab.SESSIONS.name
                returnToRoster = false
            }
        }
        LaunchedEffect(tab, settingsPage) {
            if (tab != WhaleTab.SESSIONS) switching = false
            if (tab != WhaleTab.SETTINGS || settingsPage != SettingsPage.HOME) opsPage = null
            if (tab != WhaleTab.SETTINGS && returnToRoster) {
                returnToRoster = false
                hostParents = emptyList()
                settingsPage = SettingsPage.HOME
            }
        }
        LaunchedEffect(settingsPage, opsPage) { cover(WhaleTab.SETTINGS, settingsPage != SettingsPage.HOME || opsPage != null) }
        // Once opened, the account route stays composed: leaving the page mid sign-in must not drop the pending request.
        var accountPage by remember { mutableStateOf<SettingsPage?>(null) }
        LaunchedEffect(settingsPage) { if (settingsPage.isAccount) accountPage = settingsPage }
        val hostRevision by services.hostRevision.collectAsState()
        val overview by services.hostOverview.collectAsState()
        val ledgerRevision by services.hosts.revision.collectAsState()
        val hosts = remember(ledgerRevision) { services.hosts.hosts }
        val activeHostId = remember(ledgerRevision) { services.hosts.activeId }
        val hostNames = remember(ledgerRevision) {
            hosts.associate { it.id to it.displayName(services.hosts.hostTag(it.id)) }
        }
        val sessionFlow = remember(hostRevision) { services.session.state }
        val boardFlow = remember(hostRevision) { services.board.state }
        val sessionState by sessionFlow.collectAsState()
        val boardState by boardFlow.collectAsState()
        val updateUi by services.core.updates.state.collectAsState()
        val issueSessionIds = boardState.snapshot?.onBoardTasks.orEmpty().mapNotNull { card ->
            val issue = TeamMirrorLink.of(card)?.issueId ?: return@mapNotNull null
            val execution = card.executions.firstOrNull { it.isOpen && !it.sessionId.isNullOrBlank() }
                ?: card.executions.sortedByDescending { it.startedAt ?: 0L }.firstOrNull { !it.sessionId.isNullOrBlank() }
            execution?.sessionId?.let { issue to it }
        }.toMap()
        val visibleSession = remember { mutableStateOf<String?>(null) }

        fun openOAuth(url: String) {
            CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
        }
        suspend fun route(uri: Uri): Boolean {
            when {
                uri.scheme == "http" || uri.scheme == "https" -> { openOAuth(uri.toString()); return true }
                uri.scheme == "whale" && uri.host == "auth" && (uri.path == "/github" || uri.path == "/apple" || uri.path == "/callback") -> {
                    oauthUri = uri
                    if (uri.path == "/callback") tabName = WhaleTab.TEAM.name
                    else { tabName = WhaleTab.SETTINGS.name; settingsPage = SettingsPage.ACCOUNT }
                    return true
                }
                uri.host == "team" -> {
                    val parts = uri.pathSegments
                    teamIssueId = uri.getQueryParameter("issue") ?: if (parts.size >= 2 && parts[0] == "issue") parts[1] else null
                    uri.getQueryParameter("team")?.let(services.team::setTeam)
                    oauthUri = null
                    tabName = WhaleTab.TEAM.name
                    return true
                }
                else -> {
                    val resolved = services.routeExternalDeepLink(uri.toString())
                    val targetUri = Uri.parse(resolved)
                    // Unverified targets or refused host switches must never navigate/execute on the current host.
                    if (targetUri.scheme == "whale" && targetUri.host == "root") return false
                    services.session.handleDeepLink(resolved)
                    tabName = WhaleTab.SESSIONS.name
                    return false
                }
            }
        }

        LaunchedEffect(externalUri) {
            val uri = externalUri ?: return@LaunchedEffect
            route(uri)
            onConsumeDeepLink(uri)
        }
        LaunchedEffect(localUri) {
            val uri = localUri ?: return@LaunchedEffect
            route(uri)
            localUri = null
        }
        LaunchedEffect(sharedDraft) {
            val id = sharedDraft ?: return@LaunchedEffect
            services.session.handleDeepLink("whale://send?draft=${Uri.encode(id)}")
            tabName = WhaleTab.SESSIONS.name
            onConsumeSharedDraft(id)
        }
        LaunchedEffect(hostRevision, sessionState.selectedSessionId, tab) {
            val next = sessionState.selectedSessionId?.takeIf { tab == WhaleTab.SESSIONS }
            if (visibleSession.value != next) {
                visibleSession.value?.let { services.core.notificationCoordinator.setVisible(it, false) }
                next?.let { services.core.notificationCoordinator.setVisible(it, true) }
                visibleSession.value = next
            }
        }
        DisposableEffect(Unit) {
            onDispose { visibleSession.value?.let { services.core.notificationCoordinator.setVisible(it, false) } }
        }

        fun openSession(id: String) {
            tabName = WhaleTab.SESSIONS.name
            scope.launch { services.session.open(id) }
        }
        val content: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize()) {
                Box(if (tab == WhaleTab.SESSIONS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    key(hostRevision) { SessionsRoute(
                    sessionStore = services.session,
                    isTabActive = tab == WhaleTab.SESSIONS,
                    shareDrafts = services.core.shareDrafts,
                    activeHostName = activeHostId?.let(hostNames::get),
                    hostAttention = overview.todos.size,
                    onOpenHosts = { switching = true },
                    onOpenPairing = { openHostShortcut(SettingsPage.CONNECTION) },
                    onOpenConnection = { openHostShortcut(SettingsPage.CONNECTION) },
                    onConversationOpenChange = { cover(WhaleTab.SESSIONS, it) },
                    ) }
                }
                Box(if (tab == WhaleTab.TASKS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    key(hostRevision) { BoardRoute(services.board, { id -> openSession(id) }, isTabActive = tab == WhaleTab.TASKS, onDetailOpenChange = { cover(WhaleTab.TASKS, it) }) }
                }
                Box(if (tab == WhaleTab.SQUADS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    key(hostRevision) { SquadsRoute(services.squads, services.agents, { id -> openSession(id) }, isTabActive = tab == WhaleTab.SQUADS, onDetailOpenChange = { cover(WhaleTab.SQUADS, it) }) }
                }
                Box(if (tab == WhaleTab.TEAM) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    TeamRoute(
                    teamHubStore = services.team,
                    isTabActive = tab == WhaleTab.TEAM,
                    onOpenDeepLink = { raw -> localUri = Uri.parse(raw) },
                    teamHubAccount = services.teamAccount,
                    accountStore = services.account,
                    serviceAddresses = services.serviceAddresses,
                    oauthCallback = oauthUri,
                    onOAuthCallbackConsumed = { if (oauthUri == it) oauthUri = null },
                    onOpenOAuth = { openOAuth(it) },
                    onOpenAccountSettings = { tabName = WhaleTab.SETTINGS.name; settingsPage = SettingsPage.ACCOUNT },
                    initialIssueId = teamIssueId,
                    onInitialIssueConsumed = { teamIssueId = null },
                    issueSessionIds = issueSessionIds,
                    onDetailOpenChange = { cover(WhaleTab.TEAM, it) },
                    )
                }
                Box(if (tab == WhaleTab.SETTINGS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    BackHandler(enabled = tab == WhaleTab.SETTINGS && settingsPage != SettingsPage.HOME) { closeSettingsPage() }
                    when {
                        tab == WhaleTab.SETTINGS && settingsPage == SettingsPage.HOME && opsPage != null -> {
                            BackHandler { closeSettingsPage() }
                            // Nested tools handle Back first, whether it comes from the system or the toolbar.
                            val page = requireNotNull(opsPage)
                            key(page, hostRevision) {
                                SettingsOpsDestinationContent(
                                    destination = page,
                                    onBack = { backDispatcher?.onBackPressed() ?: closeSettingsPage() },
                                    modifier = Modifier.navigationBarsPadding().imePadding(),
                                )
                            }
                        }
                        settingsPage == SettingsPage.HOME -> SettingsHome(
                            onOpenOps = { opsPage = it },
                            scrollState = homeScroll,
                            state = settingsHomeState(services, sessionState, updateUi, hosts, activeHostId, hostNames),
                            onOpen = { settingsPage = it },
                            onSelectHost = { services.selectHost(it.id) },
                            onOpenPrivacy = { openOAuth(services.serviceAddresses.accountService.trimEnd('/') + "/legal/privacy") },
                            onCheckUpdates = { services.core.updates.openFromSettings() },
                            onToggleAutoUpdate = { services.core.updates.setAutoCheckEnabled(it) },
                            onOpenFrameLog = { showFrameLog = true },
                        )
                        settingsPage == SettingsPage.HOSTS -> MultiHostOverviewSettingsScreen(
                            onBack = ::closeSettingsPage, management = true, onOpenSettings = ::openHostChild,
                            modifier = Modifier.navigationBarsPadding().imePadding(),
                        )
                        settingsPage == SettingsPage.ADD_HOST -> AddHostScreen(
                            services, onBack = ::closeSettingsPage,
                            onAdded = {
                                hostParents = emptyList()
                                closeSettingsPage()
                            },
                        )
                        settingsPage == SettingsPage.CONNECTION -> ConnectionScreen(
                            core = services.core,
                            onBack = ::closeSettingsPage,
                            onAddHost = { openHostChild(SettingsPage.ADD_HOST) },
                            officialUsed = hosts.count(HostQuota::usesOfficial),
                            onPaired = { outcome, relay -> services.rememberPairing(outcome, relay) },
                            onSwitchOrigin = services::switchOrigin,
                            onUnpaired = services::unpairCurrentHost,
                            pairingHooks = services.pairingAttemptHooks(),
                            activeHost = hosts.firstOrNull { it.id == activeHostId },
                            onReturnToPreviousHost = if (services.canReturnToPreviousHost()) ({ services.returnToPreviousHost() }) else null,
                        )
                    }
                    if (showFrameLog) FrameLogDialog(log = services.core.log, onDismiss = { showFrameLog = false })
                    (if (settingsPage.isAccount) settingsPage else accountPage)?.let { shownAccountPage ->
                        val shown = settingsPage.isAccount
                        Box(if (shown) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                            AccountSettingsRoute(
                                accountStore = services.account,
                                serviceAddresses = services.serviceAddresses,
                                vaultBridge = null,
                                page = shownAccountPage,
                                onPageChange = { settingsPage = it },
                                onBack = ::closeSettingsPage,
                                pairingVault = services.pairingVault,
                                hostLedger = services.hosts,
                                activityProvider = { context as? Activity },
                                onOpenOAuth = { openOAuth(it) },
                                oauthCallback = oauthUri,
                                onOAuthCallbackConsumed = { if (oauthUri == it) oauthUri = null },
                                onRequestPairing = { settingsPage = SettingsPage.CONNECTION },
                                onHostChanged = { services.selectHost(it.id) },
                                onActiveHostCleared = services::unpairCurrentHost,
                            )
                        }
                    }
                }
            }
        }
        val waiting = remember(sessionState) { sessionState.pendingInbox().waitingCount }
        val entries = WhaleTab.entries.map { NavEntry(stringResource(it.titleRes), it.icon, badge = if (it == WhaleTab.SESSIONS) waiting else 0) }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth >= 840.dp) {
                Row(Modifier.fillMaxSize()) {
                    NavigationRail(containerColor = WhaleTheme.colors.canvas) {
                        entries.forEachIndexed { index, entry ->
                            NavigationRailItem(
                                selected = tab.ordinal == index,
                                onClick = { tabName = WhaleTab.entries[index].name },
                                icon = { NavIcon(entry, LocalContentColor.current) },
                                label = { Text(entry.label) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = WhaleTheme.colors.accent, selectedTextColor = WhaleTheme.colors.accent, indicatorColor = WhaleTheme.colors.accentSoft,
                                    unselectedIconColor = WhaleTheme.colors.textFaint, unselectedTextColor = WhaleTheme.colors.textFaint,
                                ),
                            )
                        }
                    }
                    VerticalDivider(thickness = 0.75.dp, color = WhaleTheme.colors.hairline)
                    Box(Modifier.weight(1f).navigationBarsPadding()) { content() }
                }
            } else {
                CompactFrame(
                    showBottomBar = tab !in covered,
                    bottomBar = { WhaleBottomBar(entries, tab.ordinal) { tabName = WhaleTab.entries[it].name } },
                    content = content,
                )
            }
        }

        val switchBlockedRes by services.hostSwitchBlockedNotice.collectAsState()
        LaunchedEffect(switchBlockedRes) {
            if (switchBlockedRes != null) {
                delay(8_000)
                services.clearHostSwitchBlockedNotice()
            }
        }
        switchBlockedRes?.let { resId ->
            Box(
                Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 72.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                NoticeBanner(
                    text = stringResource(resId),
                    modifier = Modifier.fillMaxWidth(),
                    tone = NoticeTone.Warning,
                    title = stringResource(R.string.host_switch),
                    dismissDescription = stringResource(R.string.session_dismiss_message),
                    onDismiss = { services.clearHostSwitchBlockedNotice() },
                )
            }
        }

        if (switching && tab == WhaleTab.SESSIONS && hosts.isNotEmpty()) {
            HostSwitcherSheet(
                hosts = hosts, activeId = activeHostId, overview = overview,
                onSelect = { services.selectHost(it) },
                onAdd = { openHostShortcut(SettingsPage.ADD_HOST) },
                onInbox = { openHostShortcut(SettingsPage.HOME, SettingsOpsDestination.OVERVIEW) },
                onManage = { openHostShortcut(SettingsPage.HOSTS) },
                onDismiss = { switching = false },
            )
        }

        if (updateUi.dialogVisible) {
            UpdateSheet(
                controller = services.core.updates,
                state = updateUi,
                onOpenUrl = { url -> openOAuth(url) },
            )
        }
    }
}

/**
 * Phone frame: owns the bottom bar and nothing else. Every page draws its own top app bar, which already
 * adds the status bar inset, so the frame must not add it again; the space the bottom bar takes is marked
 * consumed so nested scaffolds and imePadding() do not count it twice either.
 */
@Composable
internal fun CompactFrame(
    showBottomBar: Boolean,
    bottomBar: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Scaffold(
        containerColor = WhaleTheme.colors.canvas,
        bottomBar = { if (showBottomBar) bottomBar() },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) { content() }
    }
}

@Composable
private fun settingsHomeState(
    services: AndroidServices, session: SessionState, update: UpdateUiState,
    hosts: List<PairedHost>, activeHostId: String?, hostNames: Map<String, String>,
): SettingsHomeState {
    val account by services.account.state.collectAsState()
    val user = (account as? AccountState.SignedIn)?.session?.user
    return SettingsHomeState(
        signedIn = user != null,
        name = user?.displayName?.takeIf { it.isNotBlank() },
        email = user?.email?.takeIf { it.isNotBlank() },
        linkLabel = linkLabel(session),
        linkColor = linkColor(session),
        linkBusy = session.link == LinkState.Connecting || session.link is LinkState.Retrying,
        hosts = hosts,
        activeHostId = activeHostId,
        hostNames = hostNames,
        serverConfigured = account !is AccountState.NotConfigured,
        version = BuildConfig.VERSION_NAME,
        autoCheckUpdates = update.autoCheckEnabled,
        updateChecking = update.checking,
        updateAvailableVersion = update.offer?.latest?.version?.name,
        updateReadyToInstall = update.download is UpdateDownloadState.Ready,
    )
}
