package dev.dsh.whale.orchestration

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal val JsonElement?.strictString: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.strictBool: Boolean?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.let { primitive ->
        when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

internal val JsonElement?.strictLong: Long?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal val JsonElement?.strictInt: Int?
    get() = strictLong?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

internal val JsonElement?.strictDouble: Double?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

internal fun wireMillis(element: JsonElement?): Long? {
    if (element == null) return null
    element.strictLong?.let { return it }
    val double = element.strictDouble ?: return null
    if (!double.isFinite() || abs(double) >= 9.0e15) return null
    return double.roundToLong()
}

internal fun JsonObject.wireString(key: String): String? = this[key].strictString
internal fun JsonObject.wireNonEmpty(key: String): String? = wireString(key)?.takeIf { it.isNotEmpty() }
internal fun JsonObject.wireTrimmed(key: String): String? = wireString(key)?.trim()?.takeIf { it.isNotEmpty() }
internal fun JsonObject.wireInt(key: String): Int? = this[key].strictInt
internal fun JsonObject.wireLong(key: String): Long? = this[key].strictLong
internal fun JsonObject.wireBool(key: String): Boolean? = this[key].strictBool
internal fun JsonObject.wireDouble(key: String): Double? = this[key].strictDouble
internal fun JsonObject.wireObj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.wireArr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.wireList(key: String): List<JsonElement> = wireArr(key)?.toList().orEmpty()

internal fun Throwable.hostBridgeFailure(): BridgeFailure? {
    var current: Throwable? = this
    while (current != null) {
        when (current) {
            is BridgeRequestFailure.Refused -> return current.failure
            is BridgeFailure -> return current
        }
        val next = current.cause
        if (next === current) break
        current = next
    }
    return null
}

internal fun Throwable.plainMessage(): String =
    message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

internal fun Throwable.hostFailureText(): String =
    hostBridgeFailure()?.let { OrchestrationText.codeAndMessage(it.code, it.message) } ?: plainMessage()

internal fun utf8Bytes(element: JsonElement): Int = element.toString().toByteArray(Charsets.UTF_8).size

sealed interface StoreAvailability {
    data object Unknown : StoreAvailability
    data object Available : StoreAvailability
    data class Unavailable(val code: String) : StoreAvailability

    val isUnavailable: Boolean
        get() = this is Unavailable

    val reasonOrNull: String?
        get() = (this as? Unavailable)?.code
}

typealias BoardAvailability = StoreAvailability
typealias SquadsAvailability = StoreAvailability

data class WireAnswer(
    val payload: JsonObject,
    val bytes: Int = utf8Bytes(payload),
)

/**
 * All user-facing English strings produced by the orchestration domain live here so Android UI can
 * map each entry to stringResource() without scraping store logs or parsing status strings.
 */
object OrchestrationText {
    const val COL_BACKLOG = "Backlog"
    const val COL_TODO = "Todo"
    const val COL_RUNNING = "Running"
    const val COL_DONE = "Done"
    const val COL_FAILED = "Failed"

    const val WEEKDAY_SUNDAY = "Sunday"
    const val WEEKDAY_MONDAY = "Monday"
    const val WEEKDAY_TUESDAY = "Tuesday"
    const val WEEKDAY_WEDNESDAY = "Wednesday"
    const val WEEKDAY_THURSDAY = "Thursday"
    const val WEEKDAY_FRIDAY = "Friday"
    const val WEEKDAY_SATURDAY = "Saturday"

    const val PERMISSION_READ_ONLY = "Read only"
    const val PERMISSION_WORKSPACE_WRITE = "Workspace write"
    const val PERMISSION_FULL_ACCESS = "Full access"

    fun codeAndMessage(code: String, message: String): String = "$code — $message"
    fun methodFailed(method: String, detail: String): String = "$method: $detail"

    fun permissionAboveSessionDefault(id: String, sessionDefault: String): String =
        "$id is above this board's session default ($sessionDefault); the board UI has to confirm that binding, and this phone cannot."

    const val BOARD_BUSY = "board.apply: another board action is still in flight."
    const val BOARD_SNAPSHOT_UNUSABLE = "board.snapshot answered without a usable snapshot."
    const val BOARD_OPTIONS_UNUSABLE = "board.options answered without a usable body."
    const val BOARD_DELTA_NO_REVISION = "board.snapshot: the host answered a delta with no revision."
    const val BOARD_DELTA_NO_BASE = "board.snapshot: the host answered a delta this phone has no base for."
    const val BOARD_DELTA_UNAPPLIABLE = "board.snapshot: the host answered a delta this phone cannot apply."

    fun boardSnapshotFailed(detail: String): String = "board.snapshot: $detail"
    fun boardOptionsFailed(detail: String): String = "board.options: $detail"
    fun boardApplyFailed(kind: String, detail: String): String = "board.apply $kind: $detail"
    fun boardApplyMissingSnapshot(kind: String): String =
        "board.apply $kind: the host answered without a usable snapshot."

    const val SQUADS_HOST_UNSUPPORTED = "This host doesn't run squads"
    const val SQUADS_MISSING_TARGET = "This run is missing its squad or member"
    const val SQUADS_RUN_MISSING = "The host's reply didn't include the run"
    const val SQUADS_STATE_UNUSABLE = "squads.state: the host's reply is not a squad state"
    const val SQUADS_LIST_UNUSABLE = "squads.list: the host's reply carried no squads array"
    const val SQUADS_RUNS_UNUSABLE = "squads.runs: the host's reply carried no runs array"

    const val AGENTS_HOST_UNSUPPORTED = "This host can't create sessions"
    const val AGENTS_PRESETS_UNUSABLE =
        "presets.list answered without the roster §17.1 publishes, so no preset is offered here."
    const val AGENTS_PRESET_REGISTRY_EMPTY =
        "This host's preset registry holds no preset, so there is no role to pick here."

    fun agentCapabilityMissing(capability: String, method: String): String =
        "This host's hello announced no $capability, so $method is not part of this connection and no frame was sent."

    fun sessionCreateMissingId(body: String): String = "session.create answered without a sessionId: $body"

    const val FILTER_ALL = "All"
    const val FILTER_TODO = "To do"
    const val FILTER_ARCHIVED = "Archived"

    const val ACTION_RUN = "Run"
    const val ACTION_RERUN = "Rerun"
    const val LAUNCH_ARCHIVED = "This card is archived. Restore it before running it again."
    const val LAUNCH_OPEN_EXECUTION = "An execution is still open on this card. The host refuses a second launch."

    fun subtaskDepthLimit(depth: Int): String =
        "This board allows $depth level(s) of subtask, and this card is already one. Its subtasks belong to its parent."

    const val MEMBER_FALLBACK_NAME = "A member"
    const val AGENT_FALLBACK_NAME = "An agent"

    const val ISSUE_STATUS_TODO = "Todo"
    const val ISSUE_STATUS_ASSIGNED = "Assigned"
    const val ISSUE_STATUS_WAITING_HOST = "Waiting for host"
    const val ISSUE_STATUS_RUNNING = "Running"
    const val ISSUE_STATUS_IN_REVIEW = "In review"
    const val ISSUE_STATUS_DONE = "Done"
    const val ISSUE_STATUS_CANCELED = "Canceled"
    const val ISSUE_STATUS_FAILED = "Failed"

    fun leaseEnds(relative: String): String = "lease ends $relative"
    fun leaseEnded(relative: String): String = "lease ended $relative"

    fun relativeFromNow(secondsFromNow: Long): String {
        val absSeconds = if (secondsFromNow < 0) -secondsFromNow else secondsFromNow
        val (value, singular, plural) = when {
            absSeconds < 60 -> Triple(absSeconds, "second", "seconds")
            absSeconds < 3_600 -> Triple(absSeconds / 60, "minute", "minutes")
            absSeconds < 86_400 -> Triple(absSeconds / 3_600, "hour", "hours")
            else -> Triple(absSeconds / 86_400, "day", "days")
        }
        val unit = if (value == 1L) singular else plural
        return if (secondsFromNow > 0) "in $value $unit" else "$value $unit ago"
    }

    const val UNKNOWN_WORD = "unknown"
    const val UNREADABLE_INSTANT = "an unreadable instant"

    fun scheduleOnce(whenText: String): String = "Once, $whenText"
    fun scheduleEveryDayAt(clock: String): String = "Every day at $clock"
    fun scheduleEveryWeekdayAt(dayTitle: String, clock: String): String = "Every $dayTitle at $clock"
    fun scheduleCron(raw: String): String = "Cron $raw"

    fun scheduleEnded(reason: String): String = "Ended: $reason"
    const val SCHEDULE_EXHAUSTED = "Finished its runs"
    const val SCHEDULE_OFF = "Off"
    const val SCHEDULE_ON = "On"

    fun scheduleRunsSoFar(count: Int): String = "$count runs, no cap"
    fun scheduleRunBudget(count: Int, budget: Int): String = "$count of $budget runs"
}
