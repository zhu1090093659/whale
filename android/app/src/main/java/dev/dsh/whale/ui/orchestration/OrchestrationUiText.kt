package dev.dsh.whale.ui.orchestration

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardCronExpression
import dev.dsh.whale.orchestration.BoardExecution
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardSchedule
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardWeekday
import dev.dsh.whale.orchestration.OrchestrationText

// Keep wire/domain values stable; only the Compose label follows the phone locale.
@Composable
internal fun boardColumnLabel(column: BoardColumn): String = stringResource(when (column) {
    BoardColumn.BACKLOG -> R.string.orch_column_backlog
    BoardColumn.TODO -> R.string.orch_column_todo
    BoardColumn.RUNNING -> R.string.orch_running
    BoardColumn.DONE -> R.string.orch_done
    BoardColumn.FAILED -> R.string.orch_failed
})

@Composable
internal fun boardPermissionLabel(id: String): String = when (id) {
    "read-only", "Read only" -> stringResource(R.string.orch_permission_read_only)
    "workspace-write", "Workspace write" -> stringResource(R.string.orch_permission_workspace_write)
    "danger-full-access", "Full access" -> stringResource(R.string.orch_permission_full_access)
    else -> id
}

@Composable
internal fun boardScheduleStateText(schedule: BoardSchedule): String = when (scheduleStateKind(schedule)) {
    ScheduleStateKind.ENDED -> stringResource(R.string.orch_schedule_state_ended, schedule.endedReason.orEmpty())
    ScheduleStateKind.EXHAUSTED -> stringResource(R.string.orch_schedule_state_exhausted)
    ScheduleStateKind.OFF -> stringResource(R.string.orch_schedule_state_off)
    ScheduleStateKind.ON -> stringResource(R.string.orch_schedule_state_on)
}

@Composable
internal fun boardScheduleBudgetText(schedule: BoardSchedule): String {
    val budget = schedule.runBudget
    return if (budget == null) stringResource(R.string.orch_schedule_runs_so_far, schedule.runCount)
    else stringResource(R.string.orch_schedule_run_budget, schedule.runCount, budget)
}

@Composable
internal fun boardWeekdayLabel(day: BoardWeekday): String = stringResource(when (day) {
    BoardWeekday.SUNDAY -> R.string.orch_weekday_sunday
    BoardWeekday.MONDAY -> R.string.orch_weekday_monday
    BoardWeekday.TUESDAY -> R.string.orch_weekday_tuesday
    BoardWeekday.WEDNESDAY -> R.string.orch_weekday_wednesday
    BoardWeekday.THURSDAY -> R.string.orch_weekday_thursday
    BoardWeekday.FRIDAY -> R.string.orch_weekday_friday
    BoardWeekday.SATURDAY -> R.string.orch_weekday_saturday
})

@Composable
internal fun boardScheduleSummaryText(schedule: BoardSchedule): String {
    val summary = remember(schedule) { BoardCronExpression.summary(schedule) }
    return when (summary) {
        is BoardCronExpression.Summary.Once -> stringResource(
            R.string.orch_schedule_once,
            summary.at?.let(BoardCronExpression::formatClockInstant) ?: stringResource(R.string.orch_schedule_unreadable_instant),
        )
        is BoardCronExpression.Summary.Daily -> stringResource(
            R.string.orch_schedule_every_day_at,
            String.format(java.util.Locale.ROOT, "%02d:%02d", summary.hour, summary.minute),
        )
        is BoardCronExpression.Summary.Weekly -> stringResource(
            R.string.orch_schedule_every_weekday_at,
            boardWeekdayLabel(summary.weekday),
            String.format(java.util.Locale.ROOT, "%02d:%02d", summary.hour, summary.minute),
        )
        is BoardCronExpression.Summary.Custom -> stringResource(R.string.orch_schedule_cron, summary.cron ?: stringResource(R.string.orch_unknown_lower))
    }
}

@Composable
internal fun boardLaunchLabel(task: BoardTask): String =
    stringResource(if (BoardRules.launchTitle(task) == OrchestrationText.ACTION_RERUN) R.string.orch_rerun else R.string.orch_run)

@Composable
internal fun executionResultLabel(execution: BoardExecution): String = when {
    execution.isOpen -> stringResource(R.string.orch_running)
    else -> when (execution.result?.lowercase()) {
        null -> stringResource(R.string.orch_settled)
        "succeeded", "done" -> stringResource(R.string.orch_succeeded)
        "failed", "error" -> stringResource(R.string.orch_failed)
        "cancelled", "canceled" -> stringResource(R.string.orch_canceled)
        else -> execution.result
    }
}
