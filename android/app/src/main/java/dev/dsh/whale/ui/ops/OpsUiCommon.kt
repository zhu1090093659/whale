package dev.dsh.whale.ui.ops

import androidx.compose.foundation.background
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.ops.parseSessionScopeOptions
import androidx.compose.material3.Icon
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.theme.WhaleTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.json.buildJsonObject
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontFamily
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ui.components.FilterPill
import kotlinx.coroutines.launch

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
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    WhaleSheet(onDismissRequest = onClose, modifier = modifier) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.86f).padding(bottom = 20.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                actions()
                IconAction(WhaleIcons.Close, stringResource(R.string.ops_close_description), onClose, size = 36.dp, iconSize = 18.dp, tint = WhaleTheme.colors.textMuted)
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

@Composable
internal fun WorkspaceScopePicker(
    transport: OpsTransport,
    onSelect: (SessionScopeOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    var options by remember { mutableStateOf<List<SessionScopeOption>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var openWorkspace by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(transport) {
        loading = true
        try {
            val body = transport.requestElement(ProtocolV1.Method.SESSION_LIST, buildJsonObject {})
            options = parseSessionScopeOptions(body)
            failed = false
        } catch (_: Throwable) {
            failed = true
        } finally {
            loading = false
        }
    }
    val groups = remember(options) { options.groupBy { it.cwd.orEmpty() }.toSortedMap() }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val open = openWorkspace
        if (open == null) {
            Text(stringResource(R.string.ops_choose_a_workspace), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            when {
                loading -> OpsLoadingRow(stringResource(R.string.ops_loading_sessions))
                failed -> Text(stringResource(R.string.ops_could_not_load_session_list), style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.danger)
                groups.isEmpty() -> Text(stringResource(R.string.ops_no_sessions_listed_on_this_host), style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.textFaint)
                else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    // Same shape as the session list's workspace headers: folder, name, count, chevron.
                    groups.entries.forEach { entry ->
                        WorkspaceRow(
                            name = workspaceDisplayName(entry.key),
                            path = entry.key,
                            count = entry.value.size,
                            onClick = { if (entry.value.size == 1) onSelect(entry.value.first()) else openWorkspace = entry.key },
                        )
                    }
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { openWorkspace = null }) { Text(stringResource(R.string.ops_back_to_workspaces)) }
                Text(
                    workspaceDisplayName(open),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(stringResource(R.string.ops_sessions_in_this_workspace), style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.textMuted)
            SectionCard {
                groups[open].orEmpty().forEachIndexed { index, opt ->
                    if (index > 0) RowDivider()
                    ListRow(
                        title = opt.title,
                        subtitle = opt.id,
                        monoSubtitle = true,
                        icon = WhaleIcons.Session,
                        chevron = true,
                        onClick = { onSelect(opt) },
                    )
                }
            }
        }
    }
}

@Composable
private fun workspaceDisplayName(cwd: String): String =
    if (cwd.isBlank()) stringResource(R.string.ops_no_recorded_workspace)
    else cwd.trimEnd('/').substringAfterLast('/').ifBlank { cwd }

/** What a scoped page is looking at, and the way back to the workspace list. */
@Composable
private fun WorkspaceRow(
    name: String,
    path: String,
    count: Int,
    onClick: () -> Unit,
) {
    val colors = WhaleTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 44.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(WhaleIcons.Folder, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(15.dp))
            Column(Modifier.weight(1f, fill = false)) {
                Text(name, style = MaterialTheme.typography.labelLarge, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (path.isNotBlank() && path != name) {
                    Text(path, style = MaterialTheme.typography.labelSmall, color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(count.toString(), style = MaterialTheme.typography.labelMedium, color = colors.textFaint)
        }
        Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(15.dp))
    }
}

@Composable
internal fun ScopeHeader(
    title: String,
    subtitle: String?,
    onChange: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(WhaleIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp), tint = WhaleTheme.colors.textMuted)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        QuietButton(onClick = onChange) { Text(stringResource(R.string.ops_change_workspace)) }
    }
}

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
