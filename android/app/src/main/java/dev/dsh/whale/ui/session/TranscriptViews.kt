package dev.dsh.whale.ui.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.EarlierHistory
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.ImageRef
import dev.dsh.whale.session.model.InjectedContext
import dev.dsh.whale.session.model.JobNotice
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.MessageSegment
import dev.dsh.whale.session.model.OffloadedImage
import dev.dsh.whale.session.model.OffloadedImages
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.SubagentThreadRow
import dev.dsh.whale.session.model.TaskMessage
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.TopicThreadPlacement
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptRender
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.model.pathSegments
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.LocalInsetWell
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSelectionContainer
import dev.dsh.whale.ui.components.WhaleSelectionDismissArea
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.proseTextStyle
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val REMEMBERED_SURFACE_LIMIT = 24

/** Past the end of any row: the list clamps it, which lands on the last row's bottom instead of its top. */
internal const val TAIL_OFFSET = 1_000_000

@Composable
fun TranscriptTimeline(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    contextMode: ContextBlockMode,
    onOpenSession: (String) -> Unit,
    onOpenQuestions: () -> Unit,
    onForkFromRow: (TranscriptItem) -> Unit,
    modifier: Modifier = Modifier,
    jumpRowId: String? = null,
    jumpNonce: Int = 0,
    runs: List<SubagentThread> = state.subagentRuns(sessionId),
) {
    val runsById = remember(runs) { runs.associateBy { it.childId } }
    val rememberedSurfaces = remember(sessionId) {
        androidx.compose.runtime.mutableStateMapOf<String, UISurface>()
    }
    LaunchedEffect(state.uiSurfaces, sessionId) {
        val liveKeys = HashSet<String>()
        for ((key, surface) in state.uiSurfaces) {
            if (surface.sessionId == sessionId) {
                rememberedSurfaces[key] = surface
                liveKeys += key
            }
        }
        val staleKeys = rememberedSurfaces.keys.filter { it !in liveKeys && rememberedSurfaces[it]?.sessionId == sessionId }
        for (key in staleKeys) {
            rememberedSurfaces[key]?.let { cached ->
                rememberedSurfaces[key] = cached.copy(state = UISurface.State.SETTLED)
            }
        }
        while (rememberedSurfaces.size > REMEMBERED_SURFACE_LIMIT) {
            val oldest = rememberedSurfaces.keys.firstOrNull { rememberedSurfaces[it]?.state == UISurface.State.SETTLED }
                ?: rememberedSurfaces.keys.firstOrNull()
            if (oldest != null) rememberedSurfaces.remove(oldest) else break
        }
    }

    val timelineItems = buildTimelineItems(state, sessionId, rememberedSurfaces.values)
    // Keep hidden context anchors, but never include their content in an activity sheet.
    val hiddenKeys = remember(timelineItems, contextMode) {
        if (contextMode != ContextBlockMode.HIDDEN) emptySet() else timelineItems.filter(::isHiddenContext).mapTo(HashSet()) { it.key }
    }
    val shownItems = remember(timelineItems, hiddenKeys) { if (hiddenKeys.isEmpty()) timelineItems else timelineItems.filter { it.key !in hiddenKeys } }
    val footed = remember(timelineItems) { replyEnds(timelineItems) }
    // Built from the shown rows: a hidden first member would take the group's header down with it.
    val turnActive = state.isLive && state.selectedSessionId == sessionId &&
        (state.turnRunning || (!state.rosterIsCached && state.openSessionRow?.agentRunning == true))
    val layout = remember(shownItems, turnActive, sessionId, state.questions) {
        activityLayout(shownItems, turnActive, state.questions.filter { it.sessionID == sessionId }.mapTo(HashSet()) { it.callID })
    }
    val toolGroups = layout.groups
    val toolGroupByMember = remember(toolGroups) { toolGroups.flatMap { group -> group.members.map { it.key to group } }.toMap() }
    val displayItems = remember(timelineItems, toolGroupByMember) {
        timelineItems.filter { entry -> toolGroupByMember[entry.key]?.let { it.key == entry.key } != false }
    }
    fun displayIndex(id: String): Int {
        val rowKey = "row/$id"
        val key = toolGroupByMember[rowKey]?.key ?: rowKey
        return displayItems.indexOfFirst { it.key == key }
    }
    val expansions = remember(sessionId, sessionStore) { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    // Carry a choice made on a thought to its first tool before a snapshot replaces local row IDs.
    SideEffect {
        for ((key, choice) in expansions.toMap()) {
            val callKey = toolGroupByMember[key]?.expansionKey ?: continue
            if (callKey !in expansions) expansions[callKey] = choice
        }
    }
    var activityKey by remember(sessionId, sessionStore) { mutableStateOf<String?>(null) }
    val activity = toolGroupByMember[activityKey] ?: toolGroups.firstOrNull { it.expansionKey == activityKey }
    LaunchedEffect(activityKey, activity == null) { if (activity == null) activityKey = null }
    val activityRow: @Composable (TimelineItem.Row, RunEdge) -> Unit = { row, edge ->
        TranscriptItemCard(
            item = layout.displayItem(row), sessionStore = sessionStore, state = state, sessionId = sessionId,
            toolActive = row.key in layout.liveKeys,
            contextMode = contextMode, onOpenSession = onOpenSession, onOpenQuestions = onOpenQuestions,
            onForkFromRow = onForkFromRow, edge = edge,
        )
    }
    if (activity != null) {
        TurnActivitySheet(activity, onDismiss = { activityKey = null }, content = activityRow)
    }
    // A tap on the text is invisible to a screen reader, so every message keeps its actions while one is exploring.
    val context = LocalContext.current
    val spoken = remember(context) { context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true }
    val provenanceText = state.openSessionProvenance?.takeIf { state.historyExplanation == null }
    val transcriptBody = TranscriptRender.body(
        state.transcript.size, state.historyStatus, state.historyExplanation, state.emptyByDesign,
    )
    val showHistory = state.canLoadOlderHistory || (state.historyStatus == HistoryStatus.LOADING && state.transcript.isNotEmpty())
    val headerItemCount = (if (showHistory) 1 else 0) + (if (provenanceText != null) 1 else 0)
    val contentItemCount = if (transcriptBody is TranscriptRender.Body.EmptyBody) 1 else displayItems.size
    val lazyItemCount = headerItemCount + contentItemCount
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hasRows = state.transcript.isNotEmpty()
    var atTail by remember(sessionId) { mutableStateOf(true) }
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    // Only the reader's finger stops the list from following; content that merely grew does not.
    LaunchedEffect(listState, sessionId) {
        snapshotFlow { listState.canScrollForward to dragged }.collect { (more, byHand) ->
            if (!more) atTail = true else if (byHand) atTail = false
        }
    }
    // A streaming reply grows inside its row and the keyboard shrinks the viewport; neither changes the row count.
    LaunchedEffect(listState, sessionId) {
        snapshotFlow { Triple(listState.layoutInfo.totalItemsCount, listState.layoutInfo.viewportEndOffset, listState.layoutInfo.visibleItemsInfo.lastOrNull()?.let { it.offset + it.size }) }
            .collect { (count, _, _) ->
                if (atTail && count > 0 && listState.canScrollForward && !listState.isScrollInProgress) listState.scrollToItem(count - 1, TAIL_OFFSET)
            }
    }

    var seenPrepend by remember(sessionId) { mutableStateOf(state.historyPrepend) }
    LaunchedEffect(state.transcript.size, state.historyPrepend, state.lastAlignedSeq, lazyItemCount, headerItemCount) {
        if (state.historyPrepend != seenPrepend) {
            seenPrepend = state.historyPrepend
            val anchor = state.historyAnchorId
            if (anchor != null) {
                val idx = displayIndex(anchor)
                if (idx >= 0) {
                    atTail = false
                    listState.scrollToItem(idx + headerItemCount)
                }
            }
        } else if (atTail && lazyItemCount > 0) {
            runCatching { listState.scrollToItem(lazyItemCount - 1, TAIL_OFFSET) }
        }
    }

    LaunchedEffect(jumpNonce, jumpRowId, headerItemCount) {
        if (jumpRowId != null && jumpNonce > 0) {
            val idx = displayIndex(jumpRowId)
            if (idx >= 0) {
                atTail = false
                listState.animateScrollToItem(idx + headerItemCount)
            }
        }
    }

    // A page changes its own loading flag. Observe it without cancelling the in-flight request.
    val latest by rememberUpdatedState(state)
    LaunchedEffect(sessionStore, sessionId, listState) {
        snapshotFlow {
            val s = latest
            val ready = s.selectedSessionId == sessionId && s.isLiveAndPaired && s.snapshotErrorCode == null &&
                s.olderHistoryNote == null && !s.loadingEntireHistory && listState.layoutInfo.visibleItemsInfo.isNotEmpty() &&
                EarlierHistory.shouldAutoLoad(s.canLoadOlderHistory, s.loadingOlderHistory, listState.canScrollBackward)
            // A page of bookkeeping events moves the cursor without adding visible rows.
            if (ready) s.historyPageEpoch else null
        }.collect { epoch ->
            if (epoch != null) sessionStore.loadOlderHistory()
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (state.aligning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().heightIn(min = 2.dp))
        }
        Column(modifier = Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.isLiveAndPaired && state.snapshotErrorCode == null && state.olderHistoryNote != null) {
                SessionBanner(
                    text = stringResource(if (state.olderHistoryFailed) R.string.session_older_failed else R.string.session_older_unavailable),
                    isError = state.olderHistoryFailed,
                    actionLabel = if (state.olderHistoryFailed && !state.loadingOlderHistory) stringResource(R.string.session_try_again) else null,
                    onAction = if (state.olderHistoryFailed && !state.loadingOlderHistory) {
                        ({ scope.launch { sessionStore.loadOlderHistory() } })
                    } else null,
                )
            }
            if (state.isLiveAndPaired && state.snapshotErrorCode != null && state.transcript.isNotEmpty()) {
                SessionBanner(
                    text = snapshotFailureText(state, cached = true),
                    isError = true,
                    actionLabel = stringResource(R.string.session_retry),
                    onAction = { scope.launch { sessionStore.refreshTranscript() } },
                )
            } else if (!state.isLive && !linkNeedsAttention(state) && state.transcript.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.session_disconnected_local_rows),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        WhaleSelectionDismissArea(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            ) {
                if (showHistory) item(key = "earlier-history", contentType = "earlier") {
                    EarlierHistoryHeader(
                        state = state,
                        onLoadOlder = { scope.launch { sessionStore.loadOlderHistory() } },
                        onLoadAll = { scope.launch { sessionStore.loadEntireHistory() } },
                    )
                }
                if (provenanceText != null) {
                    item(key = "provenance", contentType = "meta") {
                        Text(provenanceText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (transcriptBody is TranscriptRender.Body.EmptyBody) {
                    item(key = "transcript-empty", contentType = "empty") {
                        TranscriptEmptyBody(
                            empty = transcriptBody.value,
                            state = state,
                            onRetry = { scope.launch { sessionStore.refreshTranscript() } },
                        )
                    }
                } else {
                    items(items = displayItems, key = { it.key }, contentType = { it::class }) { entry ->
                        if (entry.key in hiddenKeys) return@items
                        val group = toolGroupByMember[entry.key]
                        if (group != null) {
                            ActivitySummary(
                                group = group, expanded = group.isExpanded(expansions),
                                setExpanded = { group.setExpanded(expansions, it) },
                                open = { activityKey = group.expansionKey }, content = activityRow,
                            )
                            return@items
                        }
                        Box(modifier = Modifier.padding(top = 14.dp)) { when (entry) {
                            is TimelineItem.Row -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val nestedCall = entry.thread != null && entry.item.kind == TranscriptItem.Kind.TOOL_CALL
                                val rowContent: @Composable () -> Unit = {
                                    val inlineSurfaceKey = "$sessionId/${entry.item.callId}"
                                    TranscriptItemCard(
                                        item = layout.displayItem(entry),
                                        toolActive = entry.key in layout.liveKeys,
                                        sessionStore = sessionStore,
                                        state = state,
                                        sessionId = sessionId,
                                        contextMode = contextMode,
                                        uiSurfaceOverride = state.uiSurfaces[inlineSurfaceKey] ?: rememberedSurfaces[inlineSurfaceKey],
                                        waitsForTurn = entry.waitsForTurn,
                                        onOpenSession = onOpenSession,
                                        onOpenQuestions = onOpenQuestions,
                                        onForkFromRow = onForkFromRow,
                                        keepsFooter = spoken || entry.key in footed,
                                    )
                                    FileAttachmentEchoRow(entry.item.fileAttachments)
                                }
                                if (!nestedCall) rowContent()
                                entry.thread?.let { thread ->
                                    SubagentThreadCard(
                                        thread = runsById[thread.childId] ?: thread,
                                        isExpanded = entry.threadExpanded,
                                        call = if (nestedCall) rowContent else null,
                                        notice = entry.threadNotice,
                                        sessionStore = sessionStore,
                                        state = state,
                                        onToggle = { sessionStore.toggleThread(thread.childId) },
                                        onOpenSession = onOpenSession,
                                        onOpenQuestions = onOpenQuestions,
                                        onForkFromRow = onForkFromRow,
                                    )
                                }
                            }
                            is TimelineItem.TopicHead -> TopicThreadHeadCard(
                                placement = entry.placement,
                                onOpen = { onOpenSession(entry.placement.thread.id) },
                            )
                            is TimelineItem.Subagent -> SubagentThreadCard(
                                thread = runsById[entry.thread.childId] ?: entry.thread,
                                isExpanded = entry.expanded,
                                notice = entry.notice,
                                sessionStore = sessionStore,
                                state = state,
                                onToggle = { sessionStore.toggleThread(entry.thread.childId) },
                                onOpenSession = onOpenSession,
                                onOpenQuestions = onOpenQuestions,
                                onForkFromRow = onForkFromRow,
                            )
                            is TimelineItem.Surface -> UiSurfaceCard(
                                surface = rememberedSurfaces[entry.surface.key] ?: entry.surface,
                                sessionStore = sessionStore,
                            )
                            is TimelineItem.Gap -> if (state.isLiveAndPaired && state.snapshotErrorCode == null) TranscriptGapCard(
                                entry = entry,
                                onRetry = { scope.launch { sessionStore.refreshTranscript() } },
                            )
                        } }
                    }
                }
            }
            if (!atTail && hasRows) {
                Surface(
                    onClick = {
                        atTail = true
                        scope.launch {
                            if (lazyItemCount > 0) listState.animateScrollToItem(lazyItemCount - 1, TAIL_OFFSET)
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                    shape = CircleShape,
                    color = WhaleTheme.colors.raised,
                    contentColor = WhaleTheme.colors.text,
                    shadowElevation = 6.dp,
                    border = BorderStroke(0.75.dp, WhaleTheme.colors.pressed),
                ) {
                    Icon(WhaleIcons.Down, contentDescription = stringResource(R.string.session_latest), modifier = Modifier.padding(9.dp).size(18.dp))
                }
            }
            }
        }
    }
}

private fun isHiddenContext(entry: TimelineItem): Boolean {
    val item = (entry as? TimelineItem.Row)?.item ?: return false
    return item.card == null && item.task == null && item.jobNotice == null && InjectedContext.isInjected(item.text, item.sourceKind)
}

@Composable
private fun EarlierHistoryHeader(
    state: SessionState,
    onLoadOlder: () -> Unit,
    onLoadAll: () -> Unit,
) {
    val entry = EarlierHistory.entry(state.canLoadOlderHistory, state.loadingOlderHistory)
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (entry) {
            EarlierHistory.Entry.LOADING -> BusyInline(stringResource(R.string.session_loading_earlier_messages))
            EarlierHistory.Entry.LOAD_EARLIER -> {
                QuietButton(onClick = onLoadOlder) { Text(stringResource(R.string.session_load_earlier)) }
                if (!state.loadingEntireHistory) {
                    QuietButton(onClick = onLoadAll) { Text(stringResource(R.string.session_load_all)) }
                } else {
                    BusyInline(stringResource(R.string.session_loading_full_history))
                }
            }
            EarlierHistory.Entry.NOTHING_TO_LOAD -> Unit
        }
        if (state.historyStatus == HistoryStatus.LOADING && state.transcript.isNotEmpty()) {
            BusyInline(stringResource(R.string.session_refreshing_baseline))
        }
    }
}

@Composable
private fun snapshotFailureText(state: SessionState, cached: Boolean): String = stringResource(
    when {
        state.snapshotErrorCode == dev.dsh.whale.core.ProtocolV1.Code.SNAPSHOT_TOO_LARGE -> R.string.session_history_too_large
        cached -> R.string.session_baseline_refresh_failed
        else -> R.string.session_snapshot_error_detail
    },
)

@Composable
private fun TranscriptEmptyBody(
    empty: TranscriptRender.Empty,
    state: SessionState,
    onRetry: () -> Unit,
) {
    if (!state.isLiveAndPaired) {
        // The detail header already offers pairing or a manual reconnect if needed.
        if (!linkNeedsAttention(state)) BusyInline(linkLabel(state))
        return
    }
    when (empty) {
        TranscriptRender.Empty.Loading -> Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text(stringResource(R.string.session_reading_session_history), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.session_sending_session_baseline), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TranscriptRender.Empty.NothingYet -> EmptyState(
            title = stringResource(R.string.session_no_history_yet_title),
            detail = stringResource(R.string.session_no_history_yet_detail),
            modifier = Modifier.fillMaxWidth(),
        )
        TranscriptRender.Empty.EmptyByDesign -> EmptyState(
            title = stringResource(R.string.session_no_history_title),
            detail = stringResource(R.string.session_no_history_detail),
            modifier = Modifier.fillMaxWidth(),
        )
        is TranscriptRender.Empty.Unreadable -> EmptyState(
            title = stringResource(R.string.session_history_unreadable_title),
            detail = empty.explanation,
            modifier = Modifier.fillMaxWidth(),
        )
        TranscriptRender.Empty.DidNotArrive -> Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EmptyState(
                title = stringResource(R.string.session_history_not_arrived_title),
                detail = if (state.snapshotErrorCode != null) snapshotFailureText(state, cached = false) else stringResource(R.string.session_nothing_on_phone_detail),
                modifier = Modifier.fillMaxWidth(),
            )
            PrimaryButton(onClick = onRetry) { Text(stringResource(R.string.session_try_again)) }
        }
    }
}

@Composable
private fun TranscriptGapCard(entry: TimelineItem.Gap, onRetry: () -> Unit) {
    val retryable = entry.gap == TranscriptGap.ANSWER_DID_NOT_ARRIVE
    SessionBanner(
        text = stringResource(if (retryable) R.string.session_history_gap_retry else R.string.session_history_gap_window),
        isError = true,
        actionLabel = if (retryable) stringResource(R.string.session_try_again) else null,
        onAction = if (retryable) onRetry else null,
    )
}

@Composable
fun TranscriptItemCard(
    item: TranscriptItem,
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    contextMode: ContextBlockMode,
    uiSurfaceOverride: UISurface? = null,
    waitsForTurn: Boolean = false,
    compact: Boolean = false,
    onOpenSession: (String) -> Unit,
    onOpenQuestions: () -> Unit,
    onForkFromRow: (TranscriptItem) -> Unit,
    edge: RunEdge = RunEdge.SINGLE,
    keepsFooter: Boolean = false,
    toolActive: Boolean = true,
) {
    val task = item.task
    val jobNotice = item.jobNotice
    val toolCardOrNull = item.card
    when {
        task != null -> {
            val peer = task.peerSessionId
            val title = remember(peer, state.titles, state.sessions, state.threads.threads) {
                if (peer.isNullOrBlank()) null else state.titles[peer]?.takeIf { it.isNotBlank() }
                    ?: state.sessions.firstOrNull { it.id == peer }?.title?.takeIf { it.isNotBlank() }
                    ?: state.threads.thread(peer)?.label
            }
            TaskMessageCard(item, task, title, onOpenSession)
        }
        jobNotice != null -> JobNoticeCard(notice = jobNotice, time = item.time)
        toolCardOrNull != null -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val surface = uiSurfaceOverride ?: state.uiSurfaces["$sessionId/${item.callId}"]
            if (toolCardOrNull.name == "ui.present" && surface != null) {
                UiSurfaceCard(surface = surface, sessionStore = sessionStore)
            } else {
                ToolCardView(
                    card = toolCardOrNull,
                    callId = item.callId,
                    sessionId = sessionId,
                    sessionStore = sessionStore,
                    state = state,
                    rawText = item.text,
                    onOpenQuestions = onOpenQuestions,
                    toolActive = toolActive,
                    edge = edge,
                )
            }
        }
        else -> {
            val context = if (contextMode == ContextBlockMode.HIDDEN) null else InjectedContext.parse(item.text, item.sourceKind)
            when {
                context != null -> ContextBlockRow(context = context, mode = contextMode, edge = edge)
                contextMode == ContextBlockMode.HIDDEN && InjectedContext.isInjected(item.text, item.sourceKind) -> Unit
                item.kind == TranscriptItem.Kind.REASONING -> ReasoningRow(item = item, edge = edge)
                isMachineNote(item) && item.attachmentList.isEmpty() && !OffloadedImages.hasImages(item.text) && item.delivery == null -> MachineNoteRow(item = item, edge = edge)
                item.kind == TranscriptItem.Kind.ASSISTANT && LocalActivityItem.current != null -> {
                    var expanded by remember(item.id) { mutableStateOf(false) }
                    ProcessRow(
                        edge = edge, icon = WhaleIcons.Agent, title = stringResource(R.string.session_role_agent),
                        expanded = expanded, detail = if (expanded) null else firstLine(item.text),
                        onToggle = { expanded = !expanded },
                        content = if (expanded) {
                            { ProseItemCard(item, sessionStore, state, sessionId, false, false, false, onForkFromRow) }
                        } else null,
                    )
                }
                else -> ProseItemCard(
                    item = item,
                    sessionStore = sessionStore,
                    state = state,
                    sessionId = sessionId,
                    waitsForTurn = waitsForTurn,
                    compact = compact,
                    keepsFooter = keepsFooter,
                    onForkFromRow = onForkFromRow,
                )
            }
        }
    }
}

