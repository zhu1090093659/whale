package dev.dsh.whale.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.FileReferenceItem
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.QueueItem
import dev.dsh.whale.session.model.StagedFileAttachment
import dev.dsh.whale.session.model.SubagentClosingPreview
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

@Composable
internal fun ApprovalWithContextCard(
    prompt: ApprovalPrompt,
    sessionStore: SessionStore,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var pendingDecision by remember(prompt.id) { mutableStateOf<String?>(null) }
    var localFailure by remember(prompt.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val notConfirmed = stringResource(R.string.session_approval_not_confirmed)

    fun decide(decision: String) {
        if (pendingDecision != null) return
        pendingDecision = decision
        localFailure = null
        scope.launch {
            val ok = sessionStore.resolveApproval(prompt.id, decision)
            pendingDecision = null
            if (!ok) localFailure = sessionStore.state.value.errorMessage ?: notConfirmed
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth().testTag("approval-card-" + prompt.id),
        shape = RoundedCornerShape(18.dp),
        color = WhaleTheme.colors.card,
        border = BorderStroke(
            if (highlighted) 2.dp else 1.dp,
            if (highlighted) MaterialTheme.colorScheme.primary else WhaleTheme.colors.warning.copy(alpha = 0.5f),
        ),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(WhaleIcons.Permission, contentDescription = null, tint = WhaleTheme.colors.warning, modifier = Modifier.size(20.dp))
                Text(
                    text = prompt.toolName.ifBlank { stringResource(R.string.session_approval_requested) },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                StatusPill(stringResource(R.string.session_waiting_on_you), WhaleTheme.colors.warning)
            }
            SelectionContainer { Text(text = approvalSummaryOrDefault(prompt.summary), style = MaterialTheme.typography.bodyMedium) }
            prompt.reason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (prompt.callId != null) {
                    Text(stringResource(R.string.ops_call) + prompt.callId.takeLast(12), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (prompt.createdAt != null) {
                    RowMetaText(formatClock(prompt.createdAt.toDouble()) ?: "")
                }
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.ops_id) + prompt.id.takeLast(6), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            localFailure?.let { SessionBanner(text = it, isError = true, onDismiss = { localFailure = null }) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SecondaryButton(
                    onClick = { decide(ApprovalPrompt.REJECTED) },
                    enabled = pendingDecision == null,
                    modifier = Modifier.weight(1f),
                ) { ButtonLabel(stringResource(R.string.session_reject), busy = pendingDecision == ApprovalPrompt.REJECTED) }
                PrimaryButton(
                    onClick = { decide(ApprovalPrompt.ALLOWED_ONCE) },
                    enabled = pendingDecision == null,
                    modifier = Modifier.weight(1f),
                ) { ButtonLabel(stringResource(R.string.session_allow_once), busy = pendingDecision == ApprovalPrompt.ALLOWED_ONCE) }
            }
        }
    }
}

@Composable
internal fun FileMentionPanel(
    items: List<FileReferenceItem>,
    query: String,
    loading: Boolean,
    error: String?,
    onDrill: (FileReferenceItem) -> Unit,
    onPick: (FileReferenceItem) -> Unit,
    onRetry: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = WhaleTheme.colors.raised,
        modifier = Modifier.fillMaxWidth().testTag("file-mention-panel"),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.ops_files_2) + (if (query.isNotEmpty()) " · @" + query else " · @"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (loading) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            }
            when {
                error != null -> Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(error, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    QuietButton(onClick = onRetry) { Text(stringResource(R.string.session_retry)) }
                }
                !loading && items.isEmpty() -> Text(
                    stringResource(R.string.ops_no_matching_workspace_files),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
                else -> LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 230.dp)) {
                    items(items = items, key = { it.path }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { if (item.isDirectory) onDrill(item) else onPick(item) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    (if (item.isDirectory) "📁 " else "📄 ") + item.label + (if (item.isDirectory) "/" else ""),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.path != item.label) {
                                    Text(item.path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (item.isDirectory) {
                                QuietButton(onClick = { onPick(item) }) { Text(stringResource(R.string.ops_insert)) }
                                IconButton(onClick = { onDrill(item) }, modifier = Modifier.size(32.dp)) {
                                    Icon(WhaleIcons.Forward, contentDescription = stringResource(R.string.ops_open_folder), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionQueueStrip(
    items: List<QueueItem>,
    queueEditable: Boolean,
    loading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onEdit: (String, String) -> Unit,
    onRemove: (String) -> Unit,
    onResume: () -> Unit,
) {
    // Nothing queued, nothing loading, nothing wrong: the chat stays the chat.
    if (items.isEmpty() && !loading && error == null) return
    val colors = WhaleTheme.colors
    var editingId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().testTag("session-queue-strip"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(WhaleIcons.Queued, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.textMuted)
            Text(stringResource(R.string.ops_host_queue), style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
            if (items.isNotEmpty()) MetaTag(items.size.toString())
            if (loading) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.weight(1f))
            if (queueEditable && items.isNotEmpty()) {
                QuietButton(onClick = onResume) { Text(stringResource(R.string.ops_resume)) }
            }
            IconAction(
                icon = WhaleIcons.Refresh,
                contentDescription = stringResource(R.string.session_retry),
                onClick = onRefresh,
                size = 32.dp,
                iconSize = 16.dp,
                tint = colors.textMuted,
            )
        }
        error?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 2, modifier = Modifier.padding(horizontal = 4.dp))
        }
        // Each queued prompt reads as one more message in this chat, with its own pencil.
        items.take(20).forEach { item ->
            val isEditing = editingId == item.itemId
            Column(modifier = Modifier.fillMaxWidth().padding(start = 48.dp), horizontalAlignment = Alignment.End) {
                Surface(
                    modifier = Modifier.testTag("queue-item-" + item.itemId),
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp),
                    color = if (colors.isDark) colors.pressed else colors.accentSoft,
                    contentColor = colors.text,
                ) {
                    Box(modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp)) {
                        if (isEditing) {
                            WhaleTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                singleLine = false,
                                minLines = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text(item.text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    RowMetaText(stringResource(R.string.session_queued_after_turn))
                    if (queueEditable) {
                        if (isEditing) {
                            QuietButton(onClick = { editingId = null }) { Text(stringResource(R.string.ops_cancel)) }
                            QuietButton(
                                onClick = { onEdit(item.itemId, draft); editingId = null },
                                enabled = draft.trim().isNotEmpty(),
                            ) { Text(stringResource(R.string.ops_save)) }
                        } else {
                            IconAction(
                                icon = WhaleIcons.Edit,
                                contentDescription = stringResource(R.string.ops_edit_queued_message),
                                onClick = { draft = item.text; editingId = item.itemId },
                                size = 32.dp,
                                iconSize = 16.dp,
                                tint = colors.textFaint,
                            )
                            IconAction(
                                icon = WhaleIcons.Delete,
                                contentDescription = stringResource(R.string.ops_remove_from_queue),
                                onClick = { onRemove(item.itemId) },
                                size = 32.dp,
                                iconSize = 16.dp,
                                tint = colors.textFaint,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StagedFilesStrip(pendingFiles: List<StagedFileAttachment>, uploading: Boolean, onRemove: (String) -> Unit) {
    if (pendingFiles.isEmpty() && !uploading) return
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        pendingFiles.forEach { file ->
            Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(modifier = Modifier.padding(start = 10.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(modifier = Modifier.width(132.dp)) {
                        Text(file.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(file.bytes?.let { WireSize.text(it) } ?: stringResource(R.string.ops_ready_to_send), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { onRemove(file.receiptId) }, modifier = Modifier.size(28.dp)) {
                        Icon(WhaleIcons.Close, contentDescription = stringResource(R.string.session_remove_attachment), modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
        if (uploading) Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.ops_uploading), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
internal fun FileAttachmentEchoRow(files: List<MessageAttachment>) {
    if (files.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("message-file-attachments"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        files.forEach { file ->
            Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(WhaleIcons.Download, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column {
                        Text(file.name ?: "file", style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        file.byteSize?.let { Text(WireSize.text(it), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubagentStoppedCard(
    fullText: String,
    time: Double?,
    peerSessionId: String?,
    onOpenSession: (String) -> Unit,
) {
    var expanded by remember(fullText) { mutableStateOf(false) }
    val preview = remember(fullText) { SubagentClosingPreview.of(fullText) }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("subagent-closing-card"),
        shape = RoundedCornerShape(14.dp),
        color = WhaleTheme.colors.card,
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    stringResource(R.string.session_task_subagent_stopped),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                StatusPill(stringResource(R.string.session_settled), WhaleTheme.colors.success)
                FoldChevron(open = expanded, contentDescription = stringResource(if (expanded) R.string.ops_collapse_closing_message else R.string.ops_expand_closing_message))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                formatClock(time)?.let { RowMetaText(it) }
                Spacer(Modifier.weight(1f))
                if (!peerSessionId.isNullOrBlank()) {
                    QuietButton(onClick = { onOpenSession(peerSessionId) }) { Text(stringResource(R.string.session_open_peer_session)) }
                }
            }
            if (expanded) {
                Column(modifier = Modifier.fillMaxWidth().clickable { expanded = false }.testTag("subagent-closing-expanded")) {
                    MarkdownText(markdown = fullText)
                }
            } else {
                Column(modifier = Modifier.fillMaxWidth().testTag("subagent-closing-preview").clickable { expanded = true }) {
                    Text(
                        preview,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(stringResource(R.string.ops_tap_to_expand), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun GlobalSearchSheet(
    sessionStore: SessionStore,
    state: SessionState,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(state.globalSearch.query) }
    val search = state.globalSearch
    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.ops_search_all_sessions), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (!state.searchSupported) {
                Text(stringResource(R.string.ops_this_host_does_not_advertise_search_v1), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WhaleTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.ops_message_text_or_title)) },
                        modifier = Modifier.weight(1f).testTag("global-search-input"),
                    )
                    PrimaryButton(
                        onClick = { scope.launch { sessionStore.searchGlobal(query) } },
                        enabled = query.trim().isNotEmpty() && !search.loading,
                    ) { Text(stringResource(R.string.ops_search)) }
                }
                search.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (search.loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.session_sending), style = MaterialTheme.typography.labelSmall)
                }
                if (search.searched && !search.loading && search.items.isEmpty() && search.error == null) {
                    Text(stringResource(R.string.ops_no_sessions_matched), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(items = search.items, key = { it.sessionId }) { match ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenSession(match.sessionId); onDismiss() }
                                .padding(vertical = 8.dp),
                        ) {
                            Text(match.title ?: state.titles[match.sessionId] ?: match.sessionId.take(12), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (match.snippet.isNotBlank()) {
                                Text(match.snippet, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            Text(match.field, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (search.hasMore) {
                    QuietButton(
                        onClick = { scope.launch { sessionStore.searchGlobal(search.query, loadMore = true) } },
                        enabled = !search.loadingMore,
                    ) { Text(stringResource(if (search.loadingMore) R.string.ops_generic_loading else R.string.ops_load_more)) }
                }
            }
        }
    }
}
