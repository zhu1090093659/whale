package dev.dsh.whale.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.WorkspacePath
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.DiffHunk
import dev.dsh.whale.session.model.ImageRef
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.*
import dev.dsh.whale.ui.ops.FileReader
import dev.dsh.whale.ui.ops.OpsSheetFrame
import dev.dsh.whale.ui.ops.rememberBridgeOpsTransport
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun SessionFilesButton(count: Int, onClick: () -> Unit) {
    val label = stringResource(R.string.session_files_count, count)
    Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Row(Modifier.background(WhaleTheme.colors.raised, RoundedCornerShape(24.dp)).padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(WhaleIcons.Context, null, Modifier.size(17.dp))
            Text(count.toString(), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
internal fun SessionFilesSheet(
    work: SessionWork, store: SessionStore, state: SessionState, sessionId: String,
    initiallyChanges: Boolean, onDismiss: () -> Unit,
) {
    var changes by remember(sessionId) { mutableStateOf(initiallyChanges) }
    var selection by remember(sessionId) { mutableStateOf<String?>(null) }
    var query by remember(sessionId) { mutableStateOf("") }
    val selected = work.files.firstOrNull { it.id == selection }
    val filesState = key(query) { rememberLazyListState() }
    val reviewState = rememberLazyListState()
    val collapsed = remember(sessionId) { mutableStateMapOf<String, Boolean>() }
    val title = selected?.name?.ifBlank { null } ?: stringResource(if (changes) R.string.session_review_changes else R.string.session_files)
    OpsSheetFrame(title, onClose = onDismiss, onBack = if (selected != null) ({ selection = null }) else null, actions = {
        if (selected == null) QuietButton(onClick = { changes = !changes }) {
            Text(stringResource(if (changes) R.string.session_files else R.string.session_review_changes), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }) {
        if (selected != null) {
            BackHandler { selection = null }
            key(selected.id) { SessionFilePreview(selected, store, state, sessionId) }
        } else if (changes) {
            var result by remember(sessionId, work.changes) { mutableStateOf<List<ReviewDiff>?>(null) }
            LaunchedEffect(sessionId, work.changes) {
                result = withContext(Dispatchers.Default) { work.changes.map { (path, hunks) -> ReviewDiff(path, hunks) } }
            }
            val reviews = result
            when {
                reviews == null -> BusyInline(stringResource(R.string.ops_generic_loading))
                reviews.isEmpty() -> FileNotice(R.string.session_no_changes)
                else -> LazyColumn(state = reviewState, modifier = Modifier.fillMaxWidth()) {
                    item {
                        ListGroup {
                            ListRow(stringResource(R.string.session_changed_count, reviews.size), trailing = {
                                DiffCounts(reviews.sumOf { it.added }, reviews.sumOf { it.removed })
                            })
                        }
                    }
                    for (file in reviews) {
                        val expanded = collapsed[file.path] != true
                        item(key = "header/${file.path}") {
                            val corner = if (expanded) 0.dp else 16.dp
                            ListRow(file.path.substringAfterLast('/'),
                                modifier = Modifier.padding(top = 12.dp).clip(RoundedCornerShape(16.dp, 16.dp, corner, corner)).background(WhaleTheme.colors.card),
                                subtitle = file.path, subtitleMaxLines = 1, monoSubtitle = true,
                                onClick = { collapsed[file.path] = expanded }, trailing = {
                                    DiffCounts(file.added, file.removed)
                                    FoldChevron(expanded, null)
                                })
                        }
                        if (expanded) file.parts.forEachIndexed { part, rows ->
                            item {
                                Text(stringResource(R.string.session_change_hunk, part + 1),
                                    Modifier.fillMaxWidth().background(codePalette().hunkBackground).padding(horizontal = 12.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.textMuted)
                            }
                            items(rows) { ReviewLine(it) }
                        }
                    }
                    item { FileNotice(R.string.session_change_scope) }
                }
            }
        } else {
            val filtered = remember(work.files, query) { work.files.filter { it.matches(query) } }
            WhaleTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(stringResource(R.string.session_filter_files)) },
                leadingIcon = { Icon(WhaleIcons.Search, null, Modifier.size(19.dp)) },
                trailingIcon = if (query.isBlank()) null else ({
                    IconAction(WhaleIcons.Close, stringResource(R.string.ops_clear), { query = "" })
                }),
            )
            Spacer(Modifier.height(12.dp))
            if (filtered.isEmpty()) FileNotice(if (work.files.isEmpty()) R.string.session_no_files else R.string.session_no_matches)
            else LazyColumn(Modifier.clip(RoundedCornerShape(18.dp)).background(WhaleTheme.colors.card), state = filesState) {
                itemsIndexed(filtered, key = { _, file -> file.id }) { index, file ->
                    if (index > 0) RowDivider(48.dp)
                    ListRow(file.name.ifBlank { stringResource(R.string.session_attachment_cd) },
                        icon = if (file.image) WhaleIcons.Image else WhaleIcons.ReadFile,
                        subtitle = file.path.takeIf { it != file.name }, subtitleMaxLines = 2,
                        chevron = true, onClick = { selection = file.id },
                        trailing = { if (file.type.length in 1..8) MetaTag(file.type) })
                }
            }
        }
    }
}

@Composable
private fun FileNotice(message: Int) {
    Text(stringResource(message), Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
        style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted)
}

@Composable
private fun ColumnScope.SessionFilePreview(file: SessionFile, store: SessionStore, state: SessionState, sessionId: String) {
    SelectionContainer {
        Text(file.path, Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted)
    }
    if (file.attachment != null) {
        if (file.image) MessageAttachmentTile(file.attachment, store, state) else {
            FileAttachmentEchoRow(listOf(file.attachment))
            FileNotice(R.string.session_attachment_only)
        }
        return
    }
    if (file.image && state.servesToolImages) {
        LaunchedEffect(file.path) { store.requestToolImage(file.path, sessionId) }
        ToolImageBlock(ImageRef(file.path), sessionId, store, state)
        return
    }
    val transport = rememberBridgeOpsTransport()
    if (transport == null || !state.isLive || state.selectedSessionId != sessionId ||
        OpsCapability.FILES_READ !in state.effectiveCapabilities || !WorkspacePath.isAbsolute(file.path)) {
        FileNotice(R.string.session_file_preview_unavailable)
        return
    }
    val reader = remember(transport, sessionId) { FileOpsStore(transport, previewSessionId = sessionId) }
    val current by reader.state.collectAsState()
    LaunchedEffect(reader) { reader.openPreview(file.path) }
    DisposableEffect(reader) { onDispose { reader.closePreview() } }
    val preview = current.preview
    if (preview == null) {
        if (current.availability.isUnavailable) FileNotice(R.string.session_file_preview_unavailable)
        else BusyInline(stringResource(R.string.ops_reading_file))
        return
    }
    var source by remember { mutableStateOf(false) }
    if (preview.isMarkdown) QuietButton(onClick = { source = !source }) {
        Text(stringResource(if (source) R.string.ops_read_mode else R.string.ops_source_mode))
    }
    FileReader(preview, reader, source, wrap = true)
}

internal class ReviewDiff(val path: String, hunks: List<DiffHunk>) {
    val parts = hunks.map { unifiedDiff(it.oldText, it.newText) }
    val added = parts.sumOf { rows -> rows.count { it.kind == DiffLineKind.ADDED } }
    val removed = parts.sumOf { rows -> rows.count { it.kind == DiffLineKind.REMOVED } }
}

@Composable
private fun DiffCounts(added: Int, removed: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("+$added", style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.success)
        Text("−$removed", style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.danger)
    }
}

@Composable
private fun ReviewLine(line: UnifiedDiffLine) {
    val palette = codePalette()
    val (mark, background, ink) = when (line.kind) {
        DiffLineKind.ADDED -> Triple("+", palette.addedBackground, palette.addedText)
        DiffLineKind.REMOVED -> Triple("−", palette.removedBackground, palette.removedText)
        else -> Triple(" ", WhaleTheme.colors.card, palette.muted)
    }
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    Row(Modifier.fillMaxWidth().background(background).padding(horizontal = 8.dp, vertical = 2.dp)) {
        Text((line.newNumber ?: line.oldNumber)?.toString().orEmpty(), Modifier.widthIn(min = 32.dp), style = mono, color = palette.muted, textAlign = TextAlign.End)
        Text(mark, Modifier.padding(horizontal = 7.dp), style = mono, color = ink)
        SelectionContainer { Text(line.text.ifEmpty { " " }, style = mono, color = WhaleTheme.colors.text) }
    }
}
