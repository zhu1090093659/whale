package dev.dsh.whale.ui.orchestration

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.AgentPreset
import dev.dsh.whale.orchestration.SessionCreateOutcome
import dev.dsh.whale.orchestration.Squad
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.GroupLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RefreshableBox
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SearchField
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class SessionTargetKind(val label: String) {
    DEFAULT("Host default"),
    CWD("Directory path"),
    WORKSPACE("Workspace ID"),
}

@Composable
internal fun AgentDirectoryContent(
    agentDirectory: AgentDirectoryStore,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    squads: List<Squad> = emptyList(),
    onOpenMember: ((String, String) -> Unit)? = null,
    backEnabled: Boolean = true,
) {
    val dirState by agentDirectory.state.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selectedPresetId by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var createInitialPreset by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(agentDirectory) {
        try {
            agentDirectory.loadPresets()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Store publishes errorMessage.
        }
    }

    val filtered = dirState.presets.filter { preset ->
        val needle = query.trim()
        needle.isEmpty() ||
            preset.id.contains(needle, ignoreCase = true) ||
            preset.title.contains(needle, ignoreCase = true) ||
            preset.description.orEmpty().contains(needle, ignoreCase = true)
    }
    val selectedPreset = selectedPresetId?.let { dirState.preset(it) }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val isWide = maxWidth >= 700.dp
        if (isWide) {
            LaunchedEffect(filtered.map { it.id }, selectedPresetId == null) {
                if (selectedPresetId == null && filtered.isNotEmpty()) {
                    selectedPresetId = filtered.first().id
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Row(Modifier.fillMaxSize()) {
                PresetListColumn(
                    agentDirectory = agentDirectory,
                    query = query,
                    onQueryChange = { query = it },
                    presets = filtered,
                    totalCount = dirState.presets.size,
                    selectedPresetId = if (isWide) selectedPresetId else null,
                    onSelectPreset = { id -> selectedPresetId = id },
                    onCreateWithPreset = { presetId ->
                        createInitialPreset = presetId
                        showCreate = true
                    },
                    onReload = {
                        scope.launch {
                            try {
                                agentDirectory.loadPresets(force = true)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // Store publishes errorMessage.
                            }
                        }
                    },
                    modifier = if (isWide) Modifier.width(360.dp).fillMaxHeight() else Modifier.fillMaxSize(),
                )
                if (isWide) {
                    VerticalRule(Modifier.fillMaxHeight())
                    if (selectedPreset != null) {
                        PresetDetailContent(
                            agentDirectory = agentDirectory,
                            presetId = selectedPreset.id,
                            onOpenSession = onOpenSession,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            squads = squads,
                            onOpenMember = onOpenMember,
                            onClose = null,
                            closeShowsBackArrow = false,
                        )
                    } else {
                        PresetPlaceholderDetail(
                            onCreate = {
                                createInitialPreset = null
                                showCreate = true
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
        if (!isWide && selectedPreset != null) {
            PresetDetailContent(
                agentDirectory = agentDirectory,
                presetId = selectedPreset.id,
                onOpenSession = onOpenSession,
                modifier = Modifier.fillMaxSize(),
                squads = squads,
                onOpenMember = onOpenMember,
                onClose = { selectedPresetId = null },
                closeShowsBackArrow = true,
            )
        }
    }

    BackHandler(enabled = backEnabled && selectedPreset != null) {
        selectedPresetId = null
    }

    if (showCreate) {
        CreateSessionSheet(
            agentDirectory = agentDirectory,
            initialPresetId = createInitialPreset,
            onDismiss = { showCreate = false },
            onOpenSession = onOpenSession,
        )
    }
}

@Composable
private fun PresetPlaceholderDetail(
    onCreate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyStateWithAction(
            title = stringResource(R.string.orch_select_agent_preset),
            detail = stringResource(R.string.orch_select_agent_preset_detail),
            actionLabel = stringResource(R.string.orch_new_session),
            onAction = onCreate,
        )
    }
}

@Composable
private fun PresetListColumn(
    agentDirectory: AgentDirectoryStore,
    query: String,
    onQueryChange: (String) -> Unit,
    presets: List<AgentPreset>,
    totalCount: Int,
    selectedPresetId: String?,
    onSelectPreset: (String) -> Unit,
    onCreateWithPreset: (String?) -> Unit,
    onReload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dirState by agentDirectory.state.collectAsState()
    Column(modifier = modifier) {
        if (totalCount > 8 || query.isNotEmpty()) {
            SearchField(query, onQueryChange, stringResource(R.string.orch_search_presets), stringResource(R.string.orch_clear_search), Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp))
        }
        if (totalCount > 0) GroupLabel(stringResource(R.string.orch_presets_count_summary, totalCount, dirState.usablePresets.size), Modifier.padding(horizontal = 20.dp))
        dirState.errorMessage?.let { error ->
            HostErrorBanner(
                text = error,
                hostCode = dirState.lastHostFailure?.code,
                onDismiss = { agentDirectory.clearError() },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        when {
            dirState.waitingForHost && dirState.roster == null -> {
                Text(stringResource(R.string.session_empty_not_connected_title), modifier = Modifier.padding(20.dp))
            }
            dirState.loading && dirState.roster == null -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    Text(stringResource(R.string.orch_reading_presets_list), style = MaterialTheme.typography.bodyMedium)
                }
            }
            presets.isEmpty() && totalCount == 0 && dirState.errorMessage == null -> {
                EmptyStateWithAction(
                    title = stringResource(if (!agentDirectory.isCapable) R.string.orch_no_presets_channel_title else R.string.orch_no_presets_in_roster),
                    detail = if (!agentDirectory.isCapable) {
                        stringResource(R.string.orch_no_presets_channel_detail, ProtocolV1.Capability.AGENTS)
                    } else {
                        stringResource(R.string.orch_preset_registry_empty_detail)
                    },
                    actionLabel = stringResource(R.string.orch_reload_presets),
                    onAction = onReload,
                )
            }
            presets.isEmpty() -> {
                EmptyStateWithAction(
                    title = stringResource(R.string.orch_no_matching_presets),
                    detail = stringResource(R.string.orch_no_matching_presets_detail, query),
                    actionLabel = stringResource(R.string.orch_clear_search),
                    onAction = { onQueryChange("") },
                )
            }
            else -> {
                RefreshableBox({ agentDirectory.loadPresets(force = true) }, Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                        itemsIndexed(presets, key = { _, preset -> preset.id }) { index, preset ->
                            AgentPresetRow(
                                preset = preset,
                                selected = preset.id == selectedPresetId,
                                first = index == 0,
                                last = index == presets.lastIndex,
                                onOpen = { onSelectPreset(preset.id) },
                                onCreate = { onCreateWithPreset(preset.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentPresetRow(preset: AgentPreset, selected: Boolean, first: Boolean, last: Boolean, onOpen: () -> Unit, onCreate: () -> Unit) {
    val colors = WhaleTheme.colors
    Surface(onClick = onOpen, modifier = Modifier.fillMaxWidth(), shape = groupedShape(first, last), color = if (selected) colors.accentSoft else colors.card) {
        Column {
            if (!first) RowDivider(66.dp)
            Row(Modifier.padding(start = 16.dp, end = 10.dp, top = 13.dp, bottom = 13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                IconTile(WhaleIcons.Agent, hue = if (preset.isUsable) null else colors.danger)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(preset.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (preset.isDefault) MetaTag(stringResource(R.string.orch_default), emphasized = true)
                        if (!preset.isUsable) StatusPill(stringResource(R.string.orch_broken), colors.danger)
                    }
                    val detail = if (preset.isUsable) preset.description else preset.broken
                    if (!detail.isNullOrBlank()) Text(
                        detail, style = MaterialTheme.typography.bodySmall, color = if (preset.isUsable) colors.textMuted else colors.danger,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    if (preset.id != preset.title) Text(preset.id, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = colors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (preset.isUsable) IconAction(WhaleIcons.Compose, stringResource(R.string.orch_new_session_with, preset.title), onCreate, tint = colors.accent, iconSize = 19.dp)
            }
        }
    }
}

@Composable
internal fun PresetDetailContent(
    agentDirectory: AgentDirectoryStore,
    presetId: String,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    squads: List<Squad> = emptyList(),
    onOpenMember: ((String, String) -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    closeShowsBackArrow: Boolean = true,
) {
    val dirState by agentDirectory.state.collectAsState()
    val preset = dirState.preset(presetId)
    var showCreate by remember(presetId) { mutableStateOf(false) }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            DetailTopBar(
                title = preset?.title ?: presetId,
                onClose = onClose,
                closeShowsBackArrow = closeShowsBackArrow,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                dirState.errorMessage?.let { error ->
                    HostErrorBanner(
                        text = error,
                        hostCode = dirState.lastHostFailure?.code,
                        onDismiss = { agentDirectory.clearError() },
                    )
                }
                if (preset == null) {
                    EmptyStateWithAction(
                        title = stringResource(R.string.orch_preset_not_in_roster),
                        detail = stringResource(R.string.orch_preset_not_in_roster_detail, presetId),
                    )
                } else {
                    SectionCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (preset.isDefault) StatusPill(stringResource(R.string.orch_default_preset), WhaleTheme.colors.success)
                                if (preset.isUsable) {
                                    StatusPill(stringResource(R.string.orch_usable), WhaleTheme.colors.success)
                                } else {
                                    StatusPill(stringResource(R.string.orch_broken), MaterialTheme.colorScheme.error)
                                }
                            }
                            KeyValueRow(stringResource(R.string.orch_preset_id), preset.id, monospaceValue = true)
                            preset.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                Text(stringResource(R.string.orch_about), style = MaterialTheme.typography.labelLarge)
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            preset.broken?.takeIf { it.isNotBlank() }?.let { broken ->
                                HostErrorBanner(text = broken)
                            }
                        }
                    }
                    PrimaryButton(
                        onClick = { showCreate = true },
                        enabled = preset.isUsable,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(WhaleIcons.Compose, contentDescription = null, modifier = Modifier.size(17.dp))
                        Text(stringResource(R.string.orch_new_session_with, preset.title), modifier = Modifier.padding(start = 8.dp))
                    }
                    if (!preset.isUsable) {
                        Text(
                            text = stringResource(R.string.orch_broken_preset_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (squads.isNotEmpty()) {
                        val matchingMembers = squads.flatMap { squad ->
                            squad.members.filter { it.preset == preset.id }.map { member -> squad.id to member }
                        }
                        SectionHeaderRow(title = stringResource(R.string.orch_squad_members_using_preset, matchingMembers.size))
                        if (matchingMembers.isEmpty()) {
                            Text(
                                text = stringResource(R.string.orch_no_member_binds_preset, preset.id),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            matchingMembers.forEach { (sid, member) ->
                                val openMember = onOpenMember
                                SectionCard {
                                    Row(
                                        modifier = Modifier.padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = member.title,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = squads.firstOrNull { it.id == sid }?.title ?: sid,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (openMember != null) {
                                            QuietButton(onClick = { openMember(sid, member.id) }) {
                                                Text(stringResource(R.string.orch_open))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreate && preset != null) {
        CreateSessionSheet(
            agentDirectory = agentDirectory,
            initialPresetId = preset.id,
            onDismiss = { showCreate = false },
            onOpenSession = onOpenSession,
        )
    }
}

@Composable
internal fun CreateSessionSheet(
    agentDirectory: AgentDirectoryStore,
    initialPresetId: String?,
    onDismiss: () -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dirState by agentDirectory.state.collectAsState()
    val scope = rememberCoroutineScope()
    var presetId by remember { mutableStateOf(initialPresetId ?: dirState.selection()) }
    var didSeed by remember { mutableStateOf(initialPresetId != null || dirState.roster != null) }
    var targetKind by remember { mutableStateOf(SessionTargetKind.DEFAULT) }
    var cwdText by remember { mutableStateOf("") }
    var workspaceText by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var createError by remember { mutableStateOf<String?>(null) }
    var createCode by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(agentDirectory) {
        try {
            agentDirectory.loadPresets()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Store publishes errorMessage.
        }
    }
    LaunchedEffect(dirState.roster, didSeed) {
        if (!didSeed && dirState.roster != null) {
            presetId = dirState.selection()
            didSeed = true
        }
    }

    val targetReady = when (targetKind) {
        SessionTargetKind.DEFAULT -> true
        SessionTargetKind.CWD -> cwdText.trim().isNotEmpty()
        SessionTargetKind.WORKSPACE -> workspaceText.trim().isNotEmpty()
    }
    val isCreating = creating || dirState.creating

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
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.orch_new_session),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.orch_new_session_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            createError?.let { reason ->
                HostErrorBanner(
                    text = reason,
                    hostCode = createCode,
                    onDismiss = {
                        createError = null
                        createCode = null
                    },
                )
            }

            SectionCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = stringResource(R.string.orch_target_directory),
                        trailing = {
                            if (dirState.loading) BusyLabel(stringResource(R.string.orch_reading_presets))
                        },
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SessionTargetKind.values().forEach { kind ->
                            FilterPill(
                                selected = targetKind == kind,
                                onClick = { targetKind = kind },
                                enabled = !isCreating,
                                label = { Text(sessionTargetKindLabel(kind)) },
                            )
                        }
                    }
                    when (targetKind) {
                        SessionTargetKind.DEFAULT -> Text(
                            text = stringResource(R.string.orch_target_default_detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SessionTargetKind.CWD -> WhaleTextField(
                            value = cwdText,
                            onValueChange = { cwdText = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !isCreating,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orch_cwd_label)) },
                            placeholder = { Text("/home/zcl/code/project") },
                            supportingText = { Text(stringResource(R.string.orch_cwd_support)) },
                        )
                        SessionTargetKind.WORKSPACE -> WhaleTextField(
                            value = workspaceText,
                            onValueChange = { workspaceText = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !isCreating,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orch_workspace_id)) },
                            supportingText = { Text(stringResource(R.string.orch_workspace_support)) },
                        )
                    }
                }
            }

            SectionCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionHeaderRow(
                        title = stringResource(R.string.orch_agent_preset),
                        trailing = {
                            QuietButton(
                                onClick = {
                                    scope.launch {
                                        try {
                                            agentDirectory.loadPresets(force = true)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            // Store publishes errorMessage.
                                        }
                                    }
                                },
                                enabled = !dirState.loading,
                            ) {
                                Text(stringResource(if (dirState.loading) R.string.orch_loading else R.string.orch_reload))
                            }
                        },
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = presetId == null,
                                enabled = !isCreating,
                                role = Role.RadioButton,
                                onClick = {
                                    presetId = null
                                    didSeed = true
                                },
                            )
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RadioButton(
                            selected = presetId == null,
                            onClick = null,
                            enabled = !isCreating,
                        )
                        Column {
                            Text(stringResource(R.string.orch_host_default_preset), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = stringResource(R.string.orch_host_default_preset_detail),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    dirState.presets.forEach { preset ->
                        val selectablePreset = preset.isUsable && !isCreating
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = presetId == preset.id,
                                    enabled = selectablePreset,
                                    role = Role.RadioButton,
                                    onClick = {
                                        presetId = if (presetId == preset.id) null else preset.id
                                        didSeed = true
                                    },
                                )
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(
                                selected = presetId == preset.id,
                                onClick = null,
                                enabled = selectablePreset,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = preset.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (preset.isUsable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (preset.isDefault) MetaTag(stringResource(R.string.orch_default), emphasized = true)
                                }
                                Text(
                                    text = preset.id,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val detail = if (preset.isUsable) preset.description else preset.broken
                                if (!detail.isNullOrBlank()) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (preset.isUsable) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                    if (dirState.waitingForHost) {
                        Text(stringResource(R.string.session_empty_not_connected_title))
                    } else if (dirState.presets.isEmpty() && !dirState.loading) {
                        Text(
                            text = dirState.errorMessage
                                ?: stringResource(R.string.orch_preset_roster_unreadable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = presetId?.let { stringResource(R.string.orch_preset_picked_hint, it) }
                            ?: stringResource(R.string.orch_no_preset_picked_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            PrimaryButton(
                onClick = {
                    if (isCreating || !targetReady) return@PrimaryButton
                    scope.launch {
                        creating = true
                        createError = null
                        createCode = null
                        try {
                            val workspaceId = if (targetKind == SessionTargetKind.WORKSPACE) {
                                workspaceText.trim().takeIf { it.isNotEmpty() }
                            } else {
                                null
                            }
                            val cwd = if (targetKind == SessionTargetKind.CWD) {
                                cwdText.trim().takeIf { it.isNotEmpty() }
                            } else {
                                null
                            }
                            when (
                                val outcome = agentDirectory.createSession(
                                    workspaceId = workspaceId,
                                    cwd = cwd,
                                    presetId = presetId,
                                )
                            ) {
                                is SessionCreateOutcome.Created -> {
                                    onDismiss()
                                    onOpenSession(outcome.sessionId)
                                }
                                is SessionCreateOutcome.NotCreated -> {
                                    createError = outcome.reason
                                    createCode = outcome.hostFailure?.code
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            createError = error.message ?: error.javaClass.simpleName
                            createCode = null
                        } finally {
                            creating = false
                        }
                    }
                },
                enabled = !isCreating && targetReady && !dirState.waitingForHost && agentDirectory.isCapable,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (isCreating) R.string.orch_creating_session else R.string.orch_create_session))
            }
        }
    }
}

@Composable
private fun sessionTargetKindLabel(kind: SessionTargetKind): String = when (kind) {
    SessionTargetKind.DEFAULT -> stringResource(R.string.orch_target_host_default)
    SessionTargetKind.CWD -> stringResource(R.string.orch_target_cwd)
    SessionTargetKind.WORKSPACE -> stringResource(R.string.orch_target_workspace)
}
