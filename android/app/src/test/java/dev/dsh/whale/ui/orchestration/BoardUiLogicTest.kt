package dev.dsh.whale.ui.orchestration

import dev.dsh.whale.orchestration.BoardModelOption
import dev.dsh.whale.orchestration.BoardSchedule
import dev.dsh.whale.orchestration.BoardTag
import dev.dsh.whale.orchestration.BoardTagUpdate
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardWeekday
import dev.dsh.whale.orchestration.OrchestrationText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardUiLogicTest {

    @Test
    fun dailyPresetBuildsCronPatch() {
        val result = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.DAILY,
            hour = 8,
            minute = 30,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "",
            maxRunsText = "5",
            timeZoneText = "",
            enabled = true,
        )
        assertTrue(result is ScheduleDraftResult.Valid)
        val patch = (result as ScheduleDraftResult.Valid).patch
        assertEquals("cron", patch.mode)
        assertEquals("30 8 * * *", patch.cron)
        assertEquals(5, patch.maxRuns)
        assertNull(patch.at)
        assertEquals(true, patch.enabled)
    }

    @Test
    fun weeklyPresetUsesWeekdayCronField() {
        val result = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.WEEKLY,
            hour = 7,
            minute = 5,
            weekday = BoardWeekday.FRIDAY,
            onceAtMillis = 0L,
            cronText = "",
            maxRunsText = "",
            timeZoneText = "",
        )
        assertTrue(result is ScheduleDraftResult.Valid)
        val patch = (result as ScheduleDraftResult.Valid).patch
        assertEquals("5 7 * * 5", patch.cron)
        assertNull(patch.maxRuns)
    }

    @Test
    fun oncePresetCarriesAtInstantWithoutRunCap() {
        val at = 1_800_000_000_000L
        val result = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.ONCE,
            hour = 0,
            minute = 0,
            weekday = BoardWeekday.SUNDAY,
            onceAtMillis = at,
            cronText = "",
            maxRunsText = "9",
            timeZoneText = "",
        )
        assertTrue(result is ScheduleDraftResult.Valid)
        val patch = (result as ScheduleDraftResult.Valid).patch
        assertEquals("once", patch.mode)
        assertEquals(at, patch.at)
        assertNull(patch.maxRuns)
        assertEquals("once", scheduleRuleFromPatch(patch).mode)
    }

    @Test
    fun cronDraftNormalizesAndValidatesFiveFields() {
        val valid = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.CRON,
            hour = 9,
            minute = 0,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "  0   9 * * 1-5  ",
            maxRunsText = "",
            timeZoneText = "",
        )
        assertTrue(valid is ScheduleDraftResult.Valid)
        assertEquals("0 9 * * 1-5", (valid as ScheduleDraftResult.Valid).patch.cron)

        val badMinute = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.CRON,
            hour = 9,
            minute = 0,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "61 9 * * *",
            maxRunsText = "",
            timeZoneText = "",
        )
        assertTrue(badMinute is ScheduleDraftResult.Invalid)

        val fourFields = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.CRON,
            hour = 9,
            minute = 0,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "0 9 * *",
            maxRunsText = "",
            timeZoneText = "",
        )
        assertTrue(fourFields is ScheduleDraftResult.Invalid)
    }

    @Test
    fun scheduleDraftRejectsInvalidCapAndTimeZone() {
        listOf("0", "-2", "abc").forEach { badCap ->
            val result = buildScheduleDraftPatch(
                kind = ScheduleDraftKind.DAILY,
                hour = 9,
                minute = 0,
                weekday = BoardWeekday.MONDAY,
                onceAtMillis = 0L,
                cronText = "",
                maxRunsText = badCap,
                timeZoneText = "",
            )
            assertTrue("Expected invalid cap for $badCap", result is ScheduleDraftResult.Invalid)
        }
        val badZone = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.DAILY,
            hour = 9,
            minute = 0,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "",
            maxRunsText = "",
            timeZoneText = "Mars/Olympus",
        )
        assertTrue(badZone is ScheduleDraftResult.Invalid)

        val goodZone = buildScheduleDraftPatch(
            kind = ScheduleDraftKind.DAILY,
            hour = 9,
            minute = 0,
            weekday = BoardWeekday.MONDAY,
            onceAtMillis = 0L,
            cronText = "",
            maxRunsText = "",
            timeZoneText = "Asia/Shanghai",
        )
        assertTrue(goodZone is ScheduleDraftResult.Valid)
        assertEquals("Asia/Shanghai", (goodZone as ScheduleDraftResult.Valid).patch.timeZone)
    }

    @Test
    fun textUpdatePatchOnlyCarriesChangedFields() {
        val task = sampleTask()
        val unchanged = buildTextUpdatePatch(task, task.title, task.prompt, task.description)
        assertTrue(unchanged.isEmpty)

        val changed = buildTextUpdatePatch(task, "  New title ", task.prompt, "new desc")
        assertEquals("New title", changed.title)
        assertNull(changed.prompt)
        assertEquals("new desc", changed.description)
        assertFalse(changed.isEmpty)
    }

    @Test
    fun tagUpdatePreservesPromptPrefixAndClear() {
        val existing = listOf(BoardTag(name = "bug", promptPrefix = "FIX:"))
        assertEquals(BoardTagUpdate.Unchanged, buildTagUpdate(existing, setOf("bug")))
        assertEquals(BoardTagUpdate.Clear, buildTagUpdate(existing, emptySet()))

        val added = buildTagUpdate(existing, setOf("bug", "ui"))
        assertTrue(added is BoardTagUpdate.Set)
        val tags = (added as BoardTagUpdate.Set).tags
        assertEquals(2, tags.size)
        assertEquals(BoardTag(name = "bug", promptPrefix = "FIX:"), tags[0])
        assertEquals(BoardTag(name = "ui"), tags[1])
    }

    @Test
    fun scheduleStateAndBudgetTextMatchDomainRules() {
        val schedule = BoardSchedule(
            enabled = true,
            mode = "cron",
            cron = "0 9 * * *",
            runCount = 2,
            maxRuns = 2,
        )
        assertEquals(ScheduleStateKind.EXHAUSTED, scheduleStateKind(schedule))
        assertEquals(OrchestrationText.SCHEDULE_EXHAUSTED, scheduleStateText(schedule))
        assertEquals("2 of 2 runs", scheduleBudgetText(schedule))
    }

    @Test
    fun modelDisplayLabelUsesCatalogOptionNames() {
        val option = BoardModelOption(
            provider = "magpie",
            providerName = "Magpie",
            model = "deepseek-v4",
            name = "DeepSeek V4",
        )
        assertEquals(
            "DeepSeek V4 · Magpie",
            modelDisplayLabel(listOf(option), "magpie/deepseek-v4"),
        )
        assertEquals("Board default", modelDisplayLabel(listOf(option), null))
        assertEquals("other/m", modelDisplayLabel(listOf(option), "other/m"))
    }

    private fun sampleTask(): BoardTask = BoardTask(
        id = "task-1",
        title = "Original",
        description = "desc",
        prompt = "do the thing",
        status = "backlog",
    )
}
