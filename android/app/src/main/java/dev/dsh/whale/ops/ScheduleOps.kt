package dev.dsh.whale.ops

import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong

sealed interface ScheduleTimingInput {
    val json: JsonObject
    fun validationMessage(): String?

    data class After(val seconds: Int) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject { put("kind", "after"); put("after_seconds", seconds) }
        override fun validationMessage(): String? = if (seconds <= 0) "Delay must be at least 1 second." else null
    }

    data class AtRfc3339(val instant: String) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject { put("kind", "at"); put("at", instant) }
        override fun validationMessage(): String? = if (instant.trim().isEmpty()) "Enter a future RFC3339 time." else null
    }

    data class AtLocal(val date: String, val time: String, val timeZone: String) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "at")
            put("at", buildJsonObject { put("date", date); put("time", time); put("time_zone", timeZone) })
        }
        override fun validationMessage(): String? = when {
            !isValidLocalDate(date) -> "Date must be YYYY-MM-DD."
            !isValidClockTime(time) -> "Time must be HH:mm or HH:mm:ss."
            timeZone.isBlank() -> "Time zone is required."
            else -> null
        }
    }

    data class Every(val seconds: Int) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject { put("kind", "every"); put("every_seconds", seconds) }
        override fun validationMessage(): String? = if (seconds < 60) "Fixed intervals must be at least 60 seconds." else null
    }

    data class Daily(val time: String, val timeZone: String) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "daily")
            put("daily", buildJsonObject { put("time", time); put("time_zone", timeZone) })
        }
        override fun validationMessage(): String? = when {
            !isValidClockTime(time) -> "Time must be HH:mm or HH:mm:ss."
            timeZone.isBlank() -> "Time zone is required."
            else -> null
        }
    }

    data class Weekly(val time: String, val timeZone: String, val weekdays: List<Int>) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "weekly")
            put("weekly", buildJsonObject {
                put("time", time)
                put("time_zone", timeZone)
                put("weekdays", JsonArray(weekdays.distinct().sorted().map { JsonPrimitive(it) }))
            })
        }
        override fun validationMessage(): String? = when {
            !isValidClockTime(time) -> "Time must be HH:mm or HH:mm:ss."
            timeZone.isBlank() -> "Time zone is required."
            weekdays.isEmpty() || weekdays.toSet().size != weekdays.size || weekdays.any { it !in 1..7 } ->
                "Weekdays must be unique values from 1 (Monday) to 7 (Sunday)."
            else -> null
        }
    }

    data class Cron(val expression: String, val timeZone: String) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "cron")
            put("cron", buildJsonObject { put("expression", expression); put("time_zone", timeZone) })
        }
        override fun validationMessage(): String? = when {
            expression.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size != 5 ->
                "Cron needs five fields: minute hour day month weekday."
            timeZone.isBlank() -> "Time zone is required."
            else -> null
        }
    }

    data class Rrule(val rule: String) : ScheduleTimingInput {
        override val json: JsonObject get() = buildJsonObject { put("kind", "rrule"); put("rrule", rule) }
        override fun validationMessage(): String? = if (rule.isBlank()) "RRULE text cannot be empty." else null
    }

    companion object {
        fun isValidClockTime(value: String): Boolean {
            val parts = value.split(":")
            if (parts.size != 2 && parts.size != 3) return false
            if (parts[0].length != 2 || parts[1].length != 2) return false
            val hour = parts[0].toIntOrNull() ?: return false
            val minute = parts[1].toIntOrNull() ?: return false
            if (hour !in 0..23 || minute !in 0..59) return false
            if (parts.size == 3) {
                val secPart = parts[2].take(2)
                val sec = secPart.toIntOrNull() ?: return false
                if (sec !in 0..59) return false
            }
            return true
        }

        fun isValidLocalDate(value: String): Boolean {
            val parts = value.split("-")
            return parts.size == 3 && parts[0].length == 4 && parts[1].length == 2 && parts[2].length == 2 &&
                parts.all { it.toIntOrNull() != null }
        }

        fun fromRecord(record: JsonObject): ScheduleTimingInput? = when (record.string("kind")) {
            "after" -> record.int("afterSeconds")?.let { After(it) }
            "at" -> record.string("scheduledAt")?.takeIf { it.isNotEmpty() }?.let { AtRfc3339(it) }
            "every" -> record.int("everySeconds")?.let { Every(it) }
            "daily" -> record.string("time")?.takeIf { it.isNotEmpty() }?.let { Daily(it, record.string("timeZone") ?: "UTC") }
            "weekly" -> record.string("time")?.takeIf { it.isNotEmpty() }?.let { t ->
                val days = record.array("weekdays")?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: emptyList()
                Weekly(t, record.string("timeZone") ?: "UTC", days)
            }
            "cron" -> record.string("expression")?.takeIf { it.isNotEmpty() }?.let { Cron(it, record.string("timeZone") ?: "UTC") }
            "rrule" -> record.string("rrule")?.takeIf { it.isNotEmpty() }?.let { Rrule(it) }
            else -> null
        }
    }
}

