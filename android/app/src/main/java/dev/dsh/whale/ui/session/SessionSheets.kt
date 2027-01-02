package dev.dsh.whale.ui.session

import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalConfiguration
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.session.model.SessionAdminOutcome
import androidx.compose.runtime.collectAsState
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.session.model.SubagentThread
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.LocalContext
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleIcons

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.JobsAvailability
import dev.dsh.whale.session.model.PendingInbox
import dev.dsh.whale.session.model.SessionCreateOutcome
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageReminderThreshold
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.ops.JobLabelDetail
import dev.dsh.whale.ui.ops.jobSummary
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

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

private enum class CreateSheetPage { MAIN, WORKSPACE, PRESET }

private const val CREATE_DEFAULTS_PREFS = "whale.create.defaults.v1"
private const val KEY_LAST_CREATE_WORKSPACE = "last_workspace"
private const val KEY_LAST_CREATE_PRESET = "last_preset"

private data class EffortDragOrigin(val provider: String, val model: String, val index: Int)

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
    val colors = WhaleTheme.colors
    val context = LocalContext.current
    val defaultsPrefs = remember { context.applicationContext.getSharedPreferences(CREATE_DEFAULTS_PREFS, Context.MODE_PRIVATE) }
    var pageName by rememberSaveable { mutableStateOf(CreateSheetPage.MAIN.name) }
    val page = runCatching { CreateSheetPage.valueOf(pageName) }.getOrDefault(CreateSheetPage.MAIN)
    var pickedWorkspace by remember { mutableStateOf<CreateWorkspaceOption?>(null) }
    var customWorkspace by remember { mutableStateOf<CreateWorkspaceOption?>(null) }
    var presetId by remember { mutableStateOf<String?>(null) }
    var presetSeeded by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    var workspaceQuery by rememberSaveable { mutableStateOf("") }
    var customInput by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    // Opening and reconnecting are both refresh points. Do not read before a paired hello.
    LaunchedEffect(sessionStore, state.liveEpoch, state.isLiveAndPaired) {
        if (!state.isLiveAndPaired) return@LaunchedEffect
        launch { sessionStore.refreshWorkspaces() }
        sessionStore.refreshAgentPresets()
    }

    val baseChoices = remember(state.workspaces, state.sessions, state.knownWorkspaces) {
        createChoices(state.workspaces?.workspaces.orEmpty(), state.sessions, state.knownWorkspaces, registryLoaded = state.workspaces != null)
    }
    val seedOption = remember(baseChoices, seed?.workspace, state.sessions, defaultsPrefs) {
        val recent = state.sessions.maxByOrNull { it.updatedAt }?.workspacePath
        resolveSeedWorkspace(baseChoices, seed?.workspace, recent, defaultsPrefs.getString(KEY_LAST_CREATE_WORKSPACE, null))
    }
    val options = remember(baseChoices, seedOption) {
        if (seedOption != null && baseChoices.none { it.path == seedOption.path }) listOf(seedOption) + baseChoices else baseChoices
    }

    val selectedWorkspace = customWorkspace ?: pickedWorkspace?.let { picked ->
        options.firstOrNull { it.id == picked.id && it.path == picked.path }
    } ?: seedOption
    LaunchedEffect(state.agentPresets, presetSeeded, seed?.preset) {
        val roster = state.agentPresets ?: return@LaunchedEffect
        if (!presetSeeded) {
            val remembered = defaultsPrefs.getString(KEY_LAST_CREATE_PRESET, null)?.takeIf { it.isNotBlank() }
            presetId = resolveSeedPreset(roster, seed?.preset ?: remembered)
            presetSeeded = true
        } else {
            presetId = presetId?.takeIf { roster.preset(it)?.isUsable == true }
        }
    }

    val loadingPresets = state.canCreateSession && state.agentPresets == null && state.agentPresetFailure == null
    val shownPreset = effectivePresetForCreate(state.agentPresets, presetId)

    BackHandler(enabled = page != CreateSheetPage.MAIN && !creating) { pageName = CreateSheetPage.MAIN.name }

    WhaleSheet(onDismissRequest = { if (!creating) onDismiss() }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = if (page == CreateSheetPage.MAIN) 20.dp else 6.dp, end = 10.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (page != CreateSheetPage.MAIN) {
                    IconAction(WhaleIcons.Back, stringResource(R.string.create_v2_back), { pageName = CreateSheetPage.MAIN.name }, tint = colors.textMuted)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        when (page) {
                            CreateSheetPage.MAIN -> stringResource(R.string.session_new_session)
                            CreateSheetPage.WORKSPACE -> stringResource(R.string.create_v2_workspace_picker_title)
                            CreateSheetPage.PRESET -> stringResource(R.string.create_v2_preset_picker_title)
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (page == CreateSheetPage.MAIN) {
                        Text(
                            stringResource(R.string.session_new_session_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textMuted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (page == CreateSheetPage.WORKSPACE) {
                    IconAction(
                        WhaleIcons.Refresh,
                        stringResource(R.string.create_v2_refresh_workspaces),
                        { scope.launch { sessionStore.refreshWorkspaces() } },
                        tint = colors.textMuted,
                    )
                }
                if (page == CreateSheetPage.PRESET) {
                    IconAction(
                        WhaleIcons.Refresh,
                        stringResource(R.string.create_v2_refresh_presets),
                        { scope.launch { sessionStore.refreshAgentPresets() } },
                        tint = colors.textMuted,
                    )
                }
                IconAction(WhaleIcons.Close, stringResource(R.string.create_v2_close), { if (!creating) onDismiss() }, tint = colors.textMuted)
            }
            HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (page) {
                    CreateSheetPage.MAIN -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (report != null) SessionBanner(text = report!!, isError = true, onDismiss = { report = null })
                        when {
                            linkNeedsAttention(state) -> LinkStatusBanner(state, sessionStore, onOpenPairing, onOpenConnection)
                            !state.isLive -> BusyInline(linkLabel(state))
                            !state.canCreateSession -> SessionBanner(text = stringResource(R.string.create_v2_not_supported), isError = true)
                        }
                        state.workspaceFailure?.let { failure ->
                            if (state.workspaces == null && failure != SessionStrings.WORKSPACE_EMPTY) {
                                SessionBanner(
                                    text = stringResource(R.string.session_workspace_failure_suffix, failure),
                                    isError = false,
                                )
                            }
                        }

                        // Top entry 1: workspace (DSHGO-style summary selector, rendered in Whale's card language).
                        SectionCard(onClick = { if (!creating) { workspaceQuery = ""; pageName = CreateSheetPage.WORKSPACE.name } }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                IconTile(WhaleIcons.Folder, hue = colors.accent, size = 42.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(stringResource(R.string.create_v2_workspace_label), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                        selectedWorkspace?.let { ws ->
                                            MetaTag(
                                                text = stringResource(if (ws.workspaceId != null) R.string.create_v2_workspace_attached_tag else R.string.create_v2_path_only_tag),
                                                emphasized = ws.workspaceId != null,
                                            )
                                        }
                                    }
                                    Text(
                                        selectedWorkspace?.title ?: stringResource(R.string.create_v2_workspace_none),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val detail = selectedWorkspace?.detail
                                    if (!detail.isNullOrBlank() && detail != selectedWorkspace?.title) {
                                        Text(detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(18.dp))
                            }
                        }

                        // Top entry 2: preset mode card + light preset pill row right below (like DSHGO's option row).
                        SectionCard(onClick = { if (!creating) pageName = CreateSheetPage.PRESET.name }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                IconTile(WhaleIcons.Skill, hue = colors.running, size = 42.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(stringResource(R.string.create_v2_preset_label), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                        if (shownPreset?.isDefault == true || presetId == null) {
                                            MetaTag(text = stringResource(R.string.create_v2_preset_default_badge))
                                        }
                                    }
                                    Text(
                                        shownPreset?.title ?: stringResource(R.string.create_v2_preset_default_option_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val desc = if (presetId == null && shownPreset == null) {
                                        stringResource(R.string.create_v2_preset_default_option_detail)
                                    } else {
                                        shownPreset?.description?.takeIf { it.isNotBlank() } ?: stringResource(R.string.create_v2_preset_default_option_detail)
                                    }
                                    Text(desc, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(18.dp))
                            }
                        }

                        val presetList = state.agentPresets?.presets.orEmpty()
                        if (presetList.isNotEmpty()) {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val activePresetId = presetId ?: shownPreset?.id
                                presetList.forEach { preset ->
                                    FilterPill(
                                        selected = preset.id == activePresetId,
                                        onClick = { presetId = preset.id; presetSeeded = true },
                                        enabled = preset.isUsable && !creating,
                                        label = { Text(preset.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    )
                                }
                            }
                        } else if (loadingPresets) {
                            BusyInline(stringResource(R.string.orch_reading_presets))
                        } else if (state.canCreateSession && state.agentPresetFailure != null) {
                            Text(stringResource(R.string.create_v2_preset_fallback_note), style = MaterialTheme.typography.labelSmall, color = colors.textFaint)
                        }

                        selectedWorkspace?.let { ws ->
                            Text(
                                text = stringResource(
                                    if (ws.workspaceId != null) R.string.create_v2_attachment_note_workspace else R.string.create_v2_attachment_note_cwd,
                                    ws.path,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textFaint,
                            )
                        }
                    }

                    CreateSheetPage.WORKSPACE -> {
                        val filtered = options.filter {
                            val q = workspaceQuery.trim()
                            q.isEmpty() || it.title.contains(q, ignoreCase = true) || it.path.contains(q, ignoreCase = true)
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (options.size > 5) {
                                item(key = "search") {
                                    SearchField(
                                        value = workspaceQuery,
                                        onValueChange = { workspaceQuery = it },
                                        placeholder = stringResource(R.string.create_v2_workspace_search),
                                        clearDescription = stringResource(R.string.create_v2_close),
                                    )
                                }
                            }
                            if (filtered.isEmpty()) {
                                item(key = "empty") {
                                    Text(stringResource(R.string.create_v2_workspace_empty), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, modifier = Modifier.padding(vertical = 8.dp))
                                }
                            }
                            items(items = filtered, key = { option -> "${option.id}|${option.path}" }) { option ->
                                ChoiceRow(
                                    title = option.title,
                                    detail = option.detail,
                                    selected = selectedWorkspace?.path == option.path,
                                    enabled = !creating,
                                    onClick = {
                                        pickedWorkspace = option
                                        customWorkspace = null
                                        customInput = ""
                                        pageName = CreateSheetPage.MAIN.name
                                    },
                                )
                            }
                            item(key = "custom-directory") {
                                Column(Modifier.padding(top = 8.dp)) {
                                    SectionLabel(stringResource(R.string.create_v2_custom_section))
                                    Spacer(Modifier.height(8.dp))
                                    WhaleTextField(
                                        value = customInput,
                                        onValueChange = { customInput = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !creating,
                                        singleLine = true,
                                        label = { Text(stringResource(R.string.create_v2_custom_label)) },
                                        placeholder = { Text("/path/to/project") },
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    SecondaryButton(
                                        onClick = {
                                            val path = customInput.trim()
                                            if (path.isNotEmpty()) {
                                                pickedWorkspace = options.firstOrNull { it.path == path }
                                                customWorkspace = if (pickedWorkspace != null) null else CreateWorkspaceOption(
                                                    id = "cwd:$path", path = path, workspaceId = null,
                                                    title = Roster.workspaceShortName(path) ?: path, detail = path,
                                                )
                                                pageName = CreateSheetPage.MAIN.name
                                            }
                                        },
                                        enabled = customInput.trim().isNotEmpty() && !creating,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.create_v2_custom_use)) }
                                }
                            }
                        }
                    }

                    CreateSheetPage.PRESET -> {
                        val presets = state.agentPresets?.presets.orEmpty()
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item(key = "host-default-preset") {
                                ChoiceRow(
                                    title = stringResource(R.string.create_v2_preset_default_option_title),
                                    detail = stringResource(R.string.create_v2_preset_default_option_detail),
                                    selected = presetId == null,
                                    enabled = !creating,
                                    onClick = { presetId = null; presetSeeded = true; pageName = CreateSheetPage.MAIN.name },
                                )
                            }
                            items(items = presets, key = { it.id }) { preset ->
                                ChoiceRow(
                                    title = if (preset.isDefault) stringResource(R.string.session_preset_default_title, preset.title) else preset.title,
                                    detail = if (preset.isUsable) preset.description else (preset.broken ?: stringResource(R.string.session_preset_unavailable_on_host)),
                                    selected = presetId == preset.id,
                                    enabled = preset.isUsable && !creating,
                                    onClick = { presetId = preset.id; presetSeeded = true; pageName = CreateSheetPage.MAIN.name },
                                )
                            }
                            if (!state.isLiveAndPaired) {
                                item(key = "preset-link") {
                                    if (linkNeedsAttention(state)) LinkStatusBanner(state, sessionStore, onOpenPairing, onOpenConnection)
                                    else BusyInline(linkLabel(state))
                                }
                            } else if (loadingPresets) {
                                item(key = "preset-loading") { BusyInline(stringResource(R.string.orch_reading_presets)) }
                            } else if (presets.isEmpty() && state.agentPresetFailure != null) {
                                item(key = "preset-failure") {
                                    SessionBanner(text = stringResource(R.string.create_v2_preset_fallback_note), isError = false)
                                }
                            }
                        }
                    }
                }
            }

            if (page == CreateSheetPage.MAIN) {
                Column(
                    Modifier.fillMaxWidth().background(colors.canvas).navigationBarsPadding().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 12.dp),
                ) {
                    HorizontalDivider(thickness = 0.75.dp, color = colors.hairline, modifier = Modifier.padding(bottom = 10.dp))
                    PrimaryButton(
                        onClick = {
                            if (creating) return@PrimaryButton
                            creating = true
                            report = null
                            val workspace = selectedWorkspace
                            scope.launch {
                                val outcome = sessionStore.createSession(
                                    workspaceId = workspace?.workspaceId,
                                    cwd = workspace?.path,
                                    presetId = presetId,
                                )
                                creating = false
                                when (outcome) {
                                    is SessionCreateOutcome.Created -> {
                                        defaultsPrefs.edit()
                                            .putString(KEY_LAST_CREATE_WORKSPACE, workspace?.let { it.workspaceId ?: it.path } ?: "")
                                            .putString(KEY_LAST_CREATE_PRESET, presetId ?: "")
                                            .apply()
                                        onDismiss()
                                        onOpenSession(outcome.id)
                                    }
                                    is SessionCreateOutcome.NotCreated -> {
                                        report = if (outcome.resultUnknown) context.getString(R.string.create_v2_result_unknown) else outcome.text
                                    }
                                }
                            }
                        },
                        enabled = !creating && state.canCreateSession && (!loadingPresets || presetSeeded),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (creating) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.onAccentFill)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (creating) stringResource(R.string.session_creating) else stringResource(R.string.session_create))
                    }
                }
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
                WhaleTextField(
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
            PrimaryButton(
                onClick = {
                    if (busy) return@PrimaryButton
                    if (name.trim().isEmpty()) {
                        refusal = nameRequiredMsg
                        return@PrimaryButton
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
            QuietButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.session_cancel)) }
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
    val state by sessionStore.state.collectAsState()
    var checking by remember(sessionId) { mutableStateOf(true) }
    LaunchedEffect(sessionId) {
        try { sessionStore.refreshSessions() } finally { checking = false }
    }
    val children = remember(sessionId, state.sessions, state.rosterIsCached) {
        if (state.rosterIsCached) emptySet() else Roster.subagentDescendants(state.sessions, sessionId)
    }
    var includeRuns by remember(sessionId) { mutableStateOf(true) }
    var unconfirmed by remember(sessionId) { mutableStateOf(0) }
    val targets = if (includeRuns) children else emptySet()
    val stopActivity = isRunning || state.sessions.any { it.id in targets && it.agentRunning }
    if (unconfirmed > 0) {
        fun finish() { onDismiss(); onArchived() }
        AlertDialog(onDismissRequest = ::finish,
            title = { Text(stringResource(R.string.ops_parent_archived)) },
            text = { Text(stringResource(R.string.ops_partial_archive, unconfirmed)) },
            confirmButton = { QuietButton(onClick = ::finish) { Text(stringResource(R.string.ops_confirm)) } })
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (stopActivity) stringResource(R.string.session_archive_running_title) else stringResource(R.string.session_archive_session_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(archiveConfirmationText(stopActivity, name), style = MaterialTheme.typography.bodyMedium)
                if (checking) Text(stringResource(R.string.ops_loading_sessions), style = MaterialTheme.typography.bodySmall)
                else if (children.isNotEmpty()) SwitchRow(
                    title = stringResource(R.string.ops_archive_children, children.size),
                    subtitle = if (stopActivity && includeRuns) stringResource(R.string.ops_archive_children_stop) else null,
                    checked = includeRuns, onCheckedChange = { includeRuns = it }, enabled = !busy,
                )
                refusal?.let { SessionBanner(text = it, isError = true) }
            }
        },
        confirmButton = {
            PrimaryButton(
                onClick = {
                    if (busy) return@PrimaryButton
                    busy = true
                    refusal = null
                    scope.launch {
                        val outcome = sessionStore.archiveSession(sessionId, stopActivity, targets)
                        busy = false
                        when (outcome) {
                            SessionAdminOutcome.Done -> { onDismiss(); onArchived() }
                            is SessionAdminOutcome.PartiallyArchived -> unconfirmed = outcome.unconfirmed
                            is SessionAdminOutcome.Refused -> refusal = outcome.report ?: archiveFailedMsg
                        }
                    }
                },
                enabled = !busy && !checking,
                tone = ButtonTone.Danger,
            ) { Text(if (busy) stringResource(R.string.session_archiving) else stringResource(R.string.session_archive)) }
        },
        dismissButton = {
            QuietButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.session_cancel)) }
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

    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.session_permission_mode_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            SheetErrorBanners(state, sessionStore, localError) { localError = null }
            val support = state.permissionSupport
            if (!state.isLiveAndPaired) {
                Text(linkLabel(state))
            } else if (support is ComposerSupport.Unsupported || support == ComposerSupport.Retryable) {
                SessionBanner(
                    text = if (support is ComposerSupport.Unsupported) stringResource(R.string.session_permission_unsupported, support.reason)
                        else stringResource(R.string.session_catalog_retry),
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
            } else if (state.isLiveAndPaired && support == ComposerSupport.Unknown) {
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
    var effortPreview by remember { mutableStateOf<Int?>(null) }
    var effortDragOrigin by remember { mutableStateOf<EffortDragOrigin?>(null) }
    val scope = rememberCoroutineScope()

    WhaleSheet(onDismissRequest = onDismiss) {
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
                    if (!state.isLiveAndPaired) {
                        Text(linkLabel(state))
                    } else if (support is ComposerSupport.Unsupported || support == ComposerSupport.Retryable) {
                        SessionBanner(
                            text = if (support is ComposerSupport.Unsupported) stringResource(R.string.session_model_catalog_unavailable, support.reason)
                                else stringResource(R.string.session_catalog_retry),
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
                        LaunchedEffect(catalog.current.provider, catalog.current.model) {
                            if (effortDragOrigin == null) effortPreview = null
                        }
                        val selectedId = selectedEffortId(catalog)
                        val selectedIndex = efforts.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
                        val shownIndex = (effortPreview ?: selectedIndex).coerceIn(efforts.indices)
                        val gear = efforts[shownIndex]
                        val effortLabel = stringResource(R.string.session_thinking_effort)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel(effortLabel)
                            Slider(
                                value = shownIndex.toFloat(),
                                onValueChange = { raw ->
                                    if (effortDragOrigin == null) {
                                        effortDragOrigin = EffortDragOrigin(catalog.current.provider, catalog.current.model, selectedIndex)
                                    }
                                    effortPreview = raw.roundToInt().coerceIn(efforts.indices)
                                },
                                modifier = Modifier.fillMaxWidth().semantics {
                                    contentDescription = effortLabel
                                    stateDescription = gear.name
                                },
                                enabled = ComposerControlRules.effortWritable(state, savingEffort) && efforts.size > 1,
                                valueRange = 0f..maxOf(1, efforts.lastIndex).toFloat(),
                                steps = (efforts.size - 2).coerceAtLeast(0),
                                onValueChangeFinished = {
                                    val origin = effortDragOrigin
                                    val target = effortPreview ?: selectedIndex
                                    effortDragOrigin = null
                                    val sameChoice = origin == null ||
                                        (origin.provider == catalog.current.provider && origin.model == catalog.current.model)
                                    if (!sameChoice || origin?.index == target) {
                                        effortPreview = null
                                    } else if (!savingEffort) {
                                        savingEffort = true
                                        localError = null
                                        scope.launch {
                                            val ok = sessionStore.setEffort(
                                                catalog.current.provider, catalog.current.model, efforts[target].id,
                                            )
                                            savingEffort = false
                                            effortPreview = null
                                            if (!ok) localError = sessionStore.state.value.composerError ?: SessionStrings.EFFORT_UNCONFIRMED
                                        }
                                    }
                                }
                            )
                            Text(gear.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (!gear.description.isNullOrBlank()) {
                                Text(gear.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            defaultEffortName?.let { stringResource(R.string.session_effort_value_label, it) }
                        } else null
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
            } else if (catalog == null && state.isLiveAndPaired && state.modelSupport == ComposerSupport.Unknown) {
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

    WhaleSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.78f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "jobs-head") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.session_background_jobs), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterPill(
                            selected = scopeMode == JobScope.SESSION,
                            onClick = { scopeMode = JobScope.SESSION },
                            label = { Text(stringResource(R.string.session_jobs_this_session)) },
                        )
                        FilterPill(
                            selected = scopeMode == JobScope.UNOWNED,
                            onClick = { scopeMode = JobScope.UNOWNED },
                            label = { Text(stringResource(R.string.session_jobs_unowned)) },
                        )
                        Spacer(Modifier.weight(1f))
                        QuietButton(onClick = {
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
            if (!state.isLiveAndPaired) item(key = "jobs-link") { Text(linkLabel(state)) }
            if (state.isLiveAndPaired && availability is JobsAvailability.Unavailable) {
                item(key = "jobs-unsupported") {
                    EmptyState(
                        title = stringResource(R.string.session_jobs_unsupported_title),
                        detail = stringResource(R.string.session_host_refusal_code, availability.code),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                if (state.jobs.loading) item(key = "jobs-loading") { BusyInline(stringResource(R.string.session_loading_background_jobs)) }
                if (state.isLiveAndPaired && !state.jobs.loading && state.jobs.jobs.isEmpty() && state.jobs.errorMessage == null) {
                    item(key = "jobs-empty") {
                        EmptyState(
                            title = if (scopeMode == JobScope.SESSION) stringResource(R.string.session_jobs_empty_session_title) else stringResource(R.string.session_jobs_empty_unowned_title),
                            detail = stringResource(R.string.session_jobs_empty_detail),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                items(items = state.jobs.jobs, key = { it.id }) { job -> JobSummaryRow(job, now) }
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

@Composable
internal fun JobSummaryRow(job: JobView, now: Long) {
    var expanded by remember(job.id) { mutableStateOf(false) }
    SectionCard {
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(remember(job.title) { jobSummary(job.title) }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                FoldChevron(expanded, stringResource(if (expanded) R.string.session_code_show_less else R.string.ops_tap_to_expand))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val hue = statusColorForWord(jobStatusColorRole(job.status))
                RunDot(hue)
                Text(jobStatusDisplayText(job.status), style = MaterialTheme.typography.labelMedium, color = hue)
                if (job.kind.isNotBlank()) RowMetaText(job.kind)
                formatElapsed(job.elapsedMillis(now))?.let { RowMetaText(it) }
            }
        }
        if (expanded) JobLabelDetail(job)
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

    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.session_usage_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                QuietButton(onClick = { scope.launch { sessionStore.loadUsageDetail(sessionId = sessionId) } }) { Text(stringResource(R.string.session_refresh)) }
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
                            QuietButton(onClick = { runCatching { uriHandler.openUri("https://platform.deepseek.com/top_up") } }) { Text(stringResource(R.string.session_top_up)) }
                        }
                        Text(b.totalText, style = MaterialTheme.typography.headlineSmall, color = if (b.isLow) WhaleTheme.colors.warning else MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            UsageColumn(stringResource(R.string.session_topped_up), b.toppedUpText)
                            UsageColumn(stringResource(R.string.session_granted), b.grantedText)
                        }
                        Text(stringResource(R.string.session_low_balance_reminder), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            UsageReminderThreshold.CHOICES.forEach { choice ->
                                FilterPill(
                                    selected = kotlin.math.abs(state.lowBalanceThreshold - choice) < 0.001,
                                    onClick = { sessionStore.setLowBalanceThreshold(choice) },
                                    label = { Text(UsageReminderThreshold.label(choice)) },
                                )
                            }
                        }
                    }
                }
                is UsageBalance.Unsupported -> if (showsUsageBalanceError(balance)) {
                    SessionBanner(
                        text = stringResource(R.string.session_balance_unavailable, balance.refusal.provider, balance.refusal.reason ?: balance.refusal.code),
                        isError = true,
                        actionLabel = stringResource(R.string.session_try_again),
                        onAction = { scope.launch { sessionStore.loadUsageDetail(sessionId = sessionId) } },
                    )
                }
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
    threads: List<SubagentThread>,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
) {
    val colors = WhaleTheme.colors
    WhaleSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.75f).dp).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.session_subagent_runs), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                if (refreshing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else if (onRefresh != null) IconAction(WhaleIcons.Refresh, stringResource(R.string.session_refresh), onRefresh)
                IconAction(WhaleIcons.Close, stringResource(R.string.ops_close_description), onDismiss)
            }
            if (threads.isEmpty() && !refreshing) {
                EmptyState(stringResource(R.string.session_no_subagent_runs_title), stringResource(R.string.session_no_subagent_runs_detail),
                    modifier = Modifier.fillMaxWidth(), icon = WhaleIcons.Agent)
            }
            if (threads.isNotEmpty()) {
                Text(stringResource(R.string.session_subagent_runs_description, threads.size,
                    threads.count { it.state == SubagentThread.State.RUNNING }),
                    style = MaterialTheme.typography.bodySmall, color = colors.textMuted, modifier = Modifier.padding(bottom = 12.dp))
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(threads, key = { it.childId }) { thread ->
                    val hue = when (thread.state) {
                        SubagentThread.State.RUNNING -> colors.running
                        SubagentThread.State.SETTLED -> colors.success
                        SubagentThread.State.FAILED -> colors.danger
                        SubagentThread.State.RESTORED -> colors.textMuted
                    }
                    val meta = listOfNotNull(
                        if (thread.eventCount > 0) stringResource(R.string.session_events_count, thread.eventCount) else null,
                        formatElapsed(thread.elapsedMillis(System.currentTimeMillis())),
                    )
                    SectionCard(onClick = { onDismiss(); onOpenSession(thread.childId) }) {
                        ListRow(subagentThreadTitle(thread), icon = WhaleIcons.Agent, subtitle = meta.joinToString(" · "), chevron = true,
                            trailing = { StatusPill(subagentStateLabel(thread.state), hue, live = thread.state == SubagentThread.State.RUNNING) })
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

    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.session_topic_threads), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            SheetErrorBanners(state, sessionStore, report) { report = null }
            if (refusal != null) {
                SessionBanner(text = stringResource(R.string.session_topic_thread_disabled_banner, refusal.orEmpty()), isError = true)
            } else {
                WhaleTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.session_summary_optional_label)) },
                    singleLine = true,
                )
                PrimaryButton(
                    onClick = {
                        if (busy) return@PrimaryButton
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
                    shape = RoundedCornerShape(14.dp),
                    color = WhaleTheme.colors.card,
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
    WhaleSheet(onDismissRequest = onDismiss) {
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
        shape = RoundedCornerShape(14.dp),
        color = WhaleTheme.colors.card,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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

    WhaleSheet(onDismissRequest = onDismiss) {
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
                            SecondaryButton(onClick = { scope.launch { sessionStore.loadEntireHistory() } }) { Text(stringResource(R.string.session_load_entire_history)) }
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
