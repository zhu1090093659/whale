package dev.dsh.whale.ui.orchestration

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardFilter
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardWriteOutcome
import dev.dsh.whale.orchestration.StoreAvailability
import dev.dsh.whale.ui.components.CreateButton
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.GroupLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.PageHeader
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RefreshableBox
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun BoardRoute(
    boardStore: BoardStore,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    isTabActive: Boolean = true,
    onDetailOpenChange: (Boolean) -> Unit = {},
) {
    val boardState by boardStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var searchText by remember { mutableStateOf(boardState.query.needle) }
    var showsSubtasks by rememberSaveable { mutableStateOf(true) }
    var archivedOnly by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    var taskStack by remember { mutableStateOf<List<String>>(emptyList()) }
    var showNewTask by remember { mutableStateOf(false) }
    var newTaskParentId by remember { mutableStateOf<String?>(null) }
    var quickWriting by remember { mutableStateOf(false) }
    var quickError by remember { mutableStateOf<String?>(null) }
    var quickCode by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(boardStore, scope) {
        try {
            boardStore.start(scope)
            boardStore.load()
            boardStore.loadOptions()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // BoardStore publishes read failures into state.errorMessage.
        }
    }

    suspend fun readBoard() {
        boardStore.load()
        boardStore.loadOptions()
    }

    fun reloadBoard() {
        scope.launch {
            try {
                readBoard()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // BoardStore publishes errorMessage.
            }
        }
    }

    fun openNewTask(parentId: String?) {
        newTaskParentId = parentId
        showNewTask = true
    }

    fun openTask(taskId: String) {
        if (taskStack.lastOrNull() == taskId) return
        taskStack = taskStack + taskId
    }

    fun closeDetail() {
        taskStack = emptyList()
    }

    BackHandler(enabled = isTabActive && taskStack.isNotEmpty()) {
        taskStack = taskStack.dropLast(1)
    }

    fun performCardWrite(action: BoardAction) {
        if (boardState.applying || quickWriting) return
        scope.launch {
            quickWriting = true
            quickError = null
            quickCode = null
            try {
                when (val outcome = boardStore.applyDetailed(action)) {
                    is BoardWriteOutcome.Applied -> Unit
                    is BoardWriteOutcome.Refused -> {
                        quickError = outcome.text
                        quickCode = outcome.failure.code
                    }
                    is BoardWriteOutcome.Failed -> {
                        quickError = outcome.text
                        quickCode = null
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                quickError = error.message ?: error.javaClass.simpleName
                quickCode = null
            } finally {
                quickWriting = false
            }
        }
    }

    fun setArchivedOnly(value: Boolean) {
        archivedOnly = value
        boardStore.updateQuery { q -> q.copy(includeArchived = value) }
    }

    fun clearFilters() {
        searchText = ""
        boardStore.updateQuery { q -> q.copy(needle = "", tag = null) }
    }

    val queryGroups = boardState.groups
    val laneTasks = BoardColumn.displayOrder.associateWith { column ->
        queryGroups.firstOrNull { it.column == column }?.tasks.orEmpty()
            .filter { it.isOnBoard && (showsSubtasks || !BoardRules.isSubtask(it)) }
    }
    val archivedCards: List<BoardTask> = BoardRules.cards(
        groups = queryGroups,
        filter = BoardFilter.ARCHIVED,
        showsSubtasks = showsSubtasks,
    )
    val childCounts = BoardRules.childCounts(boardState.snapshot)
    val tagCandidates = BoardRules.tagCandidates(boardState.snapshot)
    val totalOnBoardInQuery = queryGroups.sumOf { group -> group.tasks.count { it.isOnBoard } }
    val hiddenSubtasksInQuery = if (showsSubtasks) {
        0
    } else {
        queryGroups.sumOf { group -> group.tasks.count { it.isOnBoard && BoardRules.isSubtask(it) } }
    }
    val filtered = boardState.query.tag != null || archivedOnly || !showsSubtasks

    // Keyed on the load so the first board decides the landing page; later refreshes leave the reader where they are.
    val pager = key(boardState.isLoaded) {
        rememberPagerState(initialPage = BoardColumn.displayOrder.indexOf(landingColumn(laneTasks.mapValues { it.value.size }))) { BoardColumn.displayOrder.size }
    }

    BoxWithConstraints(modifier.fillMaxSize().background(WhaleTheme.colors.canvas)) {
        val isWide = maxWidth >= 840.dp
        val openTaskId = taskStack.lastOrNull()
        val detailCovers = !isWide && openTaskId != null
        LaunchedEffect(detailCovers) { onDetailOpenChange(detailCovers) }

        Column(Modifier.fillMaxSize()) {
            PageHeader(
                title = stringResource(R.string.orch_task_board_title),
                status = boardState.power?.takeIf { it.runningSessions > 0 }?.let { power ->
                    { StatusPill(stringResource(R.string.orch_run_count_running, power.runningSessions), WhaleTheme.colors.running, live = true) }
                },
                actions = {
                    IconAction(WhaleIcons.Search, stringResource(R.string.orch_search_board), { searchOpen = !searchOpen })
                    IconAction(WhaleIcons.Options, stringResource(R.string.orch_board_options), { showOptions = true }, flagged = filtered)
                    if (isWide) IconAction(WhaleIcons.Add, stringResource(R.string.orch_new_task), { openNewTask(null) })
                },
            )
            AnimatedVisibility(searchOpen || searchText.isNotEmpty()) {
                SearchField(
                    value = searchText,
                    onValueChange = { value ->
                        searchText = value
                        boardStore.updateQuery { q -> q.copy(needle = value) }
                    },
                    placeholder = stringResource(R.string.orch_search_board_hint),
                    clearDescription = stringResource(R.string.orch_clear_search),
                    autoFocus = isTabActive && searchText.isEmpty(),
                    onClose = { searchOpen = false },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).widthIn(max = 640.dp),
                )
            }
            BoardTopBanners(
                storeError = boardState.errorMessage,
                storeFailureCode = boardState.lastHostFailure?.code,
                onDismissStoreError = { boardStore.clearError() },
                quickError = quickError,
                quickCode = quickCode,
                onDismissQuick = {
                    quickError = null
                    quickCode = null
                },
                onRetryRead = { reloadBoard() },
            )
            when {
                !boardState.isLoaded -> BoardUnloadedState(
                    boardStore = boardStore,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onRetry = { reloadBoard() },
                    onNewTask = { openNewTask(null) },
                )
                archivedOnly -> ArchivedBoardView(
                    archivedCards = archivedCards,
                    boardState = boardState,
                    showsSubtasks = showsSubtasks,
                    childCounts = childCounts,
                    onOpenTask = { openTask(it) },
                    onPerform = { performCardWrite(it) },
                    onOpenSession = onOpenSession,
                    onBackToBoard = { setArchivedOnly(false) },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                isWide -> Row(Modifier.weight(1f).fillMaxWidth()) {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                        val laneWidth = ((maxWidth - 32.dp - 48.dp) / 5).coerceAtLeast(256.dp)
                        Row(
                            Modifier.fillMaxHeight().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BoardColumn.displayOrder.forEach { column ->
                                BoardLaneColumn(
                                    column = column,
                                    tasks = laneTasks[column].orEmpty(),
                                    boardState = boardState,
                                    showsSubtasks = showsSubtasks,
                                    childCounts = childCounts,
                                    onOpenTask = { openTask(it) },
                                    onPerform = { performCardWrite(it) },
                                    onOpenSession = onOpenSession,
                                    modifier = Modifier.width(laneWidth),
                                )
                            }
                        }
                    }
                    if (openTaskId != null) {
                        VerticalRule(Modifier.fillMaxHeight())
                        TaskDetailContent(
                            taskId = openTaskId,
                            boardStore = boardStore,
                            onOpenSession = onOpenSession,
                            onOpenTask = { openTask(it) },
                            onCreateSubtask = { parent -> openNewTask(parent) },
                            onClose = { closeDetail() },
                            modifier = Modifier.width(420.dp).fillMaxHeight(),
                            closeShowsBackArrow = false,
                            backEnabled = isTabActive,
                        )
                    }
                }
                totalOnBoardInQuery == 0 -> RefreshableBox({ readBoard() }, Modifier.weight(1f).fillMaxWidth()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                        NarrowEmptyBoardContent(
                            boardStore = boardStore,
                            hiddenSubtasks = hiddenSubtasksInQuery,
                            onShowSubtasks = { showsSubtasks = true },
                            onClearFilters = { clearFilters() },
                            onNewTask = { openNewTask(null) },
                        )
                    }
                }
                else -> Column(Modifier.weight(1f).fillMaxWidth()) {
                    BoardColumnPills(
                        counts = laneTasks.mapValues { it.value.size },
                        selected = BoardColumn.displayOrder[pager.currentPage],
                        onSelect = { column -> scope.launch { pager.animateScrollToPage(BoardColumn.displayOrder.indexOf(column)) } },
                    )
                    RefreshableBox({ readBoard() }, Modifier.weight(1f).fillMaxWidth()) {
                        HorizontalPager(pager, Modifier.fillMaxSize(), key = { BoardColumn.displayOrder[it].wire }) { page ->
                            val column = BoardColumn.displayOrder[page]
                            BoardCardList(
                                column = column,
                                tasks = laneTasks[column].orEmpty(),
                                boardState = boardState,
                                showsSubtasks = showsSubtasks,
                                childCounts = childCounts,
                                applying = boardState.applying || quickWriting,
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                                onOpenTask = { openTask(it) },
                                onPerform = { performCardWrite(it) },
                                onOpenSession = onOpenSession,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }

        if (!isWide && openTaskId == null && !archivedOnly && boardState.isLoaded) {
            CreateButton(stringResource(R.string.orch_new_task), WhaleIcons.Add, { openNewTask(null) }, Modifier.align(Alignment.BottomEnd).padding(16.dp))
        }
        if (detailCovers) {
            TaskDetailContent(
                taskId = openTaskId,
                boardStore = boardStore,
                onOpenSession = onOpenSession,
                onOpenTask = { openTask(it) },
                onCreateSubtask = { parent -> openNewTask(parent) },
                onClose = { taskStack = taskStack.dropLast(1) },
                modifier = Modifier.fillMaxSize(),
                closeShowsBackArrow = true,
                backEnabled = isTabActive,
            )
        }
    }

    if (showOptions) {
        BoardOptionsSheet(
            boardState = boardState,
            tagCandidates = tagCandidates,
            showsSubtasks = showsSubtasks,
            onShowsSubtasksChange = { showsSubtasks = it },
            archivedOnly = archivedOnly,
            onArchivedOnlyChange = { setArchivedOnly(it) },
            onPickTag = { tag -> boardStore.updateQuery { q -> q.copy(tag = tag) } },
            onReload = { reloadBoard() },
            onDismiss = { showOptions = false },
        )
    }
    if (showNewTask) {
        NewTaskSheet(
            boardStore = boardStore,
            boardState = boardState,
            parentId = newTaskParentId,
            onDismiss = { showNewTask = false },
        )
    }
}

@Composable
private fun BoardColumnPills(counts: Map<BoardColumn, Int>, selected: BoardColumn, onSelect: (BoardColumn) -> Unit) {
    val scroll = rememberLazyListState()
    LaunchedEffect(selected) { scroll.animateScrollToItem((BoardColumn.displayOrder.indexOf(selected) - 1).coerceAtLeast(0)) }
    LazyRow(state = scroll, contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(BoardColumn.displayOrder, key = { it.wire }) { column ->
            FilterPill(
                selected = column == selected,
                onClick = { onSelect(column) },
                leadingIcon = { StatusDot(columnAccentColor(column), size = 7.dp) },
                label = { Text(boardColumnLabel(column)) },
                trailingIcon = { Text((counts[column] ?: 0).toString(), style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.textFaint) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardOptionsSheet(
    boardState: BoardState,
    tagCandidates: List<String>,
    showsSubtasks: Boolean,
    onShowsSubtasksChange: (Boolean) -> Unit,
    archivedOnly: Boolean,
    onArchivedOnlyChange: (Boolean) -> Unit,
    onPickTag: (String?) -> Unit,
    onReload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val power = boardState.power
    val facts = listOfNotNull(
        stringResource(R.string.orch_meta_on_board, boardState.onBoardCount),
        stringResource(R.string.orch_meta_archived, boardState.archivedCount),
        if (power?.enabled == false) stringResource(R.string.orch_power_paused) else null,
        power?.takeIf { it.armedSchedules > 0 }?.let { stringResource(R.string.orch_meta_armed_schedules, it.armedSchedules) },
        boardState.scheduler?.timeZone?.takeIf { it.isNotBlank() },
    )
    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.orch_board_options), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 4.dp))
            ListGroup {
                SwitchRow(stringResource(R.string.orch_show_subtasks), showsSubtasks, onShowsSubtasksChange, icon = WhaleIcons.Subtask)
                RowDivider(49.dp)
                SwitchRow(stringResource(R.string.orch_only_archived), archivedOnly, onArchivedOnlyChange, icon = WhaleIcons.Archive)
            }
            if (tagCandidates.isNotEmpty()) Column {
                GroupLabel(stringResource(R.string.orch_tag_label), Modifier.padding(horizontal = 4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(boardState.query.tag == null, { onPickTag(null) }, { Text(stringResource(R.string.orch_all_tags)) })
                    tagCandidates.forEach { tag -> FilterPill(boardState.query.tag == tag, { onPickTag(tag) }, { Text(tag) }) }
                }
            }
            ListGroup(footer = facts.joinToString(" · ")) {
                ListRow(stringResource(R.string.orch_refresh_board), icon = WhaleIcons.Refresh, enabled = !boardState.loading, onClick = { onReload(); onDismiss() })
            }
        }
    }
}

@Composable
private fun BoardTopBanners(
    storeError: String?,
    storeFailureCode: String?,
    onDismissStoreError: () -> Unit,
    quickError: String?,
    quickCode: String?,
    onDismissQuick: () -> Unit,
    onRetryRead: () -> Unit,
) {
    val showStore = storeError != null && storeError != quickError
    if (!showStore && quickError == null) return
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (quickError != null) {
            HostErrorBanner(
                text = quickError,
                hostCode = quickCode,
                onDismiss = onDismissQuick,
            )
        }
        if (showStore && storeError != null) {
            HostErrorBanner(
                text = storeError,
                hostCode = storeFailureCode,
                onDismiss = onDismissStoreError,
                onRetry = onRetryRead,
            )
        }
    }
}

@Composable
private fun BoardUnloadedState(
    boardStore: BoardStore,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit,
    onNewTask: () -> Unit,
) {
    val state by boardStore.state.collectAsState()
    val unavailable = state.availability.isUnavailable ||
        (!boardStore.isCapable && state.availability != StoreAvailability.Available)
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        when {
            state.availability.reasonOrNull == ProtocolV1.Code.UNKNOWN_METHOD ||
                (!boardStore.isCapable && !state.loading && state.isLoaded.not()) -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_board_no_channel_title),
                    detail = stringResource(R.string.orch_board_no_channel_detail, ProtocolV1.Capability.BOARD, state.availability.reasonOrNull ?: stringResource(R.string.orch_no_board_capability)),
                    actionLabel = stringResource(R.string.orch_check_again),
                    onAction = onRetry,
                )
            }
            unavailable && state.errorMessage == null -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_board_unavailable_title),
                    detail = stringResource(R.string.orch_board_unavailable_detail, state.availability.reasonOrNull ?: ProtocolV1.Code.BOARD_UNAVAILABLE),
                    actionLabel = stringResource(R.string.orch_retry_board_snapshot),
                    onAction = onRetry,
                )
            }
            state.loading -> {
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.orch_reading_board))
            }
            state.errorMessage != null -> {
                EmptyStateWithAction(
                    title = stringResource(if (state.lastHostFailure?.code == ProtocolV1.Code.UNPAIRED) R.string.orch_not_paired_yet else R.string.orch_board_read_failed_title),
                    detail = state.errorMessage!!,
                    actionLabel = stringResource(R.string.orch_try_again),
                    onAction = onRetry,
                )
            }
            else -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_board_not_read_title),
                    detail = stringResource(R.string.orch_board_not_read_detail),
                    actionLabel = stringResource(R.string.orch_load_board),
                    onAction = onRetry,
                )
            }
        }
        if (!unavailable) {
            Spacer(Modifier.height(8.dp))
            QuietButton(onClick = onNewTask) { Text(stringResource(R.string.orch_create_card)) }
        }
    }
}