sealed interface ScheduleTargetInput {
    val json: JsonObject

    data class Session(val sessionId: String) : ScheduleTargetInput {
        override val json: JsonObject get() = buildJsonObject { put("kind", "session"); put("sessionId", sessionId) }
    }

    data class NewOnce(val create: JsonObject? = null) : ScheduleTargetInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "new_once")
            if (create != null) put("create", create)
        }
    }

    data class NewSession(val create: JsonObject? = null) : ScheduleTargetInput {
        override val json: JsonObject get() = buildJsonObject {
            put("kind", "new")
            if (create != null) put("create", create)
        }
    }
}

data class ScheduleTask(
    val id: String,
    val title: String,
    val prompt: String,
    val kind: String,
    val status: String,
    val scheduledAt: String?,
    val createdAt: String?,
    val updatedAt: String?,
    val targetKind: String,
    val targetSessionId: String?,
    val executionActive: Boolean,
    val everySeconds: Int?,
    val time: String?,
    val timeZone: String?,
    val weekdays: List<Int>,
    val expression: String?,
    val recordJson: JsonObject,
) {
    val isPaused: Boolean get() = status == "paused"
    val isActive: Boolean get() = status == "active"
    val isEnded: Boolean get() = status == "ended"

    val timing: ScheduleTimingInput? get() = ScheduleTimingInput.fromRecord(recordJson)
    val targetInput: ScheduleTargetInput?
        get() = when (targetKind) {
            "session" -> targetSessionId?.let { ScheduleTargetInput.Session(it) }
            "new_once" -> ScheduleTargetInput.NewOnce()
            "new" -> ScheduleTargetInput.NewSession()
            else -> null
        }

    val timingSummary: String
        get() = when (kind) {
            "after" -> "Once, delayed by ${durationText(everySeconds ?: 0)}"
            "at" -> "At ${scheduledAt ?: "—"}"
            "every" -> "Every ${durationText(everySeconds ?: 0)}"
            "daily" -> "Daily at ${time ?: "—"} (${timeZone ?: "UTC"})"
            "weekly" -> "Weekly (${weekdays.sorted().joinToString(",")}) at ${time ?: "—"} (${timeZone ?: "UTC"})"
            "cron" -> "Cron ${expression ?: "—"} (${timeZone ?: "UTC"})"
            "rrule" -> recordJson.string("rrule") ?: "RRULE"
            else -> kind
        }

    companion object {
        fun parse(json: JsonObject): ScheduleTask? {
            val id = json.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            if (json.string("code") != null || json["kind"] == null) return null
            val target = json.obj("target")
            return ScheduleTask(
                id = id,
                title = json.string("title")?.takeIf { it.isNotEmpty() } ?: "Untitled schedule",
                prompt = json.string("prompt") ?: "",
                kind = json.string("kind") ?: "unknown",
                status = json.string("status") ?: "active",
                scheduledAt = json.string("scheduledAt"),
                createdAt = json.string("createdAt"),
                updatedAt = json.string("updatedAt"),
                targetKind = target?.string("kind") ?: "unknown",
                targetSessionId = target?.string("sessionId"),
                executionActive = json.bool("executionActive") == true,
                everySeconds = json.int("everySeconds"),
                time = json.string("time"),
                timeZone = json.string("timeZone"),
                weekdays = json.array("weekdays")?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: emptyList(),
                expression = json.string("expression"),
                recordJson = json,
            )
        }

        fun durationText(seconds: Int): String {
            val s = seconds.coerceAtLeast(0)
            if (s < 60) return "${s}s"
            if (s < 3600) return if (s % 60 == 0) "${s / 60}m" else "${s / 60}m ${s % 60}s"
            if (s < 86400) return if (s % 3600 == 0) "${s / 3600}h" else "${s / 3600}h ${(s % 3600) / 60}m"
            return "${s / 86400}d"
        }
    }
}

