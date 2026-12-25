package dev.dsh.whale.ui

import android.app.Activity
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import androidx.compose.ui.unit.dp
import dev.dsh.whale.AndroidServices
import dev.dsh.whale.orchestration.TeamMirrorLink
import dev.dsh.whale.ui.account.AccountSettingsRoute
import dev.dsh.whale.ui.orchestration.BoardRoute
import dev.dsh.whale.ui.orchestration.SquadsRoute
import dev.dsh.whale.ui.session.SessionsRoute
import dev.dsh.whale.ui.team.TeamRoute
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private enum class WhaleTab(val titleRes: Int) {
    SESSIONS(R.string.tab_sessions), TASKS(R.string.tab_tasks), SQUADS(R.string.tab_squads), TEAM(R.string.tab_team), SETTINGS(R.string.tab_settings)
}
private enum class SettingsSection { CONNECTION, ACCOUNT, HOSTS }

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
        var settingsSection by rememberSaveable { mutableStateOf(SettingsSection.CONNECTION.name) }
        val externalUri by deepLinks.collectAsState()
        val sharedDraft by sharedDraftIds.collectAsState()
        var localUri by remember { mutableStateOf<Uri?>(null) }
        var oauthUri by remember { mutableStateOf<Uri?>(null) }
        var teamIssueId by remember { mutableStateOf<String?>(null) }
        var conversationOpen by remember { mutableStateOf(false) }
        val hostRevision by services.hostRevision.collectAsState()
        val sessionFlow = remember(hostRevision) { services.session.state }
        val boardFlow = remember(hostRevision) { services.board.state }
        val sessionState by sessionFlow.collectAsState()
        val boardState by boardFlow.collectAsState()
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
                    else { tabName = WhaleTab.SETTINGS.name; settingsSection = SettingsSection.ACCOUNT.name }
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
                    services.session.handleDeepLink(uri.toString())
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
                    onOpenPairing = { tabName = WhaleTab.SETTINGS.name; settingsSection = SettingsSection.CONNECTION.name },
                    onOpenConnection = { tabName = WhaleTab.SETTINGS.name; settingsSection = SettingsSection.CONNECTION.name },
                    onConversationOpenChange = { conversationOpen = it },
                    ) }
                }
                Box(if (tab == WhaleTab.TASKS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    key(hostRevision) { BoardRoute(services.board, { id -> openSession(id) }, isTabActive = tab == WhaleTab.TASKS) }
                }
                Box(if (tab == WhaleTab.SQUADS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    key(hostRevision) { SquadsRoute(services.squads, services.agents, { id -> openSession(id) }, isTabActive = tab == WhaleTab.SQUADS) }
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
                    onOpenAccountSettings = { tabName = WhaleTab.SETTINGS.name; settingsSection = SettingsSection.ACCOUNT.name },
                    initialIssueId = teamIssueId,
                    onInitialIssueConsumed = { teamIssueId = null },
                    issueSessionIds = issueSessionIds,
                    )
                }
                Box(if (tab == WhaleTab.SETTINGS) Modifier.fillMaxSize() else Modifier.size(0.dp)) {
                    Column(Modifier.fillMaxSize().statusBarsPadding()) {
                    val section = SettingsSection.valueOf(settingsSection)
                    TabRow(selectedTabIndex = section.ordinal, containerColor = MaterialTheme.colorScheme.background) {
                        SettingsSection.entries.forEach { item ->
                            Tab(selected = section == item, onClick = { settingsSection = item.name }, text = { Text(stringResource(when (item) {
                                SettingsSection.CONNECTION -> R.string.settings_connection
                                SettingsSection.ACCOUNT -> R.string.settings_account
                                SettingsSection.HOSTS -> R.string.settings_hosts
                            })) })
                        }
                    }
                    when (section) {
                        SettingsSection.CONNECTION -> ConnectionScreen(
                            core = services.core,
                            onPaired = { outcome, relay -> services.rememberPairing(outcome, relay) },
                            onPreparePairing = { relay -> services.preparePairing(relay) },
                            onSwitchOrigin = services::switchOrigin,
                            onUnpaired = services::unpairCurrentHost,
                        )
                        SettingsSection.ACCOUNT -> AccountSettingsRoute(
                            accountStore = services.account,
                            serviceAddresses = services.serviceAddresses,
                            billingStore = services.billing,
                            vaultBridge = null,
                            pairingVault = services.pairingVault,
                            hostLedger = services.hosts,
                            activityProvider = { context as? Activity },
                            onOpenOAuth = { openOAuth(it) },
                            oauthCallback = oauthUri,
                            onOAuthCallbackConsumed = { if (oauthUri == it) oauthUri = null },
                            onRequestPairing = { settingsSection = SettingsSection.CONNECTION.name },
                            onHostChanged = { services.selectHost(it.id) },
                            onActiveHostCleared = services::unpairCurrentHost,
                        )
                        SettingsSection.HOSTS -> HostSettings(services)
                    }
                    }
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth >= 840.dp) {
                Row(Modifier.fillMaxSize()) {
                    NavigationRail {
                        WhaleTab.entries.forEach { item ->
                            NavigationRailItem(selected = tab == item, onClick = { tabName = item.name }, icon = { WhaleTabIcon(item) }, label = { Text(stringResource(item.titleRes)) })
                        }
                    }
                    Box(Modifier.weight(1f).navigationBarsPadding()) { content() }
                }
            } else {
                CompactFrame(
                    showBottomBar = !(tab == WhaleTab.SESSIONS && conversationOpen),
                    bottomBar = {
                        NavigationBar {
                            WhaleTab.entries.forEach { item ->
                                NavigationBarItem(selected = tab == item, onClick = { tabName = item.name }, icon = { WhaleTabIcon(item) }, label = { Text(stringResource(item.titleRes)) })
                            }
                        }
                    },
                    content = content,
                )
            }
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
        bottomBar = { if (showBottomBar) bottomBar() },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) { content() }
    }
}

@Composable
private fun WhaleTabIcon(tab: WhaleTab) {
    val icon = when (tab) {
        WhaleTab.SESSIONS -> Icons.Filled.Chat
        WhaleTab.TASKS -> Icons.Filled.Checklist
        WhaleTab.SQUADS -> Icons.Filled.Groups
        WhaleTab.TEAM -> Icons.Filled.People
        WhaleTab.SETTINGS -> Icons.Filled.Settings
    }
    Icon(icon, contentDescription = null)
}

@Composable
private fun HostSettings(services: AndroidServices) {
    var rows by remember { mutableStateOf(services.hosts.hosts) }
    Column(Modifier.padding(20.dp)) {
        Text(stringResource(R.string.paired_hosts))
        rows.forEach { host ->
            androidx.compose.material3.OutlinedButton(onClick = {
                services.selectHost(host.id)
                rows = services.hosts.hosts
            }) {
                Text((if (services.hosts.activeId == host.id) "● " else "") + host.alias)
            }
        }
        if (rows.isEmpty()) Text(stringResource(R.string.no_paired_hosts))
    }
}
