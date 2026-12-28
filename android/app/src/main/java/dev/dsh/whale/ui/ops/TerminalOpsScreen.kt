package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.ops.TerminalAttachmentState
import dev.dsh.whale.ops.TerminalOpsStore
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

@Composable
fun TerminalOpsSheet(store: TerminalOpsStore, sessionId: String? = null, onDismiss: () -> Unit) {
    OpsSheetFrame(title = stringResource(R.string.ops_terminals_2), onClose = onDismiss) {
        TerminalOpsBody(store = store, fixedSessionId = sessionId)
    }
}

@Composable
fun TerminalOpsScreen(store: TerminalOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null) {
    OpsPageFrame(title = stringResource(R.string.ops_terminals_2), onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            TerminalOpsBody(store = store, fixedSessionId = fixedSessionId)
        }
    }
}

@Composable
private fun TerminalOpsBody(store: TerminalOpsStore, fixedSessionId: String?) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    val transport = rememberBridgeOpsTransport()
    val readOnlyLabel = stringResource(R.string.ops_read_only_view)
    val waitingLabel = stringResource(R.string.ops_waiting_for_snapshot)
    val shellLabel = stringResource(R.string.ops_shell)
    var chosenSessionId by remember(fixedSessionId) { mutableStateOf(fixedSessionId) }
    var chosenOption by remember { mutableStateOf<SessionScopeOption?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<String?>(null) }
    var closeTarget by remember { mutableStateOf<String?>(null) }
    var handBackConfirm by remember { mutableStateOf<String?>(null) }
    var showResize by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { store.start() }
    LaunchedEffect(chosenSessionId) {
        chosenSessionId?.let {
            store.list(it)
            store.loadShells(it)
        }
    }

    val activeId = state.activeTerminalId
    val activeAtt = activeId?.let { state.attachments[it] }
    BackHandler(enabled = activeAtt != null) { store.setActiveTerminal(null) }

    if (activeAtt != null) {
        val canType = activeAtt.attached && activeAtt.writable && activeAtt.inputRefusal == null && !activeAtt.ended
        var inputText by remember(activeAtt.id) { mutableStateOf("") }
        val vertical = rememberScrollState()
        val horizontal = rememberScrollState()

        LaunchedEffect(activeAtt.screenText) { vertical.scrollTo(vertical.maxValue) }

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
            }
            Text(
                buildString {
                    append("${activeAtt.cols}×${activeAtt.rows}")
                    if (!activeAtt.writable) append(" · " + readOnlyLabel)
                    activeAtt.inputRefusal?.let { append(" · " + stringResource(R.string.ops_input_refused, it)) }
                    append(" · " + stringResource(R.string.ops_cursor_pos, activeAtt.cursorRow, activeAtt.cursorCol))
                },
                style = MaterialTheme.typography.labelSmall, color = colors.textMuted,
            )
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SecondaryButton(onClick = {
                    scope.launch { store.attach(activeAtt.sessionId, activeAtt.id, activeAtt.cols, activeAtt.rows) }
                }, enabled = !activeAtt.attaching, compact = true) {
                    Text(stringResource(if (activeAtt.attached) R.string.ops_reattach else R.string.ops_reattach_fresh_snapshot))
                }
                SecondaryButton(onClick = { showResize = true }, enabled = activeAtt.attached, compact = true) { Text(stringResource(R.string.ops_resize)) }
                SecondaryButton(onClick = { scope.launch { store.detach(activeAtt.id) } }, enabled = activeAtt.attached || activeAtt.attaching, compact = true) { Text(stringResource(R.string.ops_detach_keep_shell)) }
                SecondaryButton(onClick = { closeTarget = activeAtt.id }, tone = ButtonTone.Danger, enabled = activeAtt.sessionId.isNotBlank(), compact = true) { Text(stringResource(R.string.ops_close_process)) }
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    value = inputText, onValueChange = { inputText = it },
                    enabled = canType, singleLine = true, modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(if (canType) R.string.ops_input_not_replayed else R.string.ops_input_unavailable)) },
                )
                QuietButton(
                    onClick = {
                        val payload = inputText
                        scope.launch {
                            if (store.sendInput(activeAtt.id, payload)) inputText = ""
                        }
                    },
                    enabled = canType && inputText.isNotEmpty(),
                ) { Text(stringResource(R.string.ops_send)) }
                PrimaryButton(
                    onClick = {
                        val payload = inputText + "\r"
                        scope.launch {
                            if (store.sendInput(activeAtt.id, payload)) inputText = ""
                        }
                    },
                    enabled = canType, compact = true,
                ) { Text(stringResource(R.string.ops_line)) }
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (chosenSessionId == null) {
                // Entry: the workspace list first, the same shape as the session list.
                if (transport != null) {
                    WorkspaceScopePicker(
                        transport = transport,
                        onSelect = { opt -> chosenOption = opt; chosenSessionId = opt.id },
                    )
                }
            } else {
                ScopeHeader(
                    title = chosenOption?.title ?: chosenSessionId.orEmpty(),
                    subtitle = chosenOption?.cwd,
                    onChange = { chosenOption = null; chosenSessionId = null },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    SecondaryButton(onClick = {
                        scope.launch { store.list(chosenSessionId!!); store.loadShells(chosenSessionId!!) }
                    }, enabled = !state.listLoading && !state.availability.isUnavailable, compact = true) { Text(stringResource(R.string.ops_refresh)) }
                    PrimaryButton(onClick = { showCreate = true }, enabled = !state.creating && !state.availability.isUnavailable, compact = true) { Text(stringResource(R.string.ops_new_terminal)) }
                }
            }
            OpsErrorBanner(state.listError, onDismiss = { store.clearMessages() })
            OpsNoticeBanner(state.notice, onDismiss = { store.clearMessages() })

            if (state.attachments.isNotEmpty()) {
                Text(stringResource(R.string.ops_attached_on_this_phone_tap_to_switch), style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((id, att) in state.attachments) {
                        FilterPill(selected = id == activeId, onClick = { store.setActiveTerminal(id) }, label = { Text(id) })
                    }
                }
            }

            if (state.availability.isUnavailable) {
                val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "terminal.v1"
                OpsUnavailableCard(stringResource(R.string.ops_interactive_terminals), code)
            } else if (chosenSessionId == null) {
                // Awaiting session choice; picker above.
            } else if (state.listLoading) {
                OpsLoadingRow(stringResource(R.string.ops_loading_terminals))
            } else if (state.terminals.isEmpty()) {
                EmptyState(title = stringResource(R.string.ops_no_terminals_for_this_session), detail = stringResource(R.string.ops_no_terminals_detail))
            } else {
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ListGroup(title = stringResource(R.string.ops_terminals_2)) {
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
                                chevron = true,
                                onClick = {
                                    if (isAttachedHere) store.setActiveTerminal(term.id)
                                    else scope.launch { store.attach(termSessionId(term, chosenSessionId), term.id, term.cols, term.rows) }
                                },
                                trailing = { StatusPill(term.state, if (term.state == "running") colors.success else colors.textMuted) },
                            )
                            Row(
                                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                QuietButton(onClick = { renameTarget = term.id }, enabled = term.id !in state.busyIds) { Text(stringResource(R.string.ops_rename)) }
                                QuietButton(onClick = {
                                    val sid = termSessionId(term, chosenSessionId)
                                    scope.launch {
                                        val outcome = store.handBack(sid, term.id, confirmed = false)
                                        if (outcome != null && outcome.contains("needs-confirmation")) handBackConfirm = term.id
                                    }
                                }, enabled = term.id !in state.busyIds) { Text(stringResource(R.string.ops_hand_back)) }
                                QuietButton(onClick = { closeTarget = term.id }, enabled = term.id !in state.busyIds) { Text(stringResource(R.string.ops_close), color = colors.danger) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreate && chosenSessionId != null) {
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
                    OutlinedTextField(value = newId, onValueChange = { newId = it }, label = { Text(stringResource(R.string.ops_id_a_za_z0_9)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (state.shells.isNotEmpty()) {
                        Text(stringResource(R.string.ops_shell_optional), style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FilterPill(selected = shellPath == null, onClick = { shellPath = null }, label = { Text(stringResource(R.string.ops_default)) })
                            for (sh in state.shells) {
                                FilterPill(selected = shellPath == sh.path, onClick = { shellPath = sh.path }, label = { Text(sh.name) })
                            }
                        }
                    }
                    OutlinedTextField(value = colsText, onValueChange = { colsText = it }, label = { Text(stringResource(R.string.ops_columns_2)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = rowsText, onValueChange = { rowsText = it }, label = { Text(stringResource(R.string.ops_rows_1)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    err?.let { Text(it, color = colors.danger, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val cols = colsText.trim().toIntOrNull()
                    val rows = rowsText.trim().toIntOrNull()
                    val sid = chosenSessionId ?: return@TextButton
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
            text = { OutlinedTextField(value = newTitle, onValueChange = { newTitle = it }, label = { Text(stringResource(R.string.ops_title_1_120)) }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val sid = state.attachments[id]?.sessionId ?: chosenSessionId ?: return@TextButton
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
                    if (sid != null) scope.launch { store.closeTerminal(sid, id) }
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
                    if (sid != null) scope.launch { store.handBack(sid, id, confirmed = true) }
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
                    OutlinedTextField(value = c, onValueChange = { c = it }, label = { Text(stringResource(R.string.ops_columns)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
                    OutlinedTextField(value = r, onValueChange = { r = it }, label = { Text(stringResource(R.string.ops_rows)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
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

private fun termSessionId(term: dev.dsh.whale.ops.WebTerminalInfo, chosen: String?): String = chosen ?: ""