@Composable
private fun NarrowEmptyBoardContent(
    boardStore: BoardStore,
    hiddenSubtasks: Int,
    onShowSubtasks: () -> Unit,
    onClearFilters: () -> Unit,
    onNewTask: () -> Unit,
) {
    val state by boardStore.state.collectAsState()
    val reason = BoardRules.emptyReason(
        unavailable = state.availability.isUnavailable,
        canReach = boardStore.isCapable || state.isLoaded,
        linkLive = state.lastHostFailure?.code != ProtocolV1.Code.UNPAIRED,
        hasSnapshot = state.isLoaded,
        hiddenSubtasks = hiddenSubtasks,
        totalCards = 0,
    )
    when (reason) {
        BoardRules.EmptyReason.HIDDEN_SUBTASKS -> {
            EmptyStateWithAction(
                title = stringResource(R.string.orch_subtasks_hidden_title),
                detail = stringResource(R.string.orch_hidden_subtasks_slice_detail, hiddenSubtasks),
                actionLabel = stringResource(R.string.orch_show_subtasks),
                onAction = onShowSubtasks,
            )
        }
        else -> {
            if (state.query.needle.isNotBlank() || state.query.tag != null) {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_no_matching_cards),
                    detail = stringResource(R.string.orch_no_matching_cards_detail),
                    actionLabel = stringResource(R.string.orch_clear_filters),
                    onAction = onClearFilters,
                    secondaryLabel = stringResource(R.string.orch_new_task),
                    onSecondary = onNewTask,
                )
            } else {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_no_cards_yet),
                    detail = stringResource(R.string.orch_no_cards_yet_detail),
                    actionLabel = stringResource(R.string.orch_new_task),
                    onAction = onNewTask,
                )
            }
        }
    }
}