@Composable
private fun ProseItemCard(
    item: TranscriptItem,
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    waitsForTurn: Boolean,
    compact: Boolean,
    keepsFooter: Boolean,
    onForkFromRow: (TranscriptItem) -> Unit,
) {
    val colors = WhaleTheme.colors
    val isPerson = item.kind == TranscriptItem.Kind.USER && item.author == TranscriptItem.Author.PERSON
    val isReply = item.kind == TranscriptItem.Kind.ASSISTANT
    var revealed by remember(item.id) { mutableStateOf(false) }
    val queued = waitsForTurn && item.delivery == null
    val extraAttachments = remember(item.displayText, item.attachmentList) { OffloadedImages.attachmentsOutsideInline(item.displayText, item.attachmentList) }
    val body: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (extraAttachments.isNotEmpty()) {
                MessageAttachmentsRow(attachments = extraAttachments, sessionStore = sessionStore, state = state)
            }
            if (item.displayText.isNotBlank()) {
                ProseSegments(body = item.displayText, markdown = isReply, sessionStore = sessionStore, state = state, sessionId = sessionId)
            }
            if (item.delivery != null) DeliveryStatusRow(item = item, state = state, sessionStore = sessionStore)
        }
    }
    val footer: @Composable () -> Unit = {
        AnimatedVisibility(revealed || queued || item.streaming || keepsFooter || (!isPerson && !isReply)) {
            MessageFooter(item = item, waitsForTurn = queued, showMenu = !compact, onForkFromRow = onForkFromRow)
        }
    }
    // Not clickable(): that merges the whole message into one spoken button and hides its links and paragraphs.
    val reveal = if (compact) Modifier else Modifier.pointerInput(item.id) { detectTapGestures(onTap = { revealed = !revealed }) }
    when {
        isPerson -> Column(modifier = Modifier.fillMaxWidth().padding(start = 48.dp, top = 4.dp), horizontalAlignment = Alignment.End) {
            Surface(
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp),
                color = if (colors.isDark) colors.pressed else colors.accentSoft,
                contentColor = colors.text,
            ) {
                Box(modifier = reveal.padding(horizontal = 15.dp, vertical = 10.dp)) { body() }
            }
            footer()
        }
        // The reply is the page itself: no frame, so it reads as text and the folded work around it recedes.
        isReply -> Column(modifier = Modifier.fillMaxWidth()) {
            Box(reveal.fillMaxWidth()) { body() }
            footer()
        }
        else -> {
            val isNotice = item.kind == TranscriptItem.Kind.NOTICE
            val accent = when {
                item.isError -> colors.danger
                isNotice -> colors.warning
                else -> colors.textMuted
            }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = if (isNotice || item.isError) colors.soft(accent) else colors.card,
                contentColor = colors.text,
            ) {
                Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 11.dp, bottom = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (isNotice) stringResource(R.string.session_role_notice) else authorDisplayLabel(item.author),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                    )
                    body()
                    footer()
                }
            }
        }
    }
}

