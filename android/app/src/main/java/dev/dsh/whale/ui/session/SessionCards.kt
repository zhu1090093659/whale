package dev.dsh.whale.ui.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.platform.ui.UiSurfaceWebView
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.UISurface
import kotlinx.coroutines.launch

@Composable
fun ApprovalCard(
    prompt: ApprovalPrompt,
    sessionStore: SessionStore,
    modifier: Modifier = Modifier,
) {
    var pendingDecision by remember(prompt.id) { mutableStateOf<String?>(null) }
    var localFailure by remember(prompt.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val approvalNotConfirmedMsg = stringResource(R.string.session_approval_not_confirmed)

    fun decide(decision: String) {
        if (pendingDecision != null) return
        pendingDecision = decision
        localFailure = null
        scope.launch {
            val ok = sessionStore.resolveApproval(prompt.id, decision)
            pendingDecision = null
            if (!ok) {
                localFailure = sessionStore.state.value.errorMessage
                    ?: approvalNotConfirmedMsg
            }
        }
    }

    val border = androidx.compose.foundation.BorderStroke(1.dp, sessionWarningColor().copy(alpha = 0.65f))
    androidx.compose.material3.OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        border = border,
        colors = androidx.compose.material3.CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = sessionWarningColor(), modifier = Modifier.size(20.dp))
                Text(
                    text = if (prompt.toolName.isBlank()) stringResource(R.string.session_approval_requested) else prompt.toolName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(text = prompt.state, style = MaterialTheme.typography.labelSmall, color = sessionWarningColor())
            }
            SelectionContainer {
                Text(text = approvalSummaryOrDefault(prompt.summary), style = MaterialTheme.typography.bodyMedium)
            }
            if (localFailure != null) {
                SessionBanner(
                    text = localFailure!!,
                    isError = true,
                    onDismiss = { localFailure = null },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { decide(ApprovalPrompt.ALLOWED_ONCE) },
                    enabled = pendingDecision == null,
                ) {
                    if (pendingDecision == ApprovalPrompt.ALLOWED_ONCE) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.session_allow_once))
                }
                OutlinedButton(
                    onClick = { decide(ApprovalPrompt.REJECTED) },
                    enabled = pendingDecision == null,
                ) {
                    if (pendingDecision == ApprovalPrompt.REJECTED) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.session_reject))
                }
            }
        }
    }
}

