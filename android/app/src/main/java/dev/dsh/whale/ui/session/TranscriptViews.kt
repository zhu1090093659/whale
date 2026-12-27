package dev.dsh.whale.ui.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import dev.dsh.whale.session.model.TranscriptRender
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.model.pathSegments
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.CodeWell
import dev.dsh.whale.ui.components.DiffLineKind
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.UnifiedDiffPanel
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.proseTextStyle
import dev.dsh.whale.ui.components.unifiedDiff
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val REMEMBERED_SURFACE_LIMIT = 24
private const val COLLAPSED_CALLS = 3

/** Past the end of any row: the list clamps it, which lands on the last row's bottom instead of its top. */
private const val TAIL_OFFSET = 1_000_000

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
) {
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
    // Hidden context rows keep their slot, so jump and history anchors stay valid, but take no space or run edge.
    val hiddenKeys = remember(timelineItems, contextMode) {
        if (contextMode != ContextBlockMode.HIDDEN) emptySet() else timelineItems.filter(::isHiddenContext).mapTo(HashSet()) { it.key }
    }
    val edges = remember(timelineItems, hiddenKeys) {
        val shown = timelineItems.filter { it.key !in hiddenKeys }
        shown.zip(runEdges(shown)).mapNotNull { (entry, edge) -> edge?.let { entry.key to it } }.toMap()
    }
    val footed = remember(timelineItems) { replyEnds(timelineItems) }
    val toolGroups = remember(timelineItems) { toolRunGroups(timelineItems) }
    val toolGroupByMember = remember(toolGroups) { toolGroups.flatMap { group -> group.members.map { it.key to group } }.toMap() }
    val manualToolGroups = remember(sessionId) { mutableStateMapOf<String, Boolean>() }
    val runningToolGroups = remember(sessionId) { mutableStateOf(emptySet<String>()) }
    val runningGroupKeys = toolGroups.filter { it.running }.mapTo(LinkedHashSet()) { it.key }
    LaunchedEffect(runningGroupKeys) {
        for (key in runningToolGroups.value - runningGroupKeys) manualToolGroups.remove(key)
        runningToolGroups.value = runningGroupKeys
    }
    // A tap on the text is invisible to a screen reader, so every message keeps its actions while one is exploring.
    val context = LocalContext.current
    val spoken = remember(context) { context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true }
    val provenanceText = state.openSessionProvenance?.takeIf { state.historyExplanation == null }
    val transcriptBody = TranscriptRender.body(
        state.transcript.size, state.historyStatus, state.historyExplanation, state.emptyByDesign,
    )
    val headerItemCount = 1 + (if (provenanceText != null) 1 else 0)
    val contentItemCount = if (transcriptBody is TranscriptRender.Body.EmptyBody) 1 else timelineItems.size
    val lazyItemCount = headerItemCount + contentItemCount
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // layoutInfo changes on every measure pass; reading it in composition would remeasure, and so loop forever.
    val hasRows by remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount > 2 } }
    val viewportCount by remember(listState) { derivedStateOf { listState.layoutInfo.visibleItemsInfo.size } }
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
                val idx = timelineItems.indexOfFirst { (it as? TimelineItem.Row)?.item?.id == anchor }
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
            val idx = timelineItems.indexOfFirst { (it as? TimelineItem.Row)?.item?.id == jumpRowId }
            if (idx >= 0) {
                atTail = false
                listState.animateScrollToItem(idx + headerItemCount)
            }
        }
    }

    var automaticPages by remember(sessionId) { mutableStateOf(0) }
    LaunchedEffect(state.canLoadOlderHistory, state.loadingOlderHistory, state.historyPrepend, viewportCount) {
        if (EarlierHistory.shouldAutoLoad(state.canLoadOlderHistory, state.loadingOlderHistory, listState.canScrollBackward, automaticPages)) {
            automaticPages += 1
            sessionStore.loadOlderHistory()
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (state.aligning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().heightIn(min = 2.dp))
        }
        Column(modifier = Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            state.olderHistoryNote?.let { note ->
                SessionBanner(
                    text = note,
                    isError = state.olderHistoryFailed,
                    actionLabel = if (state.olderHistoryFailed && !state.loadingOlderHistory) stringResource(R.string.session_try_again) else null,
                    onAction = if (state.olderHistoryFailed && !state.loadingOlderHistory) {
                        ({ scope.launch { sessionStore.loadOlderHistory() } })
                    } else null,
                )
            }
            if (state.snapshotErrorCode != null && state.transcript.isNotEmpty()) {
                SessionBanner(
                    text = stringResource(R.string.session_baseline_refresh_failed, state.snapshotErrorCode.orEmpty()),
                    isError = true,
                    actionLabel = if (state.isLive) stringResource(R.string.session_retry) else stringResource(R.string.session_reconnect),
                    onAction = {
                        scope.launch {
                            if (state.isLive) sessionStore.refreshTranscript() else sessionStore.reconnect("snapshot-retry")
                        }
                    },
                )
            }
            if (!state.isLive && state.transcript.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.session_disconnected_local_rows),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            ) {
                item(key = "earlier-history", contentType = "earlier") {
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
                            onRetry = { scope.launch { sessionStore.openSession(sessionId) } },
                            onReconnect = { sessionStore.reconnect("history-retry") },
                        )
                    }
                } else {
                    items(items = timelineItems, key = { it.key }, contentType = { it::class }) { entry ->
                        if (entry.key in hiddenKeys) return@items
                        val edge = edges[entry.key]
                        val group = toolGroupByMember[entry.key]
                        val groupExpanded = group?.let { manualToolGroups[it.key] ?: it.running } ?: true
                        if (group != null && entry.key != group.key && !groupExpanded) return@items
                        Column {
                        if (group != null && entry.key == group.key) {
                            ToolGroupHeader(group = group, expanded = groupExpanded, onToggle = { manualToolGroups[group.key] = !groupExpanded })
                        }
                        if (group == null || groupExpanded) Box(modifier = Modifier.padding(top = if (edge != null && !edge.opens) 0.dp else 14.dp)) { when (entry) {
                            is TimelineItem.Row -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val inlineSurfaceKey = "$sessionId/${entry.item.callId}"
                                TranscriptItemCard(
                                    item = entry.item,
                                    sessionStore = sessionStore,
                                    state = state,
                                    sessionId = sessionId,
                                    contextMode = contextMode,
                                    uiSurfaceOverride = state.uiSurfaces[inlineSurfaceKey] ?: rememberedSurfaces[inlineSurfaceKey],
                                    waitsForTurn = entry.waitsForTurn,
                                    onOpenSession = onOpenSession,
                                    onOpenQuestions = onOpenQuestions,
                                    onForkFromRow = onForkFromRow,
                                    edge = edge ?: RunEdge.SINGLE,
                                    keepsFooter = spoken || entry.key in footed,
                                )
                                entry.thread?.let { thread ->
                                    SubagentThreadCard(
                                        thread = thread,
                                        isExpanded = entry.threadExpanded,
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
                                thread = entry.thread,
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
                            is TimelineItem.Gap -> TranscriptGapCard(
                                entry = entry,
                                onRetry = { scope.launch { sessionStore.refreshTranscript() } },
                            )
                        } }
                        }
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
private fun TranscriptEmptyBody(
    empty: TranscriptRender.Empty,
    state: SessionState,
    onRetry: () -> Unit,
    onReconnect: () -> Unit,
) {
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
                detail = if (state.snapshotErrorCode != null) stringResource(R.string.session_snapshot_error_detail, state.snapshotErrorCode.orEmpty()) else stringResource(R.string.session_nothing_on_phone_detail),
                modifier = Modifier.fillMaxWidth(),
            )
            PrimaryButton(onClick = onRetry) { Text(stringResource(R.string.session_try_again)) }
            if (!state.isLive) SecondaryButton(onClick = onReconnect) { Text(stringResource(R.string.session_reconnect_to_host)) }
        }
    }
}

@Composable
private fun TranscriptGapCard(entry: TimelineItem.Gap, onRetry: () -> Unit) {
    val text = TranscriptRender.gap(entry.gap)
    SessionBanner(
        text = "${text.title} — ${text.detail}",
        isError = true,
        actionLabel = text.action,
        onAction = if (text.action != null) onRetry else null,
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
) {
    val task = item.task
    val jobNotice = item.jobNotice
    val toolCardOrNull = item.card
    when {
        task != null -> TaskMessageCard(task = task, text = item.text, time = item.time, onOpenSession = onOpenSession)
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
    val extraAttachments = remember(item.text, item.attachmentList) { OffloadedImages.attachmentsOutsideInline(item.text, item.attachmentList) }
    val body: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (extraAttachments.isNotEmpty()) {
                MessageAttachmentsRow(attachments = extraAttachments, sessionStore = sessionStore, state = state)
            }
            if (item.text.isNotBlank()) {
                ProseSegments(body = item.text, markdown = isReply, sessionStore = sessionStore, state = state, sessionId = sessionId)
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
    val reveal = Modifier.pointerInput(item.id) { detectTapGestures(onTap = { revealed = !revealed }) }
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
                is MessageSegment.Text -> if (markdown) MarkdownText(markdown = segment.value) else SelectionContainer {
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

/** One line of agent work. Neighbouring lines share a block: only the ends of a run are rounded. */
@Composable
private fun ToolGroupHeader(group: ToolRunGroup, expanded: Boolean, onToggle: () -> Unit) {
    ProcessRow(
        edge = RunEdge.SINGLE,
        icon = WhaleIcons.Tool,
        title = stringResource(R.string.session_tool_group_count, group.members.size),
        expanded = expanded,
        onToggle = onToggle,
        toggleDescription = if (expanded) stringResource(R.string.session_collapse_tool_call) else stringResource(R.string.session_expand_tool_call),
        status = stringResource(if (group.running) R.string.session_status_running_state else R.string.session_status_finished_state),
        trailing = {
            if (group.running) CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.6.dp, color = WhaleTheme.colors.running)
        },
    )
}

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
                    color = titleColor,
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
                Column(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    }
}

private fun firstLine(text: String): String =
    text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().replace("**", "").take(160)

@Composable
private fun ReasoningRow(item: TranscriptItem, edge: RunEdge) {
    var expandedByHand by remember(item.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(item.streaming) { if (!item.streaming) expandedByHand = null }
    val expanded = item.isExpanded(expandedByHand)
    val scrollState = rememberScrollState()

    LaunchedEffect(item.text, expanded) {
        if (expanded && item.isLiveThought) scrollState.animateScrollTo(Int.MAX_VALUE)
    }

    ProcessRow(
        edge = edge,
        icon = WhaleIcons.Thought,
        title = stringResource(R.string.session_reasoning_label),
        detail = if (expanded) null else remember(item.text) { firstLine(item.text) },
        expanded = expanded,
        onToggle = { expandedByHand = !expanded },
        toggleDescription = if (expanded) stringResource(R.string.session_hide_reasoning) else stringResource(R.string.session_show_reasoning),
        trailing = { if (item.streaming) CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp) },
        content = if (expanded && item.text.isNotEmpty()) {
            {
                SelectionContainer {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = if (item.isLiveThought) Modifier.heightIn(max = 220.dp).verticalScroll(scrollState) else Modifier,
                    )
                }
            }
        } else null,
    )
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
            { SelectionContainer { Text(item.text, style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp), color = MaterialTheme.colorScheme.onSurfaceVariant) } }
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
            { SelectionContainer { Text(context.body, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant) } }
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

    val summaryBlocks = remember(card.blocks) {
        card.blocks.filterIsInstance<ToolBlock.Calls>().filter { it.calls.isNotEmpty() }
    }
    val foldedBlocks = remember(card.blocks) { card.blocks.filterNot { it is ToolBlock.Calls } }
    val hiddenForSession = state.questions.filter { it.sessionID == sessionId && it.key in state.hiddenQuestionKeys }
    val hiddenForCall = hiddenForSession.filter { it.callID == callId }
    val reopenCount = if (hiddenForCall.isNotEmpty()) hiddenForCall.size else hiddenForSession.size

    val failed = card.status == ToolCard.Status.FAILED
    val brokenImages = imagePaths.filter { state.toolImagePresentation(it).sentence != null }
    val offersQuestions = card.name == "ask_user_question" && hiddenForSession.isNotEmpty() && (card.status == ToolCard.Status.RUNNING || hiddenForCall.isNotEmpty())
    val hasContent = expanded || summaryBlocks.isNotEmpty() || brokenImages.isNotEmpty() || offersQuestions

    ProcessRow(
        edge = edge,
        icon = toolKindIcon(card.kind),
        title = if (card.title == card.kind.label) toolKindLabel(card.kind) else card.title,
        titleColor = if (failed) WhaleTheme.colors.danger else WhaleTheme.colors.textMuted,
        status = stringResource(
            when (card.status) {
                ToolCard.Status.RUNNING -> R.string.session_status_running_state
                ToolCard.Status.FAILED -> R.string.session_status_failed_cd
                ToolCard.Status.OK -> R.string.session_status_finished_state
            },
        ),
        detail = card.summary,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        toggleDescription = if (expanded) stringResource(R.string.session_collapse_tool_call) else stringResource(R.string.session_expand_tool_call),
        trailing = {
            card.notes.take(if (expanded) 2 else 1).forEach { note ->
                RowMetaText(note, modifier = Modifier.padding(start = 6.dp).widthIn(max = 88.dp))
            }
            Spacer(Modifier.width(6.dp))
            when (card.status) {
                ToolCard.Status.RUNNING -> CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.6.dp, color = WhaleTheme.colors.running)
                ToolCard.Status.FAILED -> Icon(WhaleIcons.Error, contentDescription = null, tint = WhaleTheme.colors.danger, modifier = Modifier.size(15.dp))
                ToolCard.Status.OK -> Unit
            }
        },
        content = if (!hasContent) null else {
            {
                if (expanded && card.summary.isNotBlank()) {
                    SelectionContainer { Text(card.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                summaryBlocks.forEach { block -> ToolBlockContent(block = block, expanded = expanded, sessionId = sessionId, sessionStore = sessionStore, state = state) }
                if (expanded) {
                    foldedBlocks.forEach { block -> ToolBlockContent(block = block, expanded = true, sessionId = sessionId, sessionStore = sessionStore, state = state) }
                    if (foldedBlocks.isEmpty() && summaryBlocks.isEmpty() && rawText.isNotBlank() && card.kind != ToolKind.CODE) {
                        SelectionContainer {
                            Text(rawText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                        }
                    }
                }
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
private fun ToolBlockContent(
    block: ToolBlock,
    expanded: Boolean,
    sessionId: String,
    sessionStore: SessionStore,
    state: SessionState,
) {
    when (block) {
        is ToolBlock.Text -> if (block.text.isNotBlank()) SelectionContainer {
            Text(text = block.text, style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp), maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
        }
        is ToolBlock.Code -> CodeWell(code = block.text, language = block.language, numbered = block.lines, terminal = block.language == null && block.lines == null)
        is ToolBlock.Diff -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            block.hunks.forEach { hunk ->
                val rows = remember(hunk.oldText, hunk.newText) { unifiedDiff(hunk.oldText, hunk.newText) }
                val additions = rows.count { it.kind == DiffLineKind.ADDED }
                val removals = rows.count { it.kind == DiffLineKind.REMOVED }
                UnifiedDiffPanel(rows = rows, title = shortPath(hunk.path), additions = additions, removals = removals)
            }
        }
        is ToolBlock.Items -> Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                block.title?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold) }
                block.items.forEach { item ->
                    val boxed = item.startsWith("[x] ") || item.startsWith("[ ] ")
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.Top) {
                        if (boxed) {
                            val checked = item.startsWith("[x] ")
                            Icon(if (checked) WhaleIcons.Check else WhaleIcons.Close, contentDescription = null, tint = if (checked) WhaleTheme.colors.success else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                        }
                        SelectionContainer(modifier = Modifier.weight(1f)) { Text(if (boxed) item.drop(4) else item, style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)) }
                    }
                }
            }
        }
        is ToolBlock.Links -> LinkBlockView(block)
        is ToolBlock.Matches -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            block.groups.forEach { group ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(shortPath(group.path), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    group.matches.forEach { match ->
                        Surface(shape = RoundedCornerShape(5.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
                                Text(match.lineNumber?.toString().orEmpty(), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(32.dp).padding(top = 2.dp))
                                SelectionContainer(modifier = Modifier.weight(1f)) { Text(match.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp)) }
                            }
                        }
                    }
                }
            }
        }
        is ToolBlock.KeyValues -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            block.items.forEach { kv ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(kv.key, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer { Text(kv.value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium) }
                }
            }
        }
        is ToolBlock.Image -> ToolImageBlock(ref = block.image, sessionId = sessionId, sessionStore = sessionStore, state = state)
        is ToolBlock.Calls -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val shown = if (expanded) block.calls else block.calls.take(COLLAPSED_CALLS)
            Text(
                text = stringResource(R.string.session_tools_started, block.calls.size),
                style = MaterialTheme.typography.labelSmall,
                color = WhaleTheme.colors.textFaint,
                fontWeight = FontWeight.Medium,
            )
            shown.forEach { call ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(toolKindIcon(call.kind), contentDescription = null, modifier = Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(toolKindLabel(call.kind), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (call.detail != call.kind.label) {
                        Text(text = call.detail, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
            if (block.calls.size > shown.size) RowMetaText(stringResource(R.string.session_more_calls, block.calls.size - shown.size))
        }
    }
}
@Composable
private fun LinkBlockView(block: ToolBlock.Links) {
    val uriHandler = LocalUriHandler.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        block.links.forEach { link ->
            val openable = link.url.startsWith("https://") || link.url.startsWith("http://")
            Column(
                modifier = Modifier.fillMaxWidth().clickable(enabled = openable) {
                    runCatching { uriHandler.openUri(link.url) }
                }.padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(link.title, style = MaterialTheme.typography.bodyMedium, color = if (openable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(link.url.substringAfter("://").substringBefore("/"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!link.snippet.isNullOrBlank()) {
                    Text(link.snippet, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ToolImageBlock(ref: ImageRef, sessionId: String, sessionStore: SessionStore, state: SessionState) {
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
private fun MessageAttachmentTile(attachment: MessageAttachment, sessionStore: SessionStore, state: SessionState) {
    val cached = state.remoteAttachments[attachment.attachmentId]?.bytes
    var bytes by remember(attachment.attachmentId, cached) { mutableStateOf(cached) }
    var failed by remember(attachment.attachmentId) { mutableStateOf(false) }
    var zoom by remember(attachment.attachmentId) { mutableStateOf(false) }
    var loading by remember(attachment.attachmentId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(attachment.attachmentId) {
        if (cached == null && attachment.isFetchable) {
            val loaded = sessionStore.loadAttachment(attachment)
            if (loaded != null) {
                bytes = loaded
                failed = false
            } else {
                failed = true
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
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.session_subagent_run_label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = thread.title,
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

@Composable
private fun TaskMessageCard(task: TaskMessage, text: String, time: Double?, onOpenSession: (String) -> Unit) {
    val direction = when (task.kind) {
        TaskMessage.Kind.RELAY -> stringResource(R.string.session_task_from_subagent)
        TaskMessage.Kind.SENT -> stringResource(R.string.session_task_to_subagent)
        TaskMessage.Kind.NOTICE -> stringResource(R.string.session_task_subagent_stopped)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(direction, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                if (!task.peerSessionId.isNullOrBlank()) {
                    QuietButton(onClick = { task.peerSessionId?.let(onOpenSession) }) { Text(stringResource(R.string.session_open_peer_session)) }
                }
            }
            if (text.isNotBlank()) MarkdownText(markdown = text)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (task.isMerged) {
                    Text(stringResource(R.string.session_messages_count, task.count), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                }
                Spacer(Modifier.weight(1f))
                formatClock(time)?.let { RowMetaText(it) }
            }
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

private fun shortPath(path: String): String = pathSegments(path).takeLast(2).joinToString("/").ifEmpty { path }