@Composable
private fun MessageFooter(
    item: TranscriptItem,
    waitsForTurn: Boolean,
    showMenu: Boolean,
    onForkFromRow: (TranscriptItem) -> Unit,
) {
    val colors = WhaleTheme.colors
    val clipboard = LocalClipboardManager.current
    var menuOpen by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
    Row(modifier = Modifier.heightIn(min = 34.dp).padding(top = 2.dp).then(if (showMenu && item.text.isNotBlank()) Modifier.offset(x = (-8).dp) else Modifier), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        if (item.streaming) CircularProgressIndicator(modifier = Modifier.padding(end = 6.dp).size(12.dp), strokeWidth = 1.5.dp, color = colors.running)
        if (item.text.isNotBlank() && showMenu) IconAction(
            if (copied) WhaleIcons.Check else WhaleIcons.Copy, stringResource(R.string.session_copy_text),
            { clipboard.setText(AnnotatedString(item.text)); copied = true },
            size = 32.dp, iconSize = 15.dp, tint = if (copied) colors.success else colors.textFaint,
        )
        if (showMenu) Box {
            IconAction(WhaleIcons.More, stringResource(R.string.session_message_actions), { menuOpen = true }, size = 32.dp, iconSize = 16.dp, tint = colors.textFaint)
            WhaleMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                rowUsageText(item.usage, item.totalTokens, item.timing, item.step)?.let { usage -> MenuCaption(usage) }
                WhaleMenuItem(
                    label = stringResource(R.string.session_copy_text),
                    icon = WhaleIcons.Copy,
                    onClick = {
                        menuOpen = false
                        clipboard.setText(AnnotatedString(item.text))
                    },
                )
                if (item.seq != null) {
                    WhaleMenuItem(
                        label = stringResource(R.string.session_fork_topic_thread_here),
                        icon = WhaleIcons.Thread,
                        onClick = {
                            menuOpen = false
                            onForkFromRow(item)
                        },
                    )
                }
            }
        }
        formatClock(item.time)?.let { RowMetaText(it, Modifier.padding(horizontal = 4.dp)) }
        if (waitsForTurn) RowMetaText(stringResource(R.string.session_queued_after_turn))
    }
}

