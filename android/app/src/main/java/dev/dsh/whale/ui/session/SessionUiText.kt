package dev.dsh.whale.ui.session

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SubagentThread

@Composable
internal fun subagentThreadTitle(thread: SubagentThread): String =
    subagentTitle(thread.childId, thread.label)

@Composable
internal fun subagentTitle(id: String, label: String?): String =
    label?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_subagent_short_title, id.takeLast(8))

// Domain objects keep stable English values for protocol and JVM tests. Compose resolves the copy shown to people.
@Composable
internal fun rosterActionTitle(raw: String): String = when (raw) {
    SessionStrings.PIN -> stringResource(R.string.session_pin)
    SessionStrings.UNPIN -> stringResource(R.string.session_unpin)
    SessionStrings.RENAME -> stringResource(R.string.session_rename)
    SessionStrings.FORK_SESSION -> stringResource(R.string.session_fork_session)
    SessionStrings.ARCHIVE -> stringResource(R.string.session_archive_action)
    SessionStrings.ARCHIVE_RUNNING -> stringResource(R.string.session_archive_running_action)
    SessionStrings.COPY_SESSION_ID -> stringResource(R.string.session_copy_session_id)
    else -> raw
}

@Composable
internal fun archiveConfirmationText(isRunning: Boolean, name: String): String =
    stringResource(if (isRunning) R.string.session_archive_message_running else R.string.session_archive_message_idle, name)
