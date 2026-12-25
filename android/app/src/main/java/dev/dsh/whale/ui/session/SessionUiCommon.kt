package dev.dsh.whale.ui.session

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.SessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun sessionOkColor(): Color = if (isSystemInDarkTheme()) Color(0xFF66D18A) else Color(0xFF1E7E44)

@Composable
internal fun sessionRunningColor(): Color = if (isSystemInDarkTheme()) Color(0xFF4DB6AC) else Color(0xFF0B7A75)

@Composable
internal fun sessionWarningColor(): Color = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFB26A00)

internal fun toolKindIcon(kind: ToolKind): androidx.compose.ui.graphics.vector.ImageVector = when (kind) {
    ToolKind.COMMAND, ToolKind.CODE -> Icons.Default.PlayArrow
    ToolKind.SEARCH, ToolKind.FIND_FILES, ToolKind.WEB_SEARCH -> Icons.Default.Search
    ToolKind.TODOS, ToolKind.JOB_LIST -> Icons.Default.List
    ToolKind.SUBAGENT -> Icons.Default.Person
    ToolKind.JOB_OUTPUT -> Icons.Default.Schedule
    ToolKind.QUESTION -> Icons.Default.Info
    else -> Icons.Default.Build
}

@Composable
internal fun toolKindLabel(kind: ToolKind): String = stringResource(
    when (kind) {
        ToolKind.COMMAND -> R.string.session_tool_kind_command
        ToolKind.CODE -> R.string.session_tool_kind_code
        ToolKind.READ -> R.string.session_tool_kind_read
        ToolKind.READ_IMAGE -> R.string.session_tool_kind_read_image
        ToolKind.EDIT -> R.string.session_tool_kind_edit
        ToolKind.WRITE -> R.string.session_tool_kind_write
        ToolKind.SEARCH -> R.string.session_tool_kind_search
        ToolKind.FIND_FILES -> R.string.session_tool_kind_find_files
        ToolKind.WEB_SEARCH -> R.string.session_tool_kind_web_search
        ToolKind.QUESTION -> R.string.session_tool_kind_question
        ToolKind.TODOS -> R.string.session_tool_kind_todos
        ToolKind.SKILL -> R.string.session_tool_kind_skill
        ToolKind.SUBAGENT -> R.string.session_tool_kind_subagent
        ToolKind.IMAGE -> R.string.session_tool_kind_image
        ToolKind.JOB_OUTPUT -> R.string.session_tool_kind_job_output
        ToolKind.JOB_LIST -> R.string.session_tool_kind_job_list
        ToolKind.OTHER -> R.string.session_tool_kind_other
    },
)

@Composable
internal fun SessionBanner(
    text: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    onDismiss: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val container = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f)
    val content = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = container) {
        Column(modifier = Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = if (onDismiss != null) 4.dp else 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isError) Icons.Default.Warning else Icons.Default.Info,
                    contentDescription = null,
                    tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    Text(text = text, style = MaterialTheme.typography.bodySmall, color = content)
                }
                if (onDismiss != null) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_dismiss_message), tint = content, modifier = Modifier.size(18.dp))
                    }
                }
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel, color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
internal fun LinkStatusBanner(
    state: dev.dsh.whale.session.store.SessionState,
    sessionStore: SessionStore,
    onOpenPairing: () -> Unit,
    onOpenConnection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val linkWord = SessionStrings.linkWord(state.link)
    when {
        state.authBroken || (state.link is LinkState.Live && !state.link.paired) -> SessionBanner(
            text = stringResource(R.string.session_link_unpaired_banner),
            modifier = modifier,
            isError = true,
            actionLabel = stringResource(R.string.session_pair_action),
            onAction = onOpenPairing,
        )
        !state.isLive -> {
            val detail = when (val link = state.link) {
                is LinkState.Retrying -> stringResource(R.string.session_link_reconnecting, link.attempt, link.reason)
                is LinkState.Failed -> stringResource(R.string.session_link_failed, link.reason)
                LinkState.Connecting -> stringResource(R.string.session_link_connecting)
                LinkState.Closed -> stringResource(R.string.session_link_closed)
                LinkState.Idle -> stringResource(R.string.session_link_idle)
                is LinkState.Live -> stringResource(R.string.session_link_live_word, linkWord)
            }
            val text = if (state.rosterIsCached) stringResource(R.string.session_link_detail_with_cached, detail) else detail
            Surface(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (state.link !is LinkState.Connecting) {
                            TextButton(onClick = { sessionStore.reconnect("session-ui") }) { Text(stringResource(R.string.session_reconnect)) }
                        }
                        TextButton(onClick = onOpenConnection) { Text(stringResource(R.string.session_connection_settings)) }
                    }
                }
            }
        }
        state.rosterIsCached -> SessionBanner(
            text = stringResource(R.string.session_cached_session_list_notice),
            modifier = modifier,
        )
    }
}