@Composable
private fun DeliveryStatusRow(item: TranscriptItem, state: SessionState, sessionStore: SessionStore) {
    val scope = rememberCoroutineScope()
    val matching: OutboxEntry? = state.outbox.firstOrNull { it.id == item.outboxEntryId }
        ?: state.outbox.lastOrNull { it.text == item.text && (it.failure != null) == (item.delivery == TranscriptItem.Delivery.FAILED) }
    val isFailed = item.delivery == TranscriptItem.Delivery.FAILED
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                imageVector = if (isFailed) WhaleIcons.Warning else WhaleIcons.Queued,
                contentDescription = null,
                tint = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = if (isFailed) item.deliveryFailure ?: stringResource(R.string.session_prompt_refused_by_host) else stringResource(R.string.session_queued_until_link_back),
                style = MaterialTheme.typography.labelSmall,
                color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QuietButton(onClick = {
                scope.launch {
                    if (matching != null) sessionStore.retryOutboxEntry(matching.id) else sessionStore.retryOutbox()
                }
            }) { Text(stringResource(R.string.session_retry_now)) }
            if (matching != null) {
                QuietButton(onClick = { scope.launch { sessionStore.discardOutboxEntry(matching.id) } }) {
                    Text(stringResource(R.string.session_discard), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun ProseSegments(
    body: String,
    markdown: Boolean,
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
) {
    val segments = remember(body) { OffloadedImages.segments(body) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { segment ->
            when (segment) {
                is MessageSegment.Text -> if (markdown) MarkdownText(markdown = segment.value) else WhaleSelectionContainer {
                    Text(segment.value, style = proseTextStyle())
                }
                is MessageSegment.Image -> OffloadedImageCard(image = segment.image, sessionStore = sessionStore, state = state, sessionId = sessionId)
            }
        }
    }
}

@Composable
private fun OffloadedImageCard(image: OffloadedImage, sessionStore: SessionStore, state: SessionState, sessionId: String) {
    val presentation = state.toolImagePresentation(image.path)
    LaunchedEffect(image.path, state.servesToolImages) {
        if (state.servesToolImages) sessionStore.requestToolImage(image.path, sessionId)
    }
    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(image.fileName, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.weight(1f))
                if (image.detailText.isNotBlank()) RowMetaText(image.detailText)
            }
            ToolImagePresentationContent(presentation = presentation, path = image.path, sessionId = sessionId, sessionStore = sessionStore)
        }
    }
}


@Composable
private fun RowSpinner() = CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.6.dp, color = WhaleTheme.colors.running)

