package dev.dsh.whale.ui.session

import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.GroupLabel
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun toolKindIcon(kind: ToolKind): ImageVector = when (kind) {
    ToolKind.COMMAND, ToolKind.JOB_OUTPUT -> WhaleIcons.Command
    ToolKind.CODE -> WhaleIcons.Code
    ToolKind.READ -> WhaleIcons.ReadFile
    ToolKind.EDIT -> WhaleIcons.EditFile
    ToolKind.WRITE -> WhaleIcons.WriteFile
    ToolKind.SEARCH -> WhaleIcons.Search
    ToolKind.FIND_FILES -> WhaleIcons.FindFile
    ToolKind.WEB_SEARCH -> WhaleIcons.Web
    ToolKind.READ_IMAGE, ToolKind.IMAGE -> WhaleIcons.Image
    ToolKind.TODOS -> WhaleIcons.Todos
    ToolKind.SKILL -> WhaleIcons.Skill
    ToolKind.SUBAGENT -> WhaleIcons.Agent
    ToolKind.JOB_LIST -> WhaleIcons.Jobs
    ToolKind.QUESTION -> WhaleIcons.Waiting
    ToolKind.OTHER -> WhaleIcons.Tool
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
) = NoticeBanner(
    text = if (isError && text == SessionStrings.ATTACHMENT_FRAME_TOO_LARGE) {
        stringResource(R.string.session_images_too_large)
    } else text,
    modifier = modifier,
    tone = if (isError) NoticeTone.Error else NoticeTone.Neutral,
    actionLabel = actionLabel,
    onAction = onAction,
    dismissDescription = stringResource(R.string.session_dismiss_message),
    onDismiss = onDismiss,
)

/** Whether the link needs the reader to act. Dialling and the first retry heal themselves and only colour [LinkChip]. */
internal fun linkNeedsAttention(state: SessionState): Boolean {
    val link = state.link
    return state.unpaired || link is LinkState.Failed || link == LinkState.Closed || (link is LinkState.Retrying && link.attempt >= 3)
}

@Composable
internal fun LinkStatusBanner(
    state: SessionState,
    sessionStore: SessionStore,
    onOpenPairing: () -> Unit,
    onOpenConnection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!linkNeedsAttention(state)) return
    if (state.unpaired) {
        NoticeBanner(
            text = stringResource(R.string.session_link_unpaired_banner),
            modifier = modifier,
            tone = NoticeTone.Warning,
            actionLabel = stringResource(R.string.session_pair_action),
            onAction = onOpenPairing,
        )
        return
    }
    val detail = linkDetail(state) ?: return
    NoticeBanner(
        text = if (state.rosterIsCached) stringResource(R.string.session_link_detail_with_cached, detail) else detail,
        modifier = modifier,
        tone = NoticeTone.Warning,
        actionLabel = stringResource(R.string.session_reconnect),
        onAction = { sessionStore.reconnect("session-ui") },
    )
}

/** Why the host cannot be reached, or null while the link is fine or still being dialled. */
@Composable
internal fun linkDetail(state: SessionState): String? {
    state.link.gatewayStatus?.let { return stringResource(R.string.connection_gateway_unavailable, it) }
    return when (val link = state.link) {
        is LinkState.Retrying -> stringResource(R.string.session_link_reconnecting, link.attempt)
        is LinkState.Failed -> stringResource(R.string.session_link_failed)
        LinkState.Closed -> stringResource(R.string.session_link_closed)
        else -> null
    }
}

@Composable
internal fun linkLabel(state: SessionState): String = stringResource(
    when (state.link) {
        is LinkState.Live -> when {
            state.unpaired -> R.string.connection_state_live_unpaired
            state.rosterIsCached -> R.string.session_link_syncing
            else -> R.string.connection_state_live
        }
        LinkState.Connecting -> R.string.connection_state_connecting
        is LinkState.Retrying -> R.string.connection_state_retrying
        is LinkState.Failed -> R.string.connection_state_failed
        LinkState.Closed -> R.string.connection_state_closed
        LinkState.Idle -> R.string.connection_state_idle
    },
)

@Composable
internal fun linkColor(state: SessionState): Color = when {
    state.unpaired -> WhaleTheme.colors.warning
    state.isLive -> WhaleTheme.colors.success
    state.link is LinkState.Failed -> WhaleTheme.colors.danger
    state.link == LinkState.Connecting || state.link is LinkState.Retrying -> WhaleTheme.colors.warning
    else -> WhaleTheme.colors.textFaint
}

/** Link state beside the page title. It holds one line whatever happens, so the list below never jumps while dialling. */
@Composable
internal fun LinkChip(state: SessionState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    StatusPill(
        label = linkLabel(state),
        color = linkColor(state),
        live = !state.isLive && (state.link == LinkState.Connecting || state.link is LinkState.Retrying),
        modifier = modifier.clip(CircleShape).clickable(onClickLabel = stringResource(R.string.session_connection_settings), role = Role.Button, onClick = onClick),
    )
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
    val colors = WhaleTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) colors.accentSoft else if (colors.isDark) colors.raised else colors.card)
            .selectable(selected = selected, enabled = enabled, role = if (multiSelect) Role.Checkbox else Role.RadioButton, onClick = onClick)
            .heightIn(min = 50.dp)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                fontFamily = if (monoTitle) FontFamily.Monospace else FontFamily.Default,
                color = if (enabled || selected) colors.text else colors.textFaint,
            )
            if (!detail.isNullOrBlank()) Text(text = detail, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
        }
        val mark = if (multiSelect) RoundedCornerShape(6.dp) else CircleShape
        Box(
            Modifier.size(20.dp).clip(mark)
                .background(if (selected) colors.accentFill else Color.Transparent)
                .border(1.5.dp, if (selected) colors.accentFill else MaterialTheme.colorScheme.outline, mark),
            contentAlignment = Alignment.Center,
        ) { if (selected) Icon(WhaleIcons.Check, contentDescription = null, tint = colors.onAccentFill, modifier = Modifier.size(13.dp)) }
    }
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) = GroupLabel(text, modifier.padding(top = 4.dp))

@Composable
internal fun FoldChevron(open: Boolean, contentDescription: String?, modifier: Modifier = Modifier) {
    val turn by animateFloatAsState(if (open) 90f else 0f, label = "fold")
    Icon(WhaleIcons.Forward, contentDescription = contentDescription, tint = WhaleTheme.colors.textFaint, modifier = modifier.size(16.dp).rotate(turn))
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
internal fun RunDot(color: Color, modifier: Modifier = Modifier, live: Boolean = false) = StatusDot(color, modifier, live = live)

@Composable
internal fun statusColorForWord(word: String): Color = when (word) {
    "running" -> WhaleTheme.colors.running
    "ok" -> WhaleTheme.colors.success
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

@Composable
internal fun subagentStateLabel(state: SubagentThread.State): String = when (state) {
    SubagentThread.State.RUNNING -> stringResource(R.string.session_running)
    SubagentThread.State.SETTLED -> stringResource(R.string.session_settled)
    SubagentThread.State.FAILED -> stringResource(R.string.session_job_status_failed)
    SubagentThread.State.RESTORED -> stringResource(R.string.session_subagent_restored)
}
