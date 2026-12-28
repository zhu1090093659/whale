package dev.dsh.whale.ui.ops

import androidx.compose.foundation.background
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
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
import dev.dsh.whale.ops.SessionScopeOption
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
    OpsSheetFrame(title = stringResource(R.string.ops_workspace_files), onClose = onDismiss) {
        FileOpsBody(store = store, fixedSessionId = fixedSessionId, initialPath = initialPath)
    }
}

@Composable
fun FileOpsScreen(store: FileOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null, initialPath: String? = null) {
    OpsPageFrame(title = stringResource(R.string.ops_workspace_files), onBack = onBack) {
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
    var chosenOption by remember { mutableStateOf<SessionScopeOption?>(null) }
    var picking by remember { mutableStateOf(false) }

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
                OpsUnavailableCard(stringResource(R.string.ops_workspace_files), code)
            } else {
                Text(stringResource(R.string.ops_enter_abs_path_for_session, fixedSessionId), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                OutlinedTextField(value = pathInput, onValueChange = { pathInput = it }, label = { Text(stringResource(R.string.ops_absolute_path)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                SecondaryButton(onClick = { scope.launch { store.openScope(fixedSessionId, pathInput.trim()) } }, enabled = WorkspacePath.isAbsolute(pathInput)) { Text(stringResource(R.string.ops_open_directory)) }
            }
        }
        return
    }
    if (fixedSessionId == null && (state.scopeId == null || picking)) {
        val chosen = pendingCwdSession
        if (chosen == null) {
            // Entry: the workspace list first, the same shape as the session list.
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.ops_pick_a_workspace_to_browse), style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
                if (transport != null) {
                    WorkspaceScopePicker(
                        transport = transport,
                        onSelect = { opt ->
                            chosenOption = opt
                            pendingCwdSession = opt.id to opt.cwd
                            if (opt.cwd != null) {
                                scope.launch { store.openScope(opt.id, opt.cwd); picking = false }
                            } else {
                                pathInput = ""
                                showPathInput = true
                            }
                        },
                    )
                }
            }
            return
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ScopeHeader(
                title = chosenOption?.title ?: chosen.first,
                subtitle = stringResource(R.string.ops_no_recorded_workspace),
                onChange = { chosenOption = null; pendingCwdSession = null },
            )
            Text(stringResource(R.string.ops_this_session_has_no_recorded_cwd_enter_an_absolu), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            OutlinedTextField(
                value = pathInput, onValueChange = { pathInput = it },
                label = { Text(stringResource(R.string.ops_absolute_directory_path)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            SecondaryButton(onClick = {
                if (WorkspacePath.isAbsolute(pathInput)) {
                    scope.launch { store.openScope(chosen.first, pathInput.trim()); picking = false }
                    showPathInput = false
                }
            }, enabled = WorkspacePath.isAbsolute(pathInput)) { Text(stringResource(R.string.ops_open_directory)) }
        }
        return
    }

    val preview = state.preview
    if (preview != null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { store.closePreview() }) { Text(stringResource(R.string.ops_files)) }
                Text(preview.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                MetaTag(stringResource(if (preview.mode == FilePreviewMode.TEXT) R.string.ops_preview_mode_text else R.string.ops_preview_mode_hex))
            }
            Text(
                when (preview.mode) {
                    FilePreviewMode.TEXT -> stringResource(R.string.ops_preview_status_text, preview.linesLoaded, preview.nextLineOffset)
                    FilePreviewMode.BINARY -> stringResource(R.string.ops_preview_status_binary, preview.binaryBytes.size)
                } + (if (preview.eof || preview.binaryEof) " · " + stringResource(R.string.ops_eof) else ""),
                style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
            )
            if (preview.versionChanged) {
                OpsErrorBanner(
                    stringResource(R.string.ops_file_changed_notice),
                    actionLabel = stringResource(R.string.ops_reload_action), onAction = { scope.launch { store.openPreview(preview.path, preview.name) } },
                )
            }
            if (preview.stalled) Text(stringResource(R.string.ops_preview_paging_stopped_host_skipped_line_offsets), color = colors.warning, style = MaterialTheme.typography.bodySmall)
            if (preview.phoneLimitReached) Text(stringResource(R.string.ops_reached_phone_preview_size_cap_rest_of_file_is_n), color = colors.warning, style = MaterialTheme.typography.bodySmall)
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
                            preview.mode == FilePreviewMode.BINARY -> preview.hexText.ifEmpty { stringResource(R.string.ops_binary_no_bytes) }
                            preview.text.isNotEmpty() -> preview.text
                            preview.loading -> stringResource(R.string.ops_reading_file)
                            else -> stringResource(R.string.ops_empty_file)
                        },
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.text, softWrap = false,
                    )
                }
            }
            if (preview.mode == FilePreviewMode.TEXT && !preview.eof) {
                SecondaryButton(
                    onClick = { scope.launch { store.loadMorePreview() } },
                    enabled = !preview.loadingMore && !preview.versionChanged, modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (preview.loadingMore) R.string.ops_generic_loading else R.string.ops_load_more_lines)) }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (fixedSessionId == null) {
            ScopeHeader(
                title = chosenOption?.title ?: state.scopeId.orEmpty(),
                subtitle = chosenOption?.cwd,
                onChange = { picking = true },
            )
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconAction(WhaleIcons.Back, stringResource(R.string.ops_parent_directory), onClick = { scope.launch { store.goUp() } }, size = 32.dp, iconSize = 16.dp)
            state.breadcrumbs.forEach { (label, path) ->
                FilterPill(selected = path == state.currentPath, onClick = { scope.launch { store.openBreadcrumb(path) } }, label = { Text(label) })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.ops_search_names_under_this_folder)) }, singleLine = true, modifier = Modifier.weight(1f),
            )
            QuietButton(onClick = { scope.launch { store.search(query) } }, enabled = query.isNotBlank()) { Text(stringResource(R.string.ops_search)) }
            if (state.searchActive) QuietButton(onClick = { store.clearSearch(); query = "" }) { Text(stringResource(R.string.ops_clear)) }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterPill(selected = state.includeHidden, onClick = { scope.launch { store.setSearchOptions(includeHidden = !state.includeHidden) } }, label = { Text(stringResource(R.string.ops_hidden)) })
            FilterPill(selected = state.respectGitignore, onClick = { scope.launch { store.setSearchOptions(respectGitignore = !state.respectGitignore) } }, label = { Text(stringResource(R.string.ops_gitignore)) })
            SecondaryButton(onClick = { scope.launch { store.listDirectory() } }, compact = true) { Text(stringResource(R.string.ops_refresh)) }
            SecondaryButton(onClick = { showPathInput = !showPathInput }, compact = true) { Text(stringResource(R.string.ops_go_to_path)) }
        }
        if (showPathInput) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = pathInput, onValueChange = { pathInput = it }, placeholder = { Text(stringResource(R.string.ops_absolute_path)) }, singleLine = true, modifier = Modifier.weight(1f))
                QuietButton(onClick = {
                    val s = state.scopeId
                    if (s != null && WorkspacePath.isAbsolute(pathInput)) {
                        scope.launch { store.listDirectory(pathInput.trim()) }
                        showPathInput = false
                    }
                }) { Text(stringResource(R.string.ops_open)) }
            }
        }

        OpsErrorBanner(state.errorMessage, onDismiss = { store.clearError() })
        if (state.directoryTruncated && !state.searchActive) {
            Text(stringResource(R.string.ops_directory_listing_was_capped_by_host_limits_use_), style = MaterialTheme.typography.bodySmall, color = colors.warning)
        }
        if (state.searchTruncated || state.searchIncomplete) {
            Text(
                if (state.searchIncomplete) stringResource(R.string.ops_search_partial) else stringResource(R.string.ops_more_matches_exist),
                style = MaterialTheme.typography.bodySmall, color = colors.warning,
            )
        }

        if (state.availability.isUnavailable) {
            val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "files.read.v1"
            OpsUnavailableCard(stringResource(R.string.ops_workspace_files), code)
        } else if (state.directoryLoading || state.searchLoading) {
            OpsLoadingRow(stringResource(if (state.searchLoading) R.string.ops_searching_files else R.string.ops_listing_directory))
        } else if (state.searchActive) {
            if (state.searchMatches.isEmpty()) {
                EmptyState(title = stringResource(R.string.ops_no_matches), detail = stringResource(R.string.ops_no_match_detail, state.searchQuery))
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
            EmptyState(title = stringResource(R.string.ops_empty_folder), detail = state.relativePath.ifEmpty { stringResource(R.string.ops_empty_folder_detail) })
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(state.entries, key = { it.name }) { entry ->
                    ListRow(
                        title = entry.name,
                        subtitle = if (entry.isDirectory) stringResource(R.string.ops_directory) else formatOpsBytes(entry.size),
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