/** One line of agent work. Neighbouring lines share a block: only the ends of a run are rounded. */
@Composable
private fun ProcessRow(
    edge: RunEdge,
    icon: ImageVector,
    title: String,
    expanded: Boolean,
    onToggle: (() -> Unit)?,
    detail: String? = null,
    toggleDescription: String? = null,
    titleColor: Color = WhaleTheme.colors.textMuted,
    status: String? = null,
    trailing: @Composable () -> Unit = {},
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val activityItem = LocalActivityItem.current
    if (activityItem != null) {
        ActivityStep(activityItem, edge, icon, title, detail, titleColor, expanded, onToggle, toggleDescription, status, trailing, content)
        return
    }
    val colors = WhaleTheme.colors
    val top = if (edge.opens) 14.dp else 0.dp
    val bottom = if (edge.closes) 14.dp else 0.dp
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom),
        color = colors.card,
    ) {
        Column(Modifier.padding(top = if (edge.opens) 4.dp else 0.dp, bottom = if (edge.closes) 4.dp else 0.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .then(if (onToggle != null) Modifier.clickable(onClickLabel = toggleDescription, onClick = onToggle) else Modifier)
                    .semantics { if (status != null) stateDescription = status }
                    .heightIn(min = 38.dp).padding(start = 14.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = if (titleColor == colors.danger) colors.danger else colors.textFaint)
                Spacer(Modifier.width(11.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = if (expanded && titleColor == colors.textMuted) colors.text else titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (detail.isNullOrBlank()) Modifier.weight(1f) else Modifier.widthIn(max = 150.dp),
                )
                if (!detail.isNullOrBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                }
                trailing()
                if (onToggle != null) FoldChevron(open = expanded, contentDescription = null, modifier = Modifier.padding(start = 6.dp).size(14.dp))
            }
            if (content != null) {
                CompositionLocalProvider(LocalInsetWell provides true) {
                    Column(modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
                }
            }
        }
    }
}

private fun firstLine(text: String): String =
    text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().replace("**", "").take(160)

@Composable
private fun ReasoningRow(item: TranscriptItem, edge: RunEdge) {
    var expandedByHand by remember(item.id) { mutableStateOf<Boolean?>(null) }
    val expanded = item.isExpanded(expandedByHand)
    ProcessRow(
        edge = edge,
        icon = WhaleIcons.Thought,
        title = stringResource(R.string.session_reasoning_label),
        detail = if (expanded) null else remember(item.text) { firstLine(item.text) },
        expanded = expanded,
        onToggle = { expandedByHand = !expanded },
        toggleDescription = if (expanded) stringResource(R.string.session_hide_reasoning) else stringResource(R.string.session_show_reasoning),
        trailing = { if (item.streaming) RowSpinner() },
        content = if (expanded && item.text.isNotEmpty()) {
            { ThoughtBody(text = item.text, live = item.isLiveThought && LocalKeepActivityOpen.current == null) }
        } else null,
    )
}

/** Thinking hangs off a rail under its icon, in line with the title. While it streams, a fixed window follows the newest line. */
@Composable
private fun ThoughtBody(text: String, live: Boolean) {
    val scroll = rememberScrollState()
    val dragged by scroll.interactionSource.collectIsDraggedAsState()
    var following by remember { mutableStateOf(true) }
    if (live) LaunchedEffect(scroll) {
        snapshotFlow { scroll.canScrollForward to dragged }.collect { (more, byHand) ->
            if (!more) following = true else if (byHand) following = false
        }
    }
    if (live) LaunchedEffect(scroll) {
        snapshotFlow { scroll.maxValue }.collect { if (following && it != Int.MAX_VALUE) scroll.scrollTo(it) }
    }
    val rail = WhaleTheme.colors.pressed
    Box(
        Modifier.fillMaxWidth()
            .drawBehind { drawRoundRect(rail, Offset(8.5.dp.toPx(), 0f), Size(2.dp.toPx(), size.height), CornerRadius(1.dp.toPx())) }
            .padding(start = 28.dp)
            .then(if (live) Modifier.heightIn(max = ActivityWindowHeight).fadedTop(WhaleTheme.colors.card) { scroll.value > 0 }.verticalScroll(scroll) else Modifier),
    ) { MarkdownText(text, quiet = true) }
}

/** Lines leaving the top of a window dissolve instead of being cut in half. */
internal fun Modifier.fadedTop(ground: Color, active: () -> Boolean): Modifier = drawWithContent {
    drawContent()
    if (active()) drawRect(Brush.verticalGradient(listOf(ground, ground.copy(alpha = 0f)), endY = 28.dp.toPx()), size = Size(size.width, 28.dp.toPx()))
}

/** Host reminders, state anchors and raw tool relays: nobody said them, so they stay folded behind one line. */
@Composable
private fun MachineNoteRow(item: TranscriptItem, edge: RunEdge) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    ProcessRow(
        edge = edge,
        icon = if (item.isError) WhaleIcons.Warning else WhaleIcons.Info,
        title = item.toolName.ifBlank { authorDisplayLabel(item.author) },
        titleColor = if (item.isError) WhaleTheme.colors.danger else WhaleTheme.colors.textMuted,
        detail = if (expanded) null else remember(item.text) { firstLine(item.text) },
        expanded = expanded,
        onToggle = { expanded = !expanded },
        content = if (expanded) {
            { OutputWell(item.text) }
        } else null,
    )
}

