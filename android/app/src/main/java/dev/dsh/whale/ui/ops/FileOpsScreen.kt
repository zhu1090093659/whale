package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.R
import dev.dsh.whale.ops.FileOpsLimits
import dev.dsh.whale.ops.FileOpsState
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.FilePreviewMode
import dev.dsh.whale.ops.FilePreviewState
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.ops.WorkspacePath
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MarkdownDocument
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun FileOpsSheet(store: FileOpsStore, fixedSessionId: String? = null, initialPath: String? = null, onDismiss: () -> Unit) {
    FileBrowser(store, fixedSessionId, initialPath, sheet = true, onExit = onDismiss)
}

@Composable
fun FileOpsScreen(store: FileOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null, initialPath: String? = null) {
    FileBrowser(store, fixedSessionId, initialPath, sheet = false, onExit = onBack)
}

@Composable
private fun FileBrowser(store: FileOpsStore, fixedSessionId: String?, initialPath: String?, sheet: Boolean, onExit: (() -> Unit)?) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val transport = store.transport
    var option by remember(store, fixedSessionId) { mutableStateOf<SessionScopeOption?>(null) }
    var resolving by remember(store, fixedSessionId) { mutableStateOf(fixedSessionId != null) }
    var picking by remember { mutableStateOf(false) }
    var pathInput by remember { mutableStateOf("") }
    var showPath by remember { mutableStateOf(false) }
    val preview = state.preview
    val folderList = rememberLazyListState()
    var query by remember(state.currentPath, state.scopeId) { mutableStateOf("") }
    val searching = state.searchActive || query.isNotEmpty()
    val canGoUp = state.breadcrumbs.size > 1 && !state.directoryLoading
    val focus = LocalFocusManager.current
    fun select(opt: SessionScopeOption) {
        option = opt
        picking = false
        pathInput = ""
        showPath = false
        query = ""
        val path = opt.cwd?.takeIf(WorkspacePath::isAbsolute) ?: return
        scope.launch { store.openScope(opt.id, path) }
    }
    LaunchedEffect(store, fixedSessionId, initialPath) {
        if (fixedSessionId == null) return@LaunchedEffect
        val path = initialPath?.takeIf(WorkspacePath::isAbsolute) ?: try {
            transport.scopeOptions(includeSubagents = true).firstOrNull { it.id == fixedSessionId }?.cwd
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        select(SessionScopeOption(fixedSessionId, fixedSessionId, path))
        resolving = false
    }
    val selected = option
    val needsPath = selected != null && selected.cwd?.let(WorkspacePath::isAbsolute) != true
    val browsing = !picking && !needsPath && selected != null && state.scopeId == selected.id && preview == null
    val back: (() -> Unit)? = when {
        preview != null -> store::closePreview
        picking && selected != null -> ({ picking = false })
        !picking && needsPath && fixedSessionId == null -> ({ option = null; picking = true })
        browsing && showPath -> ({ showPath = false })
        browsing && searching -> ({ query = ""; store.clearSearch() })
        browsing && canGoUp -> ({ scope.launch { store.goUp() }; Unit })
        browsing && fixedSessionId == null -> ({ option = null; picking = true })
        else -> null
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    LaunchedEffect(state.scopeId, state.currentPath, state.searchActive, state.searchQuery) { folderList.scrollToItem(0) }
    val title = preview?.name ?: stringResource(R.string.ops_workspace_files)
    var source by remember(preview?.path) { mutableStateOf(false) }
    var wrap by remember(preview?.path) { mutableStateOf(true) }
    val actions: @Composable RowScope.() -> Unit = {
        if (preview != null) {
            if (preview.isMarkdown) {
                QuietButton(onClick = { source = !source }) {
                    Text(stringResource(if (source) R.string.ops_read_mode else R.string.ops_source_mode))
                }
            }
            if (preview.mode == FilePreviewMode.TEXT && (!preview.isMarkdown || source)) {
                IconAction(WhaleIcons.Wrap, stringResource(R.string.ops_wrap_lines), { wrap = !wrap },
                    tint = if (wrap) WhaleTheme.colors.accent else WhaleTheme.colors.textMuted)
            }
        } else if (browsing) {
            OpsRefresh(!state.directoryLoading && !state.searchLoading) {
                scope.launch { if (state.searchActive) store.search(state.searchQuery) else store.listDirectory() }
            }
            OpsMenu(flagged = state.includeHidden || !state.respectGitignore) { dismiss ->
                WhaleMenuItem(stringResource(R.string.ops_go_to_path), {
                    pathInput = state.currentPath.orEmpty(); showPath = true; dismiss()
                }, icon = WhaleIcons.Folder)
                MenuDivider()
                MenuCaption(stringResource(R.string.ops_search_options))
                WhaleMenuItem(stringResource(R.string.ops_hidden), {
                    dismiss(); scope.launch { store.setSearchOptions(includeHidden = !state.includeHidden) }
                }, checked = state.includeHidden)
                WhaleMenuItem(stringResource(R.string.ops_gitignore), {
                    dismiss(); scope.launch { store.setSearchOptions(respectGitignore = !state.respectGitignore) }
                }, checked = state.respectGitignore)
            }
        }
    }
    val content: @Composable ColumnScope.() -> Unit = {
        when {
            preview != null -> key(preview.path) { FileReader(preview, store, source, wrap) }
            state.availability.isUnavailable -> OpsUnavailableCard(title, (state.availability as OpsAvailability.Unavailable).code)
            resolving -> OpsLoadingRow(stringResource(R.string.ops_loading_sessions))
            picking || selected == null -> {
                WorkspaceScopePicker(transport, ::select)
            }
            needsPath -> {
                if (fixedSessionId == null) ScopeHeader(selected.displayTitle(), null, { picking = true })
                Text(stringResource(R.string.ops_this_session_has_no_recorded_cwd_enter_an_absolu),
                    style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted)
                DirectoryInput(pathInput, { pathInput = it }) { select(selected.copy(cwd = pathInput.trim())) }
            }
            !browsing -> OpsLoadingRow(stringResource(R.string.ops_listing_directory))
            else -> {
                if (fixedSessionId == null) ScopeHeader(selected.displayTitle(), selected.cwd, { picking = true })
                if (showPath) {
                    DirectoryInput(pathInput, { pathInput = it }, onDismiss = { showPath = false }) {
                        showPath = false
                        query = ""
                        scope.launch { store.listDirectory(pathInput.trim()) }
                    }
                } else {
                    fun search() {
                        focus.clearFocus()
                        scope.launch { store.search(query) }
                    }
                    WhaleTextField(query, { query = it; if (it.isBlank()) store.clearSearch() },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        placeholder = { Text(stringResource(R.string.ops_search_names_under_this_folder), maxLines = 1) },
                        leadingIcon = { IconAction(WhaleIcons.Search, stringResource(R.string.ops_search), ::search, enabled = query.isNotBlank()) },
                        trailingIcon = if (query.isEmpty()) null else ({
                            IconAction(WhaleIcons.Close, stringResource(R.string.ops_clear), { query = ""; store.clearSearch() })
                        }),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { search() }),
                    )
                }
                val crumbs = rememberScrollState()
                LaunchedEffect(state.currentPath, crumbs.maxValue) { crumbs.scrollTo(crumbs.maxValue) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (canGoUp) IconAction(WhaleIcons.Up, stringResource(R.string.ops_parent_directory), {
                        query = ""; scope.launch { store.goUp() }
                    })
                    Row(Modifier.weight(1f).horizontalScroll(crumbs), verticalAlignment = Alignment.CenterVertically) {
                        state.breadcrumbs.forEachIndexed { index, (label, path) ->
                            if (index > 0) Icon(WhaleIcons.Forward, null, Modifier.size(14.dp), tint = WhaleTheme.colors.textFaint)
                            if (path == state.currentPath) {
                                Text(label, Modifier.padding(8.dp), style = MaterialTheme.typography.labelLarge)
                            } else QuietButton(onClick = { query = ""; scope.launch { store.openBreadcrumb(path) } }) { Text(label) }
                        }
                    }
                }
                DirectoryResults(store, state, folderList, scope)
            }
        }
    }
    val panel: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
    if (sheet) {
        OpsSheetFrame(title, onClose = { onExit?.invoke() }, onBack = back, actions = actions) { panel() }
    } else {
        OpsPageFrame(title, onBack = back ?: onExit, actions = actions) {
            Box(Modifier.weight(1f).padding(horizontal = 16.dp).padding(bottom = 12.dp)) { panel() }
        }
    }
}

