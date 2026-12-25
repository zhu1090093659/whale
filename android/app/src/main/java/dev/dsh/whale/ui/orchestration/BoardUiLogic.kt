package dev.dsh.whale.ui.orchestration

import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardCronExpression
import dev.dsh.whale.orchestration.BoardModelOption
import dev.dsh.whale.orchestration.BoardSchedule
import dev.dsh.whale.orchestration.BoardSchedulePatch
import dev.dsh.whale.orchestration.BoardSchedulePreset
import dev.dsh.whale.orchestration.BoardScheduleRule
import dev.dsh.whale.orchestration.BoardTag
import dev.dsh.whale.orchestration.BoardTagUpdate
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardTaskPatch
import dev.dsh.whale.orchestration.BoardWeekday
import dev.dsh.whale.orchestration.OrchestrationText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.text.Regex

/** Pure UI mapping helpers for the orchestration screens (no Compose or Android imports). */
internal enum class ScheduleDraftKind(val label: String) {
    DAILY("Daily"),
    WEEKLY("Weekly"),
    ONCE("Once"),
    CRON("Cron"),
}

internal sealed interface ScheduleDraftResult {
    data class Valid(val patch: BoardSchedulePatch) : ScheduleDraftResult
    data class Invalid(val reason: String) : ScheduleDraftResult
}

internal fun normalizeCronInput(raw: String): String =
    raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

internal fun isValidTimeZoneOrBlank(raw: String): Boolean {
    val zone = raw.trim()
    if (zone.isEmpty()) return true
    return runCatching { ZoneId.of(zone) }.isSuccess
}

internal fun buildScheduleDraftPatch(
    kind: ScheduleDraftKind,
    hour: Int,
    minute: Int,
    weekday: BoardWeekday,
    onceAtMillis: Long,
    cronText: String,
    maxRunsText: String,
    timeZoneText: String,
    enabled: Boolean = true,
): ScheduleDraftResult {
    val maxRuns: Int? = if (maxRunsText.isBlank()) {
        null
    } else {
        val parsed = maxRunsText.trim().toIntOrNull()
            ?: return ScheduleDraftResult.Invalid("Run limit must be a whole number, or empty for no cap.")
        if (parsed <= 0) {
            return ScheduleDraftResult.Invalid("Run limit must be at least 1, or empty for no cap.")
        }
        parsed
    }
    val timeZone = timeZoneText.trim().takeIf { it.isNotEmpty() }
    if (!isValidTimeZoneOrBlank(timeZoneText)) {
        return ScheduleDraftResult.Invalid(
            "Time zone \"${timeZoneText.trim()}\" is not a recognized IANA zone id (for example Asia/Shanghai).",
        )
    }
    return when (kind) {
        ScheduleDraftKind.DAILY -> {
            val preset = BoardSchedulePreset.daily(hour, minute)
                ?: return ScheduleDraftResult.Invalid("Pick a time between 00:00 and 23:59.")
            ScheduleDraftResult.Valid(preset.patch(enabled = enabled, timeZone = timeZone, maxRuns = maxRuns))
        }
        ScheduleDraftKind.WEEKLY -> {
            val preset = BoardSchedulePreset.weekly(weekday, hour, minute)
                ?: return ScheduleDraftResult.Invalid("Pick a time between 00:00 and 23:59.")
            ScheduleDraftResult.Valid(preset.patch(enabled = enabled, timeZone = timeZone, maxRuns = maxRuns))
        }
        ScheduleDraftKind.ONCE -> {
            if (onceAtMillis <= 0L) {
                return ScheduleDraftResult.Invalid("Pick a date and time for the one-time run.")
            }
            ScheduleDraftResult.Valid(
                BoardSchedulePreset.once(onceAtMillis).patch(enabled = enabled, timeZone = timeZone),
            )
        }
        ScheduleDraftKind.CRON -> {
            val normalized = normalizeCronInput(cronText)
            if (!BoardCronExpression.isValid(normalized)) {
                return ScheduleDraftResult.Invalid(
                    "Cron must have 5 valid fields: minute hour day-of-month month day-of-week (for example \"0 9 * * 1-5\").",
                )
            }
            ScheduleDraftResult.Valid(
                BoardSchedulePatch(
                    enabled = enabled,
                    mode = "cron",
                    cron = normalized,
                    timeZone = timeZone,
                    maxRuns = maxRuns,
                ),
            )
        }
    }
}