@Composable
private fun ContextBlockRow(context: InjectedContext, mode: ContextBlockMode, edge: RunEdge) {
    if (!mode.drawsSurface) return
    var expanded by remember(context.title, context.body.hashCode()) { mutableStateOf(false) }
    val open = expanded && mode.allowsBody
    ProcessRow(
        edge = edge,
        icon = WhaleIcons.Context,
        title = context.title,
        detail = if (open) null else context.skill?.description?.takeIf { it.isNotBlank() } ?: mode.secondaryLine(context),
        expanded = open,
        onToggle = if (mode.allowsBody) ({ expanded = !expanded }) else null,
        content = if (open) {
            { OutputWell(context.body) }
        } else null,
    )
}

@Composable
fun ToolCardView(
    card: ToolCard,
    callId: String,
    sessionId: String,
    sessionStore: SessionStore,
    state: SessionState,
    rawText: String,
    onOpenQuestions: () -> Unit,
    edge: RunEdge = RunEdge.SINGLE,
    toolActive: Boolean = true,
) {
    var expanded by remember(callId, card.name) { mutableStateOf(false) }
    val imagePaths = remember(card.blocks) {
        card.blocks.filterIsInstance<ToolBlock.Image>().map { it.image.path }
    }
    LaunchedEffect(imagePaths, state.servesToolImages, sessionId) {
        if (state.servesToolImages) {
            for (path in imagePaths) sessionStore.requestToolImage(path, sessionId)
        }
    }

    val hiddenForSession = state.questions.filter { it.sessionID == sessionId && it.key in state.hiddenQuestionKeys }
    val hiddenForCall = hiddenForSession.filter { it.callID == callId }
    val reopenCount = if (hiddenForCall.isNotEmpty()) hiddenForCall.size else hiddenForSession.size

    val failed = card.status == ToolCard.Status.FAILED
    val brokenImages = imagePaths.filter { state.toolImagePresentation(it).sentence != null }
    val offersQuestions = card.name == "ask_user_question" && hiddenForSession.isNotEmpty() && (card.status == ToolCard.Status.RUNNING || hiddenForCall.isNotEmpty())
    val hasContent = expanded || brokenImages.isNotEmpty() || offersQuestions

    ProcessRow(
        edge = edge,
        icon = toolKindIcon(card.kind),
        title = if (card.title == card.kind.label) toolKindLabel(card.kind) else card.title,
        titleColor = if (failed) WhaleTheme.colors.danger else WhaleTheme.colors.textMuted,
        status = stringResource(
            when (card.status) {
                ToolCard.Status.RUNNING -> if (toolActive) R.string.session_status_running_state else R.string.session_activity_unconfirmed
                ToolCard.Status.FAILED -> R.string.session_status_failed_cd
                ToolCard.Status.OK -> R.string.session_status_finished_state
            },
        ),
        detail = card.summary,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        toggleDescription = if (expanded) stringResource(R.string.session_collapse_tool_call) else stringResource(R.string.session_expand_tool_call),
        trailing = {
            card.notes.take(if (LocalActivityItem.current != null && !expanded) 0 else if (expanded) 2 else 1).forEach { note ->
                RowMetaText(note, modifier = Modifier.padding(start = 6.dp).widthIn(max = 88.dp))
            }
            Spacer(Modifier.width(6.dp))
            when (card.status) {
                ToolCard.Status.RUNNING -> if (toolActive) RowSpinner() else {
                    RowMetaText(stringResource(R.string.session_activity_unconfirmed), Modifier.widthIn(max = 112.dp))
                }
                ToolCard.Status.FAILED -> Icon(WhaleIcons.Error, contentDescription = null, tint = WhaleTheme.colors.danger, modifier = Modifier.size(15.dp))
                ToolCard.Status.OK -> Unit
            }
        },
        content = if (!hasContent) null else {
            {
                if (expanded) ToolCardDetail(card, rawText, sessionId, sessionStore, state, toolActive)
                for (path in brokenImages) {
                    val presentation = state.toolImagePresentation(path)
                    val sentence = presentation.sentence ?: continue
                    if (presentation is ToolImagePresentation.Failed) {
                        SessionBanner(
                            text = sentence,
                            isError = true,
                            actionLabel = stringResource(R.string.session_try_again),
                            onAction = { sessionStore.retryToolImage(path, sessionId) },
                        )
                    } else if (!expanded) {
                        Text(sentence, style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.warning)
                    }
                }
                if (offersQuestions) {
                    SecondaryButton(
                        onClick = {
                            sessionStore.reopenHiddenQuestions(sessionId, callId)
                            onOpenQuestions()
                        },
                    ) {
                        Text(if (reopenCount == 1) stringResource(R.string.session_open_the_question) else stringResource(R.string.session_open_hidden_questions_count, reopenCount))
                    }
                }
            }
        },
    )
}