@Composable
fun QuestionCard(
    request: QuestionRequest,
    sessionStore: SessionStore,
    modifier: Modifier = Modifier,
) {
    var form by remember(request.key) { mutableStateOf(QuestionFormState()) }
    var sending by remember(request.key) { mutableStateOf(false) }
    var localError by remember(request.key) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val incompleteErrorMsg = stringResource(R.string.session_question_answer_or_skip_required)
    val answerNotAcceptedMsg = stringResource(R.string.session_question_answer_not_accepted)

    LaunchedEffect(request.questions.size, request.key) {
        if (form.step > request.questions.lastIndex) form = form.moveTo(request.questions.lastIndex, request)
    }

    fun submit(snapshot: QuestionFormState) {
        if (sending) return
        val answers = snapshot.buildAnswers(request)
        if (answers == null) {
            localError = incompleteErrorMsg
            return
        }
        sending = true
        localError = null
        scope.launch {
            val ok = sessionStore.answerQuestion(request, answers)
            sending = false
            if (!ok) {
                localError = sessionStore.state.value.errorMessage
                    ?: answerNotAcceptedMsg
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        shadowElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (request.isContinued) stringResource(R.string.session_host_moved_on) else stringResource(R.string.session_waiting_on_you),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { sessionStore.hideQuestion(request) },
                    enabled = !sending,
                ) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_close_question_card))
                }
            }

            if (request.questions.size > 1) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    request.questions.forEachIndexed { index, q ->
                        FilterChip(
                            selected = index == form.step,
                            onClick = { if (!sending) form = form.moveTo(index, request) },
                            label = { Text("${index + 1}") },
                            leadingIcon = if (form.isAnswered(q) && index != form.step) {
                                { Icon(Icons.Default.Check, contentDescription = stringResource(R.string.session_answered), modifier = Modifier.size(16.dp)) }
                            } else null,
                            enabled = !sending,
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.session_question_x_of_y, (form.step + 1).coerceAtMost(request.questions.size.coerceAtLeast(1)), request.questions.size.coerceAtLeast(1)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                request.expiresAt?.let { expiry ->
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = if (expiry > System.currentTimeMillis()) stringResource(R.string.session_expires_at, formatClock(expiry).orEmpty()) else stringResource(R.string.session_expiry_passed),
                        style = MaterialTheme.typography.labelSmall,
                        color = sessionWarningColor(),
                    )
                }
            }
            LinearProgressIndicator(
                progress = { ((form.step + 1).toFloat() / request.questions.size.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
            )

            val question = request.questions.getOrNull(form.step)
            if (question == null) {
                Text(stringResource(R.string.session_no_readable_questions), style = MaterialTheme.typography.bodyMedium)
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    QuestionPromptFields(
                        question = question,
                        form = form,
                        sending = sending,
                        onToggleOption = { label -> form = form.toggleOption(question, label) },
                        onTypedChange = { text -> form = form.setTyped(question, text) },
                    )
                }
            }

            if (request.isContinued) {
                Text(
                    text = stringResource(R.string.session_late_answer_new_turn),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (localError != null) {
                SessionBanner(text = localError!!, isError = true, onDismiss = { localError = null })
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (form.step > 0) {
                    OutlinedButton(onClick = { form = form.moveTo(form.step - 1, request) }, enabled = !sending) {
                        Text(stringResource(R.string.session_back))
                    }
                }
                if (question != null) {
                    OutlinedButton(
                        onClick = {
                            val skipped = form.skip(question)
                            if (form.step >= request.questions.lastIndex) {
                                form = skipped
                                submit(skipped)
                            } else {
                                form = skipped.moveTo(form.step + 1, request)
                            }
                        },
                        enabled = !sending,
                    ) {
                        Text(stringResource(R.string.session_skip))
                    }
                }
                if (form.step < request.questions.lastIndex) {
                    Button(
                        onClick = { form = form.moveTo(form.step + 1, request) },
                        enabled = !sending && question != null && form.isAnswered(question),
                    ) {
                        Text(stringResource(R.string.session_next))
                    }
                } else {
                    Button(
                        onClick = { submit(form) },
                        enabled = !sending && form.isComplete(request),
                    ) {
                        if (sending) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (request.isContinued) stringResource(R.string.session_send_answer) else stringResource(R.string.session_answer))
                    }
                }
            }
        }
    }
}

