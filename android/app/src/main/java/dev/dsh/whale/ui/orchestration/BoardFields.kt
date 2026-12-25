@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardCronExpression
import dev.dsh.whale.orchestration.BoardEffortOption
import dev.dsh.whale.orchestration.BoardModelCatalog
import dev.dsh.whale.orchestration.BoardModelOption
import dev.dsh.whale.orchestration.BoardPermissionChoice
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardSchedule
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardWeekday
import dev.dsh.whale.ui.components.StatusPill
import java.util.Calendar

@Composable
internal fun SelectableValueRow(
    title: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitle: String? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.55f else 0.3f),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(
                imageVector = Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun PermissionSelectField(
    current: String?,
    choices: List<BoardPermissionChoice>,
    sessionDefault: String?,
    enabled: Boolean,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.orch_permission),
) {
    var showPicker by remember { mutableStateOf(false) }
    val boardDefaultLabel = stringResource(R.string.orch_board_default)
    val currentLabel = if (current.isNullOrEmpty()) {
        sessionDefault?.let { stringResource(R.string.orch_board_default_with_value, boardPermissionLabel(it)) }
            ?: boardDefaultLabel
    } else {
        boardPermissionLabel(current)
    }
    val capReason = choices.firstOrNull { it.id == current && !it.isSelectable }?.reason
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableValueRow(
            title = title,
            value = currentLabel,
            enabled = enabled,
            onClick = { showPicker = true },
            subtitle = capReason,
        )
        if (current.isNullOrEmpty() && !sessionDefault.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.orch_permission_follows_session_default, boardPermissionLabel(sessionDefault)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (showPicker) {
        val defaultSubtitle = sessionDefault?.let {
            stringResource(R.string.orch_session_default_is, boardPermissionLabel(it), it)
        } ?: stringResource(R.string.orch_uses_session_default_permission)
        val options = ArrayList<UiPickerOption>()
        options.add(
            UiPickerOption(
                id = "",
                title = stringResource(R.string.orch_board_default),
                subtitle = defaultSubtitle,
                selected = current.isNullOrEmpty(),
            ),
        )
        choices.forEach { choice ->
            options.add(
                UiPickerOption(
                    id = choice.id,
                    title = choice.name,
                    subtitle = if (choice.isSelectable) choice.id else choice.reason,
                    enabled = choice.isSelectable,
                    selected = choice.id == current,
                    isWarning = !choice.isSelectable && choice.reason != null,
                ),
            )
        }
        OptionPickerSheet(
            title = title,
            groups = listOf(UiPickerGroup(title = null, options = options)),
            onDismiss = { showPicker = false },
            onPick = { picked -> onPick(picked.takeIf { it.isNotEmpty() }) },
            footer = sessionDefault?.let {
                stringResource(R.string.orch_permission_footer_with_default, boardPermissionLabel(it), it)
            } ?: stringResource(R.string.orch_permission_footer_no_default),
        )
    }
}

@Composable
internal fun ModelSelectField(
    qualifiedModel: String?,
    catalog: BoardModelCatalog?,
    modelOptions: List<BoardModelOption>,
    loadingOptions: Boolean,
    enabled: Boolean,
    onReloadCatalog: () -> Unit,
    onPick: (BoardModelOption?) -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(R.string.orch_model),
) {
    var showPicker by remember { mutableStateOf(false) }
    val label = if (qualifiedModel.isNullOrBlank()) stringResource(R.string.orch_board_default) else modelDisplayLabel(modelOptions, qualifiedModel)
    val isOutsideCatalog = !qualifiedModel.isNullOrBlank() && !BoardRules.isCatalogModel(catalog, qualifiedModel)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableValueRow(
            title = title,
            value = label,
            enabled = enabled,
            onClick = { showPicker = true },
            subtitle = if (isOutsideCatalog) {
                stringResource(R.string.orch_model_not_in_catalog)
            } else if (qualifiedModel.isNullOrBlank()) {
                catalog?.defaultRoute?.let { stringResource(R.string.orch_host_default_route, it.qualifiedModel) } ?: stringResource(R.string.orch_follows_board_default_model)
            } else {
                qualifiedModel
            },
        )
        if (isOutsideCatalog) {
            Text(
                text = stringResource(R.string.orch_only_catalog_models),
                style = MaterialTheme.typography.bodySmall,
                color = warningColor(),
            )
        }
    }
    if (showPicker) {
        val groups = ArrayList<UiPickerGroup>()
        groups.add(
            UiPickerGroup(
                title = null,
                options = listOf(
                    UiPickerOption(
                        id = "",
                        title = stringResource(R.string.orch_board_default),
                        subtitle = catalog?.defaultRoute?.let { stringResource(R.string.orch_host_default_route, it.qualifiedModel) }
                            ?: stringResource(R.string.orch_clears_model_pin),
                        selected = qualifiedModel.isNullOrBlank(),
                    ),
                ),
            ),
        )
        modelOptions.groupBy { it.provider to it.providerName }.forEach { (key, list) ->
            groups.add(
                UiPickerGroup(
                    title = key.second,
                    options = list.map { option ->
                        val effortSummary = if (option.efforts.isNotEmpty()) {
                            stringResource(R.string.orch_efforts_summary, option.efforts.joinToString(", ") { it.name })
                        } else {
                            null
                        }
                        UiPickerOption(
                            id = option.id,
                            title = option.name,
                            subtitle = listOfNotNull(option.model, effortSummary).joinToString("\n"),
                            selected = option.id == qualifiedModel,
                        )
                    },
                ),
            )
        }
        OptionPickerSheet(
            title = title,
            groups = groups,
            onDismiss = { showPicker = false },
            onPick = { pickedId ->
                onPick(modelOptions.firstOrNull { it.id == pickedId })
            },
            footer = stringResource(R.string.orch_model_picker_footer),
            emptyMessage = if (modelOptions.isEmpty()) {
                stringResource(R.string.orch_model_catalog_empty)
            } else {
                null
            },
            onReload = onReloadCatalog,
            reloading = loadingOptions,
        )
    }
}