@Composable
private fun ArchivedBoardView(
    archivedCards: List<BoardTask>,
    boardState: BoardState,
    showsSubtasks: Boolean,
    childCounts: Map<String, Int>,
    onOpenTask: (String) -> Unit,
    onPerform: (BoardAction) -> Unit,
    onOpenSession: (String) -> Unit,
    onBackToBoard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GroupLabel(
            stringResource(R.string.orch_archived_count, archivedCards.size),
            Modifier.padding(horizontal = 20.dp),
            trailing = { QuietButton(onClick = onBackToBoard) { Text(stringResource(R.string.orch_back_to_columns)) } },
        )
        if (archivedCards.isEmpty()) {
            EmptyStateWithAction(
                title = stringResource(R.string.orch_no_archived_cards),
                detail = stringResource(R.string.orch_no_archived_cards_detail),
                actionLabel = stringResource(R.string.orch_back_to_columns),
                onAction = onBackToBoard,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(archivedCards, key = { it.id }) { task ->
                    BoardTaskCard(
                        task = task,
                        boardState = boardState,
                        showsSubtasks = showsSubtasks,
                        childCount = childCounts[task.id] ?: 0,
                        applying = boardState.applying,
                        onOpen = { onOpenTask(task.id) },
                        onPerform = onPerform,
                        onOpenSession = onOpenSession,
                    )
                }
            }
        }
    }
}
