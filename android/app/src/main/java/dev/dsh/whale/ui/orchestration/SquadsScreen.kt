@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.SquadRun
import dev.dsh.whale.orchestration.SquadsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val TAB_SQUADS = 0
private const val TAB_MEMBERS = 1
private const val TAB_RUNS = 2
private const val TAB_AGENTS = 3

private sealed interface SquadsNavTarget {
    data class SquadTarget(val squadId: String) : SquadsNavTarget
    data class MemberTarget(val squadId: String, val memberId: String) : SquadsNavTarget
}

@Composable
fun SquadsRoute(
    squadsStore: SquadsStore,
    agentDirectory: AgentDirectoryStore,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    isTabActive: Boolean = true,
) {
    val state by squadsStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var selectedTab by rememberSaveable { mutableStateOf(TAB_SQUADS) }
    var navStack by remember { mutableStateOf<List<SquadsNavTarget>>(emptyList()) }
    var showCreateSession by remember { mutableStateOf(false) }
    var wideDetailClosed by remember { mutableStateOf(false) }

    LaunchedEffect(squadsStore, agentDirectory, scope) {
        try {
            squadsStore.start(scope)
            squadsStore.refresh()
            agentDirectory.loadPresets()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Stores publish read failures into their state flows.
        }
    }

    fun refreshCurrentTab() {
        scope.launch {
            try {
                if (selectedTab == TAB_AGENTS) {
                    agentDirectory.loadPresets(force = true)
                    squadsStore.loadList()
                } else {
                    squadsStore.refresh()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Stores publish errorMessage.
            }
        }
    }

    fun pushTarget(target: SquadsNavTarget) {
        if (navStack.lastOrNull() == target) return
        wideDetailClosed = false
        navStack = navStack + target
    }

    fun openSquad(squadId: String) {
        pushTarget(SquadsNavTarget.SquadTarget(squadId))
    }

    fun openMember(squadId: String, memberId: String) {
        pushTarget(SquadsNavTarget.MemberTarget(squadId, memberId))
    }

    BackHandler(enabled = isTabActive && navStack.isNotEmpty()) {
        navStack = navStack.dropLast(1)
    }

    val tabTitles = listOf(stringResource(R.string.orch_squads), stringResource(R.string.orch_members), stringResource(R.string.orch_runs), stringResource(R.string.orch_agents))
    val refreshing = when (selectedTab) {
        TAB_AGENTS -> false
        TAB_RUNS -> state.loading || state.loadingRuns
        else -> state.loading || state.loadingList
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isWide = maxWidth >= 840.dp
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.orch_squads_agents_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { refreshCurrentTab() },
                            enabled = !refreshing,
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.orch_refresh))
                        }
                        IconButton(onClick = { showCreateSession = true }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.orch_new_session))
                        }
                    },
                )
            },
        ) { innerPadding ->
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                color = MaterialTheme.colorScheme.background,
            ) {
                Column(Modifier.fillMaxSize()) {
                    TabRow(
                        selectedTabIndex = selectedTab,
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        tabTitles.forEachIndexed { index, title ->
                            Tab(
                                selected = selectedTab == index,
                                onClick = {
                                    selectedTab = index
                                    wideDetailClosed = false
                                },
                                text = { Text(title, maxLines = 1) },
                            )
                        }
                    }

                    if (selectedTab == TAB_AGENTS) {
                        AgentDirectoryContent(
                            agentDirectory = agentDirectory,
                            onOpenSession = onOpenSession,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            squads = state.squads,
                            onOpenMember = { sid, mid -> openMember(sid, mid) },
                            backEnabled = isTabActive && navStack.isEmpty(),
                        )
                    } else if (isWide) {
                        Row(Modifier.weight(1f).fillMaxWidth()) {
                            Box(
                                modifier = Modifier
                                    .width(380.dp)
                                    .fillMaxHeight(),
                            ) {
                                when (selectedTab) {
                                    TAB_SQUADS -> SquadsListPane(
                                        squadsStore = squadsStore,
                                        onOpenSquad = { openSquad(it) },
                                    )
                                    TAB_MEMBERS -> MembersListPane(
                                        squadsStore = squadsStore,
                                        onOpenMember = { sid, mid -> openMember(sid, mid) },
                                    )
                                    else -> RunsListPane(
                                        squadsStore = squadsStore,
                                        onOpenSession = onOpenSession,
                                        onOpenSquad = { openSquad(it) },
                                        onOpenMember = { sid, mid -> openMember(sid, mid) },
                                    )
                                }
                            }
                            VerticalRule(Modifier.fillMaxHeight())
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            ) {
                                val current = navStack.lastOrNull()
                                when {
                                    current is SquadsNavTarget.SquadTarget -> {
                                        SquadDetailContent(
                                            squadsStore = squadsStore,
                                            agentDirectory = agentDirectory,
                                            squadId = current.squadId,
                                            onOpenSession = onOpenSession,
                                            onOpenMember = { sid, mid -> openMember(sid, mid) },
                                            modifier = Modifier.fillMaxSize(),
                                            onClose = {
                                                navStack = emptyList()
                                                wideDetailClosed = true
                                            },
                                            closeShowsBackArrow = false,
                                            onOpenSquad = { openSquad(it) },
                                        )
                                    }
                                    current is SquadsNavTarget.MemberTarget -> {
                                        MemberDetailContent(
                                            squadsStore = squadsStore,
                                            agentDirectory = agentDirectory,
                                            squadId = current.squadId,
                                            memberId = current.memberId,
                                            onOpenSession = onOpenSession,
                                            onOpenSquad = { openSquad(it) },
                                            modifier = Modifier.fillMaxSize(),
                                            onClose = {
                                                navStack = emptyList()
                                                wideDetailClosed = true
                                            },
                                            closeShowsBackArrow = false,
                                        )
                                    }
                                    !wideDetailClosed && selectedTab == TAB_SQUADS && state.squads.isNotEmpty() -> {
                                        SquadDetailContent(
                                            squadsStore = squadsStore,
                                            agentDirectory = agentDirectory,
                                            squadId = state.squads.first().id,
                                            onOpenSession = onOpenSession,
                                            onOpenMember = { sid, mid -> openMember(sid, mid) },
                                            modifier = Modifier.fillMaxSize(),
                                            onClose = { wideDetailClosed = true },
                                            closeShowsBackArrow = false,
                                            onOpenSquad = { openSquad(it) },
                                        )
                                    }
                                    !wideDetailClosed && selectedTab == TAB_MEMBERS && state.memberDirectory.isNotEmpty() -> {
                                        val first = state.memberDirectory.first()
                                        MemberDetailContent(
                                            squadsStore = squadsStore,
                                            agentDirectory = agentDirectory,
                                            squadId = first.squadId,
                                            memberId = first.memberId,
                                            onOpenSession = onOpenSession,
                                            onOpenSquad = { openSquad(it) },
                                            modifier = Modifier.fillMaxSize(),
                                            onClose = { wideDetailClosed = true },
                                            closeShowsBackArrow = false,
                                        )
                                    }
                                    else -> {
                                        Column(
                                            modifier = Modifier.fillMaxSize(),
                                            verticalArrangement = Arrangement.Center,
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                        ) {
                                            val placeholderTitle = when (selectedTab) {
                                                TAB_MEMBERS -> stringResource(R.string.orch_select_member)
                                                TAB_RUNS -> stringResource(R.string.orch_inspect_run_target)
                                                else -> stringResource(R.string.orch_select_squad)
                                            }
                                            val placeholderDetail = when (selectedTab) {
                                                TAB_RUNS -> stringResource(R.string.orch_inspect_run_detail)
                                                else -> stringResource(R.string.orch_pick_item_detail)
                                            }
                                            EmptyStateWithAction(
                                                title = placeholderTitle,
                                                detail = placeholderDetail,
                                                actionLabel = stringResource(R.string.orch_new_session),
                                                onAction = { showCreateSession = true },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (selectedTab) {
                                TAB_SQUADS -> SquadsListPane(
                                    squadsStore = squadsStore,
                                    onOpenSquad = { openSquad(it) },
                                )
                                TAB_MEMBERS -> MembersListPane(
                                    squadsStore = squadsStore,
                                    onOpenMember = { sid, mid -> openMember(sid, mid) },
                                )
                                else -> RunsListPane(
                                    squadsStore = squadsStore,
                                    onOpenSession = onOpenSession,
                                    onOpenSquad = { openSquad(it) },
                                    onOpenMember = { sid, mid -> openMember(sid, mid) },
                                )
                            }
                        }
                    }
                }
            }
        }

            val topTarget = navStack.lastOrNull()
            if (topTarget != null && (!isWide || selectedTab == TAB_AGENTS)) {
                Box(Modifier.fillMaxSize().statusBarsPadding()) {
                    when (topTarget) {
                        is SquadsNavTarget.SquadTarget -> {
                            SquadDetailContent(
                                squadsStore = squadsStore,
                                agentDirectory = agentDirectory,
                                squadId = topTarget.squadId,
                                onOpenSession = onOpenSession,
                                onOpenMember = { sid, mid -> openMember(sid, mid) },
                                modifier = Modifier.fillMaxSize(),
                                onClose = { navStack = navStack.dropLast(1) },
                                closeShowsBackArrow = true,
                                onOpenSquad = { openSquad(it) },
                            )
                        }
                        is SquadsNavTarget.MemberTarget -> {
                            MemberDetailContent(
                                squadsStore = squadsStore,
                                agentDirectory = agentDirectory,
                                squadId = topTarget.squadId,
                                memberId = topTarget.memberId,
                                onOpenSession = onOpenSession,
                                onOpenSquad = { openSquad(it) },
                                modifier = Modifier.fillMaxSize(),
                                onClose = { navStack = navStack.dropLast(1) },
                                closeShowsBackArrow = true,
                            )
                        }
                    }
                }
            }
    }

    if (showCreateSession) {
        CreateSessionSheet(
            agentDirectory = agentDirectory,
            initialPresetId = null,
            onDismiss = { showCreateSession = false },
            onOpenSession = onOpenSession,
        )
    }
}

@Composable
private fun SquadsListPane(
    squadsStore: SquadsStore,
    onOpenSquad: (String) -> Unit,
) {
    val state by squadsStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }

    fun reload() {
        scope.launch {
            try {
                squadsStore.refresh()
                if (squadsStore.isCapable) squadsStore.loadList()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Store publishes errorMessage.
            }
        }
    }

    val squads = state.squads.filter { squad ->
        val needle = query.trim()
        needle.isEmpty() ||
            squad.title.contains(needle, ignoreCase = true) ||
            squad.summary.orEmpty().contains(needle, ignoreCase = true) ||
            squad.id.contains(needle, ignoreCase = true)
    }
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.orch_search_squads)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (state.squads.isNotEmpty()) stringResource(R.string.orch_squads_count, state.squads.size) else stringResource(R.string.orch_squads),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (state.loadingList) {
                    BusyLabel(stringResource(R.string.orch_reading_squads_list))
                } else {
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                squadsStore.loadList()
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // Store publishes errorMessage.
                            }
                        }
                    }) { Text(stringResource(R.string.orch_reload_squads_list)) }
                }
            }
        }
        if (state.errorMessage != null && state.squads.isNotEmpty()) {
            HostErrorBanner(
                text = state.errorMessage!!,
                hostCode = state.lastHostFailure?.code,
                onDismiss = { squadsStore.clearError() },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        when {
            squads.isNotEmpty() -> {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(squads, key = { it.id }) { squad ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = { onOpenSquad(squad.id) }),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = squad.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        MetaBadge(
                                            if (squad.memberCount == 1) stringResource(R.string.orch_member_count_one) else stringResource(R.string.orch_member_count_other, squad.memberCount),
                                        )
                                        squad.leadPreset?.let { MetaBadge(stringResource(R.string.orch_lead_lowercase_badge, it)) }
                                    }
                                    squad.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                                        Text(
                                            text = summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
            query.isNotBlank() && state.squads.isNotEmpty() -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_no_matching_squads),
                    detail = stringResource(R.string.orch_no_matching_squads_detail, query),
                    actionLabel = stringResource(R.string.orch_clear_search),
                    onAction = { query = "" },
                )
            }
            state.availability.isUnavailable || !squadsStore.isCapable && !state.loading && state.squads.isEmpty() && state.errorMessage == null -> {
                val code = state.availability.reasonOrNull
                val noChannel = !squadsStore.isCapable ||
                    code == ProtocolV1.Capability.SQUADS ||
                    code == ProtocolV1.Code.UNKNOWN_METHOD
                EmptyStateWithAction(
                    title = stringResource(if (noChannel) R.string.orch_no_squad_channel_title else R.string.orch_squads_unreachable_title),
                    detail = if (noChannel) {
                        stringResource(R.string.orch_no_squads_channel_detail, ProtocolV1.Capability.SQUADS)
                    } else {
                        stringResource(R.string.orch_squads_unreachable_detail, ProtocolV1.Capability.SQUADS, code ?: "unavailable")
                    },
                    actionLabel = stringResource(R.string.orch_try_again),
                    onAction = { reload() },
                )
            }
            state.loading || state.loadingList -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    Text(stringResource(R.string.orch_reading_squads_full), style = MaterialTheme.typography.bodyMedium)
                }
            }
            state.errorMessage != null -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_squads_read_failed),
                    detail = state.errorMessage!!,
                    actionLabel = stringResource(R.string.orch_try_again),
                    onAction = { reload() },
                )
            }
            else -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_no_squads_title),
                    detail = stringResource(R.string.orch_no_squads_detail),
                    actionLabel = stringResource(R.string.orch_reload_squads),
                    onAction = { reload() },
                )
            }
        }
    }
}

