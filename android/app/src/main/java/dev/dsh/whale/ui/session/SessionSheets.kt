package dev.dsh.whale.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobsAvailability
import dev.dsh.whale.session.model.PendingInbox
import dev.dsh.whale.session.model.SessionCreateOutcome
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageReminderThreshold
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.EmptyState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SheetErrorBanners(
    state: SessionState,
    sessionStore: SessionStore,
    localError: String? = null,
    onDismissLocal: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (localError != null) {
            SessionBanner(text = localError, isError = true, onDismiss = onDismissLocal)
        }
        state.composerError?.let { err ->
            SessionBanner(text = err, isError = true, onDismiss = { sessionStore.clearComposerError() })
        }
        state.errorMessage?.let { err ->
            SessionBanner(text = err, isError = true, onDismiss = { sessionStore.clearError() })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NewSessionSheet(
    sessionStore: SessionStore,
    state: SessionState,
    seed: DeepLink.New?,
    onOpenPairing: () -> Unit,
    onOpenConnection: () -> Unit,
    onDismiss: () -> Unit,
    onOpenSession: (String) -> Unit,
) {
    LaunchedEffect(Unit) {
        sessionStore.loadWorkspaces()
        sessionStore.loadAgentPresets()
    }
    var selectedWorkspace by remember { mutableStateOf<CreateWorkspaceOption?>(null) }
    var customCwd by remember(seed?.workspace) { mutableStateOf("") }
    var presetId by remember { mutableStateOf<String?>(null) }
    var workspaceSeeded by remember { mutableStateOf(false) }
    var presetSeeded by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val baseChoices = remember(state.workspaces, state.sessions) {
        createChoices(state.workspaces?.workspaces.orEmpty(), state.sessions)
    }
    val seedOption = remember(baseChoices, seed?.workspace, state.sessions) {
        val recent = state.sessions.maxByOrNull { it.updatedAt }?.workspacePath
        resolveSeedWorkspace(baseChoices, seed?.workspace, recent)
    }
    val options = remember(baseChoices, seedOption) {
        if (seedOption != null && baseChoices.none { it.id == seedOption.id }) listOf(seedOption) + baseChoices else baseChoices
    }

    LaunchedEffect(options, workspaceSeeded) {
        if (!workspaceSeeded && options.isNotEmpty() && seedOption != null) {
            selectedWorkspace = seedOption
            workspaceSeeded = true
        }
    }
    LaunchedEffect(state.agentPresets, presetSeeded, seed?.preset) {
        if (!presetSeeded && state.agentPresets != null) {
            presetId = resolveSeedPreset(state.agentPresets, seed?.preset)
            presetSeeded = true
        }
    }

    val effectiveWorkspaceId = selectedWorkspace?.workspaceId
    val effectiveCwd = when {
        customCwd.isNotBlank() -> customCwd.trim()
        selectedWorkspace != null && selectedWorkspace?.workspaceId == null -> selectedWorkspace?.path
        else -> null
    }
    val capabilityMissing = !state.hasCapability(ProtocolV1.Capability.AGENTS)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.session_new_session), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                text = stringResource(R.string.session_new_session_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (report != null) SessionBanner(text = report!!, isError = true, onDismiss = { report = null })
            SheetErrorBanners(state = state, sessionStore = sessionStore)
            LinkStatusBanner(state = state, sessionStore = sessionStore, onOpenPairing = onOpenPairing, onOpenConnection = onOpenConnection)

            if (capabilityMissing) {
                SessionBanner(text = SessionStrings.CREATE_CAPABILITY_MISSING, isError = true)
            }
            createBlockedReason(state)?.let { blocked ->
                SessionBanner(
                    text = blocked,
                    isError = true,
                    actionLabel = if (!state.isLive) stringResource(R.string.session_reconnect) else null,
                    onAction = if (!state.isLive) ({ sessionStore.reconnect("create-sheet") }) else null,
                )
            }

            SectionLabel(stringResource(R.string.session_workspace_label))
            state.workspaceFailure?.let { failure ->
                if (state.workspaces == null || failure != SessionStrings.WORKSPACE_EMPTY) {
                    SessionBanner(
                        text = stringResource(R.string.session_workspace_failure_suffix, failure),
                        isError = failure != SessionStrings.WORKSPACE_EMPTY,
                    )
                }
            }
            options.forEach { option ->
                ChoiceRow(
                    title = option.title,
                    detail = option.detail,
                    selected = customCwd.isBlank() && selectedWorkspace?.id == option.id,
                    enabled = !creating,
                    onClick = {
                        selectedWorkspace = option
                        customCwd = ""
                    },
                )
            }
            if (options.isEmpty()) {
                Text(
                    text = stringResource(R.string.session_no_workspace_history),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = customCwd,
                onValueChange = { customCwd = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !creating,
                singleLine = true,
                label = { Text(stringResource(R.string.session_working_directory_optional)) },
                placeholder = { Text("/path/to/project") },
            )

            SectionLabel(stringResource(R.string.session_agent_preset_label))
            val roster = state.agentPresets
            if (roster != null && roster.presets.isNotEmpty()) {
                roster.presets.forEach { preset ->
                    ChoiceRow(
                        title = if (preset.isDefault) stringResource(R.string.session_preset_default_title, preset.title) else preset.title,
                        detail = if (preset.isUsable) preset.description else (preset.broken ?: stringResource(R.string.session_preset_unavailable_on_host)),
                        selected = presetId == preset.id,
                        enabled = preset.isUsable && !creating,
                        onClick = { presetId = if (presetId == preset.id) null else preset.id },
                    )
                }
                Text(
                    text = if (presetId == null) {
                        stringResource(R.string.session_preset_none_picked_hint)
                    } else {
                        stringResource(R.string.session_preset_selected_hint, presetId.orEmpty())
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = if (state.agentPresetFailure != null) stringResource(R.string.session_preset_roster_failed_full, state.agentPresetFailure.orEmpty()) else stringResource(R.string.session_preset_roster_unavailable_full),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Button(
                onClick = {
                    if (creating) return@Button
                    creating = true
                    report = null
                    scope.launch {
                        val outcome = sessionStore.createSession(
                            workspaceId = effectiveWorkspaceId,
                            cwd = effectiveCwd,
                            presetId = presetId,
                        )
                        creating = false
                        when (outcome) {
                            is SessionCreateOutcome.Created -> {
                                onDismiss()
                                onOpenSession(outcome.id)
                            }
                            is SessionCreateOutcome.NotCreated -> {
                                report = outcome.text + (sessionStore.createUnavailableDiagnostic?.let { "\n$it" } ?: "")
                            }
                        }
                    }
                },
                enabled = !creating && !capabilityMissing,
                modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            ) {
                if (creating) {
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (creating) stringResource(R.string.session_creating) else stringResource(R.string.session_create))
            }
        }
    }
}

@Composable
internal fun RenameSessionDialog(
    sessionId: String,
    currentTitle: String,
    sessionStore: SessionStore,
    onDismiss: () -> Unit,
) {
    var name by remember(sessionId) { mutableStateOf(currentTitle) }
    var busy by remember(sessionId) { mutableStateOf(false) }
    var refusal by remember(sessionId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val renameFailedMsg = stringResource(R.string.session_rename_failed)
    val nameRequiredMsg = stringResource(R.string.session_name_required)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.session_rename_session_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.session_name_label)) },
                )
                refusal?.let { SessionBanner(text = it, isError = true) }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    if (name.trim().isEmpty()) {
                        refusal = nameRequiredMsg
                        return@Button
                    }
                    busy = true
                    refusal = null
                    scope.launch {
                        val outcome = sessionStore.renameSession(sessionId, name)
                        busy = false
                        if (outcome.isDone) onDismiss() else refusal = outcome.report ?: renameFailedMsg
                    }
                },
                enabled = !busy,
            ) { Text(if (busy) stringResource(R.string.session_saving) else stringResource(R.string.session_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.session_cancel)) }
        },
    )
}

