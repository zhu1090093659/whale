package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.R
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.ops.TerminalOpsStore
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

@Composable
fun TerminalOpsSheet(store: TerminalOpsStore, sessionId: String, onDismiss: () -> Unit) {
    OpsSheetFrame(title = stringResource(R.string.ops_terminals_2), onClose = onDismiss) {
        TerminalOpsBody(store, sessionId)
    }
}

@Composable
internal fun TerminalOpsScreen(transport: OpsTransport, onBack: () -> Unit) {
    var selected by remember { mutableStateOf<SessionScopeOption?>(null) }
    OpsPageFrame(title = stringResource(R.string.ops_terminals_2), onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            val option = selected
            if (option == null) {
                WorkspaceScopePicker(transport, { selected = it })
            } else {
                // Each terminal store owns its attachments. Leaving a session detaches, never kills its shells.
                val store = remember(transport, option.id) { TerminalOpsStore(transport) }
                DisposableEffect(store) { onDispose { store.close() } }
                BackHandler { selected = null }
                TerminalOpsBody(store, option.id) { ScopeHeader(option.displayTitle(), option.cwd, { selected = null }) }
            }
        }
    }
}

@Composable
private fun TerminalOpsBody(store: TerminalOpsStore, chosenSessionId: String, header: (@Composable () -> Unit)? = null) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    val readOnlyLabel = stringResource(R.string.ops_read_only_view)
    val waitingLabel = stringResource(R.string.ops_waiting_for_snapshot)
    val shellLabel = stringResource(R.string.ops_shell)
    var showCreate by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<String?>(null) }
    var closeTarget by remember { mutableStateOf<String?>(null) }
    var handBackConfirm by remember { mutableStateOf<String?>(null) }
    var showResize by remember { mutableStateOf(false) }

    LaunchedEffect(store) {
        store.start()
        store.list(chosenSessionId)
        store.loadShells(chosenSessionId)
    }

    val activeId = state.activeTerminalId
    val activeAtt = activeId?.let { state.attachments[it] }
    BackHandler(enabled = activeAtt != null) { store.setActiveTerminal(null) }

    if (activeAtt != null) {
        val canType = activeAtt.attached && activeAtt.writable && activeAtt.inputRefusal == null && !activeAtt.ended
        var inputText by remember(activeAtt.id) { mutableStateOf("") }
        val vertical = rememberScrollState()
        val horizontal = rememberScrollState()

        LaunchedEffect(vertical.maxValue) { vertical.scrollTo(vertical.maxValue) }

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { store.setActiveTerminal(null) }) { Text(stringResource(R.string.ops_terminals)) }
                Text(activeAtt.info?.title ?: activeAtt.id, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val (label, hue) = when {
                    activeAtt.ended -> stringResource(R.string.ops_status_ended) to colors.textMuted
                    activeAtt.attaching -> stringResource(R.string.ops_status_attaching) to colors.warning
                    activeAtt.attached -> stringResource(R.string.ops_status_attached) to colors.success
                    else -> stringResource(R.string.ops_status_detached) to colors.warning
                }
                StatusPill(label, hue, live = activeAtt.attached && !activeAtt.ended)
                OpsMenu { dismiss ->
                    MenuCaption("${activeAtt.cols} × ${activeAtt.rows} · " + stringResource(R.string.ops_cursor_pos, activeAtt.cursorRow, activeAtt.cursorCol))
                    WhaleMenuItem(stringResource(R.string.ops_reattach), {
                        dismiss(); scope.launch { store.attach(activeAtt.sessionId, activeAtt.id, activeAtt.cols, activeAtt.rows) }
                    }, icon = WhaleIcons.Refresh, enabled = !activeAtt.attaching)
                    WhaleMenuItem(stringResource(R.string.ops_resize), { dismiss(); showResize = true }, enabled = activeAtt.attached)
                    WhaleMenuItem(stringResource(R.string.ops_detach_keep_shell), {
                        dismiss(); scope.launch { store.detach(activeAtt.id) }
                    }, enabled = activeAtt.attached || activeAtt.attaching)
                    MenuDivider()
                    WhaleMenuItem(stringResource(R.string.ops_close_process), { dismiss(); closeTarget = activeAtt.id },
                        danger = true, enabled = !activeAtt.ended && activeAtt.id !in state.busyIds)
                }
            }
            if (!activeAtt.writable || activeAtt.inputRefusal != null) {
                Text(activeAtt.inputRefusal?.let { stringResource(R.string.ops_input_refused, it) } ?: readOnlyLabel,
                    style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
            }
            OpsNoticeBanner(activeAtt.notice, onDismiss = { store.clearAttachmentNotice(activeAtt.id) })
            if (activeAtt.ended) {
                OpsErrorBanner(stringResource(R.string.ops_attachment_ended, activeAtt.endReason ?: stringResource(R.string.ops_status_ended), activeAtt.endDetail?.let { ": $it" } ?: ""))
            }

            Box(
                Modifier.weight(1f).fillMaxWidth().background(Color(0xFF0E1116), RoundedCornerShape(12.dp))
                    .verticalScroll(vertical).horizontalScroll(horizontal).padding(10.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = activeAtt.screenText.ifEmpty { if (activeAtt.attaching) waitingLabel else " " },
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFFE6EDF3), softWrap = false,
                    )
                }
            }

            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    Triple("Enter", "\r", true),
                    Triple("Tab", "\t", true),
                    Triple("Esc", "\u001b", true),
                    Triple("Ctrl+C", "\u0003", true),
                    Triple("Ctrl+D", "\u0004", true),
                    Triple("↑", "\u001b[A", true),
                    Triple("↓", "\u001b[B", true),
                    Triple("←", "\u001b[D", true),
                    Triple("→", "\u001b[C", true),
                ).forEach { (label, seq, typedFlag) ->
                    FilterPill(selected = false, enabled = canType, onClick = { scope.launch { store.sendInput(activeAtt.id, seq, typed = typedFlag) } }, label = { Text(label) })
                }
            }
            var sending by remember(activeAtt.id) { mutableStateOf(false) }
            fun send(line: Boolean) {
                if (!canType || sending || (inputText.isEmpty() && !line)) return
                val draft = inputText
                sending = true
                scope.launch {
                    try {
                        if (store.sendInput(activeAtt.id, if (line) draft + "\r" else draft) && inputText == draft) inputText = ""
                    } finally {
                        sending = false
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                WhaleTextField(
                    value = inputText, onValueChange = { inputText = it },
                    enabled = canType, singleLine = true, modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(if (canType) R.string.ops_input_not_replayed else R.string.ops_input_unavailable), maxLines = 1) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send(false) }),
                )
                QuietButton(onClick = { send(false) }, enabled = canType && !sending && inputText.isNotEmpty()) {
                    Text(stringResource(R.string.ops_send))
                }
                PrimaryButton(onClick = { send(true) }, enabled = canType && !sending, compact = true) { Text(stringResource(R.string.ops_line)) }
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            header?.invoke()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ops_terminals_2), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                OpsRefresh(!state.listLoading && !state.availability.isUnavailable) {
                    scope.launch { store.list(chosenSessionId); store.loadShells(chosenSessionId) }
                }
                PrimaryButton(onClick = { showCreate = true }, enabled = !state.creating && !state.availability.isUnavailable, compact = true) {
                    Text(stringResource(R.string.ops_new_terminal))
                }
            }
            OpsErrorBanner(state.listError, onDismiss = { store.clearMessages() })
            OpsNoticeBanner(state.notice, onDismiss = { store.clearMessages() })

            if (state.availability.isUnavailable) {
                val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "terminal.v1"
                OpsUnavailableCard(stringResource(R.string.ops_interactive_terminals), code)
            } else if (state.listLoading) {
                OpsLoadingRow(stringResource(R.string.ops_loading_terminals))
            } else if (state.terminals.isEmpty()) {
                EmptyState(title = stringResource(R.string.ops_no_terminals_for_this_session), detail = stringResource(R.string.ops_no_terminals_detail))
            } else {
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ListGroup {
                        state.terminals.forEachIndexed { index, term ->
                            if (index > 0) RowDivider()
                            val isAttachedHere = state.attachments[term.id]?.attached == true
                            ListRow(
                                title = term.title,
                                subtitle = listOfNotNull(
                                    term.shellName ?: term.shellPath ?: shellLabel,
                                    term.cwd.takeIf { it.isNotBlank() },
                                ).joinToString(" · "),
                                icon = WhaleIcons.Command,
                                onClick = {
                                    if (isAttachedHere) store.setActiveTerminal(term.id)
                                    else scope.launch { store.attach(chosenSessionId, term.id, term.cols, term.rows) }
                                },
                                trailing = {
                                    StatusPill(if (isAttachedHere) stringResource(R.string.ops_status_attached) else operationStatus(term.state),
                                        if (term.state == "running") colors.success else colors.textMuted)
                                    val enabled = term.id !in state.busyIds
                                    OpsMenu { dismiss ->
                                        WhaleMenuItem(stringResource(R.string.ops_rename), { dismiss(); renameTarget = term.id }, enabled = enabled)
                                        WhaleMenuItem(stringResource(R.string.ops_hand_back), {
                                            dismiss()
                                            scope.launch {
                                                val result = store.handBack(chosenSessionId, term.id, confirmed = false)
                                                if (result?.contains("needs-confirmation") == true) handBackConfirm = term.id
                                            }
                                        }, enabled = enabled)
                                        MenuDivider()
                                        WhaleMenuItem(stringResource(R.string.ops_close_process), { dismiss(); closeTarget = term.id }, danger = true, enabled = enabled)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        var advanced by remember { mutableStateOf(false) }
        var newId by remember { mutableStateOf("m-" + (100000..999999).random()) }
        var colsText by remember { mutableStateOf("100") }
        var rowsText by remember { mutableStateOf("30") }
        var shellPath by remember { mutableStateOf<String?>(null) }
        var err by remember { mutableStateOf<String?>(null) }
        val errColsRows = stringResource(R.string.ops_err_cols_rows)
        val errIdFormat = stringResource(R.string.ops_err_id_format)
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text(stringResource(R.string.ops_new_terminal_2)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.shells.isNotEmpty()) {
                        Text(stringResource(R.string.ops_shell_optional), style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilterPill(selected = shellPath == null, onClick = { shellPath = null }, label = { Text(stringResource(R.string.ops_default)) })
                            for (sh in state.shells) {
                                FilterPill(selected = shellPath == sh.path, onClick = { shellPath = sh.path }, label = { Text(sh.name) })
                            }
                        }
                    }
                    ListRow(title = stringResource(R.string.ops_advanced), value = "$colsText × $rowsText",
                        onClick = { advanced = !advanced }, trailing = { Icon(if (advanced) WhaleIcons.Up else WhaleIcons.Down, null) })
                    if (advanced) {
                        WhaleTextField(value = newId, onValueChange = { newId = it }, label = { Text(stringResource(R.string.ops_id_a_za_z0_9)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        WhaleTextField(value = colsText, onValueChange = { colsText = it }, label = { Text(stringResource(R.string.ops_columns_2)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                        WhaleTextField(value = rowsText, onValueChange = { rowsText = it }, label = { Text(stringResource(R.string.ops_rows_1)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    if (err == null) state.listError?.let { Text(it, color = colors.danger, style = MaterialTheme.typography.bodySmall) }
                    err?.let { Text(it, color = colors.danger, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(enabled = !state.creating, onClick = {
                    val cols = colsText.trim().toIntOrNull()
                    val rows = rowsText.trim().toIntOrNull()
                    val sid = chosenSessionId
                    when {
                        cols == null || rows == null || cols < 2 || rows < 1 -> err = errColsRows
                        !Regex("^[A-Za-z0-9_-]{1,128}$").matches(newId) -> err = errIdFormat
                        else -> {
                            err = null
                            scope.launch {
                                val info = store.create(sid, newId, cols, rows, shellPath)
                                if (info != null) {
                                    showCreate = false
                                    store.attach(sid, info.id, info.cols, info.rows)
                                }
                            }
                        }
                    }
                }) { Text(stringResource(R.string.ops_create_attach)) }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    renameTarget?.let { id ->
        var newTitle by remember(id) { mutableStateOf(state.terminals.firstOrNull { it.id == id }?.title ?: id) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.ops_rename_terminal)) },
            text = { WhaleTextField(value = newTitle, onValueChange = { newTitle = it }, label = { Text(stringResource(R.string.ops_title_1_120)) }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = state.attachments[id]?.sessionId ?: chosenSessionId
                    scope.launch { if (store.rename(sid, id, newTitle)) renameTarget = null }
                }) { Text(stringResource(R.string.ops_save)) }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    closeTarget?.let { id ->
        AlertDialog(
            onDismissRequest = { closeTarget = null },
            title = { Text(stringResource(R.string.ops_kill_terminal_process)) },
            text = { Text(stringResource(R.string.ops_this_calls_terminal_close_and_kills_the_host_she)) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = state.attachments[id]?.sessionId ?: chosenSessionId
                    closeTarget = null
                    scope.launch { store.closeTerminal(sid, id) }
                }) { Text(stringResource(R.string.ops_kill_process), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { closeTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    handBackConfirm?.let { id ->
        AlertDialog(
            onDismissRequest = { handBackConfirm = null },
            title = { Text(stringResource(R.string.ops_confirm_hand_back)) },
            text = { Text(stringResource(R.string.ops_the_host_asked_for_confirmation_to_hand_terminal)) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = state.attachments[id]?.sessionId ?: chosenSessionId
                    handBackConfirm = null
                    scope.launch { store.handBack(sid, id, confirmed = true) }
                }) { Text(stringResource(R.string.ops_confirm)) }
            },
            dismissButton = { TextButton(onClick = { handBackConfirm = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    if (showResize && activeAtt != null) {
        var c by remember(activeAtt.id) { mutableStateOf(activeAtt.cols.toString()) }
        var r by remember(activeAtt.id) { mutableStateOf(activeAtt.rows.toString()) }
        AlertDialog(
            onDismissRequest = { showResize = false },
            title = { Text(stringResource(R.string.ops_resize_terminal)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    WhaleTextField(value = c, onValueChange = { c = it }, label = { Text(stringResource(R.string.ops_columns)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    WhaleTextField(value = r, onValueChange = { r = it }, label = { Text(stringResource(R.string.ops_rows)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val ci = c.toIntOrNull() ?: return@TextButton
                    val ri = r.toIntOrNull() ?: return@TextButton
                    scope.launch { if (store.resize(activeAtt.id, ci, ri)) showResize = false }
                }) { Text(stringResource(R.string.ops_resize)) }
            },
            dismissButton = { TextButton(onClick = { showResize = false }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }
}