@Composable
internal fun EffortSelectField(
    qualifiedModel: String?,
    currentEffort: String?,
    boardState: BoardState,
    enabled: Boolean,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPicker by remember { mutableStateOf(false) }
    val pair = qualifiedModel?.let { BoardRules.resolveCatalogPair(boardState.catalog, it) }
    val options: List<BoardEffortOption> = pair?.let { boardState.effortOptions(it.first, it.second) }.orEmpty()
    val hasModel = !qualifiedModel.isNullOrBlank() && pair != null
    val effortTitle = currentEffort?.takeIf { it.isNotEmpty() }?.let { id ->
        options.firstOrNull { it.id == id }?.name ?: id
    } ?: stringResource(R.string.orch_model_default)
    val missingEffort = !currentEffort.isNullOrEmpty() && options.none { it.id == currentEffort }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectableValueRow(
            title = stringResource(R.string.orch_reasoning_effort),
            value = effortTitle,
            enabled = enabled && hasModel,
            onClick = { if (hasModel) showPicker = true },
            subtitle = when {
                qualifiedModel.isNullOrBlank() -> stringResource(R.string.orch_effort_no_model)
                !hasModel -> stringResource(R.string.orch_effort_model_missing)
                options.isEmpty() -> stringResource(R.string.orch_effort_single_level)
                missingEffort -> stringResource(R.string.orch_effort_not_in_ladder, currentEffort.orEmpty())
                else -> currentEffort
            },
        )
        if (missingEffort && hasModel) {
            Text(
                text = stringResource(R.string.orch_effort_ids_hint),
                style = MaterialTheme.typography.bodySmall,
                color = warningColor(),
            )
        }
    }
    if (showPicker && hasModel && pair != null) {
        val defaultEffort = boardState.catalog?.defaultEffort(pair.first, pair.second)
        val pickerOptions = ArrayList<UiPickerOption>()
        pickerOptions.add(
            UiPickerOption(
                id = "",
                title = stringResource(R.string.orch_model_default),
                subtitle = defaultEffort?.let { stringResource(R.string.orch_model_default_effort, it) } ?: stringResource(R.string.orch_let_model_default_effort),
                selected = currentEffort.isNullOrEmpty(),
            ),
        )
        options.forEach { option ->
            pickerOptions.add(
                UiPickerOption(
                    id = option.id,
                    title = option.name,
                    subtitle = option.id,
                    selected = option.id == currentEffort,
                ),
            )
        }
        OptionPickerSheet(
            title = stringResource(R.string.orch_reasoning_effort),
            groups = listOf(UiPickerGroup(title = null, options = pickerOptions)),
            onDismiss = { showPicker = false },
            onPick = { picked -> onPick(picked.takeIf { it.isNotEmpty() }) },
            footer = stringResource(R.string.orch_effort_picker_footer),
        )
    }
}