internal fun scheduleRuleFromPatch(patch: BoardSchedulePatch): BoardScheduleRule = BoardScheduleRule(
    enabled = patch.enabled ?: true,
    mode = patch.mode,
    cron = patch.cron,
    at = patch.at,
    timeZone = patch.timeZone,
    maxRuns = patch.maxRuns,
)

internal fun buildTextUpdatePatch(
    task: BoardTask,
    titleDraft: String,
    promptDraft: String,
    descriptionDraft: String,
): BoardTaskPatch {
    val cleanTitle = titleDraft.trim()
    return BoardTaskPatch(
        title = cleanTitle.takeIf { it.isNotEmpty() && it != task.title },
        prompt = promptDraft.takeIf { it != task.prompt },
        description = descriptionDraft.takeIf { it != task.description },
    )
}

internal fun buildTagUpdate(existingTags: List<BoardTag>, selectedNames: Set<String>): BoardTagUpdate {
    val cleanNames = selectedNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    val currentNames = existingTags.map { it.name }.distinct().sorted()
    if (cleanNames == currentNames) return BoardTagUpdate.Unchanged
    if (cleanNames.isEmpty()) return BoardTagUpdate.Clear
    val byName = existingTags.associateBy { it.name }
    return BoardTagUpdate.Set(cleanNames.map { name -> byName[name] ?: BoardTag(name = name) })
}

internal fun modelDisplayLabel(modelOptions: List<BoardModelOption>, qualified: String?): String {
    if (qualified.isNullOrBlank()) return "Board default"
    val match = modelOptions.firstOrNull { it.id == qualified }
    if (match != null) return "${match.name} · ${match.providerName}"
    return qualified
}

internal fun formatBoardStamp(millis: Long?): String? {
    if (millis == null || millis <= 0L) return null
    return runCatching {
        val zoned = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
        zoned.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT))
    }.getOrNull()
}

internal fun formatBoardClock(hour: Int, minute: Int): String =
    String.format(Locale.ROOT, "%02d:%02d", hour, minute)

internal enum class ScheduleStateKind { ENDED, EXHAUSTED, OFF, ON }

internal fun scheduleStateKind(schedule: BoardSchedule): ScheduleStateKind = when {
    schedule.endedReason != null && schedule.endedAt != null -> ScheduleStateKind.ENDED
    schedule.isExhausted -> ScheduleStateKind.EXHAUSTED
    !schedule.enabled -> ScheduleStateKind.OFF
    else -> ScheduleStateKind.ON
}

internal fun scheduleStateText(schedule: BoardSchedule): String = when (scheduleStateKind(schedule)) {
    ScheduleStateKind.ENDED -> OrchestrationText.scheduleEnded(schedule.endedReason.orEmpty())
    ScheduleStateKind.EXHAUSTED -> OrchestrationText.SCHEDULE_EXHAUSTED
    ScheduleStateKind.OFF -> OrchestrationText.SCHEDULE_OFF
    ScheduleStateKind.ON -> OrchestrationText.SCHEDULE_ON
}

internal fun scheduleBudgetText(schedule: BoardSchedule): String {
    val budget = schedule.runBudget
    return if (budget == null) {
        OrchestrationText.scheduleRunsSoFar(schedule.runCount)
    } else {
        OrchestrationText.scheduleRunBudget(schedule.runCount, budget)
    }
}

/** Where the board opens: on work in flight, then on work to pick up, never on an empty first column. */
internal fun landingColumn(counts: Map<BoardColumn, Int>): BoardColumn =
    listOf(BoardColumn.RUNNING, BoardColumn.TODO, BoardColumn.FAILED, BoardColumn.BACKLOG, BoardColumn.DONE)
        .firstOrNull { (counts[it] ?: 0) > 0 } ?: BoardColumn.TODO
