package dev.dsh.whale.ui.ops

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.FilePreviewMode
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.WorkspacePath
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject

@Composable
fun FileOpsSheet(store: FileOpsStore, fixedSessionId: String? = null, initialPath: String? = null, onDismiss: () -> Unit) {
    OpsSheetFrame(title = "Workspace files", onClose = onDismiss) {
        FileOpsBody(store = store, fixedSessionId = fixedSessionId, initialPath = initialPath)
    }
}

@Composable
fun FileOpsScreen(store: FileOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null, initialPath: String? = null) {
    OpsPageFrame(title = "Workspace files", onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            FileOpsBody(store = store, fixedSessionId = fixedSessionId, initialPath = initialPath)
        }
    }
}

@Composable
private fun FileOpsBody(store: FileOpsStore, fixedSessionId: String?, initialPath: String?) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    val transport = rememberBridgeOpsTransport()
    var query by remember { mutableStateOf("") }
    var showPathInput by remember { mutableStateOf(false) }
    var pathInput by remember { mutableStateOf("") }
    var pendingCwdSession by remember { mutableStateOf<Pair<String, String?>?>(null) }

    var scopeLookupDone by remember(fixedSessionId, initialPath) { mutableStateOf(false) }
    LaunchedEffect(fixedSessionId, initialPath, transport) {
        if (fixedSessionId == null) return@LaunchedEffect
        if (initialPath != null && WorkspacePath.isAbsolute(initialPath)) {
            store.openScope(fixedSessionId, initialPath)
            scopeLookupDone = true
        } else if (transport != null) {
            val opt = runCatching {
                val body = transport.requestElement(dev.dsh.whale.core.ProtocolV1.Method.SESSION_LIST, buildJsonObject {})
                dev.dsh.whale.ops.parseSessionScopeOptions(body).firstOrNull { it.id == fixedSessionId }
            }.getOrNull()
            if (opt?.cwd != null) store.openScope(fixedSessionId, opt.cwd)
            scopeLookupDone = true
        }
    }

    if (state.scopeId == null && fixedSessionId != null && scopeLookupDone) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OpsErrorBanner(state.errorMessage, onDismiss = { store.clearError() })
            if (state.availability.isUnavailable) {
                val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "files.read.v1"
                OpsUnavailableCard("Workspace files", code)
            } else {
                Text("Enter the absolute workspace directory path on the host for session $fixedSessionId.", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                OutlinedTextField(value = pathInput, onValueChange = { pathInput = it }, label = { Text("Absolute path") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                SecondaryButton(onClick = { scope.launch { store.openScope(fixedSessionId, pathInput.trim()) } }, enabled = WorkspacePath.isAbsolute(pathInput)) { Text("Open directory") }
            }
        }
        return
    }
    if (state.scopeId == null && fixedSessionId == null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Choose a session to browse its read-only workspace files.", style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
            if (transport != null) {
                SessionScopePicker(
                    transport = transport, selectedSessionId = pendingCwdSession?.first,
                    onSelect = { opt ->
                        pendingCwdSession = opt.id to opt.cwd
                        if (opt.cwd != null) {
                            scope.launch { store.openScope(opt.id, opt.cwd) }
                        } else {
                            pathInput = ""
                            showPathInput = true
                        }
                    },
                )
            }
            if (pendingCwdSession?.second == null && pendingCwdSession != null) {
                Text("This session has no recorded cwd. Enter an absolute workspace directory on the host.", style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
            OutlinedTextField(
                value = pathInput, onValueChange = { pathInput = it },
                label = { Text("Absolute directory path") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            SecondaryButton(onClick = {
                val scopeId = pendingCwdSession?.first ?: fixedSessionId
                if (scopeId != null && WorkspacePath.isAbsolute(pathInput)) {
                    scope.launch { store.openScope(scopeId, pathInput.trim()) }
                    showPathInput = false
                }
            }, enabled = WorkspacePath.isAbsolute(pathInput) && pendingCwdSession != null) { Text("Open directory") }
        }
        return
    }

    val preview = state.preview
    if (preview != null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { store.closePreview() }) { Text("‹ Files") }
                Text(preview.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                MetaTag(if (preview.mode == FilePreviewMode.TEXT) "text" else "hex")
            }
            Text(
                when (preview.mode) {
                    FilePreviewMode.TEXT -> "${preview.linesLoaded} line(s) loaded · offset ${preview.nextLineOffset}"
                    FilePreviewMode.BINARY -> "${preview.binaryBytes.size} byte(s) read for preview"
                } + (if (preview.eof || preview.binaryEof) " · EOF" else ""),
                style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
            )
            if (preview.versionChanged) {
                OpsErrorBanner(
                    "This file changed on the host while previewing. Reload to read the new version.",
                    actionLabel = "Reload", onAction = { scope.launch { store.openPreview(preview.path, preview.name) } },
                )
            }
            if (preview.stalled) Text("Preview paging stopped: host skipped line offsets.", color = colors.warning, style = MaterialTheme.typography.bodySmall)
            if (preview.phoneLimitReached) Text("Reached phone preview size cap; rest of file is not loaded.", color = colors.warning, style = MaterialTheme.typography.bodySmall)
            OpsErrorBanner(preview.errorMessage)
            val vertical = rememberScrollState()
            val horizontal = rememberScrollState()
            Box(
                Modifier.weight(1f).fillMaxWidth().background(colors.card, RoundedCornerShape(12.dp))
                    .verticalScroll(vertical).horizontalScroll(horizontal).padding(12.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = when {
                            preview.mode == FilePreviewMode.BINARY -> preview.hexText.ifEmpty { "(binary file; no bytes to display)" }
                            preview.text.isNotEmpty() -> preview.text
                            preview.loading -> "Reading file…"
                            else -> "(empty file)"
                        },
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.text, softWrap = false,
                    )
                }
            }
            if (preview.mode == FilePreviewMode.TEXT && !preview.eof) {
                SecondaryButton(
                    onClick = { scope.launch { store.loadMorePreview() } },
                    enabled = !preview.loadingMore && !preview.versionChanged, modifier = Modifier.fillMaxWidth(),
                ) { Text(if (preview.loadingMore) "Loading…" else "Load more lines") }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconAction(WhaleIcons.Back, "Parent directory", onClick = { scope.launch { store.goUp() } }, size = 32.dp, iconSize = 16.dp)
            state.breadcrumbs.forEach { (label, path) ->
                FilterPill(selected = path == state.currentPath, onClick = { scope.launch { store.openBreadcrumb(path) } }, label = { Text(label) })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("Search names under this folder") }, singleLine = true, modifier = Modifier.weight(1f),
            )
            QuietButton(onClick = { scope.launch { store.search(query) } }, enabled = query.isNotBlank()) { Text("Search") }
            if (state.searchActive) QuietButton(onClick = { store.clearSearch(); query = "" }) { Text("Clear") }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterPill(selected = state.includeHidden, onClick = { scope.launch { store.setSearchOptions(includeHidden = !state.includeHidden) } }, label = { Text("Hidden") })
            FilterPill(selected = state.respectGitignore, onClick = { scope.launch { store.setSearchOptions(respectGitignore = !state.respectGitignore) } }, label = { Text("gitignore") })
            SecondaryButton(onClick = { scope.launch { store.listDirectory() } }, compact = true) { Text("Refresh") }
            SecondaryButton(onClick = { showPathInput = !showPathInput }, compact = true) { Text("Go to path") }
        }
        if (showPathInput) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = pathInput, onValueChange = { pathInput = it }, placeholder = { Text("Absolute path") }, singleLine = true, modifier = Modifier.weight(1f))
                QuietButton(onClick = {
                    val s = state.scopeId
                    if (s != null && WorkspacePath.isAbsolute(pathInput)) {
                        scope.launch { store.listDirectory(pathInput.trim()) }
                        showPathInput = false
                    }
                }) { Text("Open") }
            }
        }

        OpsErrorBanner(state.errorMessage, onDismiss = { store.clearError() })
        if (state.directoryTruncated && !state.searchActive) {
            Text("Directory listing was capped by host limits; use search to find specific names.", style = MaterialTheme.typography.bodySmall, color = colors.warning)
        }
        if (state.searchTruncated || state.searchIncomplete) {
            Text(
                if (state.searchIncomplete) "Search scan was partial on the host; narrow the query or folder." else "More matches exist than shown; narrow the query.",
                style = MaterialTheme.typography.bodySmall, color = colors.warning,
            )
        }

        if (state.availability.isUnavailable) {
            val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "files.read.v1"
            OpsUnavailableCard("Workspace files", code)
        } else if (state.directoryLoading || state.searchLoading) {
            OpsLoadingRow(if (state.searchLoading) "Searching files…" else "Listing directory…")
        } else if (state.searchActive) {
            if (state.searchMatches.isEmpty()) {
                EmptyState(title = "No matches", detail = "No file or folder name matched “${state.searchQuery}” under this directory.")
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(state.searchMatches, key = { it.path }) { match ->
                        ListRow(
                            title = match.path,
                            subtitle = match.type,
                            icon = if (match.isDirectory) WhaleIcons.Folder else WhaleIcons.ReadFile,
                            chevron = match.isDirectory,
                            onClick = { scope.launch { store.openSearchMatch(match) } },
                        )
                    }
                }
            }
        } else if (state.entries.isEmpty()) {
            EmptyState(title = "Empty folder", detail = state.relativePath.ifEmpty { "This directory has no direct children, or only filtered entries." })
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(state.entries, key = { it.name }) { entry ->
                    ListRow(
                        title = entry.name,
                        subtitle = if (entry.isDirectory) "directory" else formatOpsBytes(entry.size),
                        monoSubtitle = entry.isDirectory,
                        icon = if (entry.isDirectory) WhaleIcons.Folder else if (entry.isFile) WhaleIcons.ReadFile else WhaleIcons.Tool,
                        chevron = entry.isDirectory,
                        onClick = { scope.launch { store.openEntry(entry) } },
                    )
                }
            }
        }
    }
}