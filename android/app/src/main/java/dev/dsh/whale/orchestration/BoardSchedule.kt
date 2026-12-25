package dev.dsh.whale.orchestration

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class BoardWeekday(val rawValue: Int, val title: String) {
    SUNDAY(0, OrchestrationText.WEEKDAY_SUNDAY),
    MONDAY(1, OrchestrationText.WEEKDAY_MONDAY),
    TUESDAY(2, OrchestrationText.WEEKDAY_TUESDAY),
    WEDNESDAY(3, OrchestrationText.WEEKDAY_WEDNESDAY),
    THURSDAY(4, OrchestrationText.WEEKDAY_THURSDAY),
    FRIDAY(5, OrchestrationText.WEEKDAY_FRIDAY),
    SATURDAY(6, OrchestrationText.WEEKDAY_SATURDAY),
    ;

    val cronField: String get() = rawValue.toString()

    companion object {
        fun fromRaw(raw: Int): BoardWeekday? = BoardWeekday.values().firstOrNull { it.rawValue == raw }
    }
}

data class BoardSchedulePreset private constructor(
    val weekday: BoardWeekday?,
    val hour: Int,
    val minute: Int,
    val at: Long?,
) {
    val isOnce: Boolean get() = at != null
    val mode: String get() = if (isOnce) "once" else "cron"

    val cron: String? get() {
        if (isOnce) return null
        val dayOfWeek = weekday?.cronField ?: "*"
        return "$minute $hour * * $dayOfWeek"
    }

    fun patch(enabled: Boolean = true, timeZone: String? = null, maxRuns: Int? = null): BoardSchedulePatch =
        BoardSchedulePatch(
            enabled = enabled,
            mode = mode,
            cron = cron,
            at = at,
            timeZone = timeZone,
            maxRuns = if (isOnce) null else maxRuns,
        )

    fun rule(enabled: Boolean = true, timeZone: String? = null, maxRuns: Int? = null): BoardScheduleRule =
        BoardScheduleRule(
            enabled = enabled,
            mode = mode,
            cron = cron,
            at = at,
            timeZone = timeZone,
            maxRuns = if (isOnce) null else maxRuns,
        )

    companion object {
        fun daily(hour: Int, minute: Int): BoardSchedulePreset? {
            if (!isClock(hour, minute)) return null
            return BoardSchedulePreset(null, hour, minute, null)
        }

        fun weekly(weekday: BoardWeekday, hour: Int, minute: Int): BoardSchedulePreset? {
            if (!isClock(hour, minute)) return null
            return BoardSchedulePreset(weekday, hour, minute, null)
        }

        fun once(atMilliseconds: Long): BoardSchedulePreset =
            BoardSchedulePreset(null, 0, 0, atMilliseconds)

        private fun isClock(hour: Int, minute: Int): Boolean = hour in 0..23 && minute in 0..59
    }
}

data class BoardSchedulePatch(
    val enabled: Boolean? = null,
    val mode: String? = null,
    val cron: String? = null,
    val at: Long? = null,
    val timeZone: String? = null,
    val maxRuns: Int? = null,
) {
    val isEmpty: Boolean
        get() = enabled == null && mode == null && cron == null &&
            at == null && timeZone == null && maxRuns == null

    fun toJson(): JsonObject = buildJsonObject {
        enabled?.let { put("enabled", it) }
        mode?.let { put("mode", it) }
        cron?.let { put("cron", it) }
        at?.let { put("at", it) }
        timeZone?.let { put("timeZone", it) }
        maxRuns?.let { put("maxRuns", it) }
    }

    val json: JsonObject get() = toJson()

    companion object {
        fun enabled(value: Boolean): BoardSchedulePatch = BoardSchedulePatch(enabled = value)
    }
}

data class BoardScheduleRule(
    val enabled: Boolean,
    val mode: String? = null,
    val cron: String? = null,
    val at: Long? = null,
    val timeZone: String? = null,
    val maxRuns: Int? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        mode?.let { put("mode", it) }
        cron?.let { put("cron", it) }
        at?.let { put("at", it) }
        timeZone?.let { put("timeZone", it) }
        maxRuns?.let { put("maxRuns", it) }
    }

    val json: JsonObject get() = toJson()
}

/**
 * Five-field cron (minute hour day-of-month month day-of-week). Supports *, numbers, lists,
 * ranges and steps; day-of-week 7 is accepted as Sunday per standard cron.
 */
