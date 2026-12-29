package dev.dsh.whale.ops

import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.array
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.core.string
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Capabilities and wire names for the v23 mobile operations console (PROTO stays 1, minor stays 23 on bridge). */
object OpsCapability {
    const val JOBS = "jobs.v1"
    const val HOST_OPS = "host.ops.v1"
    const val JOBS_OUTPUT = "jobs.output.v1"
    const val JOBS_KILL = "jobs.kill.v1"
    const val SCHEDULE = "schedule.v1"
    const val FILES_READ = "files.read.v1"
    const val DIAGNOSTICS = "diagnostics.v1"
    const val TERMINAL = "terminal.v1"
}

object OpsMethod {
    const val SESSION_LIST = ProtocolV1.Method.SESSION_LIST
    const val JOBS_LIST = ProtocolV1.Method.JOBS_LIST
    const val JOBS_OUTPUT = "jobs.output"
    const val JOBS_KILL = "jobs.kill"

    const val SCHEDULE_DELIVERY_LIMITS = "schedule.deliveryLimits"
    const val SCHEDULE_CATALOG = "schedule.catalog"
    const val SCHEDULE_LIST = "schedule.list"
    const val SCHEDULE_VIEW = "schedule.view"
    const val SCHEDULE_HISTORY = "schedule.history"
    const val SCHEDULE_CREATE = "schedule.create"
    const val SCHEDULE_EDIT = "schedule.edit"
    const val SCHEDULE_RUN = "schedule.run"
    const val SCHEDULE_DELETE_INACTIVE = "schedule.deleteInactive"

    const val FILES_LIST = ProtocolV1.Method.FILES_LIST
    const val FILES_READ = ProtocolV1.Method.FILES_READ
    const val FILES_STAT = ProtocolV1.Method.FILES_STAT
    const val FILES_READ_BYTES = ProtocolV1.Method.FILES_READ_BYTES
    const val FILES_SEARCH = ProtocolV1.Method.FILES_SEARCH

    const val HOST_READINESS = "host.readiness"
    const val DEVICES_LIST = "devices.list"
    const val DEVICES_REVOKE = "devices.revoke"
    const val DIAGNOSTICS_LINK = "diagnostics.link"
    const val PLUGINS_LIST = "plugins.list"

    const val TERMINAL_LIST = "terminal.list"
    const val TERMINAL_SHELLS = "terminal.shells"
    const val TERMINAL_CREATE = "terminal.create"
    const val TERMINAL_ATTACH = "terminal.attach"
    const val TERMINAL_INPUT = "terminal.input"
    const val TERMINAL_DETACH = "terminal.detach"
    const val TERMINAL_CLOSE = "terminal.close"
    const val TERMINAL_RENAME = "terminal.rename"
    const val TERMINAL_HANDBACK = "terminal.handBack"
}

object OpsTopic {
    const val JOBS_CHANGED = "jobs.changed"
    const val SCHEDULE_CHANGED = "schedule.changed"
    const val TERMINAL_FRAME = "terminal.frame"
}

object OpsCode {
    const val UNKNOWN_METHOD = ProtocolV1.Code.UNKNOWN_METHOD
    const val INVALID_ARGS = ProtocolV1.Code.INVALID_ARGS
    const val JOBS_UNAVAILABLE = ProtocolV1.Code.JOBS_UNAVAILABLE
    const val FILES_UNAVAILABLE = ProtocolV1.Code.FILES_UNAVAILABLE
    const val HOST_OPS_UNAVAILABLE = "host-ops-unavailable"
    const val SCHEDULE_UNAVAILABLE = "schedule-unavailable"
    const val PLUGINS_UNAVAILABLE = "plugins-unavailable"
    const val DIAGNOSTICS_UNAVAILABLE = "diagnostics-unavailable"
    const val TERMINAL_UNAVAILABLE = "terminal-unavailable"
    const val TERMINAL_NOT_ATTACHED = "terminal-not-attached"
    const val TERMINAL_INPUT_OVERFLOW = "terminal-input-overflow"
    const val TERMINAL_ATTACHMENT_LIMIT = "terminal-attachment-limit"
    const val RATE_LIMITED = "rate-limited"
    const val SNAPSHOT_TOO_LARGE = ProtocolV1.Code.SNAPSHOT_TOO_LARGE
    const val SCHEDULE_NOT_FOUND = "schedule_not_found"
    const val SCHEDULE_CONFLICT = "schedule_conflict"
    const val SCHEDULE_EXECUTION_PENDING = "schedule_execution_pending"
    const val DELIVERY_CURSOR_NOT_FOUND = "delivery_cursor_not_found"
    const val JOB_NOT_FOUND = "job/not-found"
    const val FILE_NOT_TEXT = "workspace-file/not-text"
    const val FILE_NOT_FOUND = "workspace-file/not-found"
    const val FILE_NOT_DIRECTORY = "workspace-file/not-directory"
    const val FILE_OUTSIDE_WORKSPACE = "workspace-file/outside-workspace"
    const val FILE_NOT_REGULAR = "workspace-file/not-regular-file"
    const val TIMEOUT = "timeout"
    const val DISCONNECTED = "disconnected"
    const val NOT_CONNECTED = "not-connected"
    const val NOT_SENT = "not-sent"
}

