package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.ops.WorkspacePath
import dev.dsh.whale.ops.parseSessionScopeOptions
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.theme.WhaleTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject

@Composable
fun rememberBridgeOpsTransport(): OpsTransport? {
    val app = LocalContext.current.applicationContext as? WhaleApplication
    return remember(app) { app?.let { BridgeClientOpsTransport(it.core.bridge) } }
}

@Composable
internal fun OpsPageFrame(
    title: String,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxSize().background(WhaleTheme.colors.canvas)) {
        WhaleTopBar(title = title, onBack = onBack, backDescription = stringResource(R.string.ops_back_description), actions = actions)
        content()
    }
}

@Composable
internal fun OpsSheetFrame(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    WhaleSheet(onDismissRequest = onClose, modifier = modifier) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.86f).padding(bottom = 20.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onBack != null) IconAction(WhaleIcons.Back, stringResource(R.string.ops_back_description), onBack)
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                actions()
                IconAction(WhaleIcons.Close, stringResource(R.string.ops_close_description), onClose, tint = WhaleTheme.colors.textMuted)
            }
            Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), content = content)
        }
    }
}

@Composable
internal fun OpsUnavailableCard(title: String, code: String, onRetry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth()) {
        EmptyState(
            title = stringResource(R.string.ops_unavailable_title, title),
            detail = stringResource(R.string.ops_unavailable_detail, code),
        )
        if (onRetry != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                PrimaryButton(onClick = onRetry, compact = true) { Text(stringResource(R.string.ops_try_again)) }
            }
        }
    }
}

@Composable
internal fun OpsErrorBanner(message: String?, onDismiss: (() -> Unit)? = null, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    if (message.isNullOrBlank()) return
    NoticeBanner(
        text = message,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        tone = NoticeTone.Error,
        actionLabel = actionLabel, onAction = onAction,
        dismissDescription = stringResource(R.string.ops_dismiss_description), onDismiss = onDismiss,
    )
}

@Composable
internal fun OpsNoticeBanner(message: String?, onDismiss: (() -> Unit)? = null) {
    if (message.isNullOrBlank()) return
    NoticeBanner(
        text = message,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        tone = NoticeTone.Neutral,
        dismissDescription = stringResource(R.string.ops_dismiss_description), onDismiss = onDismiss,
    )
}

@Composable
internal fun OpsLinkBanner(link: LinkState) {
    if (link is LinkState.Live && link.paired) return
    NoticeBanner(
        text = stringResource(R.string.ops_not_connected_to_a_paired_host_right_now_retryin),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        tone = NoticeTone.Neutral,
    )
}

@Composable
internal fun OpsLoadingRow(label: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(label, style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted)
    }
}

internal suspend fun OpsTransport.scopeOptions(includeSubagents: Boolean = false): List<SessionScopeOption> =
    parseSessionScopeOptions(requestElement(ProtocolV1.Method.SESSION_LIST, buildJsonObject {}), includeSubagents).distinctBy { it.id }

internal fun List<SessionScopeOption>.matchingScopes(query: String): List<SessionScopeOption> {
    val term = query.trim()
    if (term.isEmpty()) return this
    return filter { it.title.contains(term, true) || it.id.contains(term, true) || it.cwd?.contains(term, true) == true }
}