data class BoardCronExpression(
    val minuteField: Set<Int>,
    val hourField: Set<Int>,
    val dayOfMonthField: Set<Int>,
    val monthField: Set<Int>,
    val daysOfWeek: Set<Int>,
    val raw: String,
) {

    val isFixedClockTime: Boolean
        get() = minuteField.size == 1 && hourField.size == 1 &&
            dayOfMonthField.size == 31 && monthField.size == 12

    val fixedMinute: Int? get() = minuteField.singleOrNull()
    val fixedHour: Int? get() = hourField.singleOrNull()
    val fixedWeekday: Int? get() = daysOfWeek.singleOrNull()

    sealed interface Summary {
        data class Once(val at: Long?) : Summary
        data class Daily(val hour: Int, val minute: Int) : Summary
        data class Weekly(val weekday: BoardWeekday, val hour: Int, val minute: Int) : Summary
        data class Custom(val cron: String?) : Summary

        val text: String
            get() = when (this) {
                is Once -> OrchestrationText.scheduleOnce(
                    at?.let { formatClockInstant(it) } ?: OrchestrationText.UNREADABLE_INSTANT,
                )
                is Daily -> OrchestrationText.scheduleEveryDayAt(String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute))
                is Weekly -> OrchestrationText.scheduleEveryWeekdayAt(
                    weekday.title,
                    String.format(java.util.Locale.ROOT, "%02d:%02d", hour, minute),
                )
                is Custom -> OrchestrationText.scheduleCron(cron ?: OrchestrationText.UNKNOWN_WORD)
            }
    }

    companion object {
        fun parse(cron: String): BoardCronExpression? {
            val fields = cron.trim().split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }
            if (fields.size != 5) return null
            val minuteSet = expand(fields[0], 0, 59) ?: return null
            val hourSet = expand(fields[1], 0, 23) ?: return null
            val domSet = expand(fields[2], 1, 31) ?: return null
            val monthSet = expand(fields[3], 1, 12) ?: return null
            val dowRaw = expand(fields[4], 0, 7) ?: return null
            val dowSet = dowRaw.map { if (it == 7) 0 else it }.toSet()
            if (minuteSet.isEmpty() || hourSet.isEmpty() || domSet.isEmpty() || monthSet.isEmpty() || dowSet.isEmpty()) return null
            return BoardCronExpression(
                minuteField = minuteSet,
                hourField = hourSet,
                dayOfMonthField = domSet,
                monthField = monthSet,
                daysOfWeek = dowSet,
                raw = fields.joinToString(" "),
            )
        }

        fun isValid(cron: String): Boolean = parse(cron) != null

        internal fun expand(field: String, min: Int, max: Int): Set<Int>? {
            if (field.isEmpty()) return null
            val result = sortedSetOf<Int>()
            for (part in field.split(",")) {
                if (part.isEmpty()) return null
                val pieces = part.split("/")
                if (pieces.size > 2) return null
                val step = if (pieces.size == 2) pieces[1].toIntOrNull() ?: return null else 1
                if (step <= 0) return null
                val base = pieces[0]
                val range: IntRange = when {
                    base == "*" -> min..max
                    "-" in base -> {
                        val ends = base.split("-")
                        if (ends.size != 2) return null
                        val start = ends[0].toIntOrNull() ?: return null
                        val end = ends[1].toIntOrNull() ?: return null
                        if (start !in min..max || end !in min..max || start > end) return null
                        start..end
                    }
                    else -> {
                        val single = base.toIntOrNull() ?: return null
                        if (single !in min..max) return null
                        single..single
                    }
                }
                for (value in range step step) result.add(value)
            }
            return result.toSet()
        }

        fun summary(schedule: BoardSchedule): Summary {
            if (schedule.isOnce) return Summary.Once(schedule.at)
            val cron = schedule.cron
            val parsed = cron?.let(::parse)
            if (parsed != null && parsed.isFixedClockTime) {
                val hour = parsed.fixedHour
                val minute = parsed.fixedMinute
                if (hour != null && minute != null) {
                    if (parsed.daysOfWeek.size == 7) return Summary.Daily(hour, minute)
                    val weekday = parsed.fixedWeekday?.let(BoardWeekday::fromRaw)
                    if (weekday != null) return Summary.Weekly(weekday, hour, minute)
                }
            }
            return Summary.Custom(cron)
        }

        fun summaryText(schedule: BoardSchedule): String = summary(schedule).text

        internal fun formatClockInstant(atMillis: Long): String {
            val zoned = java.time.Instant.ofEpochMilli(atMillis)
                .atZone(java.time.ZoneId.systemDefault())
            return String.format(
                java.util.Locale.ROOT,
                "%04d-%02d-%02d %02d:%02d",
                zoned.year,
                zoned.monthValue,
                zoned.dayOfMonth,
                zoned.hour,
                zoned.minute,
            )
        }
    }
}

typealias BoardCron = BoardCronExpression
