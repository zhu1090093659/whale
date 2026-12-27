package dev.dsh.whale.ui.orchestration

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.SquadRun
import dev.dsh.whale.orchestration.SquadsStore
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.PageHeader
import dev.dsh.whale.ui.components.RefreshableBox
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.SegmentedTabs
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.components.plainPreview
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val TAB_SQUADS = 0
private const val TAB_MEMBERS = 1
private const val TAB_RUNS = 2
private const val TAB_AGENTS = 3

/** A search box over a handful of rows is furniture; it appears once the list outgrows a screen. */
private const val SEARCH_THRESHOLD = 8

@Composable
private fun EntityRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    meta: String,
    first: Boolean,
    last: Boolean,
    onClick: () -> Unit,
) {
    val colors = WhaleTheme.colors
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = groupedShape(first, last), color = colors.card) {
        Column {
            if (!first) RowDivider(66.dp)
            Row(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                IconTile(icon)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(meta, style = MaterialTheme.typography.labelSmall, color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(17.dp))
            }
        }
    }
}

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
    onDetailOpenChange: (Boolean) -> Unit = {},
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

    val tabTitles = listOf(stringResource(R.string.orch_squads), stringResource(R.string.orch_members), stringResource(R.string.orch_runs), stringResource(R.string.orch_member_presets))

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isWide = maxWidth >= 840.dp
        val detailCovers = navStack.isNotEmpty() && (!isWide || selectedTab == TAB_AGENTS)
        LaunchedEffect(detailCovers) { onDetailOpenChange(detailCovers) }
        Box(Modifier.fillMaxSize().background(WhaleTheme.colors.canvas).navigationBarsPadding()) {
            Column(Modifier.fillMaxSize().background(WhaleTheme.colors.canvas)) {
                PageHeader(
                    title = stringResource(R.string.orch_agents_tab_title),
                    status = state.attachedRuns.count { it.status.isRunning }.takeIf { it > 0 }?.let { running ->
                        { StatusPill(stringResource(R.string.orch_run_count_running, running), WhaleTheme.colors.running, live = true) }
                    },
                    actions = {
                        IconAction(WhaleIcons.Refresh, stringResource(R.string.orch_refresh), { refreshCurrentTab() })
                        IconAction(WhaleIcons.Compose, stringResource(R.string.orch_new_session), { showCreateSession = true })
                    },
                )
                SegmentedTabs(
                    labels = tabTitles,
                    selectedIndex = selectedTab,
                    onSelect = { index ->
                        selectedTab = index
                        wideDetailClosed = false
                    },
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).widthIn(max = 560.dp),
                )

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

            val topTarget = navStack.lastOrNull()
            if (topTarget != null && (!isWide || selectedTab == TAB_AGENTS)) {
                Box(Modifier.fillMaxSize()) {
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
        if (state.squads.size > SEARCH_THRESHOLD || query.isNotEmpty()) {
            SearchField(query, { query = it }, stringResource(R.string.orch_search_squads), stringResource(R.string.orch_clear_search), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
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
                RefreshableBox({ squadsStore.refresh() }, Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                        itemsIndexed(squads, key = { _, squad -> squad.id }) { index, squad ->
                            EntityRow(
                                icon = WhaleIcons.Team,
                                title = squad.title,
                                subtitle = squad.summary?.takeIf { it.isNotBlank() }?.let(::plainPreview),
                                meta = listOfNotNull(
                                    if (squad.memberCount == 1) stringResource(R.string.orch_member_count_one) else stringResource(R.string.orch_member_count_other, squad.memberCount),
                                    squad.leadPreset?.let { stringResource(R.string.orch_lead_lowercase_badge, it) },
                                ).joinToString(" · "),
                                first = index == 0,
                                last = index == squads.lastIndex,
                                onClick = { onOpenSquad(squad.id) },
                            )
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
        if (state.memberDirectory.size > SEARCH_THRESHOLD || query.isNotEmpty()) {
            SearchField(query, { query = it }, stringResource(R.string.orch_search_members), stringResource(R.string.orch_clear_search), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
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
            RefreshableBox({ squadsStore.refresh() }, Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                    itemsIndexed(directory, key = { _, entry -> entry.key }) { index, entry ->
                        EntityRow(
                            icon = WhaleIcons.Agent,
                            title = entry.title,
                            subtitle = listOfNotNull(
                                entry.member.preset,
                                entry.member.permission?.let { boardPermissionLabel(it) },
                                entry.member.model?.substringAfterLast('/'),
                                entry.member.reasoningEffort,
                            ).joinToString(" · ").ifEmpty { null },
                            meta = entry.squadName,
                            first = index == 0,
                            last = index == directory.lastIndex,
                            onClick = { onOpenMember(entry.squadId, entry.memberId) },
                        )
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

    val filtered = state.attachedRuns.filter { run ->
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
    val runningCount = state.attachedRuns.count { it.status.isRunning }

    Column(Modifier.fillMaxSize()) {
        if (state.runs.size > SEARCH_THRESHOLD || query.isNotEmpty()) {
            SearchField(query, { query = it }, stringResource(R.string.orch_search_runs), stringResource(R.string.orch_clear_search), Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp))
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("all" to R.string.orch_all, "running" to R.string.orch_running, "settled" to R.string.orch_settled, "failed" to R.string.orch_failed).forEach { (id, label) ->
                FilterPill(
                    selected = statusFilter == id,
                    onClick = { statusFilter = id },
                    label = { Text(if (id == "running" && runningCount > 0) stringResource(label) + " " + runningCount else stringResource(label)) },
                )
            }
            Box(Modifier.width(0.75.dp).height(20.dp).background(WhaleTheme.colors.pressed))
            listOf("squad" to R.string.orch_squad, "member" to R.string.orch_member).forEach { (id, label) ->
                FilterPill(selected = kindFilter == id, onClick = { kindFilter = if (kindFilter == id) "all" else id }, label = { Text(stringResource(label)) })
            }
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
            RefreshableBox({ squadsStore.loadRuns() }, Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