enum class ScheduleActiveFilter(val wireLabel: String, val activeArgument: Boolean?) {
    ALL("all", null),
    ACTIVE("active", true),
    INACTIVE("inactive", false),
}

data class ScheduleListPage(
    val items: List<ScheduleTask>,
    val shown: Int,
    val total: Int,
    val limit: Int,
    val offset: Int,
) {
    val hasMore: Boolean get() = shown > 0 && offset + shown < total

    companion object {
        fun parse(json: JsonObject): ScheduleListPage? {
            val rawItems = json.array("items") ?: return null
            val items = rawItems.mapNotNull { (it as? JsonObject)?.let(ScheduleTask::parse) }
            val shown = json.int("shown") ?: items.size
            return ScheduleListPage(
                items = items, shown = shown, total = json.int("total") ?: items.size,
                limit = json.int("limit") ?: items.size.coerceAtLeast(1), offset = json.int("offset") ?: 0,
            )
        }
    }
}

data class SchedulePatchInput(
    val title: String? = null,
    val prompt: String? = null,
    val timing: ScheduleTimingInput? = null,
    val target: ScheduleTargetInput? = null,
    val active: Boolean? = null,
) {
    /** Returns validated patch JsonObject or an error message string. */
    fun validate(): Result<JsonObject> = runCatching {
        val patch = buildJsonObject {
            if (title != null) {
                if (title.trim().isEmpty() || title.length > 120) throw IllegalArgumentException("Title must be 1–120 characters.")
                put("title", title)
            }
            if (prompt != null) {
                if (prompt.trim().isEmpty() || prompt.length > 65_536) throw IllegalArgumentException("Prompt must be non-empty and at most 65,536 characters.")
                put("prompt", prompt)
            }
            if (timing != null) {
                timing.validationMessage()?.let { throw IllegalArgumentException(it) }
                put("timing", timing.json)
            }
            if (target is ScheduleTargetInput.Session && target.sessionId.isBlank()) {
                throw IllegalArgumentException("Choose a target session.")
            }
            if (target != null) put("target", target.json)
            if (active != null) put("active", active)
        }
        require(patch.isNotEmpty()) { "Nothing changed." }
        patch
    }
}

data class ScheduleDeliveryRecord(
    val scheduledAt: String,
    val deliveredAt: String,
    val messageId: String,
    val targetSessionId: String,
    val prompt: String?,
) {
    companion object {
        fun parse(json: JsonObject): ScheduleDeliveryRecord? {
            val messageId = json.string("messageId")?.takeIf { it.isNotEmpty() } ?: return null
            val target = json.string("targetSessionId")?.takeIf { it.isNotEmpty() } ?: return null
            val scheduled = json.string("scheduledAt") ?: ""
            return ScheduleDeliveryRecord(
                scheduledAt = scheduled, deliveredAt = json.string("deliveredAt") ?: scheduled,
                messageId = messageId, targetSessionId = target, prompt = json.string("prompt"),
            )
        }
    }
}

data class ScheduleHistoryPage(
    val records: List<ScheduleDeliveryRecord>,
    val nextBefore: String?,
    val missCode: String?,
    val earlierRecordsUnavailable: Boolean,
    val earlierRecordsPruned: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): ScheduleHistoryPage? {
            val code = json.string("code")?.takeIf { it.isNotEmpty() }
            if (code != null) {
                return ScheduleHistoryPage(emptyList(), null, code, earlierRecordsUnavailable = false, earlierRecordsPruned = false)
            }
            val raw = json.array("records") ?: return null
            return ScheduleHistoryPage(
                records = raw.mapNotNull { (it as? JsonObject)?.let(ScheduleDeliveryRecord::parse) },
                nextBefore = json.string("nextBefore")?.takeIf { it.isNotEmpty() }, missCode = null,
                earlierRecordsUnavailable = json.bool("earlierRecordsUnavailable") == true,
                earlierRecordsPruned = json.bool("earlierRecordsPruned") == true,
            )
        }
    }
}

sealed interface ScheduleEditOutcome {
    data class Updated(val task: ScheduleTask) : ScheduleEditOutcome
    data class Deleted(val id: String, val removed: Boolean) : ScheduleEditOutcome
    data class NotFound(val id: String) : ScheduleEditOutcome
    data class Conflict(val id: String) : ScheduleEditOutcome
    data class ExecutionPending(val id: String) : ScheduleEditOutcome
    data object Unrecognized : ScheduleEditOutcome