/** RPC/event surface used by ops stores. Fake implementations in JVM tests implement only this interface. */
interface OpsTransport {
    val capabilities: StateFlow<Set<String>>
    val link: StateFlow<LinkState>
    val signals: Flow<BridgeSignal>
    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject {
        val element = requestElement(method, payload)
        return element as? JsonObject ?: throw IllegalStateException("$method returned a non-object result")
    }
}

class BridgeClientOpsTransport(private val client: BridgeClient) : OpsTransport {
    override val capabilities: StateFlow<Set<String>> get() = client.hostCapabilities
    override val link: StateFlow<LinkState> get() = client.link
    override val signals: Flow<BridgeSignal> get() = client.signals
    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement = client.requestElement(method, payload)
}

data class OpsErrorInfo(val code: String?, val message: String) {
    fun isCapabilityGap(vararg domainUnavailableCodes: String): Boolean {
        if (code == OpsCode.UNKNOWN_METHOD) return true
        return code != null && code in domainUnavailableCodes
    }

    companion object {
        fun from(error: Throwable): OpsErrorInfo = when (error) {
            is BridgeRequestFailure.Refused -> OpsErrorInfo(error.failure.code, error.failure.message)
            is BridgeFailure -> OpsErrorInfo(error.code, error.message)
            is BridgeRequestFailure.Timeout -> OpsErrorInfo(OpsCode.TIMEOUT, error.message ?: "request timed out")
            is BridgeRequestFailure.Disconnected -> OpsErrorInfo(OpsCode.DISCONNECTED, error.message ?: "connection dropped")
            is BridgeRequestFailure.NotConnected -> OpsErrorInfo(OpsCode.NOT_CONNECTED, error.message ?: "not connected to host")
            is BridgeRequestFailure.NotSent -> OpsErrorInfo(OpsCode.NOT_SENT, error.message ?: "request not sent")
            else -> OpsErrorInfo(null, error.message ?: error.javaClass.simpleName)
        }
    }
}

sealed interface OpsAvailability {
    data object Unknown : OpsAvailability
    data object Available : OpsAvailability
    data class Unavailable(val code: String) : OpsAvailability
    val isUnavailable: Boolean get() = this is Unavailable
}

fun OpsTransport.capabilitySupported(cap: String, withdrawn: Set<String> = emptySet()): Boolean {
    if (cap in withdrawn) return false
    val known = capabilities.value
    return known.isEmpty() || cap in known
}

/** Never pass message/prompt/screen/data bodies into log. Callers pass codes and counts only. */
fun EventLog?.opsLog(tag: String, safeSummary: String) {
    runCatching { this?.write(tag, safeSummary) }
}

/** Short metadata-only summary of a refusal payload or bridge error; never includes screen/input/file text. */
fun Throwable.safeCodeLabel(): String = OpsErrorInfo.from(this).let { info ->
    if (info.code != null) info.code else info.message.take(80)
}

fun JsonObject.codeField(): String? = string("code")?.takeIf { it.isNotEmpty() }

/** Minimal session row for scope pickers in host-level Jobs/Files/Terminals screens. */
data class SessionScopeOption(val id: String, val title: String, val cwd: String?)

fun parseSessionScopeOptions(element: JsonElement, includeSubagents: Boolean = false): List<SessionScopeOption> {
    val arr = element as? kotlinx.serialization.json.JsonArray
        ?: (element as? JsonObject)?.let { it.array("sessions") ?: it.array("rows") }
        ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        if (obj.bool("archived") == true || (!includeSubagents && obj.string("origin") == RemoteSession.SUBAGENT_ORIGIN)) return@mapNotNull null
        SessionScopeOption(
            id = id, title = obj.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: id,
            cwd = obj.string("cwd")?.takeIf { it.isNotBlank() },
        )
    }
}