@Composable
internal fun ArchiveSessionDialog(
    sessionId: String,
    name: String,
    isRunning: Boolean,
    sessionStore: SessionStore,
    onArchived: () -> Unit,
    onDismiss: () -> Unit,
) {
    var busy by remember(sessionId) { mutableStateOf(false) }
    var refusal by remember(sessionId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val archiveFailedMsg = stringResource(R.string.session_archive_failed)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (isRunning) stringResource(R.string.session_archive_running_title) else stringResource(R.string.session_archive_session_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(archiveConfirmationText(isRunning, name), style = MaterialTheme.typography.bodyMedium)
                refusal?.let { SessionBanner(text = it, isError = true) }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    refusal = null
                    scope.launch {
                        val outcome = sessionStore.archiveSession(sessionId, stopActivity = isRunning)
                        busy = false
                        if (outcome.isDone) { onDismiss(); onArchived() } else refusal = outcome.report ?: archiveFailedMsg
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) { Text(if (busy) stringResource(R.string.session_archiving) else stringResource(R.string.session_archive)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.session_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionSheet(
    sessionStore: SessionStore,
    state: SessionState,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { sessionStore.loadPermissions() }
    var saving by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val customPermissionExitMsg = stringResource(R.string.session_custom_permission_exit_hint)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.session_permission_mode_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            SheetErrorBanners(state, sessionStore, localError) { localError = null }
            val support = state.permissionSupport
            if (support is ComposerSupport.Unsupported) {
                SessionBanner(
                    text = stringResource(R.string.session_permission_unsupported, support.reason),
                    isError = true,
                    actionLabel = stringResource(R.string.session_try_again),
                    onAction = { scope.launch { sessionStore.loadPermissions() } },
                )
            }
            val permissions = state.permissions
            if (permissions != null) {
                SectionLabel(stringResource(R.string.session_permission_presets_label))
                permissions.options.forEach { option ->
                    ChoiceRow(
                        title = option.name,
                        detail = option.description,
                        selected = option.id == permissions.current.id,
                        enabled = ComposerControlRules.permissionWritable(state, saving),
                        onClick = {
                            if (saving) return@ChoiceRow
                            saving = true
                            localError = null
                            scope.launch {
                                val ok = sessionStore.setPermission(option.id)
                                saving = false
                                if (ok) onDismiss() else {
                                    localError = sessionStore.state.value.composerError ?: SessionStrings.PERMISSION_UNCONFIRMED
                                }
                            }
                        },
                    )
                }
                if (saving) BusyInline(stringResource(R.string.session_updating_permission_mode))
                SectionLabel(stringResource(R.string.session_in_force_now))
                if (permissions.custom) {
                    ChoiceRow(
                        title = permissions.current.displayName,
                        detail = stringResource(R.string.session_custom_permission_detail),
                        selected = true,
                        enabled = false,
                        onClick = { localError = customPermissionExitMsg },
                    )
                }
                permissions.current.sandbox?.let { KnobRow(stringResource(R.string.session_knob_sandbox), it) }
                permissions.current.approval?.let { KnobRow(stringResource(R.string.session_knob_approval), it) }
            } else if (support !is ComposerSupport.Unsupported) {
                BusyInline(stringResource(R.string.session_reading_permission_presets))
            }
            Text(
                text = if (state.turnRunning) {
                    stringResource(R.string.session_permission_running_turn_note)
                } else {
                    stringResource(R.string.session_permission_next_turn_note)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }
}

@Composable
private fun KnobRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelSheet(
    sessionStore: SessionStore,
    state: SessionState,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { sessionStore.loadModels() }
    var savingModel by remember { mutableStateOf(false) }
    var savingEffort by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.82f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "head") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.session_model_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    SheetErrorBanners(state, sessionStore, localError) { localError = null }
                    val support = state.modelSupport
                    if (support is ComposerSupport.Unsupported) {
                        SessionBanner(
                            text = stringResource(R.string.session_model_catalog_unavailable, support.reason),
                            isError = true,
                            actionLabel = stringResource(R.string.session_try_again),
                            onAction = { scope.launch { sessionStore.loadModels() } },
                        )
                    }
                }
            }
            val catalog = state.models
            if (catalog != null && !state.modelSupport.isRefused) {
                val choice = catalog.currentChoice
                val efforts = choice?.reasoning?.efforts.orEmpty()
                if (choice != null && efforts.isNotEmpty()) {
                    item(key = "efforts") {
                        val selectedId = selectedEffortId(catalog)
                        val gear = efforts.firstOrNull { it.id == selectedId }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel(stringResource(R.string.session_thinking_effort))
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                efforts.forEach { effort ->
                                    FilterChip(
                                        selected = effort.id == selectedId,
                                        onClick = {
                                            if (savingEffort) return@FilterChip
                                            savingEffort = true
                                            localError = null
                                            scope.launch {
                                                val ok = sessionStore.setEffort(catalog.current.provider, catalog.current.model, effort.id)
                                                savingEffort = false
                                                if (!ok) localError = sessionStore.state.value.composerError ?: SessionStrings.EFFORT_UNCONFIRMED
                                            }
                                        },
                                        label = { Text(effort.name) },
                                        enabled = ComposerControlRules.effortWritable(state, savingEffort),
                                    )
                                }
                            }
                            if (gear != null) {
                                Text(gear.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (!gear.description.isNullOrBlank()) {
                                    Text(gear.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (savingEffort) BusyInline(stringResource(R.string.session_saving_effort))
                            Text(
                                text = if (state.effortSaveSupport.isRefused) SessionStrings.EFFORT_UNSUPPORTED_HOST else stringResource(R.string.session_effort_next_turn_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                catalog.groups.forEach { group ->
                    item(key = "group-${group.id}") { SectionLabel(group.name) }
                    items(items = group.models, key = { "${group.id}/${it.id}" }) { model ->
                        val defaultEffortName = model.reasoning?.defaultEffort?.let { def -> model.reasoning?.nameOf(def) }
                        val detail = if (model.reasoning?.efforts.isNullOrEmpty()) {
                            listOfNotNull(model.description?.takeIf { it.isNotBlank() }, if (defaultEffortName != null) stringResource(R.string.session_effort_value_label, defaultEffortName) else null)
                                .joinToString(" · ").ifEmpty { null }
                        } else model.description
                        ChoiceRow(
                            title = model.name,
                            detail = detail,
                            selected = model.id == catalog.current.model && (group.id == catalog.current.provider || group.id.isEmpty()),
                            enabled = ComposerControlRules.modelWritable(state, savingModel),
                            onClick = {
                                if (savingModel) return@ChoiceRow
                                savingModel = true
                                localError = null
                                scope.launch {
                                    val ok = sessionStore.setModel(group.id, model.id, null)
                                    savingModel = false
                                    if (!ok) localError = sessionStore.state.value.composerError ?: SessionStrings.MODEL_UNCONFIRMED
                                }
                            },
                        )
                    }
                }
                if (savingModel) item(key = "saving-model") { BusyInline(stringResource(R.string.session_switching_model)) }
                catalog.fallback?.let { fallback ->
                    item(key = "fallback") {
                        Text(stringResource(R.string.session_model_fallback_label, fallback.provider, fallback.model), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (catalog.failures.isNotEmpty()) {
                    item(key = "failures-head") { SectionLabel(stringResource(R.string.session_unavailable_providers)) }
                    items(items = catalog.failures, key = { it.id }) { failure ->
                        Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                Text(failure.name, style = MaterialTheme.typography.bodyMedium)
                                Text(if (failure.message.isBlank()) stringResource(R.string.session_provider_list_failed) else failure.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else if (catalog == null && state.modelSupport !is ComposerSupport.Unsupported) {
                item(key = "loading-models") { BusyInline(stringResource(R.string.session_reading_model_catalog)) }
            }
            item(key = "model-foot") {
                Text(
                    text = if (state.turnRunning) stringResource(R.string.session_model_running_turn_note) else stringResource(R.string.session_model_next_turn_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 28.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JobsSheet(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    onDismiss: () -> Unit,
) {
    var scopeMode by remember(sessionId) { mutableStateOf(JobScope.SESSION) }
    LaunchedEffect(scopeMode, sessionId) {
        sessionStore.loadJobs(scope = scopeMode, sessionId = if (scopeMode == JobScope.SESSION) sessionId else null)
    }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000L)
            now = System.currentTimeMillis()
        }
    }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.78f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "jobs-head") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.session_background_jobs), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = scopeMode == JobScope.SESSION,
                            onClick = { scopeMode = JobScope.SESSION },
                            label = { Text(stringResource(R.string.session_jobs_this_session)) },
                        )
                        FilterChip(
                            selected = scopeMode == JobScope.UNOWNED,
                            onClick = { scopeMode = JobScope.UNOWNED },
                            label = { Text(stringResource(R.string.session_jobs_unowned)) },
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            scope.launch { sessionStore.loadJobs(scope = scopeMode, sessionId = if (scopeMode == JobScope.SESSION) sessionId else null) }
                        }) { Text(stringResource(R.string.session_refresh)) }
                    }
                    Text(
                        text = if (scopeMode == JobScope.SESSION) {
                            stringResource(R.string.session_jobs_session_scope_note)
                        } else {
                            stringResource(R.string.session_jobs_unowned_scope_note)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SheetErrorBanners(state, sessionStore)
                    state.jobs.errorMessage?.let { err ->
                        SessionBanner(
                            text = err,
                            isError = true,
                            actionLabel = stringResource(R.string.session_try_again),
                            onAction = { scope.launch { sessionStore.loadJobs(scope = scopeMode, sessionId = if (scopeMode == JobScope.SESSION) sessionId else null) } },
                        )
                    }
                }
            }
            val availability = state.jobs.availability
            if (availability is JobsAvailability.Unavailable) {
                item(key = "jobs-unsupported") {
                    EmptyState(
                        title = stringResource(R.string.session_jobs_unsupported_title),
                        detail = stringResource(R.string.session_host_refusal_code, availability.code),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                if (state.jobs.loading) item(key = "jobs-loading") { BusyInline(stringResource(R.string.session_loading_background_jobs)) }
                if (!state.jobs.loading && state.jobs.jobs.isEmpty() && state.jobs.errorMessage == null) {
                    item(key = "jobs-empty") {
                        EmptyState(
                            title = if (scopeMode == JobScope.SESSION) stringResource(R.string.session_jobs_empty_session_title) else stringResource(R.string.session_jobs_empty_unowned_title),
                            detail = stringResource(R.string.session_jobs_empty_detail),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                items(items = state.jobs.jobs, key = { it.id }) { job ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 1.dp,
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(job.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RunDot(statusColorForWord(jobStatusColorRole(job.status)))
                                Text(jobStatusDisplayText(job.status), style = MaterialTheme.typography.labelMedium, color = statusColorForWord(jobStatusColorRole(job.status)))
                                if (job.kind.isNotBlank()) RowMetaText(job.kind)
                                formatElapsed(job.elapsedMillis(now))?.let { RowMetaText(it) }
                            }
                        }
                    }
                }
            }
            item(key = "jobs-foot") {
                Text(
                    text = stringResource(R.string.session_jobs_readonly_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 28.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UsageSheet(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(sessionId, state.models?.current?.provider) {
        sessionStore.loadUsageDetail(sessionId = sessionId)
    }
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val card = usageCardFor(state)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.session_usage_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = { scope.launch { sessionStore.loadUsageDetail(sessionId = sessionId) } }) { Text(stringResource(R.string.session_refresh)) }
            }
            if (state.usageDetailLoading) BusyInline(stringResource(R.string.session_reading_usage_detail))
            if (!state.usageServiced || !state.usageStatsServiced) {
                SessionBanner(
                    text = when {
                        !state.usageServiced && !state.usageStatsServiced -> stringResource(R.string.session_usage_v1_missing_both)
                        !state.usageServiced -> stringResource(R.string.session_usage_v1_missing)
                        else -> stringResource(R.string.session_usage_stats_missing)
                    },
                )
            }
            SheetErrorBanners(state, sessionStore)

            card.context?.let { context ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.session_context_label))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(context.headline, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        context.percentText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    context.fraction?.let { fraction ->
                        LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                    }
                    context.compositionText?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }

            card.conversation?.let { conversation ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.session_this_conversation))
                    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        conversation.inputText?.let { UsageColumn(stringResource(R.string.session_usage_input), it) }
                        conversation.outputText?.let { UsageColumn(stringResource(R.string.session_usage_output), it) }
                        conversation.cacheHitText?.let { UsageColumn(stringResource(R.string.session_usage_cache_hit), it) }
                    }
                    conversation.footnote?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }

            when (val balance = state.usageBalance) {
                is UsageBalance.Amounts -> card.balance?.let { b ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.session_deepseek_balance), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            TextButton(onClick = { runCatching { uriHandler.openUri("https://platform.deepseek.com/top_up") } }) { Text(stringResource(R.string.session_top_up)) }
                        }
                        Text(b.totalText, style = MaterialTheme.typography.headlineSmall, color = if (b.isLow) sessionWarningColor() else MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            UsageColumn(stringResource(R.string.session_topped_up), b.toppedUpText)
                            UsageColumn(stringResource(R.string.session_granted), b.grantedText)
                        }
                        Text(stringResource(R.string.session_low_balance_reminder), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            UsageReminderThreshold.CHOICES.forEach { choice ->
                                FilterChip(
                                    selected = kotlin.math.abs(state.lowBalanceThreshold - choice) < 0.001,
                                    onClick = { sessionStore.setLowBalanceThreshold(choice) },
                                    label = { Text(UsageReminderThreshold.label(choice)) },
                                )
                            }
                        }
                    }
                }
                is UsageBalance.Unsupported -> SessionBanner(
                    text = stringResource(R.string.session_balance_unavailable, balance.refusal.provider, balance.refusal.reason ?: balance.refusal.code),
                    isError = true,
                    actionLabel = stringResource(R.string.session_try_again),
                    onAction = { scope.launch { sessionStore.loadUsageDetail(sessionId = sessionId) } },
                )
                null -> Unit
            }

            card.trend?.let { trend ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel(stringResource(R.string.session_usage_trend))
                    Text(stringResource(R.string.session_trend_today, trend.todayText), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.session_trend_month, trend.monthText), style = MaterialTheme.typography.bodySmall)
                    if (trend.days.isNotEmpty()) {
                        UsageHeatmap(days = trend.days)
                        trend.caption?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    trend.spendText?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }

            if (card.isEmpty) {
                EmptyState(stringResource(R.string.session_usage_empty_title), stringResource(R.string.session_usage_empty_detail), modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun UsageColumn(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun UsageHeatmap(days: List<dev.dsh.whale.session.model.UsageStats.Day>) {
    val max = days.maxOfOrNull { it.buckets.total }?.coerceAtLeast(1) ?: 1
    val base = MaterialTheme.colorScheme.primary
    val empty = MaterialTheme.colorScheme.surfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        days.takeLast(70).chunked(14).forEach { weekRow ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                weekRow.forEach { day ->
                    val ratio = day.buckets.total.toFloat() / max.toFloat()
                    val color = when {
                        day.buckets.total == 0 -> empty
                        ratio < 0.25f -> base.copy(alpha = 0.25f)
                        ratio < 0.5f -> base.copy(alpha = 0.5f)
                        ratio < 0.75f -> base.copy(alpha = 0.75f)
                        else -> base
                    }
                    Box(modifier = Modifier.size(14.dp).background(color, RoundedCornerShape(3.dp)))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThreadsSheet(
    state: SessionState,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.75f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "threads-head") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.session_subagent_runs), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = stringResource(R.string.session_subagent_runs_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.threads.threads.isEmpty()) {
                item(key = "threads-empty") {
                    EmptyState(stringResource(R.string.session_no_subagent_runs_title), stringResource(R.string.session_no_subagent_runs_detail), modifier = Modifier.fillMaxWidth())
                }
            }
            items(items = state.threads.threads, key = { it.childId }) { thread ->
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable {
                        onDismiss()
                        onOpenSession(thread.childId)
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(thread.title, style = MaterialTheme.typography.titleSmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(thread.state.wire, style = MaterialTheme.typography.labelSmall, color = if (thread.state == dev.dsh.whale.session.model.SubagentThread.State.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                RowMetaText(stringResource(R.string.session_events_count, thread.eventCount))
                                formatElapsed(thread.elapsedMillis(System.currentTimeMillis()))?.let { RowMetaText(it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TopicThreadsSheet(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var summary by remember(sessionId) { mutableStateOf("") }
    var busy by remember(sessionId) { mutableStateOf(false) }
    var report by remember(sessionId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val threads = remember(state.topicThreads, sessionId) {
        state.topicThreads.forParent(sessionId).sortedByDescending { it.createdAt }
    }
    val refusal = forkUnavailableReason(state)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.session_topic_threads), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            SheetErrorBanners(state, sessionStore, report) { report = null }
            if (refusal != null) {
                SessionBanner(text = stringResource(R.string.session_topic_thread_disabled_banner, refusal.orEmpty()), isError = true)
            } else {
                OutlinedTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.session_summary_optional_label)) },
                    singleLine = true,
                )
                Button(
                    onClick = {
                        if (busy) return@Button
                        busy = true
                        report = null
                        scope.launch {
                            val outcome = sessionStore.startTopicThread(
                                atSeq = null,
                                summary = summary.trim().ifEmpty { null },
                                entry = SessionForkEntry.SESSION_MENU,
                                openChild = false,
                            )
                            busy = false
                            when (outcome) {
                                is SessionForkOutcome.Forked -> {
                                    onDismiss()
                                    onOpenSession(outcome.value.id)
                                }
                                is SessionForkOutcome.NotForked -> report = outcome.report
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (busy) stringResource(R.string.session_forking) else stringResource(R.string.session_fork_topic_thread_here)) }
            }
            HorizontalDivider()
            if (threads.isEmpty()) {
                EmptyState(stringResource(R.string.session_no_topic_threads_title), stringResource(R.string.session_no_topic_threads_detail), modifier = Modifier.fillMaxWidth())
            }
            threads.forEach { thread ->
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable {
                        onDismiss()
                        onOpenSession(thread.id)
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(thread.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_topic_thread_fallback_title, thread.id.takeLast(8)), style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            thread.atSeq?.let { seq -> RowMetaText(stringResource(R.string.session_at_seq_label, seq.toString())) }
                            relativeTimeText(thread.createdAt)?.let { RowMetaText(it) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PendingInboxSheet(
    state: SessionState,
    onOpenItem: (sessionId: String, questionKey: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val inbox = state.pendingInbox()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.8f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "inbox-head") { Text(stringResource(R.string.session_waiting_on_you), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
            item(key = "q-head") { SectionLabel(stringResource(R.string.session_questions_section_label)) }
            if (inbox.questions.isEmpty()) {
                item(key = "q-empty") { Text(stringResource(R.string.session_no_question_waiting), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(items = inbox.questions, key = { it.id }) { item ->
                InboxItemRow(item = item, onClick = {
                    onDismiss()
                    onOpenItem(item.sessionID, item.key)
                })
            }
            item(key = "a-head") { SectionLabel(stringResource(R.string.session_approvals_section_label)) }
            if (inbox.approvals.isEmpty()) {
                item(key = "a-empty") { Text(stringResource(R.string.session_no_tool_waiting_approval), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(items = inbox.approvals, key = { it.id }) { item ->
                InboxItemRow(item = item, onClick = {
                    onDismiss()
                    onOpenItem(item.sessionID, null)
                })
            }
            item(key = "inbox-bottom") { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun InboxItemRow(item: PendingInbox.Item, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.headline, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = listOfNotNull(item.sessionLabel, item.detail).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TurnListSheet(
    sessionStore: SessionStore,
    state: SessionState,
    onJumpToRow: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val rows = state.transcript
    val anchors = remember(rows) { buildTurnAnchors(rows) }
    val excerpts = remember(rows, anchors) { turnExcerpts(rows, anchors) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.8f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "turns-head") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.session_jump_to_turn), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (state.canLoadOlderHistory) {
                        if (state.loadingEntireHistory) {
                            BusyInline(stringResource(R.string.session_loading_earlier_turns))
                        } else {
                            OutlinedButton(onClick = { scope.launch { sessionStore.loadEntireHistory() } }) { Text(stringResource(R.string.session_load_entire_history)) }
                        }
                    }
                }
            }
            if (anchors.isEmpty()) {
                item(key = "turns-empty") { Text(stringResource(R.string.session_no_turns_in_window), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            items(items = anchors, key = { it.rowId }) { anchor ->
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable {
                        onDismiss()
                        onJumpToRow(anchor.rowId)
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val noTextPlaceholder = stringResource(R.string.session_no_text_on_turn)
                        Text(stringResource(R.string.session_turn_number, anchor.ordinal + 1), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Text(
                            text = excerpts[anchor.rowId]?.ifBlank { noTextPlaceholder } ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}