    companion object {
        fun parse(json: JsonObject, expectId: String? = null): ScheduleEditOutcome {
            val code = json.string("code")
            val id = json.string("id")?.takeIf { it.isNotEmpty() } ?: expectId ?: ""
            if (code == OpsCode.SCHEDULE_CONFLICT) return Conflict(id)
            if (code == OpsCode.SCHEDULE_EXECUTION_PENDING) return ExecutionPending(id)
            if (code == OpsCode.SCHEDULE_NOT_FOUND || code == OpsCode.DELIVERY_CURSOR_NOT_FOUND) return NotFound(id)
            if (json.bool("deleted") != null) return Deleted(id, json.bool("deleted") == true)
            val task = ScheduleTask.parse(json)
            if (task != null) return Updated(task)
            return Unrecognized
        }
    }
}

data class ScheduleConflictState(
    val taskId: String,
    val patch: SchedulePatchInput?,
    val isDelete: Boolean = false,
    val latestTask: ScheduleTask? = null,
)

data class ScheduleOpsState(
    val availability: OpsAvailability = OpsAvailability.Unknown,
    val tasks: List<ScheduleTask> = emptyList(),
    val total: Int = 0,
    val offset: Int = 0,
    val filter: ScheduleActiveFilter = ScheduleActiveFilter.ALL,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val mutationInFlight: Boolean = false,
    val errorMessage: String? = null,
    val noticeMessage: String? = null,
    val conflict: ScheduleConflictState? = null,
    val detailTask: ScheduleTask? = null,
    val detailLoading: Boolean = false,
    val historyTaskId: String? = null,
    val history: List<ScheduleDeliveryRecord> = emptyList(),
    val historyNextBefore: String? = null,
    val historyLoading: Boolean = false,
    val historyNotice: String? = null,
    val historyMissCode: String? = null,
    val deliveryLimits: JsonObject? = null,
    val catalogCount: Int? = null,
) {
    val hasMore: Boolean get() = tasks.size < total
}

