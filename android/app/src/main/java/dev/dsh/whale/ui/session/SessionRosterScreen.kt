package dev.dsh.whale.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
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
import dev.dsh.whale.ui.components.EmptyState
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
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val sessionIdCopiedMsg = stringResource(R.string.session_id_copied)
    var groupMenu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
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

    LaunchedEffect(state.isLive, state.paired) {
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

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.session_sessions_title), fontWeight = FontWeight.SemiBold) },
            actions = {
                IconButton(
                    onClick = {
                        scope.launch {
                            if (!state.isLive) sessionStore.reconnect("manual-refresh")
                            sessionStore.refreshSessions()
                        }
                    },
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.session_refresh_sessions_cd))
                }
                IconButton(onClick = { onOpenCreate(null) }) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.session_new_session))
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        Column(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LinkStatusBanner(
                state = state,
                sessionStore = sessionStore,
                onOpenPairing = onOpenPairing,
                onOpenConnection = onOpenConnection,
            )
            state.errorMessage?.let { error ->
                SessionBanner(
                    text = error,
                    isError = true,
                    onDismiss = { sessionStore.clearError() },
                    actionLabel = if (state.isLive) stringResource(R.string.session_refresh) else stringResource(R.string.session_reconnect),
                    onAction = {
                        scope.launch {
                            sessionStore.clearError()
                            if (state.isLive) sessionStore.refreshSessions() else sessionStore.reconnect("error-retry")
                        }
                    },
                )
            }
            if (menuNotice != null) {
                SessionBanner(
                    text = menuNotice!!,
                    isError = menuNoticeIsError,
                    onDismiss = { menuNotice = null },
                )
            }

            OutlinedTextField(
                value = filter.needle,
                onValueChange = { onFilterChange(filter.copy(needle = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                ),
                placeholder = { Text(stringResource(R.string.session_search_hint), style = MaterialTheme.typography.bodyMedium) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
                trailingIcon = {
                    if (filter.needle.isNotEmpty()) {
                        IconButton(onClick = { onFilterChange(filter.copy(needle = "")) }) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_clear_search), modifier = Modifier.size(18.dp))
                        }
                    }
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = filter.runningOnly,
                    onClick = { onFilterChange(filter.copy(runningOnly = !filter.runningOnly, waitingOnly = false)) },
                    label = { Text(if (snapshot.inbox.runningCount > 0) stringResource(R.string.session_filter_running_count, snapshot.inbox.runningCount) else stringResource(R.string.session_filter_running)) },
                )
                FilterChip(
                    selected = filter.waitingOnly,
                    onClick = { onFilterChange(filter.copy(waitingOnly = !filter.waitingOnly, runningOnly = false)) },
                    label = { Text(if (snapshot.inbox.waitingCount > 0) stringResource(R.string.session_filter_waiting_count, snapshot.inbox.waitingCount) else stringResource(R.string.session_filter_waiting)) },
                )
                Box {
                    FilterChip(
                        selected = filter.grouping != RosterGrouping.SINGLE,
                        onClick = { groupMenu = true },
                        label = {
                            Text(
                                when (filter.grouping) {
                                    RosterGrouping.SINGLE -> stringResource(R.string.session_group_single)
                                    RosterGrouping.WORKSPACE -> stringResource(R.string.session_group_workspace)
                                    RosterGrouping.WORKSPACE_TREE -> stringResource(R.string.session_group_tree)
                                },
                            )
                        },
                        trailingIcon = { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    )
                    DropdownMenu(expanded = groupMenu, onDismissRequest = { groupMenu = false }) {
                        listOf(
                            RosterGrouping.SINGLE to stringResource(R.string.session_group_single),
                            RosterGrouping.WORKSPACE to stringResource(R.string.session_group_workspace_menu),
                            RosterGrouping.WORKSPACE_TREE to stringResource(R.string.session_group_tree_menu),
                        ).forEach { (grouping, title) ->
                            DropdownMenuItem(
                                text = { Text(title) },
                                onClick = {
                                    groupMenu = false
                                    onFilterChange(filter.copy(grouping = grouping))
                                },
                                trailingIcon = if (filter.grouping == grouping) ({
                                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                }) else null,
                            )
                        }
                    }
                }
                Box {
                    FilterChip(
                        selected = filter.ordering == RosterOrdering.MANUAL || filter.hideBlank || filter.hideSubagent,
                        onClick = { sortMenu = true },
                        label = { Text(if (filter.ordering == RosterOrdering.MANUAL) stringResource(R.string.session_sort_manual_short) else stringResource(R.string.session_sort_recent_short)) },
                        trailingIcon = { Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    )
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_sort_recent_first)) },
                            onClick = { onFilterChange(filter.copy(ordering = RosterOrdering.RECENT)); sortMenu = false },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_sort_manual_order)) },
                            onClick = { onFilterChange(filter.copy(ordering = RosterOrdering.MANUAL, grouping = RosterGrouping.SINGLE)); sortMenu = false },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_hide_blank)) },
                            trailingIcon = { Checkbox(checked = filter.hideBlank, onCheckedChange = null) },
                            onClick = { onFilterChange(filter.copy(hideBlank = !filter.hideBlank)) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_hide_subagent)) },
                            trailingIcon = { Checkbox(checked = filter.hideSubagent, onCheckedChange = null) },
                            onClick = { onFilterChange(filter.copy(hideSubagent = !filter.hideSubagent)) },
                        )
                    }
                }
                if (archived.isNotEmpty()) {
                    FilterChip(
                        selected = showArchived,
                        onClick = { showArchived = !showArchived },
                        label = { Text(stringResource(R.string.session_archived_count, archived.size)) },
                    )
                }
            }
        }

        if (state.rosterLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
        }

        if (!snapshot.inbox.isEmpty) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clickable { showInbox = true },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (snapshot.inbox.waitingCount == 1) stringResource(R.string.session_inbox_waiting_one) else stringResource(R.string.session_inbox_waiting_many, snapshot.inbox.waitingCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.Default.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (canReorderRoster(filter) && snapshot.flatCount > 1) {
            Text(
                text = stringResource(R.string.session_manual_order_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val emptyReason = snapshot.empty
            if (emptyReason != null) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    when (emptyReason) {
                        RosterEmpty.NotConnected -> {
                            EmptyState(stringResource(R.string.session_empty_not_connected_title), stringResource(R.string.session_empty_not_connected_detail))
                            OutlinedButton(onClick = { sessionStore.reconnect("empty-roster") }) { Text(stringResource(R.string.session_reconnect)) }
                        }
                        RosterEmpty.Listing -> {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.session_listing_sessions), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                        }
                        RosterEmpty.NoSessions -> {
                            EmptyState(stringResource(R.string.session_empty_no_sessions_title), stringResource(R.string.session_empty_no_sessions_detail))
                            Button(onClick = { onOpenCreate(null) }, modifier = Modifier.padding(top = 8.dp)) { Text(stringResource(R.string.session_new_session)) }
                        }
                        RosterEmpty.NoMatches -> {
                            EmptyState(
                                title = if (filter.waitingOnly && snapshot.inbox.waitingCount == 0) stringResource(R.string.session_empty_nothing_waiting_title) else stringResource(R.string.session_empty_no_matches_title),
                                detail = stringResource(R.string.session_empty_no_matches_detail),
                            )
                            OutlinedButton(
                                onClick = {
                                    onFilterChange(
                                        filter.copy(needle = "", runningOnly = false, waitingOnly = false, hideBlank = false, hideSubagent = false),
                                    )
                                },
                                modifier = Modifier.padding(top = 8.dp),
                            ) { Text(stringResource(R.string.session_clear_filters)) }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = rosterListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (group in snapshot.groups) {
                        val title = group.header.title
                        if (group.header !is RosterSectionHeader.None && title != null) {
                            item(key = "header/${group.id}", contentType = "header") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        onFilterChange(filter.toggleSection(group.id))
                                    }.padding(horizontal = 4.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    FoldChevron(open = group.isOpen, contentDescription = if (group.isOpen) stringResource(R.string.session_collapse_group) else stringResource(R.string.session_expand_group))
                                    Spacer(Modifier.width(4.dp))
                                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(group.totalRows.toString(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        items(items = group.rows, key = { "row/${group.id}/${it.id}" }) { row ->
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
                                showWorkspace = group.header !is RosterSectionHeader.Workspace,
                                menuItems = menuItems,
                                selected = highlightedSessionId == row.id,
                                collapsedParent = hasCollapsedParent,
                                onToggleTree = if (treeParent != null) ({ onFilterChange(filter.toggleParent(treeParent)) }) else null,
                                onOpen = { onOpenSession(row.id) },
                                onRename = {
                                    renameTarget = RenameTarget(row.id, state.titles[row.id] ?: if (row.hasName) row.label else "")
                                },
                                onArchive = { archiveTarget = ArchiveTarget(row.id, row.label, row.isRunning) },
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

                    if (showArchived && archived.isNotEmpty()) {
                        item(key = "archived-header", contentType = "header") {
                            SectionLabel(stringResource(R.string.session_archived_sessions_label), modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                        }
                        items(items = archived, key = { "archived/${it.id}" }) { session ->
                            val name = Roster.label(session, state.titles)
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surface,
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f).clickable { onOpenSession(session.id) }) {
                                        Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        relativeTimeText(session.updatedAt)?.let { RowMetaText(it) }
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                val outcome = sessionStore.unarchiveSession(session.id)
                                                reportOutcome(outcome.report)
                                            }
                                        },
                                    ) { Text(stringResource(R.string.session_unarchive)) }
                                }
                            }
                        }
                    }
                }
            }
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
private fun RosterRowItem(
    row: RosterRow,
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
    var menuOpen by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 12.dp + (row.depth * 14).dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onToggleTree != null) {
                IconButton(onClick = onToggleTree, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = if (collapsedParent) Icons.Default.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,
                        contentDescription = if (collapsedParent) stringResource(R.string.session_expand_child_sessions) else stringResource(R.string.session_collapse_child_sessions),
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            val dotColor: Color = when {
                row.waitingOnYou -> sessionWarningColor()
                row.isRunning -> sessionRunningColor()
                else -> MaterialTheme.colorScheme.outline
            }
            RunDot(dotColor)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = row.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (row.hasName) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    relativeTimeText(row.updatedAt)?.let { RowMetaText(it) }
                    val ws = row.workspaceShort
                    if (showWorkspace && !ws.isNullOrBlank() && ws != row.label) RowMetaText(ws)
                    val runningWord = row.runningWord
                    if (runningWord != null) {
                        Text(
                            text = if (runningWord == "running a subagent") stringResource(R.string.session_running_a_subagent) else stringResource(R.string.session_running),
                            style = MaterialTheme.typography.labelSmall,
                            color = sessionRunningColor(),
                        )
                    }
                    if (row.waitingOnYou) {
                        Text(stringResource(R.string.session_needs_answer), style = MaterialTheme.typography.labelSmall, color = sessionWarningColor())
                    }
                }
            }
            if (reorder != null) {
                IconButton(onClick = reorder.onMoveUp, enabled = reorder.canMoveUp, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.session_move_session_up), modifier = Modifier.size(18.dp).rotate(180f))
                }
                IconButton(onClick = reorder.onMoveDown, enabled = reorder.canMoveDown, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.session_move_session_down), modifier = Modifier.size(18.dp))
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.session_actions_cd), modifier = Modifier.size(20.dp))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    menuItems.forEach { item ->
                        DropdownMenuItem(
                            text = { Text(rosterActionTitle(item.title)) },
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
