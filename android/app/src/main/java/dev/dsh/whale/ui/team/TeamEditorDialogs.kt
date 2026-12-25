package dev.dsh.whale.ui.team

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.dsh.whale.R
import dev.dsh.whale.team.TeamAssigneeType
import dev.dsh.whale.team.TeamHubAgent
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamIssueDraft
import dev.dsh.whale.team.TeamMember
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class ChoiceRow(val id: String?, val label: String)

@Composable
private fun ChoiceDropdown(
    label: String,
    choices: List<ChoiceRow>,
    selectedId: String?,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val selectedLabel = choices.firstOrNull { it.id == selectedId }?.label ?: choices.firstOrNull()?.label.orEmpty()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth()) {
            SecondaryButton(
                enabled = enabled,
                onClick = { menuOpen = true },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(selectedLabel, modifier = Modifier.weight(1f)) }
            WhaleMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                choices.forEach { choice ->
                    WhaleMenuItem(
                        label = choice.label,
                        onClick = {
                            onSelect(choice.id)
                            menuOpen = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun TeamCreateIssueDialog(
    store: TeamHubStore,
    members: List<TeamMember>,
    agents: List<TeamHubAgent>,
    isWriting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onCreated: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(TeamAssigneeType.MEMBER) }
    var assigneeId by remember { mutableStateOf<String?>(null) }
    var reviewerId by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }
    val busy = isWriting || submitting
    val unassignedLabel = stringResource(R.string.team_ui_unassigned)
    val nobodyLabel = stringResource(R.string.team_ui_nobody)

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.9f),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.team_ui_new_issue), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    QuietButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.team_ui_cancel)) }
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    WhaleTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.team_ui_title_label)) },
                        singleLine = true,
                        enabled = !busy,
                    )
                    WhaleTextField(
                        value = description,
                        onValueChange = { description = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.team_ui_description_markdown_label)) },
                        minLines = 3,
                        maxLines = 8,
                        enabled = !busy,
                    )

                    Text(stringResource(R.string.team_ui_assignee_type), style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterPill(
                            selected = kind == TeamAssigneeType.MEMBER,
                            enabled = !busy,
                            onClick = { kind = TeamAssigneeType.MEMBER; assigneeId = null },
                            label = { Text(stringResource(R.string.team_ui_a_member)) },
                        )
                        FilterPill(
                            selected = kind == TeamAssigneeType.AGENT,
                            enabled = !busy,
                            onClick = { kind = TeamAssigneeType.AGENT; assigneeId = null },
                            label = { Text(stringResource(R.string.team_ui_an_agent_option)) },
                        )
                    }

                    if (kind == TeamAssigneeType.MEMBER) {
                        val choices = listOf(ChoiceRow(null, unassignedLabel)) +
                            members.filter { it.status == "active" }.map { ChoiceRow(it.id, it.label) }
                        ChoiceDropdown(stringResource(R.string.team_ui_member_dropdown_label), choices, assigneeId, !busy) { assigneeId = it }
                        Text(
                            stringResource(R.string.team_ui_member_finish_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val choices = listOf(ChoiceRow(null, unassignedLabel)) +
                            agents.map { agent ->
                                ChoiceRow(
                                    agent.id,
                                    if (agent.isHostOnline) agent.name else context.getString(R.string.team_ui_agent_host_offline_name_format, agent.name),
                                )
                            }
                        if (agents.isEmpty()) {
                            Text(
                                stringResource(R.string.team_ui_no_agents_registered),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        ChoiceDropdown(stringResource(R.string.team_ui_agent_dropdown_label), choices, assigneeId, !busy) { assigneeId = it }
                        Text(
                            stringResource(R.string.team_ui_agent_bound_host_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    val reviewerChoices = listOf(ChoiceRow(null, nobodyLabel)) +
                        members.filter { it.status == "active" }.map { ChoiceRow(it.id, it.label) }
                    ChoiceDropdown(stringResource(R.string.team_ui_reviewer_label), reviewerChoices, reviewerId, !busy) { reviewerId = it }
                    Text(
                        stringResource(R.string.team_ui_reviewer_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    errorMessage?.let { TeamBanner(it, error = true) }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Row(Modifier.fillMaxWidth().padding(16.dp)) {
                    PrimaryButton(
                        enabled = title.trim().isNotEmpty() && !busy,
                        onClick = {
                            if (submitting) return@PrimaryButton
                            submitting = true
                            val draft = TeamIssueDraft(
                                title = title.trim(),
                                description = description.trim().ifEmpty { null },
                                assigneeType = if (assigneeId == null) null else kind,
                                assigneeId = assigneeId,
                                reviewerMemberId = reviewerId,
                            )
                            scope.launch {
                                try {
                                    val created = store.createIssue(draft)
                                    if (created != null) {
                                        store.refreshInbox()
                                        onCreated(created.id)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    // TeamHubStore publishes its failure text in errorMessage below.
                                } finally {
                                    submitting = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (submitting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(stringResource(R.string.team_ui_create_issue))
                    }
                }
            }
        }
    }
}

@Composable
internal fun TeamInviteDialog(
    store: TeamHubStore,
    isWriting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("member") }
    var submitting by remember { mutableStateOf(false) }
    val busy = isWriting || submitting

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.team_ui_invite_member_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                WhaleTextField(
                    value = email,
                    onValueChange = { email = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.team_ui_email_label)) },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(
                        selected = role == "member",
                        enabled = !busy,
                        onClick = { role = "member" },
                        label = { Text(stringResource(R.string.team_ui_role_member)) },
                    )
                    FilterPill(
                        selected = role == "admin",
                        enabled = !busy,
                        onClick = { role = "admin" },
                        label = { Text(stringResource(R.string.team_ui_role_admin)) },
                    )
                }
                Text(
                    stringResource(R.string.team_ui_invite_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            PrimaryButton(
                enabled = email.trim().isNotEmpty() && !busy,
                onClick = {
                    if (submitting) return@PrimaryButton
                    submitting = true
                    scope.launch {
                        try {
                            val invited = store.invite(email.trim(), role)
                            if (invited != null) onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Store errorMessage is displayed in this dialog.
                        } finally {
                            submitting = false
                        }
                    }
                },
            ) { Text(stringResource(if (submitting) R.string.team_ui_sending else R.string.team_ui_send_invite)) }
        },
        dismissButton = { QuietButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.team_ui_cancel)) } },
    )
}