@Composable
internal fun ExecutionTogglesBlock(
    reuseSession: Boolean,
    teamRun: Boolean,
    goalRun: Boolean,
    skipVerification: Boolean?,
    teamRunAvailable: Boolean?,
    goalRunEnabled: Boolean?,
    enabled: Boolean,
    onReuseChange: (Boolean) -> Unit,
    onTeamRunChange: (Boolean) -> Unit,
    onGoalRunChange: (Boolean) -> Unit,
    onSkipVerificationChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        AppSwitchRow(
            title = stringResource(R.string.orch_reuse_session),
            checked = reuseSession,
            onCheckedChange = onReuseChange,
            enabled = enabled,
        )
        AppSwitchRow(
            title = stringResource(R.string.orch_run_as_team),
            checked = teamRun,
            onCheckedChange = onTeamRunChange,
            enabled = enabled && teamRunAvailable == true,
            subtitle = if (teamRunAvailable != true) {
                stringResource(R.string.orch_no_agent_teams)
            } else {
                null
            },
        )
        AppSwitchRow(
            title = stringResource(R.string.orch_goal_run),
            checked = goalRun,
            onCheckedChange = onGoalRunChange,
            enabled = enabled && goalRunEnabled != false,
            subtitle = if (goalRunEnabled == false) {
                stringResource(R.string.orch_goal_mode_off)
            } else {
                null
            },
        )
        AppSwitchRow(
            title = stringResource(R.string.orch_skip_verification),
            checked = skipVerification == true,
            onCheckedChange = onSkipVerificationChange,
            enabled = enabled,
            subtitle = stringResource(R.string.orch_skip_verification_hint),
        )
    }
}

@Composable
internal fun TagPickerField(
    candidates: List<String>,
    selectedNames: Set<String>,
    enabled: Boolean,
    onChange: (Set<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var newLabel by remember { mutableStateOf("") }
    val allNames = (candidates + selectedNames).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        .sortedWith(String.CASE_INSENSITIVE_ORDER)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (allNames.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                allNames.forEach { name ->
                    FilterChip(
                        selected = name in selectedNames,
                        enabled = enabled,
                        onClick = {
                            val next = if (name in selectedNames) selectedNames - name else selectedNames + name
                            onChange(next)
                        },
                        label = { Text(name) },
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = newLabel,
                onValueChange = { newLabel = it },
                modifier = Modifier.weight(1f),
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.orch_new_label)) },
                placeholder = { Text(stringResource(R.string.orch_label_name)) },
            )
            OutlinedButton(
                onClick = {
                    val trimmed = newLabel.trim()
                    if (trimmed.isNotEmpty()) {
                        onChange(selectedNames + trimmed)
                        newLabel = ""
                    }
                },
                enabled = enabled && newLabel.trim().isNotEmpty(),
            ) {
                Text(stringResource(R.string.orch_add))
            }
        }
    }
}

@Composable
internal fun ScheduleSummaryBlock(
    schedule: BoardSchedule,
    hostTimeZone: String?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val stateColor = when (scheduleStateKind(schedule)) {
                ScheduleStateKind.ON -> okColor()
                ScheduleStateKind.OFF, ScheduleStateKind.ENDED, ScheduleStateKind.EXHAUSTED -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            StatusPill(
                label = boardScheduleStateText(schedule),
                color = stateColor,
            )
            Text(
                text = boardScheduleSummaryText(schedule),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        }
        schedule.plannedAt?.let { planned ->
            KeyValueRow(stringResource(R.string.orch_next_run), formatBoardStamp(planned) ?: stringResource(R.string.orch_unknown))
        }
        KeyValueRow(stringResource(R.string.orch_runs_budget_label), boardScheduleBudgetText(schedule))
        if (!hostTimeZone.isNullOrBlank()) {
            KeyValueRow(stringResource(R.string.orch_host_zone), hostTimeZone, monospaceValue = true)
        }
        schedule.lastTriggeredAt?.let { last ->
            KeyValueRow(stringResource(R.string.orch_last_triggered), formatBoardStamp(last) ?: stringResource(R.string.orch_unknown))
        }
        schedule.skippedReason?.takeIf { it.isNotBlank() }?.let { skipped ->
            Text(
                text = stringResource(R.string.orch_last_skip, skipped),
                style = MaterialTheme.typography.bodySmall,
                color = warningColor(),
            )
        }
    }
}

