@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.SquadRunStatus
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.theme.WhaleTheme

@Composable
internal fun columnAccentColor(column: BoardColumn?): Color = when (column) {
    BoardColumn.BACKLOG -> MaterialTheme.colorScheme.onSurfaceVariant
    BoardColumn.TODO -> WhaleTheme.colors.accent
    BoardColumn.RUNNING -> WhaleTheme.colors.running
    BoardColumn.DONE -> WhaleTheme.colors.success
    BoardColumn.FAILED -> MaterialTheme.colorScheme.error
    null -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun squadStatusColor(status: SquadRunStatus): Color = when (status) {
    SquadRunStatus.Running -> WhaleTheme.colors.running
    SquadRunStatus.Settled -> WhaleTheme.colors.textMuted
    SquadRunStatus.Failed -> MaterialTheme.colorScheme.error
    is SquadRunStatus.Other -> WhaleTheme.colors.warning
}

@Composable
internal fun executionResultColor(isOpen: Boolean, result: String?): Color = when {
    isOpen -> WhaleTheme.colors.running
    result.equals("failed", ignoreCase = true) || result.equals("error", ignoreCase = true) -> MaterialTheme.colorScheme.error
    result.equals("succeeded", ignoreCase = true) || result.equals("done", ignoreCase = true) -> WhaleTheme.colors.success
    result.equals("cancelled", ignoreCase = true) || result.equals("canceled", ignoreCase = true) -> WhaleTheme.colors.warning
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun VerticalRule(modifier: Modifier = Modifier) = Box(modifier.width(0.75.dp).background(WhaleTheme.colors.hairline))

@Composable
internal fun HostErrorBanner(
    text: String,
    modifier: Modifier = Modifier,
    hostCode: String? = null,
    onDismiss: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
) = NoticeBanner(
    text = text,
    modifier = modifier,
    tone = NoticeTone.Error,
    title = hostCode?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.orch_host_message_with_code, it) },
    actionLabel = stringResource(R.string.orch_try_again),
    onAction = onRetry,
    dismissDescription = stringResource(R.string.orch_dismiss_message),
    onDismiss = onDismiss,
)

@Composable
internal fun NoticeCard(text: String, modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) =
    NoticeBanner(text = text, modifier = modifier, dismissDescription = stringResource(R.string.orch_dismiss_note), onDismiss = onDismiss)

@Composable
internal fun BusyLabel(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
        )
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun KeyValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    monospaceValue: Boolean = false,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(104.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = if (monospaceValue) FontFamily.Monospace else FontFamily.Default,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun SectionHeaderRow(title: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = title, style = MaterialTheme.typography.titleSmall, color = WhaleTheme.colors.text, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
internal fun DetailTopBar(
    title: String,
    onClose: (() -> Unit)?,
    modifier: Modifier = Modifier,
    closeShowsBackArrow: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) = WhaleTopBar(
    title = title,
    modifier = modifier,
    onBack = onClose,
    backIcon = if (closeShowsBackArrow) WhaleIcons.Back else WhaleIcons.Close,
    backDescription = stringResource(if (closeShowsBackArrow) R.string.orch_back else R.string.orch_close_details),
    actions = actions,
)

internal data class UiPickerOption(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val isWarning: Boolean = false,
)

internal data class UiPickerGroup(
    val title: String? = null,
    val options: List<UiPickerOption>,
)

@Composable
internal fun OptionPickerSheet(
    title: String,
    groups: List<UiPickerGroup>,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    footer: String? = null,
    emptyMessage: String? = null,
    onReload: (() -> Unit)? = null,
    reloading: Boolean = false,
    dismissOnPick: Boolean = true,
) {
    val hasOptions = groups.any { it.options.isNotEmpty() }
    WhaleSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionHeaderRow(
                title = title,
                trailing = {
                    if (onReload != null) {
                        IconButton(onClick = onReload, enabled = !reloading) {
                            Icon(WhaleIcons.Refresh, contentDescription = stringResource(R.string.orch_reload_options))
                        }
                    }
                },
            )
            if (reloading) {
                BusyLabel(stringResource(R.string.orch_reading_options))
            }
            if (!hasOptions && emptyMessage != null) {
                Text(
                    text = emptyMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                if (onReload != null) {
                    SecondaryButton(onClick = onReload, enabled = !reloading) {
                        Text(stringResource(R.string.orch_read_options))
                    }
                }
            }
            groups.forEach { group ->
                if (!group.title.isNullOrBlank()) {
                    Text(
                        text = group.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
                    )
                }
                group.options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = option.selected,
                                enabled = option.enabled,
                                role = Role.RadioButton,
                                onClick = {
                                    onPick(option.id)
                                    if (dismissOnPick) onDismiss()
                                },
                            )
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = option.title,
                                style = MaterialTheme.typography.bodyLarge,
                                color = when {
                                    !option.enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    option.isWarning -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (!option.subtitle.isNullOrBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = option.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (option.isWarning) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                        if (option.selected) {
                            Icon(
                                imageVector = WhaleIcons.Check,
                                contentDescription = stringResource(R.string.orch_selected),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            if (!footer.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = footer,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            PrimaryButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Text(stringResource(R.string.orch_done))
            }
        }
    }
}

@Composable
internal fun EmptyStateWithAction(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyState(title = title, detail = detail)
        if (actionLabel != null && onAction != null) {
            PrimaryButton(onClick = onAction, modifier = Modifier.padding(bottom = 8.dp)) {
                Text(actionLabel)
            }
        }
        if (secondaryLabel != null && onSecondary != null) {
            SecondaryButton(onClick = onSecondary) {
                Text(secondaryLabel)
            }
        }
    }
}

@Composable
internal fun squadRunStatusLabel(status: SquadRunStatus): String = when (status) {
    SquadRunStatus.Running -> stringResource(R.string.orch_running)
    SquadRunStatus.Settled -> stringResource(R.string.orch_settled)
    SquadRunStatus.Failed -> stringResource(R.string.orch_failed)
    is SquadRunStatus.Other -> status.word
}

@Composable
internal fun SquadStatusBadge(status: SquadRunStatus, modifier: Modifier = Modifier) {
    StatusPill(
        label = squadRunStatusLabel(status),
        live = status == SquadRunStatus.Running,
        color = squadStatusColor(status),
        modifier = modifier,
    )
}