@Composable
private fun QuestionPromptFields(
    question: RemoteQuestion,
    form: QuestionFormState,
    sending: Boolean,
    onToggleOption: (String) -> Unit,
    onTypedChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!question.header.isNullOrBlank()) {
            Text(
                text = question.header.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(text = question.question, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (!question.detail.isNullOrBlank()) {
            Text(text = question.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (question.id in form.skipped) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = stringResource(R.string.session_question_skipped_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        }
        question.options.forEach { option ->
            val selected = option.label in form.picked[question.id].orEmpty()
            ChoiceRow(
                title = option.label,
                detail = option.description,
                selected = selected,
                enabled = !sending,
                onClick = { onToggleOption(option.label) },
                multiSelect = question.multiSelect,
            )
        }
        OutlinedTextField(
            value = form.typed[question.id].orEmpty(),
            onValueChange = onTypedChange,
            enabled = !sending,
            modifier = Modifier.fillMaxWidth(),
            minLines = 1,
            maxLines = 5,
            placeholder = {
                Text(if (question.options.isEmpty()) stringResource(R.string.session_your_answer) else stringResource(R.string.session_something_else))
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuestionStackSheet(
    questions: List<QuestionRequest>,
    initialIndex: Int,
    sessionStore: SessionStore,
    onDismiss: () -> Unit,
) {
    if (questions.isEmpty()) return
    var index by remember(questions.map { it.key }) { mutableStateOf(initialIndex.coerceIn(0, questions.lastIndex)) }
    LaunchedEffect(questions.size) {
        if (index > questions.lastIndex) index = questions.lastIndex
    }
    val current = questions.getOrNull(index) ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = {
            sessionStore.hideQuestion(current)
            onDismiss()
        },
        sheetState = sheetState,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 28.dp)) {
            if (questions.size > 1) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.session_waiting_on_you_progress, index + 1, questions.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { index -= 1 }, enabled = index > 0) { Text(stringResource(R.string.session_previous)) }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { index += 1 }, enabled = index < questions.lastIndex) { Text(stringResource(R.string.session_next)) }
                }
            }
            QuestionCard(
                request = current,
                sessionStore = sessionStore,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
fun UiSurfaceCard(
    surface: UISurface,
    sessionStore: SessionStore,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var violation by remember(surface.key) { mutableStateOf<String?>(null) }
    var eventError by remember(surface.key, surface.html) { mutableStateOf<String?>(null) }
    val surfaceSettledErrorMsg = stringResource(R.string.session_ui_surface_settled_error)
    val uiEventRejectedMsg = stringResource(R.string.session_ui_event_not_accepted)
    val isOpen = surface.state == UISurface.State.OPEN
    val resolvedHeight = (surface.height ?: 180.0).coerceIn(120.0, 520.0)
    val platformSurface = remember(
        surface.key, surface.html, surface.state.wire, resolvedHeight, surface.title, surface.expiresAt,
    ) {
        dev.dsh.whale.platform.ui.UiSurface(
            sessionId = surface.sessionId,
            callId = surface.callId,
            state = surface.state.wire,
            title = surface.title,
            html = surface.html,
            suggestedHeight = resolvedHeight,
            expiresAt = surface.expiresAt?.toLong(),
        )
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = surface.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_interactive_card),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isOpen) stringResource(R.string.session_waiting_on_you) else stringResource(R.string.session_settled),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            UiSurfaceWebView(
                surface = platformSurface,
                onEvent = { type, payload ->
                    if (!isOpen) {
                        eventError = surfaceSettledErrorMsg
                    } else {
                        scope.launch {
                            val ok = sessionStore.sendUIEvent(surface.sessionId, surface.callId, type, payload)
                            eventError = if (ok) {
                                null
                            } else {
                                sessionStore.state.value.composerError
                                    ?: sessionStore.state.value.errorMessage
                                    ?: uiEventRejectedMsg
                            }
                        }
                    }
                },
                onViolation = { note -> violation = note },
                modifier = Modifier.fillMaxWidth().height(resolvedHeight.dp).clip(RoundedCornerShape(10.dp)),
            )
            if (violation != null) {
                SessionBanner(
                    text = stringResource(R.string.session_ui_sandbox_refused, violation.orEmpty()),
                    isError = true,
                    onDismiss = { violation = null },
                )
            }
            if (eventError != null) {
                SessionBanner(text = eventError!!, isError = true, onDismiss = { eventError = null })
            }
        }
    }
}

@Composable
fun OutboxStrip(
    entries: List<OutboxEntry>,
    sessionStore: SessionStore,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (entries.size == 1) stringResource(R.string.session_outbox_one) else stringResource(R.string.session_outbox_many, entries.size),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        scope.launch {
                            entries.firstOrNull()?.let { sessionStore.retryOutboxEntry(it.id) }
                            sessionStore.retryOutbox()
                            busy = false
                        }
                    },
                    enabled = !busy,
                ) { Text(stringResource(R.string.session_send_queued)) }
            }
            entries.take(5).forEach { entry ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (entry.text.isBlank()) stringResource(R.string.session_outbox_attachments_only, entry.attachments.size) else entry.text,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!entry.failure.isNullOrBlank()) {
                        Text(entry.failure, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(
                            onClick = {
                                if (busy) return@TextButton
                                busy = true
                                scope.launch {
                                    sessionStore.retryOutboxEntry(entry.id)
                                    busy = false
                                }
                            },
                            enabled = !busy,
                        ) { Text(stringResource(R.string.session_retry)) }
                        TextButton(
                            onClick = {
                                if (busy) return@TextButton
                                busy = true
                                scope.launch {
                                    sessionStore.discardOutboxEntry(entry.id)
                                    busy = false
                                }
                            },
                            enabled = !busy,
                        ) { Text(stringResource(R.string.session_discard), color = MaterialTheme.colorScheme.error) }
                    }
                }
                HorizontalDivider()
            }
            if (entries.size > 5) {
                Text(stringResource(R.string.session_outbox_more_queued, entries.size - 5), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}