internal class ScheduleDraftState(
    initial: BoardSchedule?,
    initialKind: ScheduleDraftKind = ScheduleDraftKind.DAILY,
) {
    private val initialSummary = initial?.let { BoardCronExpression.summary(it) }
    var kind: ScheduleDraftKind by mutableStateOf(
        when (initialSummary) {
            is BoardCronExpression.Summary.Once -> ScheduleDraftKind.ONCE
            is BoardCronExpression.Summary.Daily -> ScheduleDraftKind.DAILY
            is BoardCronExpression.Summary.Weekly -> ScheduleDraftKind.WEEKLY
            is BoardCronExpression.Summary.Custom -> if (initial != null) ScheduleDraftKind.CRON else initialKind
            null -> initialKind
        },
    )
    var hour: Int by mutableIntStateOf(
        (initialSummary as? BoardCronExpression.Summary.Daily)?.hour
            ?: (initialSummary as? BoardCronExpression.Summary.Weekly)?.hour
            ?: 9,
    )
    var minute: Int by mutableIntStateOf(
        (initialSummary as? BoardCronExpression.Summary.Daily)?.minute
            ?: (initialSummary as? BoardCronExpression.Summary.Weekly)?.minute
            ?: 0,
    )
    var weekday: BoardWeekday by mutableStateOf(
        (initialSummary as? BoardCronExpression.Summary.Weekly)?.weekday ?: BoardWeekday.MONDAY,
    )
    var onceAtMillis: Long by mutableLongStateOf(
        initial?.at ?: (System.currentTimeMillis() + 3_600_000L),
    )
    var cronText: String by mutableStateOf(initial?.cron.orEmpty())
    var maxRunsText: String by mutableStateOf(initial?.maxRuns?.toString().orEmpty())
    var timeZoneText: String by mutableStateOf(initial?.timeZone.orEmpty())
    var enabled: Boolean by mutableStateOf(initial?.enabled ?: true)

    fun toResult(enabledOverride: Boolean? = null): ScheduleDraftResult = buildScheduleDraftPatch(
        kind = kind,
        hour = hour,
        minute = minute,
        weekday = weekday,
        onceAtMillis = onceAtMillis,
        cronText = cronText,
        maxRunsText = maxRunsText,
        timeZoneText = timeZoneText,
        enabled = enabledOverride ?: enabled,
    )
}