@Composable
private fun MembersListPane(
    squadsStore: SquadsStore,
    onOpenMember: (String, String) -> Unit,
) {
    val state by squadsStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    val directory = state.memberDirectory.filter { entry ->
        val needle = query.trim()
        needle.isEmpty() ||
            entry.title.contains(needle, ignoreCase = true) ||
            entry.squadName.contains(needle, ignoreCase = true) ||
            entry.member.preset.orEmpty().contains(needle, ignoreCase = true) ||
            entry.member.model.orEmpty().contains(needle, ignoreCase = true)
    }
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.orch_search_members)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.orch_member_directory_count, state.memberDirectory.size),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        scope.launch {
                            try {
                                squadsStore.loadList()
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // Store publishes errorMessage.
                            }
                        }
                    },
                    enabled = !state.loadingList,
                ) {
                    Text(stringResource(if (state.loadingList) R.string.orch_loading else R.string.orch_reload))
                }
            }
        }
        state.errorMessage?.let { error ->
            if (state.squads.isNotEmpty()) {
                HostErrorBanner(
                    text = error,
                    hostCode = state.lastHostFailure?.code,
                    onDismiss = { squadsStore.clearError() },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
        if (directory.isEmpty()) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            ) {
                when {
                    state.loading && state.squads.isEmpty() -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_reading_members),
                            detail = stringResource(R.string.orch_reading_members_detail),
                        )
                    }
                    state.errorMessage != null && state.squads.isEmpty() -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_members_read_failed),
                            detail = state.errorMessage!!,
                            actionLabel = stringResource(R.string.orch_reload_members),
                            onAction = {
                                scope.launch {
                                    try {
                                        squadsStore.loadList()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Store publishes errorMessage.
                                    }
                                }
                            },
                        )
                    }
                    state.memberDirectory.isNotEmpty() && query.isNotBlank() -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_no_matching_members),
                            detail = stringResource(R.string.orch_no_matching_members_detail, query),
                            actionLabel = stringResource(R.string.orch_clear_search),
                            onAction = { query = "" },
                        )
                    }
                    else -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_no_members_loaded),
                            detail = stringResource(R.string.orch_no_members_loaded_detail),
                            actionLabel = stringResource(R.string.orch_reload_squads_list),
                            onAction = {
                                scope.launch {
                                    try {
                                        squadsStore.loadList()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Store publishes errorMessage.
                                    }
                                }
                            },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(directory, key = { it.key }) { entry ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = { onOpenMember(entry.squadId, entry.memberId) }),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = entry.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    Icons.Default.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                MetaBadge(entry.squadName, emphasized = true)
                                entry.member.preset?.let { MetaBadge(it) }
                            }
                            val bits = listOfNotNull(
                                entry.member.permission?.let { BoardRules.permissionName(it) },
                                entry.member.model,
                                entry.member.reasoningEffort,
                            )
                            if (bits.isNotEmpty()) {
                                Text(
                                    text = bits.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RunsListPane(
    squadsStore: SquadsStore,
    onOpenSession: (String) -> Unit,
    onOpenSquad: (String) -> Unit,
    onOpenMember: (String, String) -> Unit,
) {
    val state by squadsStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var statusFilter by rememberSaveable { mutableStateOf("all") }
    var kindFilter by rememberSaveable { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var selectedRun by remember { mutableStateOf<SquadRun?>(null) }

    val filtered = state.runs.filter { run ->
        val statusOk = when (statusFilter) {
            "running" -> run.status.isRunning
            "settled" -> run.status.wireValue == "settled"
            "failed" -> run.status.wireValue == "failed"
            else -> true
        }
        val kindOk = when (kindFilter) {
            "squad" -> run.kind.wire == "squad"
            "member" -> run.kind.wire == "member"
            else -> true
        }
        val squadName = state.squad(run.squadId)?.title ?: run.squadId
        val memberName = run.memberId?.let { mid -> state.member(run.squadId, mid)?.title ?: mid }.orEmpty()
        val needle = query.trim()
        val queryOk = needle.isEmpty() ||
            squadName.contains(needle, ignoreCase = true) ||
            memberName.contains(needle, ignoreCase = true) ||
            run.sessionId.orEmpty().contains(needle, ignoreCase = true) ||
            run.failure.orEmpty().contains(needle, ignoreCase = true)
        statusOk && kindOk && queryOk
    }.sortedByDescending { it.createdAt }
    val runningCount = state.runs.count { it.status.isRunning }

    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.orch_search_runs)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("all" to stringResource(R.string.orch_all), "running" to stringResource(R.string.orch_running), "settled" to stringResource(R.string.orch_settled), "failed" to stringResource(R.string.orch_failed)).forEach { (id, label) ->
                    FilterChip(
                        selected = statusFilter == id,
                        onClick = { statusFilter = id },
                        label = { Text(label) },
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("all" to stringResource(R.string.orch_all_kinds), "squad" to stringResource(R.string.orch_squad_runs_filter), "member" to stringResource(R.string.orch_member_runs_filter)).forEach { (id, label) ->
                    FilterChip(
                        selected = kindFilter == id,
                        onClick = { kindFilter = id },
                        label = { Text(label) },
                    )
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            try {
                                squadsStore.loadRuns()
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // Store publishes errorMessage.
                            }
                        }
                    },
                    enabled = !state.loadingRuns,
                ) {
                    Text(if (state.loadingRuns) stringResource(R.string.orch_loading) else stringResource(R.string.orch_reload_runs))
                }
            }
            Text(
                text = stringResource(R.string.orch_runs_summary, state.runs.size, runningCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.errorMessage?.let { error ->
            HostErrorBanner(
                text = error,
                hostCode = state.lastHostFailure?.code,
                onDismiss = { squadsStore.clearError() },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (filtered.isEmpty()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when {
                    state.loadingRuns && state.runs.isEmpty() -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_reading_runs),
                            detail = stringResource(R.string.orch_reading_runs_detail),
                        )
                    }
                    state.runs.isNotEmpty() -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_no_matching_runs),
                            detail = stringResource(R.string.orch_no_matching_runs_detail),
                            actionLabel = stringResource(R.string.orch_clear_filters),
                            onAction = {
                                statusFilter = "all"
                                kindFilter = "all"
                                query = ""
                            },
                        )
                    }
                    else -> {
                        EmptyStateWithAction(
                            title = stringResource(R.string.orch_no_runs_recorded),
                            detail = stringResource(R.string.orch_no_runs_detail),
                            actionLabel = stringResource(R.string.orch_reload_runs),
                            onAction = {
                                scope.launch {
                                    try {
                                        squadsStore.loadRuns()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Store publishes errorMessage.
                                    }
                                }
                            },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.id }) { run ->
                    SquadRunCard(
                        run = run,
                        squadName = state.squad(run.squadId)?.title ?: run.squadId,
                        memberName = run.memberId?.let { mid -> state.member(run.squadId, mid)?.title ?: mid },
                        onOpenSession = onOpenSession,
                        onOpenDetail = { selectedRun = run },
                    )
                }
            }
        }
    }

    selectedRun?.let { run ->
        val squadTitle = state.squad(run.squadId)?.title ?: run.squadId
        val memberTitle = run.memberId?.let { mid -> state.member(run.squadId, mid)?.title ?: mid }
        SquadRunDetailSheet(
            run = run,
            squadTitle = squadTitle,
            memberTitle = memberTitle,
            onOpenSession = onOpenSession,
            onDismiss = { selectedRun = null },
            onOpenSquad = onOpenSquad,
            onOpenMember = onOpenMember,
        )
    }
}
