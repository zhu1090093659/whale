package dev.dsh.whale.ui.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.DiffHunk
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
import dev.dsh.whale.session.model.TopicThreadPlacement
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptRender
import dev.dsh.whale.session.model.EarlierHistory
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.MarkdownText
import kotlinx.coroutines.launch

private const val REMEMBERED_SURFACE_LIMIT = 24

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
    val provenanceText = state.openSessionProvenance?.takeIf { state.historyExplanation == null }
    val transcriptBody = TranscriptRender.body(
        state.transcript.size, state.historyStatus, state.historyExplanation, state.emptyByDesign,
    )
    val headerItemCount = 1 + (if (provenanceText != null) 1 else 0)
    val contentItemCount = if (transcriptBody is TranscriptRender.Body.EmptyBody) 1 else timelineItems.size
    val lazyItemCount = headerItemCount + contentItemCount
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val layoutInfo = listState.layoutInfo
    val totalItems = layoutInfo.totalItemsCount
    val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
    val nearTail = totalItems == 0 || lastVisibleIndex >= totalItems - 2
    var atTail by remember(sessionId) { mutableStateOf(true) }
    LaunchedEffect(nearTail) { atTail = nearTail }

    var seenPrepend by remember(sessionId) { mutableStateOf(state.historyPrepend) }
    LaunchedEffect(state.transcript.size, state.historyPrepend, state.lastAlignedSeq, lazyItemCount, headerItemCount) {
        if (state.historyPrepend != seenPrepend) {
            seenPrepend = state.historyPrepend
            val anchor = state.historyAnchorId
            if (anchor != null) {
                val idx = timelineItems.indexOfFirst { (it as? TimelineItem.Row)?.item?.id == anchor }
                if (idx >= 0) listState.scrollToItem(idx + headerItemCount)
            }
        } else if (atTail && lazyItemCount > 0) {
            runCatching { listState.scrollToItem(lazyItemCount - 1) }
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
    val viewportCount = layoutInfo.visibleItemsInfo.size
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
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
                    items(items = timelineItems, key = { it.key }) { entry ->
                        when (entry) {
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
                        }
                    }
                }
            }
            if (!atTail && totalItems > 2) {
                FilledTonalButton(
                    onClick = {
                        atTail = true
                        scope.launch {
                            if (lazyItemCount > 0) listState.animateScrollToItem(lazyItemCount - 1)
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                ) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.session_latest))
                }
            }
        }
    }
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
                TextButton(onClick = onLoadOlder) { Text(stringResource(R.string.session_load_earlier)) }
                if (!state.loadingEntireHistory) {
                    TextButton(onClick = onLoadAll) { Text(stringResource(R.string.session_load_all)) }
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
            Button(onClick = onRetry) { Text(stringResource(R.string.session_try_again)) }
            if (!state.isLive) OutlinedButton(onClick = onReconnect) { Text(stringResource(R.string.session_reconnect_to_host)) }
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
                )
            }
        }
        else -> {
            val context = if (contextMode == ContextBlockMode.HIDDEN) null else InjectedContext.parse(item.text, item.sourceKind)
            when {
                context != null -> ContextBlockCard(context = context, mode = contextMode)
                contextMode == ContextBlockMode.HIDDEN && InjectedContext.isInjected(item.text, item.sourceKind) -> Unit
                item.kind == TranscriptItem.Kind.REASONING -> ReasoningCard(item = item)
                else -> ProseItemCard(
                    item = item,
                    sessionStore = sessionStore,
                    state = state,
                    sessionId = sessionId,
                    waitsForTurn = waitsForTurn,
                    compact = compact,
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
    onForkFromRow: (TranscriptItem) -> Unit,
) {
    val isPerson = item.kind == TranscriptItem.Kind.USER && item.author == TranscriptItem.Author.PERSON
    val clipboard = LocalClipboardManager.current
    var menuOpen by remember { mutableStateOf(false) }

    val shape = RoundedCornerShape(if (isPerson) 18.dp else 14.dp)
    val background = when {
        isPerson -> MaterialTheme.colorScheme.primaryContainer
        item.kind == TranscriptItem.Kind.NOTICE -> sessionWarningColor().copy(alpha = 0.10f)
        else -> MaterialTheme.colorScheme.surface
    }

    Row(modifier = Modifier.fillMaxWidth()) {
        if (isPerson) Spacer(Modifier.weight(1f))
        Surface(
            modifier = if (isPerson) Modifier.fillMaxWidth(0.88f) else Modifier.fillMaxWidth(),
            shape = shape,
            color = background,
            border = if (isPerson) null else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val roleText = when {
                        isPerson -> stringResource(R.string.session_role_you)
                        item.kind == TranscriptItem.Kind.ASSISTANT -> stringResource(R.string.session_role_agent)
                        item.kind == TranscriptItem.Kind.USER -> authorDisplayLabel(item.author)
                        item.kind == TranscriptItem.Kind.TOOL_CALL -> stringResource(R.string.session_role_tool_call)
                        item.kind == TranscriptItem.Kind.TOOL_RESULT -> stringResource(R.string.session_role_tool_result)
                        item.kind == TranscriptItem.Kind.NOTICE -> stringResource(R.string.session_role_notice)
                        else -> item.kind.name.lowercase()
                    }
                    Text(
                        text = roleText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            item.isError -> MaterialTheme.colorScheme.error
                            isPerson -> MaterialTheme.colorScheme.primary
                            item.kind == TranscriptItem.Kind.NOTICE -> sessionWarningColor()
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (item.streaming) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
                    }
                    if (item.header.isNotBlank() && !compact) {
                        Text(
                            text = item.header,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    formatClock(item.time)?.let { stamp -> RowMetaText(stamp) }
                    if (!compact) {
                        Box {
                            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.session_message_actions), modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.session_copy_text)) },
                                    onClick = {
                                        menuOpen = false
                                        clipboard.setText(AnnotatedString(item.text))
                                    },
                                )
                                if (item.seq != null) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.session_fork_topic_thread_here)) },
                                        onClick = {
                                            menuOpen = false
                                            onForkFromRow(item)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (item.attachmentList.isNotEmpty()) {
                    MessageAttachmentsRow(attachments = item.attachmentList, sessionStore = sessionStore, state = state)
                }

                if (item.text.isNotBlank()) {
                    val mono = item.kind == TranscriptItem.Kind.TOOL_CALL || item.kind == TranscriptItem.Kind.TOOL_RESULT
                    if (mono) {
                        SelectionContainer {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = if (item.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else {
                        ProseSegments(
                            body = item.text,
                            markdown = item.kind == TranscriptItem.Kind.ASSISTANT,
                            sessionStore = sessionStore,
                            state = state,
                            sessionId = sessionId,
                        )
                    }
                }

                val usageText = rowUsageText(item.usage, item.totalTokens, item.timing, item.step)
                if (usageText != null && !isPerson) {
                    RowMetaText(usageText)
                }

                if (item.delivery != null) {
                    DeliveryStatusRow(item = item, state = state, sessionStore = sessionStore)
                } else if (waitsForTurn) {
                    Text(
                        text = stringResource(R.string.session_queued_after_turn),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (!isPerson) Spacer(Modifier.width(0.dp))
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
                imageVector = if (isFailed) Icons.Default.Warning else Icons.Default.Schedule,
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
            TextButton(onClick = {
                scope.launch {
                    if (matching != null) sessionStore.retryOutboxEntry(matching.id) else sessionStore.retryOutbox()
                }
            }) { Text(stringResource(R.string.session_retry_now)) }
            if (matching != null) {
                TextButton(onClick = { scope.launch { sessionStore.discardOutboxEntry(matching.id) } }) {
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
                    Text(segment.value, style = MaterialTheme.typography.bodyMedium)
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
private fun ReasoningCard(item: TranscriptItem) {
    var expandedByHand by remember(item.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(item.streaming) { if (!item.streaming) expandedByHand = null }
    val expanded = item.isExpanded(expandedByHand)
    val scrollState = rememberScrollState()

    LaunchedEffect(item.text, expanded) {
        if (expanded && item.isLiveThought) scrollState.animateScrollTo(Int.MAX_VALUE)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expandedByHand = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.session_reasoning_label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (item.streaming) {
                    Spacer(Modifier.width(8.dp))
                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { expandedByHand = !expanded }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowRight,
                        contentDescription = if (expanded) stringResource(R.string.session_hide_reasoning) else stringResource(R.string.session_show_reasoning),
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded && item.text.isNotEmpty()) {
                SelectionContainer {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = if (item.isLiveThought) Modifier.heightIn(max = 220.dp).verticalScroll(scrollState) else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun ContextBlockCard(context: InjectedContext, mode: ContextBlockMode) {
    if (!mode.drawsSurface) return
    var expanded by remember(context.title, context.body.hashCode()) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = if (mode.allowsBody) Modifier.fillMaxWidth().clickable { expanded = !expanded } else Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.List, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(context.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (mode.showsChevron) FoldChevron(open = expanded, contentDescription = null)
            }
            context.skill?.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val secondary = mode.secondaryLine(context)
            if (secondary != null && (!expanded || !mode.allowsBody)) {
                Text(secondary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (expanded && mode.allowsBody) {
                SelectionContainer {
                    Text(context.body, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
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

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            width = 1.dp,
            color = if (card.status == ToolCard.Status.FAILED) MaterialTheme.colorScheme.error.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(toolKindIcon(card.kind), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (card.status == ToolCard.Status.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                if (card.summary.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = card.summary,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                card.notes.take(2).forEach { note ->
                    Spacer(Modifier.width(4.dp))
                    Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                Spacer(Modifier.width(4.dp))
                when (card.status) {
                    ToolCard.Status.RUNNING -> CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                    ToolCard.Status.FAILED -> Icon(Icons.Default.Warning, contentDescription = stringResource(R.string.session_status_failed_cd), tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                    ToolCard.Status.OK -> Icon(Icons.Default.Check, contentDescription = stringResource(R.string.session_status_finished_cd), tint = sessionOkColor(), modifier = Modifier.size(15.dp))
                }
                Spacer(Modifier.width(4.dp))
                FoldChevron(open = expanded, contentDescription = if (expanded) stringResource(R.string.session_collapse_tool_call) else stringResource(R.string.session_expand_tool_call))
            }

            summaryBlocks.forEach { block -> ToolBlockContent(block = block, expanded = expanded, sessionId = sessionId, sessionStore = sessionStore, state = state) }

            if (expanded) {
                foldedBlocks.forEach { block -> ToolBlockContent(block = block, expanded = true, sessionId = sessionId, sessionStore = sessionStore, state = state) }
                if (foldedBlocks.isEmpty() && summaryBlocks.isEmpty() && rawText.isNotBlank()) {
                    SelectionContainer {
                        Text(rawText, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            }

            for (path in imagePaths) {
                val presentation = state.toolImagePresentation(path)
                val sentence = presentation.sentence
                if (sentence != null && presentation is ToolImagePresentation.Failed) {
                    SessionBanner(
                        text = sentence,
                        isError = true,
                        actionLabel = stringResource(R.string.session_try_again),
                        onAction = { sessionStore.retryToolImage(path, sessionId) },
                    )
                } else if (sentence != null && !expanded) {
                    Text(sentence, style = MaterialTheme.typography.labelSmall, color = sessionWarningColor())
                }
            }

            if (card.name == "ask_user_question" && hiddenForSession.isNotEmpty() && (card.status == ToolCard.Status.RUNNING || hiddenForCall.isNotEmpty())) {
                OutlinedButton(
                    onClick = {
                        sessionStore.reopenHiddenQuestions(sessionId, callId)
                        onOpenQuestions()
                    },
                ) {
                    Text(if (reopenCount == 1) stringResource(R.string.session_open_the_question) else stringResource(R.string.session_open_hidden_questions_count, reopenCount))
                }
            }
        }
    }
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
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        is ToolBlock.Code -> CodeBlockView(block)
        is ToolBlock.Diff -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            block.hunks.forEach { hunk -> DiffHunkView(hunk = hunk, expanded = expanded) }
        }
        is ToolBlock.Items -> Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            block.title?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold) }
            block.items.forEach { item -> Text(item, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)) }
        }
        is ToolBlock.Links -> LinkBlockView(block)
        is ToolBlock.Matches -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            block.groups.forEach { group ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(shortPath(group.path), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    group.matches.forEach { match ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(match.lineNumber?.toString().orEmpty(), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(36.dp))
                            Text(match.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        is ToolBlock.KeyValues -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            block.items.forEach { kv ->
                Column {
                    Text(kv.key, style = MaterialTheme.typography.labelMedium)
                    Text(kv.value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        is ToolBlock.Image -> ToolImageBlock(ref = block.image, sessionId = sessionId, sessionStore = sessionStore, state = state)
        is ToolBlock.Calls -> Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            block.calls.forEach { call ->
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(toolKindIcon(call.kind), contentDescription = null, modifier = Modifier.size(14.dp).padding(top = 1.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(call.kind.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (call.detail != call.kind.label) {
                        Text(
                            text = call.detail,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = if (expanded) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockView(block: ToolBlock.Code) {
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)) {
        Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
            block.language?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
            }
            val horizontal = rememberScrollState()
            Column(modifier = Modifier.horizontalScroll(horizontal)) {
                if (block.lines != null) {
                    block.lines.forEach { line ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = line.number.toString(),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(34.dp),
                            )
                            Text(line.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                        }
                    }
                } else {
                    Text(block.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            }
        }
    }
}

@Composable
private fun DiffHunkView(hunk: DiffHunk, expanded: Boolean) {
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) {
        Column(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(shortPath(hunk.path), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurfaceVariant)
            DiffLinesView(text = hunk.oldText, prefix = "- ", color = MaterialTheme.colorScheme.error, background = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f), expanded = expanded)
            DiffLinesView(text = hunk.newText, prefix = "+ ", color = sessionOkColor(), background = sessionOkColor().copy(alpha = 0.12f), expanded = expanded)
        }
    }
}

@Composable
private fun DiffLinesView(text: String?, prefix: String, color: androidx.compose.ui.graphics.Color, background: androidx.compose.ui.graphics.Color, expanded: Boolean) {
    if (text.isNullOrEmpty()) return
    val lines = remember(text) { text.split('\n') }
    val shown = if (expanded) lines else lines.take(8)
    SelectionContainer {
        Column(modifier = Modifier.fillMaxWidth().background(background, RoundedCornerShape(6.dp)).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            shown.chunked(40).forEach { chunk ->
                val rendered = buildAnnotatedString {
                    chunk.forEachIndexed { index, line ->
                        if (index > 0) append('\n')
                        withStyle(SpanStyle(color = color)) { append(prefix) }
                        append(line)
                    }
                }
                Text(rendered, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            }
            if (!expanded && lines.size > shown.size) {
                Text(stringResource(R.string.session_more_lines_hidden, lines.size - shown.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
                                Row { Spacer(Modifier.weight(1f)); IconButton(onClick = { zoom = false }) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_close_image)) } }
                                Image(bitmap = bitmap, contentDescription = path, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        ToolImagePresentation.Loading -> BusyInline(stringResource(R.string.session_loading_image))
        ToolImagePresentation.Waiting -> TextButton(onClick = { sessionStore.requestToolImage(path, sessionId) }) { Text(stringResource(R.string.session_load_image)) }
        is ToolImagePresentation.Failed -> OutlinedButton(onClick = { sessionStore.retryToolImage(path, sessionId) }) { Text(stringResource(R.string.session_retry_image_with_code, presentation.code)) }
        ToolImagePresentation.TooLarge -> Text(dev.dsh.whale.session.model.SessionStrings.toolImageTooLarge(dev.dsh.whale.core.ProtocolV1.MAX_FRAME_BYTES.toLong()), style = MaterialTheme.typography.labelSmall, color = sessionWarningColor())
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
                    imageVector = if (failed) Icons.Default.Warning else Icons.Default.OpenInNew,
                    contentDescription = null,
                    tint = if (failed) sessionWarningColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = attachment.name ?: if (attachment.isFetchable) stringResource(R.string.session_image_fallback) else stringResource(R.string.session_attached_image),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (failed && attachment.isFetchable) {
                    TextButton(
                        onClick = {
                            if (loading) return@TextButton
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
                        IconButton(onClick = { zoom = false }) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_close)) }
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
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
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
                            SubagentThread.State.RUNNING -> sessionRunningColor()
                            SubagentThread.State.SETTLED -> sessionOkColor()
                            SubagentThread.State.FAILED -> MaterialTheme.colorScheme.error
                            SubagentThread.State.RESTORED -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        RunDot(color = dotColor)
                        if (!thread.mode.isNullOrBlank()) RowMetaText(thread.mode)
                        RowMetaText(thread.state.wire)
                        RowMetaText(summary)
                    }
                }
                FoldChevron(open = isExpanded, contentDescription = if (isExpanded) stringResource(R.string.session_close_subagent_run) else stringResource(R.string.session_open_subagent_run))
            }
            if (!notice.isNullOrBlank()) {
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isExpanded) {
                HorizontalDivider()
                when {
                    thread.isLoaded -> thread.process.forEach { child ->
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
                        )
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
            Row {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onOpenSession(thread.childId) }) {
                    Text(stringResource(R.string.session_open_session))
                    Icon(Icons.Default.OpenInNew, contentDescription = null, modifier = Modifier.size(14.dp).padding(start = 2.dp))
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
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(direction, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                if (!task.peerSessionId.isNullOrBlank()) {
                    TextButton(onClick = { task.peerSessionId?.let(onOpenSession) }) { Text(stringResource(R.string.session_open_peer_session)) }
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
            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(thread.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_topic_thread_fallback_title, thread.id.takeLast(8)), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RowMetaText(stringResource(R.string.session_topic_threads_label))
                    RowMetaText(stringResource(R.string.session_on_this_phone))
                    formatRelativeTime(thread.createdAt)?.let { RowMetaText(it) }
                }
                if (placement.anchorMissing) {
                    Text(
                        text = stringResource(R.string.session_topic_thread_anchor_missing),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(Icons.Default.OpenInNew, contentDescription = stringResource(R.string.session_open_topic_thread_session), modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun shortPath(path: String): String = path.split('/').filter { it.isNotEmpty() }.takeLast(2).joinToString("/").ifEmpty { path }