@Composable
internal fun ScheduleDraftFields(
    draft: ScheduleDraftState,
    hostTimeZone: String?,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showWeekdayPicker by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ScheduleDraftKind.values().forEach { kind ->
                FilterChip(
                    selected = draft.kind == kind,
                    onClick = { if (enabled) draft.kind = kind },
                    enabled = enabled,
                    label = { Text(scheduleDraftKindLabel(kind)) },
                )
            }
        }
        when (draft.kind) {
            ScheduleDraftKind.DAILY, ScheduleDraftKind.WEEKLY -> {
                OutlinedButton(
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, pickedHour, pickedMinute ->
                                draft.hour = pickedHour
                                draft.minute = pickedMinute
                            },
                            draft.hour,
                            draft.minute,
                            true,
                        ).show()
                    },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        Icons.Default.Schedule,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                    Text(formatBoardClock(draft.hour, draft.minute))
                }
            }
            ScheduleDraftKind.ONCE -> {
                OutlinedButton(
                    onClick = {
                        val cal = Calendar.getInstance().apply { timeInMillis = draft.onceAtMillis }
                        DatePickerDialog(
                            context,
                            { _, year, month, day ->
                                TimePickerDialog(
                                    context,
                                    { _, pickedHour, pickedMinute ->
                                        val picked = Calendar.getInstance().apply {
                                            set(Calendar.YEAR, year)
                                            set(Calendar.MONTH, month)
                                            set(Calendar.DAY_OF_MONTH, day)
                                            set(Calendar.HOUR_OF_DAY, pickedHour)
                                            set(Calendar.MINUTE, pickedMinute)
                                            set(Calendar.SECOND, 0)
                                            set(Calendar.MILLISECOND, 0)
                                        }
                                        draft.onceAtMillis = picked.timeInMillis
                                    },
                                    cal.get(Calendar.HOUR_OF_DAY),
                                    cal.get(Calendar.MINUTE),
                                    true,
                                ).show()
                            },
                            cal.get(Calendar.YEAR),
                            cal.get(Calendar.MONTH),
                            cal.get(Calendar.DAY_OF_MONTH),
                        ).show()
                    },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(formatBoardStamp(draft.onceAtMillis) ?: stringResource(R.string.orch_pick_date_time))
                }
            }
            ScheduleDraftKind.CRON -> {
                val normalized = normalizeCronInput(draft.cronText)
                val cronValid = BoardCronExpression.isValid(normalized)
                OutlinedTextField(
                    value = draft.cronText,
                    onValueChange = { draft.cronText = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = enabled,
                    singleLine = true,
                    isError = draft.cronText.isNotBlank() && !cronValid,
                    label = { Text(stringResource(R.string.orch_cron_expression)) },
                    placeholder = { Text("0 9 * * 1-5") },
                    supportingText = {
                        Text(
                            text = when {
                                draft.cronText.isBlank() -> stringResource(R.string.orch_cron_hint_empty)
                                cronValid -> stringResource(R.string.orch_cron_valid, normalized)
                                else -> stringResource(R.string.orch_cron_invalid)
                            },
                            color = if (draft.cronText.isNotBlank() && !cronValid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
        }
        if (draft.kind == ScheduleDraftKind.WEEKLY) {
            SelectableValueRow(
                title = stringResource(R.string.orch_day_of_week),
                value = draft.weekday.title,
                enabled = enabled,
                onClick = { showWeekdayPicker = true },
            )
        }
        if (draft.kind != ScheduleDraftKind.ONCE) {
            OutlinedTextField(
                value = draft.maxRunsText,
                onValueChange = { draft.maxRunsText = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.orch_run_limit_optional)) },
                placeholder = { Text(stringResource(R.string.orch_no_cap)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                supportingText = { Text(stringResource(R.string.orch_run_limit_support)) },
            )
        }
        OutlinedTextField(
            value = draft.timeZoneText,
            onValueChange = { draft.timeZoneText = it },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.orch_timezone_optional)) },
            placeholder = { Text(hostTimeZone?.takeIf { it.isNotBlank() } ?: stringResource(R.string.orch_host_clock)) },
            isError = !isValidTimeZoneOrBlank(draft.timeZoneText),
            supportingText = {
                Text(
                    text = if (isValidTimeZoneOrBlank(draft.timeZoneText)) {
                        stringResource(R.string.orch_timezone_support_valid)
                    } else {
                        stringResource(R.string.orch_timezone_unrecognized)
                    },
                    fontFamily = FontFamily.Default,
                    color = if (isValidTimeZoneOrBlank(draft.timeZoneText)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            },
        )
        AppSwitchRow(
            title = stringResource(R.string.orch_schedule_enabled),
            checked = draft.enabled,
            onCheckedChange = { draft.enabled = it },
            enabled = enabled,
        )
    }
    if (showWeekdayPicker) {
        OptionPickerSheet(
            title = stringResource(R.string.orch_day_of_week),
            groups = listOf(
                UiPickerGroup(
                    options = BoardWeekday.values().map { day ->
                        UiPickerOption(
                            id = day.rawValue.toString(),
                            title = day.title,
                            subtitle = stringResource(R.string.orch_cron_weekday, day.cronField),
                            selected = day == draft.weekday,
                        )
                    },
                ),
            ),
            onDismiss = { showWeekdayPicker = false },
            onPick = { picked ->
                BoardWeekday.fromRaw(picked.toIntOrNull() ?: -1)?.let { draft.weekday = it }
            },
        )
    }
}

@Composable
private fun scheduleDraftKindLabel(kind: ScheduleDraftKind): String = when (kind) {
    ScheduleDraftKind.DAILY -> stringResource(R.string.orch_schedule_kind_daily)
    ScheduleDraftKind.WEEKLY -> stringResource(R.string.orch_schedule_kind_weekly)
    ScheduleDraftKind.ONCE -> stringResource(R.string.orch_schedule_kind_once)
    ScheduleDraftKind.CRON -> stringResource(R.string.orch_schedule_kind_cron)
}