@Composable
internal fun ToolImageBlock(ref: ImageRef, sessionId: String, sessionStore: SessionStore, state: SessionState) {
    val presentation = state.toolImagePresentation(ref.path)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(ref.path.substringAfterLast('/'), style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.weight(1f))
            if (ref.width != null && ref.height != null) {
                Text("${ref.width}x${ref.height}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        ToolImagePresentationContent(presentation = presentation, path = ref.path, sessionId = sessionId, sessionStore = sessionStore)
    }
}

@Composable
private fun ToolImagePresentationContent(
    presentation: ToolImagePresentation,
    path: String,
    sessionId: String,
    sessionStore: SessionStore,
) {
    when (presentation) {
        is ToolImagePresentation.Image -> {
            val bitmap = rememberDecodedBitmap(presentation.bytes)
            var zoom by remember(presentation) { mutableStateOf(false) }
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = stringResource(R.string.session_tool_image_cd, path.substringAfterLast('/')),
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { zoom = true },
                )
                if (zoom) {
                    Dialog(onDismissRequest = { zoom = false }) {
                        Surface(shape = RoundedCornerShape(12.dp)) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row { Spacer(Modifier.weight(1f)); IconButton(onClick = { zoom = false }) { Icon(WhaleIcons.Close, contentDescription = stringResource(R.string.session_close_image)) } }
                                Image(bitmap = bitmap, contentDescription = path, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        ToolImagePresentation.Loading -> BusyInline(stringResource(R.string.session_loading_image))
        ToolImagePresentation.Waiting -> QuietButton(onClick = { sessionStore.requestToolImage(path, sessionId) }) { Text(stringResource(R.string.session_load_image)) }
        is ToolImagePresentation.Failed -> SecondaryButton(onClick = { sessionStore.retryToolImage(path, sessionId) }) { Text(stringResource(R.string.session_retry_image_with_code, presentation.code)) }
        ToolImagePresentation.TooLarge -> Text(dev.dsh.whale.session.model.SessionStrings.toolImageTooLarge(dev.dsh.whale.core.ProtocolV1.MAX_FRAME_BYTES.toLong()), style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.warning)
        ToolImagePresentation.Chip -> Unit
    }
}

@Composable
private fun MessageAttachmentsRow(attachments: List<MessageAttachment>, sessionStore: SessionStore, state: SessionState) {
    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        attachments.forEach { attachment -> MessageAttachmentTile(attachment = attachment, sessionStore = sessionStore, state = state) }
    }
}

@Composable
internal fun MessageAttachmentTile(attachment: MessageAttachment, sessionStore: SessionStore, state: SessionState) {
    val cached = state.remoteAttachments[attachment.attachmentId]?.bytes
    var bytes by remember(attachment.attachmentId, cached) { mutableStateOf(cached) }
    var failed by remember(attachment.attachmentId) { mutableStateOf(false) }
    var zoom by remember(attachment.attachmentId) { mutableStateOf(false) }
    var loading by remember(attachment.attachmentId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(attachment.attachmentId, state.selectedSessionId, state.liveEpoch, state.isLive) {
        if (state.isLive && cached == null && attachment.isFetchable) {
            failed = false
            val loaded = sessionStore.loadAttachment(attachment)
            if (loaded != null) {
                bytes = loaded
                failed = false
            } else {
                failed = attachment.attachmentId in sessionStore.state.value.attachmentFailures
            }
        }
    }

    val bitmap = rememberDecodedBitmap(bytes)
    Surface(
        modifier = Modifier.size(104.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        onClick = { if (bitmap != null) zoom = true },
    ) {
        if (bitmap != null) {
            Image(bitmap = bitmap, contentDescription = attachment.name ?: stringResource(R.string.session_attached_image), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Column(
                modifier = Modifier.fillMaxSize().padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = if (failed) WhaleIcons.Warning else WhaleIcons.External,
                    contentDescription = null,
                    tint = if (failed) WhaleTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = attachment.name ?: if (attachment.isFetchable) stringResource(R.string.session_image_fallback) else stringResource(R.string.session_attached_image),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (failed && attachment.isFetchable) {
                    QuietButton(
                        onClick = {
                            if (loading) return@QuietButton
                            loading = true
                            scope.launch {
                                val loaded = sessionStore.retryAttachment(attachment.attachmentId)
                                loading = false
                                if (loaded != null) { bytes = loaded; failed = false }
                            }
                        },
                        enabled = !loading,
                        modifier = Modifier.heightIn(min = 28.dp),
                    ) { Text(if (loading) "…" else stringResource(R.string.session_retry), style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
    if (zoom && bitmap != null) {
        Dialog(onDismissRequest = { zoom = false }) {
            Surface(shape = RoundedCornerShape(12.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row {
                        Text(attachment.name ?: stringResource(R.string.session_image_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = { zoom = false }) { Icon(WhaleIcons.Close, contentDescription = stringResource(R.string.session_close)) }
                    }
                    Image(bitmap = bitmap, contentDescription = attachment.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun SubagentThreadCard(
    thread: SubagentThread,
    isExpanded: Boolean,
    notice: String?,
    sessionStore: SessionStore,
    state: SessionState,
    onToggle: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenQuestions: () -> Unit,
    onForkFromRow: (TranscriptItem) -> Unit,
    call: (@Composable () -> Unit)? = null,
) {
    val elapsed = thread.elapsedMillis(System.currentTimeMillis())
    val eventsPart = if (thread.eventCount == 1) stringResource(R.string.session_event_one) else stringResource(R.string.session_events_count, thread.eventCount)
    val elapsedText = formatElapsed(elapsed)
    val elapsedPart = when {
        elapsedText == null -> null
        thread.state == SubagentThread.State.RUNNING -> stringResource(R.string.session_elapsed_so_far, elapsedText)
        else -> elapsedText
    }
    val tokenCount = thread.tokens
    val tokensPart = if (tokenCount != null) stringResource(R.string.session_ctx_tokens_short, WireSize.tokens(tokenCount.toLong())) else null
    val summary = listOfNotNull(eventsPart, elapsedPart, tokensPart).joinToString(" · ")

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxWidth().subagentToggle(onToggle).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.session_subagent_run_label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = subagentThreadTitle(thread),
                            style = MaterialTheme.typography.titleSmall,
                            color = if (thread.state == SubagentThread.State.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val dotColor = when (thread.state) {
                            SubagentThread.State.RUNNING -> WhaleTheme.colors.running
                            SubagentThread.State.SETTLED -> WhaleTheme.colors.success
                            SubagentThread.State.FAILED -> MaterialTheme.colorScheme.error
                            SubagentThread.State.RESTORED -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        RunDot(color = dotColor, live = thread.state == SubagentThread.State.RUNNING)
                        if (!thread.mode.isNullOrBlank()) RowMetaText(thread.mode)
                        RowMetaText(subagentStateLabel(thread.state))
                        RowMetaText(summary)
                    }
                }
                IconButton(onClick = { onOpenSession(thread.childId) }, modifier = Modifier.size(36.dp)) {
                    Icon(WhaleIcons.External, contentDescription = stringResource(R.string.session_open_session), modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
                FoldChevron(open = isExpanded, contentDescription = if (isExpanded) stringResource(R.string.session_close_subagent_run) else stringResource(R.string.session_open_subagent_run))
            }
            if (!notice.isNullOrBlank()) {
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isExpanded) {
                HorizontalDivider()
                call?.invoke()
                when {
                    thread.isLoaded -> {
                        val rows = remember(thread.process) { thread.process.map { TimelineItem.Row(it) }.let { it.zip(runEdges(it)) } }
                        Column { rows.forEach { (row, edge) ->
                        val child = row.item
                        if (edge == null || edge.opens) Spacer(Modifier.height(8.dp))
                        TranscriptItemCard(
                            item = child,
                            sessionStore = sessionStore,
                            state = state,
                            sessionId = thread.childId,
                            contextMode = ContextBlockMode.FOLDED,
                            compact = true,
                            toolActive = thread.state == SubagentThread.State.RUNNING,
                            waitsForTurn = false,
                            onOpenSession = onOpenSession,
                            onOpenQuestions = onOpenQuestions,
                            onForkFromRow = onForkFromRow,
                            edge = edge ?: RunEdge.SINGLE,
                        )
                        } }
                    }
                    thread.replies.isEmpty() -> {
                        if (thread.state == SubagentThread.State.RUNNING) BusyInline(stringResource(R.string.session_subagent_is_running)) else Text(stringResource(R.string.session_nothing_from_agent_yet), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> thread.replies.forEach { row ->
                        if (row.kind == SubagentThreadRow.Kind.NOTICE) HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(if (row.kind == SubagentThreadRow.Kind.NOTICE) stringResource(R.string.session_settled) else stringResource(R.string.session_reply_label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                formatClock(row.time)?.let { RowMetaText(it) }
                            }
                            MarkdownText(markdown = row.text)
                        }
                    }
                }
            }
        }
    }
}

// Keep the header accessible as a button without merging the whole Markdown body into it.
// Unconsumed taps (including padding) toggle the card; links and explicit actions keep priority.
@Composable
private fun Modifier.subagentToggle(onToggle: () -> Unit): Modifier {
    val toggle by rememberUpdatedState(onToggle)
    return pointerInput(Unit) { detectTapGestures { toggle() } }
}

@Composable
internal fun TaskMessageCard(
    item: TranscriptItem, task: TaskMessage, peerTitle: String?, onOpenSession: (String) -> Unit,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    val toggle = { expanded = !expanded }
    val direction = when (task.kind) {
        TaskMessage.Kind.RELAY -> stringResource(R.string.session_task_from_subagent)
        TaskMessage.Kind.SENT -> stringResource(R.string.session_task_to_subagent)
        TaskMessage.Kind.NOTICE -> stringResource(R.string.session_task_subagent_stopped)
    }
    val peer = task.peerSessionId?.takeIf { it.isNotBlank() }
    val meta = listOfNotNull(
        peer?.let { subagentTitle(it, peerTitle) },
        if (task.isMerged) stringResource(R.string.session_messages_count, task.count) else null,
        formatClock(item.time),
    ).joinToString(" · ")
    SectionCard {
        Column(Modifier.fillMaxWidth().subagentToggle(toggle).padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(Modifier.fillMaxWidth().clickable(onClick = toggle).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(WhaleIcons.Agent, null, Modifier.size(17.dp), tint = WhaleTheme.colors.textMuted)
                Column(Modifier.weight(1f)) {
                    Text(direction, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (meta.isNotEmpty()) RowMetaText(meta)
                }
                if (peer != null) IconAction(WhaleIcons.External, stringResource(R.string.session_open_peer_session),
                    onClick = { onOpenSession(peer) }, iconSize = 17.dp)
                FoldChevron(expanded, stringResource(if (expanded) R.string.session_code_show_less else R.string.ops_tap_to_expand))
            }
            if (expanded && item.text.isNotBlank()) MarkdownText(item.text, Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
    }
}

@Composable
private fun JobNoticeCard(notice: JobNotice, time: Double?) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.session_background_job_label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                formatClock(time)?.let { RowMetaText(it) }
            }
            Text(notice.subject, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                notice.status?.let { status ->
                    Text(jobStatusDisplayText(status), style = MaterialTheme.typography.labelSmall, color = statusColorForWord(jobStatusColorRole(status)))
                }
                notice.detail?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun TopicThreadHeadCard(placement: TopicThreadPlacement, onOpen: () -> Unit) {
    val thread = placement.thread
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
    ) {
        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(WhaleIcons.Run, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(thread.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_topic_thread_fallback_title, thread.id.takeLast(8)), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RowMetaText(stringResource(R.string.session_topic_threads_label))
                    RowMetaText(stringResource(R.string.session_on_this_phone))
                    relativeTimeText(thread.createdAt)?.let { RowMetaText(it) }
                }
                if (placement.anchorMissing) {
                    Text(
                        text = stringResource(R.string.session_topic_thread_anchor_missing),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(WhaleIcons.External, contentDescription = stringResource(R.string.session_open_topic_thread_session), modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun shortPath(path: String): String = pathSegments(path).takeLast(2).joinToString("/").ifEmpty { path }