class ScheduleOpsStore(
    private val transport: OpsTransport,
    private val pageSize: Int = 50,
) {
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val effectivePageSize: Int = pageSize.coerceIn(1, 500)
    private val generation = AtomicLong(0L)
    private var observeJob: Job? = null
    private var linkJob: Job? = null
    private var debounceJob: Job? = null
    private val historyGen = AtomicLong(0L)

    private val _state = MutableStateFlow(ScheduleOpsState())
    val state: StateFlow<ScheduleOpsState> = _state.asStateFlow()

    fun preflight() {
        val caps = transport.capabilities.value
        if (caps.isEmpty()) return
        _state.update { s ->
            if (OpsCapability.SCHEDULE !in caps && !s.availability.isUnavailable) {
                s.copy(availability = OpsAvailability.Unavailable(OpsCapability.SCHEDULE))
            } else s
        }
    }

    fun startObserving(scope: CoroutineScope = storeScope, debounceMillis: Long = 250L) {
        if (observeJob?.isActive != true) {
            observeJob = scope.launch {
                transport.signals.collect { signal ->
                    if (signal is BridgeSignal.Event && signal.topic == OpsTopic.SCHEDULE_CHANGED) {
                        debounceJob?.cancel()
                        debounceJob = scope.launch {
                            delay(debounceMillis)
                            refresh(silent = true)
                        }
                    }
                }
            }
        }
        if (linkJob?.isActive != true) {
            linkJob = scope.launch {
                var wasOffline = false
                transport.link.collect { link ->
                    if (link is LinkState.Live && link.paired) {
                        if (wasOffline) {
                            wasOffline = false
                            refresh(silent = true)
                        }
                    } else {
                        wasOffline = true
                    }
                }
            }
        }
    }

    suspend fun load(filter: ScheduleActiveFilter? = null) {
        if (filter != null) _state.update { it.copy(filter = filter) }
        generation.incrementAndGet()
        val gen = generation.get()
        _state.update { it.copy(loading = true) }
        preflight()
        if (_state.value.availability.isUnavailable) {
            _state.update { it.copy(loading = false) }
            return
        }
        _state.update { it.copy(offset = 0) }
        fetchPage(offset = 0, replace = true, gen = gen)
        startObserving()
    }

    suspend fun refresh(silent: Boolean = true) {
        if (_state.value.availability.isUnavailable) return
        if (_state.value.loading || _state.value.mutationInFlight) return
        val gen = generation.get()
        if (!silent) _state.update { it.copy(loading = true) }
        fetchPage(offset = 0, replace = true, gen = gen, limitOverride = effectivePageSize.coerceAtLeast(_state.value.tasks.size).coerceAtMost(500))
    }

    suspend fun loadMore() {
        val s = _state.value
        if (!s.hasMore || s.loading || s.loadingMore || s.availability.isUnavailable) return
        _state.update { it.copy(loadingMore = true) }
        val gen = generation.get()
        fetchPage(offset = s.tasks.size, replace = false, gen = gen)
    }

    private suspend fun fetchPage(offset: Int, replace: Boolean, gen: Long, limitOverride: Int? = null) {
        val payload = buildJsonObject {
            put("limit", limitOverride ?: effectivePageSize)
            put("offset", offset)
            _state.value.filter.activeArgument?.let { put("active", it) }
        }
        try {
            val body = transport.request(OpsMethod.SCHEDULE_LIST, payload)
            val page = ScheduleListPage.parse(body)
            if (gen != generation.get()) return
            if (page == null) {
                _state.update { it.copy(loading = false, loadingMore = false, errorMessage = "schedule.list: unreadable reply") }
                return
            }
            _state.update { s ->
                val merged = if (replace) page.items else {
                    val known = s.tasks.map { it.id }.toSet()
                    s.tasks + page.items.filterNot { it.id in known }
                }
                s.copy(
                    availability = OpsAvailability.Available, tasks = merged, total = page.total, offset = page.offset,
                    loading = false, loadingMore = false, errorMessage = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (gen != generation.get()) return
            _state.update { it.copy(loading = false, loadingMore = false) }
            settleError(e, "schedule.list failed")
        }
    }

    suspend fun view(id: String): ScheduleTask? {
        _state.update { it.copy(detailLoading = true) }
        return try {
            val body = transport.request(OpsMethod.SCHEDULE_VIEW, buildJsonObject { put("id", id) })
            val task = ScheduleTask.parse(body)
            _state.update { it.copy(detailLoading = false, detailTask = task ?: it.detailTask?.takeIf { d -> d.id != id }) }
            task
        } catch (e: CancellationException) {
            _state.update { it.copy(detailLoading = false) }
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            _state.update { it.copy(detailLoading = false) }
            if (info.isCapabilityGap(OpsCode.SCHEDULE_UNAVAILABLE)) {
                _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.SCHEDULE_UNAVAILABLE)) }
            }
            null
        }
    }

    fun clearDetail() { _state.update { it.copy(detailTask = null) } }

    suspend fun create(title: String, prompt: String, timing: ScheduleTimingInput, target: ScheduleTargetInput?): Boolean {
        if (_state.value.mutationInFlight) return false
        if (title.trim().isEmpty() || title.length > 120) {
            _state.update { it.copy(errorMessage = "Title must be 1–120 characters.") }; return false
        }
        if (prompt.trim().isEmpty() || prompt.length > 65_536) {
            _state.update { it.copy(errorMessage = "Prompt must be non-empty and at most 65,536 characters.") }; return false
        }
        timing.validationMessage()?.let { msg -> _state.update { it.copy(errorMessage = msg) }; return false }
        if (target is ScheduleTargetInput.Session && target.sessionId.isBlank()) {
            _state.update { it.copy(errorMessage = "Choose a target session.") }; return false
        }
        val payload = buildJsonObject {
            put("title", title)
            put("prompt", prompt)
            put("timing", timing.json)
            if (target != null) put("target", target.json)
        }
        return runWrite(OpsMethod.SCHEDULE_CREATE, payload, "Schedule created", conflictPatch = null, conflictIsDelete = false) {
            reloadAfterWrite()
        }
    }

    suspend fun update(id: String, patch: SchedulePatchInput, expectedUpdatedAt: String? = null, successNotice: String = "Schedule saved"): Boolean {
        if (_state.value.mutationInFlight) return false
        val patchJson = patch.validate().getOrElse { failure ->
            _state.update { it.copy(errorMessage = failure.message ?: "Invalid schedule change") }
            return false
        }
        val stamp = expectedUpdatedAt ?: _state.value.tasks.firstOrNull { it.id == id }?.updatedAt
        val payload = buildJsonObject {
            put("id", id)
            put("action", "update")
            put("patch", patchJson)
            if (stamp != null) put("expectedUpdatedAt", stamp)
        }
        _state.update { it.copy(conflict = null) }
        return runWrite(OpsMethod.SCHEDULE_EDIT, payload, successNotice, conflictPatch = patch, conflictIsDelete = false) {
            reloadAfterWrite()
        }
    }

    suspend fun setPaused(paused: Boolean, task: ScheduleTask): Boolean =
        update(
            id = task.id,
            patch = SchedulePatchInput(active = !paused),
            expectedUpdatedAt = task.updatedAt,
            successNotice = if (paused) "Schedule paused" else "Schedule resumed",
        )

    suspend fun delete(task: ScheduleTask): Boolean {
        if (_state.value.mutationInFlight) return false
        val payload = buildJsonObject {
            put("id", task.id)
            put("action", "delete")
            task.updatedAt?.let { put("expectedUpdatedAt", it) }
        }
        _state.update { it.copy(conflict = null) }
        return runWrite(OpsMethod.SCHEDULE_EDIT, payload, "Schedule deleted", conflictPatch = null, conflictIsDelete = true) {
            _state.update { s -> s.copy(tasks = s.tasks.filterNot { t -> t.id == task.id }) }
            reloadAfterWrite()
        }
    }

    suspend fun runNow(task: ScheduleTask): Boolean {
        if (_state.value.mutationInFlight || _state.value.availability.isUnavailable) return false
        _state.update { it.copy(mutationInFlight = true) }
        return try {
            val body = transport.request(OpsMethod.SCHEDULE_RUN, buildJsonObject { put("id", task.id) })
            _state.update { it.copy(mutationInFlight = false) }
            when (val outcome = ScheduleEditOutcome.parse(body, task.id)) {
                is ScheduleEditOutcome.Updated -> {
                    replaceInList(outcome.task)
                    _state.update { it.copy(noticeMessage = "Run started — delivery was handed to the target.", errorMessage = null) }
                    true
                }
                is ScheduleEditOutcome.ExecutionPending -> {
                    _state.update { it.copy(noticeMessage = "A run for this schedule is already pending.", errorMessage = null) }
                    false
                }
                is ScheduleEditOutcome.NotFound -> {
                    _state.update { s ->
                        s.copy(tasks = s.tasks.filterNot { it.id == task.id }, noticeMessage = "This schedule no longer exists.", errorMessage = null)
                    }
                    false
                }
                is ScheduleEditOutcome.Conflict -> {
                    _state.update { it.copy(noticeMessage = "Schedule changed while starting a run; refresh and retry.") }
                    false
                }
                else -> {
                    if (body.bool("ok") == true || body.string("runId") != null) {
                        _state.update { it.copy(noticeMessage = "Run started on the host.", errorMessage = null) }
                        reloadAfterWrite()
                        true
                    } else {
                        _state.update { it.copy(errorMessage = "schedule.run: unexpected host reply") }
                        false
                    }
                }
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(mutationInFlight = false) }
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(mutationInFlight = false) }
            val info = OpsErrorInfo.from(e)
            if (info.code == OpsCode.SCHEDULE_EXECUTION_PENDING || bodyCode(e) == OpsCode.SCHEDULE_EXECUTION_PENDING) {
                _state.update { it.copy(noticeMessage = "A run for this schedule is already pending.", errorMessage = null) }
            } else {
                settleError(e, "schedule.run failed")
            }
            false
        }
    }

    private fun bodyCode(e: Throwable): String? = OpsErrorInfo.from(e).code

    suspend fun deleteInactive(): Boolean {
        if (_state.value.mutationInFlight || _state.value.availability.isUnavailable) return false
        _state.update { it.copy(mutationInFlight = true) }
        return try {
            val body = transport.request(OpsMethod.SCHEDULE_DELETE_INACTIVE, JsonObject(emptyMap()))
            val count = body.int("deleted") ?: 0
            _state.update { it.copy(mutationInFlight = false, noticeMessage = "Removed $count ended schedule(s)", errorMessage = null) }
            reloadAfterWrite()
            true
        } catch (e: CancellationException) {
            _state.update { it.copy(mutationInFlight = false) }
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(mutationInFlight = false) }
            settleError(e, "schedule.deleteInactive failed")
            false
        }
    }

    suspend fun loadDeliveryLimits(): Boolean {
        return try {
            val body = transport.request(OpsMethod.SCHEDULE_DELIVERY_LIMITS, JsonObject(emptyMap()))
            _state.update { it.copy(deliveryLimits = body) }
            true
        } catch (e: CancellationException) { throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.isCapabilityGap(OpsCode.SCHEDULE_UNAVAILABLE)) false
            else {
                _state.update { it.copy(errorMessage = info.message) }
                false
            }
        }
    }

    suspend fun loadCatalogCount(): Boolean = try {
        val body = transport.request(OpsMethod.SCHEDULE_CATALOG, JsonObject(emptyMap()))
        val count = body.array("items")?.size ?: body.array("tasks")?.size ?: body.array("entries")?.size
        _state.update { it.copy(catalogCount = count) }
        true
    } catch (e: CancellationException) { throw e
    } catch (e: Throwable) { false }

    suspend fun reapplyConflict(): Boolean {
        val conflict = _state.value.conflict ?: return false
        if (_state.value.mutationInFlight) return false
        val fresh = view(conflict.taskId)
        if (fresh == null) {
            _state.update { it.copy(conflict = null, noticeMessage = "The schedule no longer exists; it was not modified.") }
            return false
        }
        _state.update { it.copy(conflict = null) }
        return if (conflict.isDelete) {
            delete(fresh)
        } else {
            val patch = conflict.patch ?: return false
            update(fresh.id, patch, expectedUpdatedAt = fresh.updatedAt, successNotice = "Reapplied to the latest version")
        }
    }

    fun dismissConflict() { _state.update { it.copy(conflict = null) } }

    suspend fun loadHistory(id: String, reset: Boolean = true) {
        if (_state.value.historyLoading) return
        val gen = historyGen.incrementAndGet()
        _state.update { it.copy(historyLoading = true, historyTaskId = id, historyNotice = if (reset) null else it.historyNotice) }
        val payload = buildJsonObject {
            put("id", id)
            put("limit", 50)
            if (!reset) _state.value.historyNextBefore?.let { put("before", it) }
        }
        try {
            val body = transport.request(OpsMethod.SCHEDULE_HISTORY, payload)
            if (gen != historyGen.get()) return
            val page = ScheduleHistoryPage.parse(body)
            if (page == null) {
                _state.update { it.copy(historyLoading = false, historyNotice = "Unreadable history reply") }
                return
            }
            if (page.missCode != null) {
                _state.update { s ->
                    s.copy(
                        historyLoading = false,
                        history = if (reset) emptyList() else s.history,
                        historyNextBefore = if (reset) null else s.historyNextBefore,
                        historyMissCode = page.missCode,
                        historyNotice = when (page.missCode) {
                            OpsCode.DELIVERY_CURSOR_NOT_FOUND -> "That history cursor is no longer retained."
                            else -> "This schedule no longer exists."
                        },
                    )
                }
                return
            }
            _state.update { s ->
                val merged = if (reset) page.records else {
                    val known = s.history.map { it.messageId }.toSet()
                    s.history + page.records.filterNot { it.messageId in known }
                }
                s.copy(
                    historyLoading = false, history = merged, historyNextBefore = page.nextBefore, historyMissCode = null,
                    historyNotice = if (page.earlierRecordsUnavailable || page.earlierRecordsPruned)
                        "Older deliveries are unavailable or pruned by host retention." else null,
                )
            }
        } catch (e: CancellationException) {
            if (gen == historyGen.get()) _state.update { it.copy(historyLoading = false) }
            throw e
        } catch (e: Throwable) {
            if (gen != historyGen.get()) return
            val info = OpsErrorInfo.from(e)
            if (info.code == OpsCode.DELIVERY_CURSOR_NOT_FOUND) {
                _state.update { it.copy(historyLoading = false, historyMissCode = info.code, historyNotice = "That history cursor is no longer retained.") }
            } else {
                _state.update { it.copy(historyLoading = false, historyNotice = info.message) }
            }
        }
    }

    fun clearHistory() {
        historyGen.incrementAndGet()
        _state.update { it.copy(historyTaskId = null, history = emptyList(), historyNextBefore = null, historyNotice = null, historyMissCode = null, historyLoading = false) }
    }

    private suspend fun runWrite(
        method: String,
        payload: JsonObject,
        successNotice: String,
        conflictPatch: SchedulePatchInput?,
        conflictIsDelete: Boolean,
        afterSuccess: suspend () -> Unit,
    ): Boolean {
        _state.update { it.copy(mutationInFlight = true) }
        return try {
            val body = transport.request(method, payload)
            _state.update { it.copy(mutationInFlight = false) }
            val id = payload.string("id")
            when (val outcome = ScheduleEditOutcome.parse(body, id)) {
                is ScheduleEditOutcome.Updated -> {
                    _state.update { it.copy(conflict = null) }
                    replaceInList(outcome.task)
                    _state.update { it.copy(noticeMessage = successNotice, errorMessage = null) }
                    afterSuccess()
                    true
                }
                is ScheduleEditOutcome.Deleted -> {
                    _state.update { it.copy(conflict = null, noticeMessage = if (outcome.removed) successNotice else "Schedule was already removed", errorMessage = null) }
                    afterSuccess()
                    outcome.removed
                }
                is ScheduleEditOutcome.NotFound -> {
                    _state.update { s ->
                        s.copy(
                            conflict = null, tasks = s.tasks.filterNot { t -> t.id == outcome.id },
                            noticeMessage = "Schedule no longer exists on the host.", errorMessage = null,
                        )
                    }
                    false
                }
                is ScheduleEditOutcome.Conflict -> {
                    handleConflict(outcome.id, method, conflictPatch, conflictIsDelete)
                    false
                }
                is ScheduleEditOutcome.ExecutionPending -> {
                    _state.update { it.copy(noticeMessage = "This schedule is already running.", errorMessage = null) }
                    false
                }
                ScheduleEditOutcome.Unrecognized -> {
                    val fallbackTask = ScheduleTask.parse(body)
                    if (fallbackTask != null) {
                        replaceInList(fallbackTask)
                        _state.update { it.copy(noticeMessage = successNotice, errorMessage = null) }
                        afterSuccess()
                        true
                    } else {
                        _state.update { it.copy(errorMessage = "$method: the host reply could not be read") }
                        false
                    }
                }
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(mutationInFlight = false) }
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(mutationInFlight = false) }
            val info = OpsErrorInfo.from(e)
            if (info.code == OpsCode.SCHEDULE_CONFLICT) {
                handleConflict(payload.string("id") ?: "", method, conflictPatch, conflictIsDelete)
            } else {
                settleError(e, method)
            }
            false
        }
    }

    private suspend fun handleConflict(taskId: String, method: String, patch: SchedulePatchInput?, isDelete: Boolean) {
        val isEdit = method == OpsMethod.SCHEDULE_EDIT
        _state.update { it.copy(
            conflict = if (isEdit && taskId.isNotEmpty()) ScheduleConflictState(taskId = taskId, patch = patch, isDelete = isDelete) else null,
            errorMessage = "This schedule changed on another device. Reload or reapply your change.",
        ) }
        if (isEdit && taskId.isNotEmpty()) {
            val fresh = runCatching { transport.request(OpsMethod.SCHEDULE_VIEW, buildJsonObject { put("id", taskId) }) }.getOrNull()
                ?.let(ScheduleTask::parse)
            if (fresh != null) _state.update { s -> s.copy(conflict = s.conflict?.copy(latestTask = fresh), detailTask = fresh) }
        }
    }

    private fun replaceInList(task: ScheduleTask) {
        _state.update { s ->
            val idx = s.tasks.indexOfFirst { it.id == task.id }
            val next = if (idx >= 0) s.tasks.map { if (it.id == task.id) task else it } else listOf(task) + s.tasks
            s.copy(tasks = next, detailTask = if (s.detailTask?.id == task.id) task else s.detailTask)
        }
    }

    private suspend fun reloadAfterWrite() {
        val gen = generation.get()
        fetchPage(offset = 0, replace = true, gen = gen, limitOverride = effectivePageSize.coerceAtLeast(_state.value.tasks.size).coerceAtMost(500))
    }

    private fun settleError(error: Throwable, fallback: String) {
        val info = OpsErrorInfo.from(error)
        if (info.isCapabilityGap(OpsCode.SCHEDULE_UNAVAILABLE)) {
            _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.SCHEDULE_UNAVAILABLE), errorMessage = null) }
        } else {
            val prefix = if (info.code != null) "${info.code}: " else "$fallback: "
            _state.update { it.copy(errorMessage = prefix + info.message) }
        }
    }

    fun clearFeedback() { _state.update { it.copy(errorMessage = null, noticeMessage = null) } }

    fun close() {
        observeJob?.cancel()
        linkJob?.cancel()
        debounceJob?.cancel()
        storeScope.cancel()
    }
}