@Composable
private fun DirectoryInput(path: String, onChange: (String) -> Unit, onDismiss: (() -> Unit)? = null, onOpen: () -> Unit) {
    val valid = WorkspacePath.isAbsolute(path.trim())
    val focus = LocalFocusManager.current
    fun open() { if (valid) { focus.clearFocus(); onOpen() } }
    WhaleTextField(path, onChange, modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(R.string.ops_absolute_directory_path)) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { open() }))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        if (onDismiss != null) QuietButton(onClick = onDismiss) { Text(stringResource(R.string.ops_cancel)) }
        PrimaryButton(onClick = ::open, enabled = valid, compact = true) { Text(stringResource(R.string.ops_open_directory)) }
    }
}

@Composable
private fun ColumnScope.DirectoryResults(
    store: FileOpsStore, state: FileOpsState, list: LazyListState, pageScope: CoroutineScope,
) {
    OpsErrorBanner(state.errorMessage, onDismiss = store::clearError)
    val warning = when {
        !state.searchActive && state.directoryTruncated -> R.string.ops_directory_listing_was_capped_by_host_limits_use_
        state.searchIncomplete -> R.string.ops_search_partial
        state.searchTruncated -> R.string.ops_more_matches_exist
        else -> null
    }
    if (warning != null) Text(stringResource(warning), color = WhaleTheme.colors.warning, style = MaterialTheme.typography.bodySmall)
    val count = if (state.searchActive) state.searchMatches.size else state.entries.size
    when {
        state.directoryLoading || state.searchLoading -> OpsLoadingRow(stringResource(if (state.searchLoading) R.string.ops_searching_files else R.string.ops_listing_directory))
        count == 0 && state.errorMessage != null -> Unit
        count == 0 && state.searchActive -> EmptyState(stringResource(R.string.ops_no_matches), stringResource(R.string.ops_no_match_detail, state.searchQuery))
        count == 0 -> EmptyState(stringResource(R.string.ops_empty_folder), stringResource(R.string.ops_empty_folder_detail), icon = WhaleIcons.Folder)
        else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
            items(count) { index ->
                val match = if (state.searchActive) state.searchMatches[index] else null
                val entry = if (match == null) state.entries[index] else null
                val directory = match?.isDirectory ?: (entry?.isDirectory == true)
                Column(Modifier.clip(groupedShape(index == 0, index == count - 1)).background(WhaleTheme.colors.card)) {
                    if (index > 0) RowDivider(49.dp)
                    ListRow(
                        title = entry?.name ?: WorkspacePath.lastComponent(requireNotNull(match).path),
                        subtitle = match?.path?.takeIf { it != WorkspacePath.lastComponent(it) },
                        value = if (directory) null else formatOpsBytes(entry?.size),
                        icon = if (directory) WhaleIcons.Folder else WhaleIcons.ReadFile,
                        iconHue = if (directory) WhaleTheme.colors.accent else null, chevron = directory,
                        onClick = { pageScope.launch {
                            if (match != null) store.openSearchMatch(match) else if (entry != null) store.openEntry(entry)
                        } },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.FileReader(preview: FilePreviewState, store: FileOpsStore, source: Boolean, wrap: Boolean) {
    val colors = WhaleTheme.colors
    val scope = rememberCoroutineScope()
    val formatted = rememberLazyListState()
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    val binary = preview.mode == FilePreviewMode.BINARY
    if (preview.loading) {
        OpsLoadingRow(stringResource(R.string.ops_reading_file))
        return
    }
    val issue = when {
        preview.versionChanged -> stringResource(R.string.ops_file_changed_notice)
        preview.stalled -> stringResource(R.string.ops_preview_paging_stopped_host_skipped_line_offsets)
        else -> preview.errorMessage
    }
    OpsErrorBanner(issue, actionLabel = stringResource(R.string.ops_reload_action),
        onAction = { scope.launch { store.openPreview(preview.path, preview.name) } })
    if (preview.phoneLimitReached) Text(stringResource(R.string.ops_reached_phone_preview_size_cap_rest_of_file_is_n),
        color = colors.warning, style = MaterialTheme.typography.bodySmall)
    val text = if (binary) preview.hexText else preview.text
    if (text.isEmpty() && issue != null) return
    val reader = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.card)
    when {
        text.isEmpty() -> Text(stringResource(if (binary) R.string.ops_binary_no_bytes else R.string.ops_empty_file),
            reader.padding(16.dp), color = colors.textMuted)
        preview.isMarkdown && !source && text.isNotBlank() -> MarkdownDocument(text, formatted, reader)
        else -> {
            val softWrap = !binary && wrap
            Box(reader.verticalScroll(vertical).then(if (softWrap) Modifier else Modifier.horizontalScroll(horizontal)).padding(14.dp)) {
                SelectionContainer {
                    Text(text, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp, color = colors.text, softWrap = softWrap)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            binary -> stringResource(R.string.ops_hex_bytes, minOf(preview.binaryBytes.size, FileOpsLimits.HEX_DISPLAY_BYTES))
            preview.eof && !preview.phoneLimitReached -> stringResource(R.string.ops_line_count, preview.linesLoaded)
            else -> stringResource(R.string.ops_loaded_lines, preview.linesLoaded)
        }
        Text(status, Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
        if (preview.canLoadMore || preview.loadingMore) {
            SecondaryButton(onClick = { scope.launch { store.loadMorePreview() } }, enabled = preview.canLoadMore, compact = true) {
                Text(stringResource(if (preview.loadingMore) R.string.ops_generic_loading else R.string.ops_load_more_lines))
            }
        }
    }
}