@Composable
internal fun WorkspaceScopePicker(
    transport: OpsTransport,
    onSelect: (SessionScopeOption) -> Unit,
    modifier: Modifier = Modifier,
    excluded: Set<String> = emptySet(),
) {
    var options by remember(transport) { mutableStateOf<List<SessionScopeOption>?>(null) }
    var failed by remember(transport) { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(transport, retry) {
        failed = false
        try {
            options = transport.scopeOptions()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val available = remember(options, excluded) { options.orEmpty().filterNot { it.id in excluded } }
    val groups = remember(available, query) {
        available.matchingScopes(query).groupBy { it.cwd.orEmpty() }.entries.sortedBy { it.key.isBlank() }
    }
    val titleCounts = remember(available) { available.groupingBy { it.title }.eachCount() }
    val list = rememberLazyListState()
    val colors = WhaleTheme.colors
    val focus = LocalFocusManager.current
    fun select(option: SessionScopeOption) { focus.clearFocus(); onSelect(option) }
    BackHandler(enabled = query.isNotEmpty() || expanded != null) {
        if (query.isNotEmpty()) query = "" else expanded = null
    }
    LaunchedEffect(query) { list.scrollToItem(0) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            failed -> OpsErrorBanner(stringResource(R.string.ops_could_not_load_session_list),
                actionLabel = stringResource(R.string.ops_try_again), onAction = { retry++ })
            options == null -> OpsLoadingRow(stringResource(R.string.ops_loading_sessions))
            available.isEmpty() -> EmptyState(stringResource(R.string.ops_no_sessions_listed_on_this_host),
                stringResource(R.string.ops_sessions_hint), icon = WhaleIcons.Sessions)
            else -> {
                SearchField(query, { query = it }, stringResource(R.string.ops_scope_search), stringResource(R.string.ops_clear))
                LazyColumn(state = list, contentPadding = PaddingValues(bottom = 20.dp)) {
                    if (groups.isEmpty()) item {
                        EmptyState(stringResource(R.string.ops_no_matches), stringResource(R.string.ops_search_hint), icon = WhaleIcons.Search)
                    }
                    groups.forEach { (path, sessions) ->
                        val showSessions = expanded == path || query.isNotBlank()
                        item(key = "folder:$path") {
                            val name = WorkspacePath.lastComponent(path).ifBlank { path.ifBlank { stringResource(R.string.ops_no_recorded_workspace) } }
                            ListRow(
                                title = name, subtitle = path.takeIf { it != name && it.isNotBlank() },
                                modifier = Modifier.padding(top = 8.dp).clip(groupedShape(true, !showSessions)).background(colors.card),
                                icon = WhaleIcons.Folder, iconHue = colors.accent,
                                value = sessions.size.toString(),
                                onClick = if (query.isNotBlank()) null else ({
                                    if (sessions.size == 1) select(sessions.first())
                                    else expanded = if (showSessions) null else path
                                }),
                                trailing = {
                                    if (query.isBlank()) Icon(if (showSessions) WhaleIcons.Up else WhaleIcons.Forward,
                                        contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(16.dp))
                                },
                            )
                        }
                        if (showSessions) itemsIndexed(sessions, key = { _, opt -> "session:${opt.id}" }) { index, opt ->
                            Column(Modifier.clip(groupedShape(false, index == sessions.lastIndex)).background(colors.card)) {
                                RowDivider(49.dp)
                                ListRow(title = opt.displayTitle(), icon = WhaleIcons.Session, chevron = true,
                                    subtitle = opt.id.takeIf { opt.title != it && titleCounts.getValue(opt.title) > 1 },
                                    onClick = { select(opt) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionScopeOption.displayTitle(): String =
    if (title == id) stringResource(R.string.ops_untitled_session, id.takeLast(6)) else title

@Composable
internal fun ScopeHeader(title: String, subtitle: String?, onChange: () -> Unit, modifier: Modifier = Modifier) {
    SectionCard(modifier = modifier, onClick = onChange) {
        ListRow(title = title, subtitle = subtitle, subtitleMaxLines = 1, icon = WhaleIcons.Folder, iconHue = WhaleTheme.colors.accent,
            trailing = { Icon(WhaleIcons.Switch, stringResource(R.string.ops_change_workspace), tint = WhaleTheme.colors.textMuted) })
    }
}

@Composable
internal fun OpsRefresh(enabled: Boolean, onClick: () -> Unit) =
    IconAction(WhaleIcons.Refresh, stringResource(R.string.ops_refresh), onClick, enabled = enabled, iconSize = 19.dp)

@Composable
internal fun OpsMenu(flagged: Boolean = false, content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(WhaleIcons.More, stringResource(R.string.ops_more_actions), { open = true }, flagged = flagged)
        WhaleMenu(open, { open = false }) { content { open = false } }
    }
}

@Composable
internal fun operationStatus(word: String): String = when (word) {
    "running" -> stringResource(R.string.ops_running)
    "stopping" -> stringResource(R.string.ops_stopping)
    "completed" -> stringResource(R.string.ops_completed)
    "killed", "exited", "closed" -> stringResource(R.string.ops_status_ended)
    "failed" -> stringResource(R.string.ops_status_failed)
    else -> word
}

@Composable
internal fun SessionChoiceSheet(
    onDismiss: () -> Unit,
    excluded: Set<String> = emptySet(),
    onSelect: (SessionScopeOption) -> Unit,
) {
    val transport = rememberBridgeOpsTransport()
    var manual by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    OpsSheetFrame(stringResource(R.string.ops_choose_session), onClose = onDismiss, actions = {
        if (transport != null) QuietButton(onClick = { manual = !manual }) {
            Text(stringResource(if (manual) R.string.ops_session_list else R.string.ops_enter_id))
        }
    }) {
        if (!manual && transport != null) {
            WorkspaceScopePicker(transport, onSelect, excluded = excluded)
        } else {
            val id = input.trim()
            WhaleTextField(input, { input = it }, label = { Text(stringResource(R.string.ops_session_id)) },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            PrimaryButton(
                onClick = { onSelect(SessionScopeOption(id, id, null)) },
                enabled = id.isNotEmpty() && id.length <= 200 && id.none { it.isISOControl() } && id !in excluded,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            ) { Text(stringResource(R.string.ops_confirm)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ClockDialog(minute: Int, onDismiss: () -> Unit, onSelect: (Int) -> Unit) {
    val clock = rememberTimePickerState(initialHour = minute / 60, initialMinute = minute % 60, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { TimeInput(clock) },
        confirmButton = { TextButton(onClick = { onSelect(clock.hour * 60 + clock.minute) }) { Text(stringResource(R.string.ops_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ops_cancel)) } },
    )
}

internal fun formatMinute(minute: Int): String = "%02d:%02d".format(Locale.ROOT, minute / 60, minute % 60)

internal fun formatOpsTime(epochMillis: Long): String {
    if (epochMillis <= 0L) return "—"
    return runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMillis)) }.getOrDefault("—")
}

internal fun formatOpsBytes(bytes: Long?): String {
    if (bytes == null) return ""
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return "${"%.1f".format(bytes / 1024.0)} KB"
    return "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
}
