@file:OptIn(ExperimentalMaterial3Api::class)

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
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
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardFilter
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardWriteOutcome
import dev.dsh.whale.orchestration.StoreAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun BoardRoute(
    boardStore: BoardStore,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    isTabActive: Boolean = true,
) {
    val boardState by boardStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var searchText by remember { mutableStateOf(boardState.query.needle) }
    var showsSubtasks by rememberSaveable { mutableStateOf(true) }
    var archivedOnly by rememberSaveable { mutableStateOf(false) }
    var selectedColumnWire by rememberSaveable { mutableStateOf(BoardColumn.displayOrder.first().wire) }
    var taskStack by remember { mutableStateOf<List<String>>(emptyList()) }
    var showNewTask by remember { mutableStateOf(false) }
    var newTaskParentId by remember { mutableStateOf<String?>(null) }
    var tagMenuOpen by remember { mutableStateOf(false) }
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

    fun reloadBoard() {
        scope.launch {
            try {
                boardStore.load()
                boardStore.loadOptions()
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
    val selectedIndex = BoardColumn.displayOrder.indexOfFirst { it.wire == selectedColumnWire }
        .coerceAtLeast(0)
    val selectedColumn = BoardColumn.displayOrder[selectedIndex]

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isWide = maxWidth >= 840.dp
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = stringResource(R.string.orch_task_board_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { reloadBoard() },
                            enabled = !boardState.loading,
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.orch_refresh_board))
                        }
                        IconButton(onClick = { openNewTask(null) }) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.orch_new_task))
                        }
                    },
                )
            },
            floatingActionButton = {
                if (!isWide && taskStack.isEmpty() && !archivedOnly) {
                    FloatingActionButton(onClick = { openNewTask(null) }) {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.orch_new_task))
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (isWide) {
                    Column(Modifier.fillMaxSize()) {
                        BoardChromeBar(
                            boardStore = boardStore,
                            searchText = searchText,
                            onSearchChange = { value ->
                                searchText = value
                                boardStore.updateQuery { q -> q.copy(needle = value) }
                            },
                            showsSubtasks = showsSubtasks,
                            onToggleSubtasks = { showsSubtasks = !showsSubtasks },
                            archivedOnly = archivedOnly,
                            onToggleArchived = { setArchivedOnly(!archivedOnly) },
                            tagCandidates = tagCandidates,
                            tagMenuOpen = tagMenuOpen,
                            onTagMenuOpenChange = { tagMenuOpen = it },
                            onPickTag = { tag -> boardStore.updateQuery { q -> q.copy(tag = tag) } },
                            isWide = true,
                        )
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
                        if (!boardState.isLoaded) {
                            BoardUnloadedState(
                                boardStore = boardStore,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                onRetry = { reloadBoard() },
                                onNewTask = { openNewTask(null) },
                            )
                        } else if (archivedOnly) {
                            ArchivedBoardView(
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
                        } else {
                            if (totalOnBoardInQuery == 0) {
                                BoardEmptySliceBar(
                                    boardStore = boardStore,
                                    hiddenSubtasks = hiddenSubtasksInQuery,
                                    hasQueryFilter = boardState.query.needle.isNotBlank() || boardState.query.tag != null,
                                    onShowSubtasks = { showsSubtasks = true },
                                    onClearFilters = { clearFilters() },
                                    onNewTask = { openNewTask(null) },
                                )
                            }
                                                      Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            ) {
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                ) {
                                    val laneWidth = ((maxWidth - 32.dp - 48.dp) / 5).coerceAtLeast(248.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 16.dp, vertical = 6.dp),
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
                                val openTaskId = taskStack.lastOrNull()
                                if (openTaskId != null) {
                                    VerticalRule(Modifier.fillMaxHeight())
                                    TaskDetailContent(
                                        taskId = openTaskId,
                                        boardStore = boardStore,
                                        onOpenSession = onOpenSession,
                                        onOpenTask = { openTask(it) },
                                        onCreateSubtask = { parent -> openNewTask(parent) },
                                        onClose = { closeDetail() },
                                        modifier = Modifier
                                            .width(400.dp)
                                            .fillMaxHeight(),
                                        closeShowsBackArrow = false,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        BoardChromeBar(
                            boardStore = boardStore,
                            searchText = searchText,
                            onSearchChange = { value ->
                                searchText = value
                                boardStore.updateQuery { q -> q.copy(needle = value) }
                            },
                            showsSubtasks = showsSubtasks,
                            onToggleSubtasks = { showsSubtasks = !showsSubtasks },
                            archivedOnly = archivedOnly,
                            onToggleArchived = { setArchivedOnly(!archivedOnly) },
                            tagCandidates = tagCandidates,
                            tagMenuOpen = tagMenuOpen,
                            onTagMenuOpenChange = { tagMenuOpen = it },
                            onPickTag = { tag -> boardStore.updateQuery { q -> q.copy(tag = tag) } },
                            isWide = false,
                        )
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
                        if (!boardState.isLoaded) {
                            BoardUnloadedState(
                                boardStore = boardStore,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                onRetry = { reloadBoard() },
                                onNewTask = { openNewTask(null) },
                            )
                        } else if (archivedOnly) {
                            ArchivedBoardView(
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
                        } else {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            ) {
                                ScrollableTabRow(
                                    selectedTabIndex = selectedIndex,
                                    edgePadding = 12.dp,
                                    containerColor = MaterialTheme.colorScheme.surface,
                                ) {
                                    BoardColumn.displayOrder.forEachIndexed { index, column ->
                                        Tab(
                                            selected = index == selectedIndex,
                                            onClick = { selectedColumnWire = column.wire },
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.orch_column_tab_count, boardColumnLabel(column), laneTasks[column]?.size ?: 0),
                                                    maxLines = 1,
                                                )
                                            },
                                        )
                                    }
                                }
                                val columnCards = laneTasks[selectedColumn].orEmpty()
                                if (columnCards.isEmpty()) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 16.dp),
                                    ) {
                                        if (totalOnBoardInQuery == 0) {
                                            NarrowEmptyBoardContent(
                                                boardStore = boardStore,
                                                hiddenSubtasks = hiddenSubtasksInQuery,
                                                onShowSubtasks = { showsSubtasks = true },
                                                onClearFilters = { clearFilters() },
                                                onNewTask = { openNewTask(null) },
                                            )
                                        } else {
                                            Surface(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 12.dp),
                                                shape = RoundedCornerShape(14.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.orch_no_column_cards, boardColumnLabel(selectedColumn)),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(24.dp),
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    LazyColumn(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                        contentPadding = PaddingValues(
                                            horizontal = 16.dp,
                                            vertical = 10.dp,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        items(columnCards, key = { it.id }) { task ->
                                            BoardTaskCard(
                                                task = task,
                                                boardState = boardState,
                                                showsSubtasks = showsSubtasks,
                                                childCount = childCounts[task.id] ?: 0,
                                                applying = boardState.applying || quickWriting,
                                                onOpen = { openTask(task.id) },
                                                onPerform = { performCardWrite(it) },
                                                onOpenSession = onOpenSession,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val narrowOpenTaskId = taskStack.lastOrNull()
        if (!isWide && narrowOpenTaskId != null) {
            TaskDetailContent(
                taskId = narrowOpenTaskId,
                boardStore = boardStore,
                onOpenSession = onOpenSession,
                onOpenTask = { openTask(it) },
                onCreateSubtask = { parent -> openNewTask(parent) },
                onClose = { taskStack = taskStack.dropLast(1) },
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
                closeShowsBackArrow = true,
            )
        }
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
private fun BoardChromeBar(
    boardStore: BoardStore,
    searchText: String,
    onSearchChange: (String) -> Unit,
    showsSubtasks: Boolean,
    onToggleSubtasks: () -> Unit,
    archivedOnly: Boolean,
    onToggleArchived: () -> Unit,
    tagCandidates: List<String>,
    tagMenuOpen: Boolean,
    onTagMenuOpenChange: (Boolean) -> Unit,
    onPickTag: (String?) -> Unit,
    isWide: Boolean,
) {
    val boardState by boardStore.state.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = searchText,
            onValueChange = onSearchChange,
            modifier = if (isWide) Modifier.widthIn(max = 560.dp) else Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text(stringResource(R.string.orch_search_board_hint)) },
            leadingIcon = {
                Icon(Icons.Default.Search, contentDescription = null)
            },
            trailingIcon = {
                if (searchText.isNotEmpty()) {
                    IconButton(onClick = { onSearchChange("") }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.orch_clear_search))
                    }
                }
            },
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                val tagLabel = stringResource(R.string.orch_tag_label)
                val tagChipText = boardState.query.tag?.let { tag ->
                    stringResource(R.string.orch_tag_with_name, tag)
                } ?: tagLabel
                FilterChip(
                    selected = boardState.query.tag != null,
                    onClick = { onTagMenuOpenChange(true) },
                    label = { Text(tagChipText) },
                )
                DropdownMenu(
                    expanded = tagMenuOpen,
                    onDismissRequest = { onTagMenuOpenChange(false) },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.orch_all_tags)) },
                        onClick = {
                            onTagMenuOpenChange(false)
                            onPickTag(null)
                        },
                    )
                    tagCandidates.forEach { tag ->
                        DropdownMenuItem(
                            text = { Text(tag) },
                            onClick = {
                                onTagMenuOpenChange(false)
                                onPickTag(tag)
                            },
                        )
                    }
                }
            }
            FilterChip(
                selected = showsSubtasks,
                onClick = onToggleSubtasks,
                label = { Text(stringResource(R.string.orch_subtasks)) },
            )
            FilterChip(
                selected = archivedOnly,
                onClick = onToggleArchived,
                label = { Text(stringResource(R.string.orch_archived_count, boardState.archivedCount)) },
            )
        }
        val power = boardState.power
        val powerOn = stringResource(R.string.orch_power_on)
        val powerOff = stringResource(R.string.orch_power_off)
        val onBoardMeta = stringResource(R.string.orch_meta_on_board, boardState.onBoardCount)
        val archivedMeta = stringResource(R.string.orch_meta_archived, boardState.archivedCount)
        val powerMeta = power?.let {
            val phaseText = if (it.phase.isBlank()) (if (it.enabled) powerOn else powerOff) else it.phase
            stringResource(R.string.orch_meta_power, phaseText)
        }
        val runningSessionsMeta = power?.let { stringResource(R.string.orch_meta_running_sessions, it.runningSessions) }
        val armedMeta = power?.let { stringResource(R.string.orch_meta_armed_schedules, it.armedSchedules) }
        val revMeta = boardState.revision?.let { rev -> stringResource(R.string.orch_meta_rev, rev) }
        val metaLine = buildList {
            add(onBoardMeta)
            add(archivedMeta)
            if (power != null) {
                powerMeta?.let { add(it) }
                if (power.runningSessions > 0) runningSessionsMeta?.let { add(it) }
                if (power.armedSchedules > 0) armedMeta?.let { add(it) }
            }
            boardState.scheduler?.timeZone?.takeIf { it.isNotBlank() }?.let { add(it) }
            revMeta?.let { add(it) }
        }.joinToString(" · ")
        Text(
            text = metaLine,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
            TextButton(onClick = onNewTask) { Text(stringResource(R.string.orch_create_card)) }
        }
    }
}

@Composable
private fun BoardEmptySliceBar(
    boardStore: BoardStore,
    hiddenSubtasks: Int,
    hasQueryFilter: Boolean,
    onShowSubtasks: () -> Unit,
    onClearFilters: () -> Unit,
    onNewTask: () -> Unit,
) {
    val boardState by boardStore.state.collectAsState()
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val message = when {
                hasQueryFilter -> stringResource(R.string.orch_no_cards_match_filter)
                hiddenSubtasks > 0 -> stringResource(R.string.orch_subtasks_hidden_message, hiddenSubtasks)
                else -> stringResource(R.string.orch_no_cards_on_board)
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (hasQueryFilter) {
                TextButton(onClick = onClearFilters) { Text(stringResource(R.string.orch_clear_filters)) }
            } else if (hiddenSubtasks > 0) {
                TextButton(onClick = onShowSubtasks) { Text(stringResource(R.string.orch_show_subtasks)) }
            } else {
                TextButton(onClick = onNewTask) { Text(stringResource(R.string.orch_new_task)) }
            }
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
    Spacer(Modifier.height(12.dp))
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
        Row(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.orch_archived_count, archivedCards.size),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onBackToBoard) { Text(stringResource(R.string.orch_back_to_columns)) }
        }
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