@Composable
internal fun ChoiceRow(
    title: String,
    detail: String?,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    multiSelect: Boolean = false,
    monoTitle: Boolean = false,
) {
    val contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    OutlinedCard(
        modifier = modifier.fillMaxWidth().selectable(
            selected = selected,
            enabled = enabled,
            role = if (multiSelect) Role.Checkbox else Role.RadioButton,
            onClick = onClick,
        ),
        shape = RoundedCornerShape(12.dp),
        colors = androidx.compose.material3.CardDefaults.outlinedCardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (multiSelect) {
                Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
            } else {
                RadioButton(selected = selected, onClick = null, enabled = enabled)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    fontFamily = if (monoTitle) FontFamily.Monospace else FontFamily.Default,
                    color = contentColor,
                )
                if (!detail.isNullOrBlank()) {
                    Text(text = detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@Composable
internal fun FoldChevron(open: Boolean, contentDescription: String?, onClick: (() -> Unit)? = null, modifier: Modifier = Modifier) {
    val icon = if (open) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowRight
    if (onClick != null) {
        IconButton(onClick = onClick, modifier = modifier.size(36.dp)) {
            Icon(icon, contentDescription = contentDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        Icon(icon, contentDescription = contentDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.size(20.dp))
    }
}

@Composable
internal fun rememberDecodedBitmap(bytes: ByteArray?): ImageBitmap? {
    // Unkeyed on purpose: the previous picture stays up while new bytes decode.
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(bytes) {
        bitmap = if (bytes == null || bytes.isEmpty()) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    return bitmap
}

@Composable
internal fun RunDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(9.dp).background(color, CircleShape))
}

@Composable
internal fun statusColorForWord(word: String): Color = when (word) {
    "running" -> sessionRunningColor()
    "ok" -> sessionOkColor()
    "error" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun jobStatusDisplayText(status: JobStatus): String {
    val unknownText = stringResource(R.string.session_job_status_unknown)
    return when (status) {
        JobStatus.Running -> stringResource(R.string.session_job_status_running)
        JobStatus.Stopping -> stringResource(R.string.session_job_status_stopping)
        JobStatus.Completed -> stringResource(R.string.session_job_status_completed)
        JobStatus.Killed -> stringResource(R.string.session_job_status_killed)
        JobStatus.Failed -> stringResource(R.string.session_job_status_failed)
        is JobStatus.Other -> status.raw.ifEmpty { unknownText }
    }
}

@Composable
internal fun authorDisplayLabel(author: TranscriptItem.Author): String = when (author) {
    TranscriptItem.Author.PERSON -> stringResource(R.string.session_role_you)
    TranscriptItem.Author.AGENT -> stringResource(R.string.session_role_agent)
    TranscriptItem.Author.TOOL -> stringResource(R.string.session_author_tool)
    TranscriptItem.Author.HOST -> stringResource(R.string.session_author_host)
}

@Composable
internal fun BusyInline(text: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun RowMetaText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
}

@Composable
internal fun relativeTimeText(epochMs: Double?): String? = formatRelativeTime(
    epochMs,
    words = RelativeTimeWords(
        now = stringResource(R.string.session_time_now),
        minutes = stringResource(R.string.session_time_minutes),
        hours = stringResource(R.string.session_time_hours),
        days = stringResource(R.string.session_time_days),
    ),
)

@Composable
internal fun usageWords(): UsageWords = UsageWords(
    turns = stringResource(R.string.session_usage_turns),
    steps = stringResource(R.string.session_usage_steps),
    cached = stringResource(R.string.session_usage_cached),
    context = stringResource(R.string.session_usage_context),
)

internal fun formatClock(epochMs: Double?): String? {
    if (epochMs == null || epochMs <= 0) return null
    val time = java.time.Instant.ofEpochMilli(epochMs.toLong()).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
    return String.format(java.util.Locale.US, "%02d:%02d", time.hour, time.minute)
}

internal fun approvalSummaryOrDefault(summary: String): String = summary.trim().ifEmpty { SessionStrings.APPROVAL_FALLBACK_SUMMARY }
