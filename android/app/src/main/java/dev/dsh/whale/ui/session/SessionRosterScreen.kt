package dev.dsh.whale.ui.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.RosterEmpty
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterOrdering
import dev.dsh.whale.session.model.RosterRow
import dev.dsh.whale.session.model.RosterRowAction
import dev.dsh.whale.session.model.RosterRowMenu
import dev.dsh.whale.session.model.RosterRowMenuItem
import dev.dsh.whale.session.model.RosterSectionHeader
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.CreateButton
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.PageHeader
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RefreshableBox
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

private data class RenameTarget(val id: String, val currentTitle: String)
private data class ArchiveTarget(val id: String, val name: String, val isRunning: Boolean)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionRosterPane(
    sessionStore: SessionStore,
    state: SessionState,
    filter: SessionRosterFilter,
    onFilterChange: (SessionRosterFilter) -> Unit,
    highlightedSessionId: String?,
    onOpenSession: (String) -> Unit,
    onOpenCreate: (DeepLink.New?) -> Unit,
    onOpenPairing: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenInboxItem: (sessionId: String, questionKey: String?) -> Unit,
    onSessionArchived: (String) -> Unit,
    focusRowId: String? = null,
    modifier: Modifier = Modifier,
    activeHostName: String? = null,
    hostAttention: Int = 0,
    onOpenHosts: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val sessionIdCopiedMsg = stringResource(R.string.session_id_copied)
    var optionsOpen by remember { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var showArchived by remember { mutableStateOf(false) }
    var showInbox by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<RenameTarget?>(null) }
    var archiveTarget by remember { mutableStateOf<ArchiveTarget?>(null) }
    var menuNotice by remember { mutableStateOf<String?>(null) }
    var menuNoticeIsError by remember { mutableStateOf(false) }

    val snapshot = remember(state, filter) { buildRosterSnapshot(state, filter) }
    val rosterListState = rememberLazyListState()
    LaunchedEffect(focusRowId, snapshot.positions) {
        if (focusRowId != null) {
            val position = snapshot.positions[focusRowId]
            if (position != null) {
                var lazyIndex = 0
                for (group in snapshot.groups) {
                    if (group.header.title != null && group.id !in filter.collapsedSections) lazyIndex += 1
                    val rowInGroup = group.rows.indexOfFirst { it.id == focusRowId }
                    if (rowInGroup >= 0) {
                        lazyIndex += rowInGroup
                        break
                    }
                    lazyIndex += group.rows.size
                }
                if (lazyIndex < rosterListState.layoutInfo.totalItemsCount || rosterListState.layoutInfo.totalItemsCount == 0) {
                    runCatching { rosterListState.animateScrollToItem(lazyIndex) }
                }
            }
        }
    }
    val archived = remember(state.sessions) { archivedSessions(state) }

    suspend fun refreshRoster() {
        if (state.unpaired) return onOpenPairing()
        if (!state.isLive) sessionStore.reconnect("manual-refresh")
        sessionStore.refreshSessions()
        sessionStore.refreshWorkspaces()
    }

    LaunchedEffect(sessionStore, state.liveEpoch, state.isLiveAndPaired) {
        if (state.isLive && state.paired) {
            sessionStore.refreshSessions()
            sessionStore.loadWorkspaces()
        }
    }

    fun reportOutcome(text: String?, isError: Boolean = true) {
        if (text != null) {
            menuNotice = text
            menuNoticeIsError = isError
        }
    }

    val colors = WhaleTheme.colors
    if (state.unpaired && state.sessions.isEmpty()) {
        Column(modifier.fillMaxSize().background(colors.canvas)) {
            PageHeader(
                title = stringResource(R.string.session_sessions_title),
                status = { if (activeHostName != null) HostChip(activeHostName, state, hostAttention, onOpenHosts) },
            )
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                EmptyState(
                    stringResource(R.string.session_pair_host_title), stringResource(R.string.session_link_unpaired_banner),
                    icon = WhaleIcons.Host,
                )
                PrimaryButton(onClick = onOpenPairing) { ButtonLabel(stringResource(R.string.session_pair_action), WhaleIcons.Link) }
            }
        }
        return
    }
    Box(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            PageHeader(
                title = stringResource(R.string.session_sessions_title),
                status = {
                    if (activeHostName == null) LinkChip(state, onClick = onOpenConnection)
                    else HostChip(activeHostName, state, hostAttention, onOpenHosts)
                },
                actions = {
                    IconAction(WhaleIcons.Search, stringResource(R.string.session_search_sessions), { searchOpen = !searchOpen })
                    Box {
                        IconAction(
                            WhaleIcons.Options, stringResource(R.string.session_list_options), { optionsOpen = true },
                            flagged = filter.ordering == RosterOrdering.MANUAL || filter.hideBlank,
                        )
                        RosterOptionsMenu(
                            filter, optionsOpen, { optionsOpen = false }, onFilterChange,
                            onRefresh = { scope.launch { refreshRoster() } },
                        )
                    }
                },
            )
            AnimatedVisibility(searchOpen || filter.needle.isNotEmpty()) {
                SearchField(
                    value = filter.needle,
                    onValueChange = { onFilterChange(filter.copy(needle = it)) },
                    placeholder = stringResource(R.string.session_search_hint),
                    clearDescription = stringResource(R.string.session_clear_search),
                    autoFocus = filter.needle.isEmpty(),
                    onClose = { searchOpen = false },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterPill(
                    selected = !filter.runningOnly && !filter.waitingOnly && !showArchived,
                    onClick = { showArchived = false; onFilterChange(filter.copy(runningOnly = false, waitingOnly = false)) },
                    label = { Text(stringResource(R.string.session_filter_all)) },
                )
                FilterPill(
                    selected = filter.runningOnly && !showArchived,
                    onClick = { showArchived = false; onFilterChange(filter.copy(runningOnly = !filter.runningOnly, waitingOnly = false)) },
                    leadingIcon = if (snapshot.inbox.runningCount > 0) ({ StatusDot(colors.running, size = 7.dp, live = true) }) else null,
                    label = { Text(if (snapshot.inbox.runningCount > 0) stringResource(R.string.session_filter_running_count, snapshot.inbox.runningCount) else stringResource(R.string.session_filter_running)) },
                )
                FilterPill(
                    selected = filter.waitingOnly && !showArchived,
                    onClick = { showArchived = false; onFilterChange(filter.copy(waitingOnly = !filter.waitingOnly, runningOnly = false)) },
                    leadingIcon = if (snapshot.inbox.waitingCount > 0) ({ StatusDot(colors.warning, size = 7.dp) }) else null,
                    label = { Text(if (snapshot.inbox.waitingCount > 0) stringResource(R.string.session_filter_waiting_count, snapshot.inbox.waitingCount) else stringResource(R.string.session_filter_waiting)) },
                )
                if (archived.isNotEmpty()) FilterPill(
                    selected = showArchived,
                    onClick = { showArchived = !showArchived },
                    label = { Text(stringResource(R.string.session_archived_count, archived.size)) },
                )
            }

            Column(Modifier.padding(horizontal = 16.dp).padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // The empty page below already explains a dead link and offers the same way back.
                if (snapshot.empty != RosterEmpty.NotConnected || state.unpaired) LinkStatusBanner(state = state, sessionStore = sessionStore, onOpenPairing = onOpenPairing, onOpenConnection = onOpenConnection)
                state.errorMessage?.let { error ->
                    SessionBanner(
                        text = error,
                        isError = true,
                        onDismiss = { sessionStore.clearError() },
                        actionLabel = if (state.isLive) stringResource(R.string.session_refresh) else stringResource(R.string.session_reconnect),
                        onAction = {
                            scope.launch {
                                sessionStore.clearError()
                                if (state.isLive) refreshRoster() else sessionStore.reconnect("error-retry")
                            }
                        },
                    )
                }
                menuNotice?.let { SessionBanner(text = it, isError = menuNoticeIsError, onDismiss = { menuNotice = null }) }
                if (!snapshot.inbox.isEmpty) WaitingStrip(snapshot.inbox.waitingCount) { showInbox = true }
                if (canReorderRoster(filter) && snapshot.flatCount > 1) {
                    Text(stringResource(R.string.session_manual_order_hint), style = MaterialTheme.typography.labelSmall, color = colors.textFaint, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }

            RefreshableBox(
                onRefresh = { refreshRoster() },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                val emptyReason = snapshot.empty
                if (emptyReason != null && !showArchived) {
                    RosterEmptyBody(
                        reason = emptyReason,
                        linkDetail = linkDetail(state),
                        nothingWaiting = filter.waitingOnly && snapshot.inbox.waitingCount == 0,
                        onReconnect = { sessionStore.reconnect("empty-roster") },
                        onCreate = { onOpenCreate(null) },
                        onClearFilters = {
                            onFilterChange(filter.copy(needle = "", runningOnly = false, waitingOnly = false, hideBlank = false))
                        },
                    )
                } else {
                    LazyColumn(
                        state = rosterListState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 96.dp),
                    ) {
                        if (!showArchived) for (group in snapshot.groups) {
                            val title = group.header.title
                            if (group.header !is RosterSectionHeader.None && title != null) {
                                item(key = "header/${group.id}", contentType = "header") {
                                    RosterGroupHeader(title, group.totalRows, group.isOpen) { onFilterChange(filter.toggleSection(group.id)) }
                                }
                            }
                            itemsIndexed(items = group.rows, key = { _, row -> "row/${group.id}/${row.id}" }) { rowIndex, row ->
                                val position = snapshot.positions[row.id]
                                val treeParent = row.id.takeIf { it in group.parentIds }
                                val hasCollapsedParent = treeParent != null && treeParent in filter.collapsedParents
                                val menuItems = remember(state.effectiveCapabilities, state.workspaces?.pinnedSessionIDs, row.id, row.isRunning) {
                                    RosterRowMenu.items(
                                        capabilities = state.effectiveCapabilities,
                                        pinnedSessionIds = state.workspaces?.pinnedSessionIDs,
                                        sessionId = row.id,
                                        isRunning = row.isRunning,
                                    )
                                }
                                RosterRowItem(
                                    row = row,
                                    isSubagent = row.isSubagent,
                                    first = rowIndex == 0,
                                    last = rowIndex == group.rows.lastIndex,
                                    showWorkspace = group.header !is RosterSectionHeader.Workspace,
                                    menuItems = menuItems,
                                    selected = highlightedSessionId == row.id,
                                    collapsedParent = hasCollapsedParent,
                                    onToggleTree = if (treeParent != null) ({ onFilterChange(filter.toggleParent(treeParent)) }) else null,
                                    onOpen = { onOpenSession(row.id) },
                                    onRename = {
                                        renameTarget = RenameTarget(row.id, state.titles[row.id] ?: if (row.hasName) row.label else "")
                                    },
                                    onArchive = { archiveTarget = ArchiveTarget(row.id, row.label, row.agentRunning || row.connectionRunning) },
                                    onFork = {
                                        scope.launch {
                                            menuNotice = null
                                            val outcome = sessionStore.forkSession(
                                                sessionId = row.id,
                                                entry = SessionForkEntry.ROSTER_ROW,
                                                openChild = false,
                                            )
                                            when (outcome) {
                                                is SessionForkOutcome.Forked -> {
                                                    sessionStore.refreshSessions()
                                                    onOpenSession(outcome.value.id)
                                                }
                                                is SessionForkOutcome.NotForked -> reportOutcome(outcome.report)
                                            }
                                        }
                                    },
                                    onCopyId = {
                                        clipboard.setText(AnnotatedString(row.id))
                                        reportOutcome(sessionIdCopiedMsg, isError = false)
                                    },
                                    onAdminOutcome = { action ->
                                        scope.launch {
                                            menuNotice = null
                                            val outcome = when (action) {
                                                RosterRowAction.PIN -> sessionStore.pinSession(row.id)
                                                RosterRowAction.UNPIN -> sessionStore.unpinSession(row.id)
                                                else -> null
                                            }
                                            if (outcome != null) reportOutcome(outcome.report)
                                        }
                                    },
                                    reorder = if (canReorderRoster(filter) && position != null) {
                                        val current = position
                                        RosterReorderHandles(
                                            canMoveUp = current > 0,
                                            canMoveDown = current < snapshot.displayedIds.lastIndex,
                                            onMoveUp = {
                                                onFilterChange(
                                                    filter.copy(
                                                        manualOrder = moveRosterRow(filter.manualOrder, snapshot.displayedIds, current, current - 1),
                                                    ),
                                                )
                                            },
                                            onMoveDown = {
                                                onFilterChange(
                                                    filter.copy(
                                                        manualOrder = moveRosterRow(filter.manualOrder, snapshot.displayedIds, current, current + 1),
                                                    ),
                                                )
                                            },
                                        )
                                    } else null,
                                )
                                LaunchedEffect(row.id, position) {
                                    if (position != null) sessionStore.pageTitles(snapshot.displayedIds, appearedAt = position)
                                }
                            }
                        }
                        if (showArchived) itemsIndexed(items = archived, key = { _, session -> "archived/${session.id}" }) { index, session ->
                            Surface(onClick = { onOpenSession(session.id) }, modifier = Modifier.fillMaxWidth(), shape = groupedShape(index == 0, index == archived.lastIndex), color = colors.card) {
                                Column {
                                    if (index > 0) RowDivider()
                                    ListRow(
                                        title = Roster.label(session, state.titles),
                                        subtitle = relativeTimeText(session.updatedAt),
                                        trailing = {
                                            QuietButton(onClick = { scope.launch { reportOutcome(sessionStore.unarchiveSession(session.id).report) } }) { Text(stringResource(R.string.session_unarchive)) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (snapshot.empty != RosterEmpty.NoSessions && state.sessions.any { !it.isSubagent && it.archived != true } && !showArchived) {
            CreateButton(stringResource(R.string.session_new_session), WhaleIcons.Compose, { onOpenCreate(null) }, Modifier.align(Alignment.BottomEnd).padding(16.dp))
        }
    }

    renameTarget?.let { target ->
        RenameSessionDialog(
            sessionId = target.id,
            currentTitle = target.currentTitle,
            sessionStore = sessionStore,
            onDismiss = { renameTarget = null },
        )
    }
    archiveTarget?.let { target ->
        ArchiveSessionDialog(
            sessionId = target.id,
            name = target.name,
            isRunning = target.isRunning,
            sessionStore = sessionStore,
            onArchived = { onSessionArchived(target.id) },
            onDismiss = { archiveTarget = null },
        )
    }
    if (showInbox) {
        PendingInboxSheet(
            state = state,
            onOpenItem = { sessionId, questionKey -> onOpenInboxItem(sessionId, questionKey) },
            onDismiss = { showInbox = false },
        )
    }
}

private class RosterReorderHandles(
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
    val onMoveUp: () -> Unit,
    val onMoveDown: () -> Unit,
)

@Composable
private fun RosterOptionsMenu(filter: SessionRosterFilter, expanded: Boolean, onDismiss: () -> Unit, onFilterChange: (SessionRosterFilter) -> Unit, onRefresh: () -> Unit) {
    WhaleMenu(expanded = expanded, onDismissRequest = onDismiss) {
        MenuCaption(stringResource(R.string.session_group_caption))
        listOf(
            RosterGrouping.SINGLE to R.string.session_group_single,
            RosterGrouping.WORKSPACE to R.string.session_group_workspace_menu,
            RosterGrouping.WORKSPACE_TREE to R.string.session_group_tree_menu,
        ).forEach { (grouping, title) ->
            WhaleMenuItem(stringResource(title), { onDismiss(); onFilterChange(filter.copy(grouping = grouping)) }, checked = filter.grouping == grouping)
        }
        MenuDivider()
        MenuCaption(stringResource(R.string.session_sort_caption))
        WhaleMenuItem(stringResource(R.string.session_sort_recent_first), { onDismiss(); onFilterChange(filter.copy(ordering = RosterOrdering.RECENT)) }, checked = filter.ordering == RosterOrdering.RECENT)
        WhaleMenuItem(
            stringResource(R.string.session_sort_manual_order),
            { onDismiss(); onFilterChange(filter.copy(ordering = RosterOrdering.MANUAL, grouping = RosterGrouping.SINGLE)) },
            checked = filter.ordering == RosterOrdering.MANUAL,
        )
        MenuDivider()
        MenuCaption(stringResource(R.string.session_show_caption))
        WhaleMenuItem(stringResource(R.string.session_hide_subagent), { onFilterChange(filter.copy(hideSubagent = !filter.hideSubagent)) }, checked = filter.hideSubagent)
        WhaleMenuItem(stringResource(R.string.session_hide_blank), { onFilterChange(filter.copy(hideBlank = !filter.hideBlank)) }, checked = filter.hideBlank)
        MenuDivider()
        WhaleMenuItem(stringResource(R.string.session_refresh_sessions_cd), { onDismiss(); onRefresh() }, icon = WhaleIcons.Refresh)
    }
}

@Composable
private fun WaitingStrip(count: Int, onClick: () -> Unit) {
    val colors = WhaleTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.soft(colors.warning)).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 46.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(WhaleIcons.Waiting, contentDescription = null, tint = colors.warning, modifier = Modifier.size(18.dp))
        Text(
            if (count == 1) stringResource(R.string.session_inbox_waiting_one) else stringResource(R.string.session_inbox_waiting_many, count),
            style = MaterialTheme.typography.labelLarge, color = colors.text, modifier = Modifier.weight(1f),
        )
        Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(17.dp))
    }
}

@Composable
private fun RosterGroupHeader(title: String, count: Int, open: Boolean, onToggle: () -> Unit) {
    val colors = WhaleTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onToggle).heightIn(min = 38.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(WhaleIcons.Folder, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(15.dp))
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = colors.textFaint)
        }
        FoldChevron(open = open, contentDescription = stringResource(if (open) R.string.session_collapse_group else R.string.session_expand_group))
    }
}

@Composable
private fun RosterEmptyBody(reason: RosterEmpty, linkDetail: String?, nothingWaiting: Boolean, onReconnect: () -> Unit, onCreate: () -> Unit, onClearFilters: () -> Unit) {
    // Scrollable so pull-to-refresh still answers on an empty page.
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        when (reason) {
            RosterEmpty.NotConnected -> {
                EmptyState(stringResource(R.string.session_empty_not_connected_title), linkDetail ?: stringResource(R.string.session_empty_not_connected_detail), icon = WhaleIcons.Offline)
                SecondaryButton(onClick = onReconnect) { ButtonLabel(stringResource(R.string.session_reconnect), WhaleIcons.Refresh) }
            }
            RosterEmpty.Listing -> {
                CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.5.dp)
                Text(stringResource(R.string.session_listing_sessions), style = MaterialTheme.typography.bodyMedium, color = WhaleTheme.colors.textMuted, modifier = Modifier.padding(top = 14.dp))
            }
            RosterEmpty.NoSessions -> {
                EmptyState(stringResource(R.string.session_empty_no_sessions_title), stringResource(R.string.session_empty_no_sessions_detail), icon = WhaleIcons.Sessions)
                PrimaryButton(onClick = onCreate) { ButtonLabel(stringResource(R.string.session_new_session), WhaleIcons.Compose) }
            }
            RosterEmpty.NoMatches -> {
                EmptyState(
                    title = stringResource(if (nothingWaiting) R.string.session_empty_nothing_waiting_title else R.string.session_empty_no_matches_title),
                    detail = stringResource(R.string.session_empty_no_matches_detail),
                    icon = if (nothingWaiting) WhaleIcons.Check else WhaleIcons.Search,
                )
                SecondaryButton(onClick = onClearFilters) { Text(stringResource(R.string.session_clear_filters)) }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RosterRowItem(
    row: RosterRow,
    isSubagent: Boolean,
    first: Boolean,
    last: Boolean,
    showWorkspace: Boolean,
    menuItems: List<RosterRowMenuItem>,
    selected: Boolean,
    collapsedParent: Boolean,
    onToggleTree: (() -> Unit)?,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onFork: () -> Unit,
    onCopyId: () -> Unit,
    onAdminOutcome: (RosterRowAction) -> Unit,
    reorder: RosterReorderHandles?,
) {
    val colors = WhaleTheme.colors
    var menuOpen by remember { mutableStateOf(false) }
    val shape = groupedShape(first, last)
    val hue = when { row.waitingOnYou -> colors.warning; row.isRunning -> colors.running; else -> null }
    Column(
        Modifier.fillMaxWidth().clip(shape).background(if (selected) colors.accentSoft else colors.card)
            .combinedClickable(onLongClickLabel = stringResource(R.string.session_actions_cd), onLongClick = { menuOpen = true }, onClick = onOpen),
    ) {
        if (!first) RowDivider(64.dp + (row.depth * 16).dp)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(start = 14.dp + (row.depth * 16).dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                IconTile(when { row.waitingOnYou -> WhaleIcons.Waiting; isSubagent -> WhaleIcons.Agent; else -> WhaleIcons.Session }, hue = hue)
                if (row.isRunning) StatusDot(colors.running, Modifier.align(Alignment.BottomEnd), live = true, size = 9.dp)
            }
            Spacer(Modifier.width(13.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(text = row.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = if (row.hasName) colors.text else colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (row.waitingOnYou) {
                        Text(stringResource(R.string.session_needs_answer), style = MaterialTheme.typography.labelSmall, color = colors.warning)
                    } else if (row.runningWord != null) {
                        Text(
                            stringResource(if (row.runningWord == "running a subagent") R.string.session_running_a_subagent else R.string.session_running),
                            style = MaterialTheme.typography.labelSmall, color = colors.running,
                        )
                    }
                    val workspace = row.workspaceShort?.takeIf { showWorkspace && it.isNotBlank() && it != row.label }
                    listOfNotNull(relativeTimeText(row.updatedAt), workspace).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { RowMetaText(it) }
                }
            }
            if (onToggleTree != null) {
                IconAction(
                    if (collapsedParent) WhaleIcons.Forward else WhaleIcons.Down,
                    stringResource(if (collapsedParent) R.string.session_expand_child_sessions else R.string.session_collapse_child_sessions),
                    onToggleTree, size = 34.dp, iconSize = 17.dp, tint = colors.textMuted,
                )
            }
            if (reorder != null) {
                IconAction(WhaleIcons.Up, stringResource(R.string.session_move_session_up), reorder.onMoveUp, enabled = reorder.canMoveUp, size = 34.dp, iconSize = 18.dp, tint = colors.textMuted)
                IconAction(WhaleIcons.Down, stringResource(R.string.session_move_session_down), reorder.onMoveDown, enabled = reorder.canMoveDown, size = 34.dp, iconSize = 18.dp, tint = colors.textMuted)
            }
            Box {
                IconAction(WhaleIcons.More, stringResource(R.string.session_actions_cd), { menuOpen = true }, size = 38.dp, iconSize = 18.dp, tint = colors.textFaint)
                WhaleMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    menuItems.forEach { item ->
                        val danger = item.action == RosterRowAction.ARCHIVE
                        if (danger) MenuDivider()
                        WhaleMenuItem(
                            label = rosterActionTitle(item.title),
                            icon = when (item.action) {
                                RosterRowAction.PIN -> WhaleIcons.Pin
                                RosterRowAction.UNPIN -> WhaleIcons.Unpin
                                RosterRowAction.RENAME -> WhaleIcons.Edit
                                RosterRowAction.FORK -> WhaleIcons.Fork
                                RosterRowAction.ARCHIVE -> WhaleIcons.Archive
                                RosterRowAction.COPY_SESSION_ID -> WhaleIcons.Copy
                            },
                            danger = danger,
                            onClick = {
                                menuOpen = false
                                when (item.action) {
                                    RosterRowAction.PIN, RosterRowAction.UNPIN -> onAdminOutcome(item.action)
                                    RosterRowAction.RENAME -> onRename()
                                    RosterRowAction.FORK -> onFork()
                                    RosterRowAction.ARCHIVE -> onArchive()
                                    RosterRowAction.COPY_SESSION_ID -> onCopyId()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
