package dev.dsh.whale.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

object ProtocolV1 {
    const val PROTO = 1
    const val MINOR = 1
    const val CLIENT_NAME = "android/0.1"
    const val WS_PATH = "/ios/v1"
    const val PAIR_TOKEN_PATH = "/remote-bridge/pair/token"
    const val MAX_FRAME_BYTES = 10 * 1024 * 1024

    object Capability {
        const val STREAM = "session.stream.v1"
        const val SNAPSHOT_TRIM = "session.snapshot.trim.v1"
        const val SNAPSHOT_PAGE = "session.snapshot.page.v1"
        const val SNAPSHOT_SINCE = "session.snapshot.since.v1"
        const val QUESTIONS = "questions.v1"
        const val QUESTION_LIST = "questions.list.v1"
        const val BOARD = "board.v1"
        const val SUBAGENT_THREAD = "subagent.thread.v1"
        const val JOBS = "jobs.v1"
        const val DELTA = "delta.v1"
        const val DEEP_HISTORY = "session.deep-history.v1"
        const val ATTACHMENT_PATH = "session.attachment.path.v1"
        const val AGENTS = "agents.v1"
        const val APPROVALS = "approvals.v1"
        const val FRAME_DEFLATE = "frame.deflate.v1"
        const val FRAME_PACKET = "frame.packet.v1"
        const val RELAY_SCHEDULE = "relay.schedule.v1"
        const val FORK = "session.fork.v1"
        const val COMMANDS = "commands.v1"
        const val WORKSPACE = "workspace.v1"
        const val SESSION_ADMIN = "session.admin.v1"
        const val SQUADS = "squads.v1"
        const val PUSH = "push.v1"
        const val TRANSPORT_P2P = "transport.p2p.v1"
        const val TRANSPORT_ROUTES = "transport.routes.v1"
        const val TRANSPORT_BOND = "transport.bond.v1"
        const val DIRECT_QUIC = "transport.direct-quic.v1"
        const val AUTO_DIRECT = "transport.auto-direct.v1"
        const val WEBRTC = "transport.webrtc.v1"
        const val SECURE_SESSION = "secure.session.v1"
        const val TRANSPORT_RENDEZVOUS = "transport.rendezvous.v1"
        const val USAGE = "usage.v1"
        const val USAGE_STATS = "usage.stats.v1"
        const val UI = "ui.v1"
        const val UI_LIST = "ui.list.v1"
        const val APPROVALS_QUERY = "approvals.query.v1"
        const val PUSH_FCM = "push.fcm.v1"
        const val PUSH_PREFS = "push.prefs.v1"
        const val HOST_OPS = "host.ops.v1"
        const val JOBS_OUTPUT = "jobs.output.v1"
        const val JOBS_KILL = "jobs.kill.v1"
        const val SCHEDULE = "schedule.v1"
        const val QUEUE = "queue.v1"
        const val QUEUE_EDIT = "queue.edit.v1"
        const val SEARCH = "search.v1"
        const val SESSION_FILE_REFERENCES = "session.file-references.v1"
        const val PROMPT_FILE = "prompt.file.v1"
        const val FILES_READ = "files.read.v1"
        const val DIAGNOSTICS = "diagnostics.v1"
        const val TERMINAL = "terminal.v1"
    }

    val clientCapabilities: List<String> = listOf(
        Capability.STREAM, Capability.SNAPSHOT_TRIM, Capability.SNAPSHOT_PAGE,
        Capability.QUESTIONS, Capability.BOARD, Capability.SUBAGENT_THREAD,
        Capability.JOBS, Capability.DELTA, Capability.DEEP_HISTORY, Capability.AGENTS,
        Capability.APPROVALS, Capability.FRAME_DEFLATE, Capability.SNAPSHOT_SINCE,
        Capability.FORK, Capability.COMMANDS, Capability.QUESTION_LIST,
        Capability.WORKSPACE, Capability.SESSION_ADMIN, Capability.SQUADS,
        Capability.PUSH, Capability.USAGE, Capability.USAGE_STATS,
        Capability.UI, Capability.UI_LIST, Capability.PUSH_PREFS, Capability.TRANSPORT_P2P,
        Capability.TRANSPORT_ROUTES, Capability.TRANSPORT_BOND,
        Capability.WEBRTC,
        Capability.APPROVALS_QUERY, Capability.QUEUE, Capability.QUEUE_EDIT,
        Capability.SEARCH, Capability.SESSION_FILE_REFERENCES, Capability.PROMPT_FILE,
        Capability.HOST_OPS, Capability.JOBS_OUTPUT, Capability.JOBS_KILL,
        Capability.SCHEDULE, Capability.FILES_READ, Capability.DIAGNOSTICS,
        Capability.TERMINAL, Capability.FRAME_PACKET,
    )

    val helloPayload: JsonObject = buildHelloPayload(clientCapabilities)

    fun helloPayload(secureSession: Boolean): JsonObject = buildHelloPayload(
        if (secureSession) {
            clientCapabilities + Capability.SECURE_SESSION + Capability.TRANSPORT_RENDEZVOUS
        } else {
            clientCapabilities
        },
    )

    private fun buildHelloPayload(capabilities: List<String>): JsonObject = buildJsonObject {
        put("proto", PROTO)
        put("minor", MINOR)
        put("client", CLIENT_NAME)
        putJsonArray("cap") { capabilities.forEach { add(JsonPrimitive(it)) } }
    }

    object Method {
        const val HELLO = "hello"
        const val SESSION_LIST = "session.list"
        const val SESSION_TITLES = "session.titles"
        const val SESSION_SNAPSHOT = "session.snapshot"
        const val SESSION_HISTORY = "session.history"
        const val SESSION_HISTORY_DEEP = "session.history.deep"
        const val SESSION_PROMPT = "session.prompt"
        const val SESSION_INTERRUPT = "session.interrupt"
        const val SESSION_PERMISSIONS = "session.permissions"
        const val SESSION_SET_PERMISSION = "session.setPermission"
        const val SESSION_MODELS = "session.models"
        const val SESSION_SET_MODEL = "session.setModel"
        const val SESSION_ATTACHMENT = "session.attachment"
        const val SESSION_ATTACHMENT_PATH = "session.attachment.path"
        const val SESSION_RENAME = "session.rename"
        const val SESSION_PIN = "session.pin"
        const val SESSION_UNPIN = "session.unpin"
        const val SESSION_ARCHIVE = "session.archive"
        const val SESSION_UNARCHIVE = "session.unarchive"
        const val WORKSPACE_LIST = "workspace.list"
        const val PRESETS_LIST = "presets.list"
        const val SESSION_CREATE = "session.create"
        const val SESSION_FORK = "session.fork"
        const val PAIR_BEGIN = "pair.begin"
        const val PAIR_FINISH = "pair.finish"
        const val TRANSPORT_RENDEZVOUS = Capability.TRANSPORT_RENDEZVOUS
        const val TRANSPORT_ROUTES = Capability.TRANSPORT_ROUTES
        const val TRANSPORT_BOND = Capability.TRANSPORT_BOND
        const val TRANSPORT_WEBRTC = Capability.WEBRTC
        const val RELAY_GRANT = "relay.grant"
        const val APPROVAL_RESOLVE = "approval.resolve"
        const val QUESTION_ANSWER = "question.answer"
        const val QUESTION_LIST = "question.list"
        const val BOARD_SNAPSHOT = "board.snapshot"
        const val BOARD_OPTIONS = "board.options"
        const val BOARD_APPLY = "board.apply"
        const val JOBS_LIST = "jobs.list"
        const val SESSION_COMMANDS = "session.commands"
        const val SESSION_COMMAND = "session.command"
        const val SQUADS_STATE = "squads.state"
        const val SQUADS_LIST = "squads.list"
        const val SQUADS_RUNS = "squads.runs"
        const val SQUADS_RUN_MEMBER = "squads.runMember"
        const val SQUADS_RUN_SQUAD = "squads.runSquad"
        const val PUSH_REGISTER = "push.register"
        const val USAGE_SESSION = "usage.session"
        const val USAGE_BALANCE = "usage.balance"
        const val USAGE_STATS = "usage.stats"
        const val UI_EVENT = "ui.event"
        const val UI_LIST = "ui.list"
        const val APPROVAL_LIST = "approval.list"
        const val SESSION_QUEUE = "session.queue"
        const val SESSION_QUEUE_UPDATE = "session.queue.update"
        const val SESSION_QUEUE_RESUME = "session.queue.resume"
        const val SEARCH_GLOBAL = "search.global"
        const val SESSION_FILE_REFERENCES = "session.fileReferences"
        const val SESSION_FILE_STAGE = "session.fileStage"
        const val FILES_LIST = "files.list"
        const val FILES_READ = "files.read"
        const val FILES_STAT = "files.stat"
        const val FILES_READ_BYTES = "files.readBytes"
        const val FILES_SEARCH = "files.search"
        const val JOBS_OUTPUT = "jobs.output"
        const val HOST_READINESS = "host.readiness"
        const val DEVICES_LIST = "devices.list"
        const val DIAGNOSTICS_LINK = "diagnostics.link"
        const val PLUGINS_LIST = "plugins.list"
    }

    object Topic {
        const val SESSION_DELTA = "session.delta"
        const val APPROVAL_REQUEST = "approval.request"
        const val QUESTION_REQUEST = "question.request"
        const val BOARD_CHANGED = "board.changed"
        const val JOBS_CHANGED = "jobs.changed"
        const val UI_REQUEST = "ui.request"
    }

    object Code {
        const val UNPAIRED = "unpaired"
        const val UNKNOWN_METHOD = "unknown-method"
        const val INVALID_ARGS = "invalid-args"
        const val TOKEN_INVALID = "token-invalid"
        const val NONCE_INVALID = "nonce-invalid"
        const val SIGNATURE_INVALID = "signature-invalid"
        const val APPROVAL_UNKNOWN = "approval-unknown"
        const val QUESTION_UNKNOWN = "question-unknown"
        const val QUESTION_LIST_UNAVAILABLE = "question-list-unavailable"
        const val SNAPSHOT_UNAVAILABLE = "snapshot-unavailable"
        const val SNAPSHOT_TOO_LARGE = "snapshot-too-large"
        const val SESSION_NOT_FOLLOWABLE = "session-not-followable"
        const val BOARD_UNAVAILABLE = "board-unavailable"
        const val JOBS_UNAVAILABLE = "jobs-unavailable"
        const val COMMANDS_UNAVAILABLE = "commands-unavailable"
        const val SQUADS_UNAVAILABLE = "squads-unavailable"
        const val SQUADS_RUN_UNAVAILABLE = "squads-run-unavailable"
        const val BOARD_REFUSED = "board-refused"
        const val UI_UNKNOWN = "ui-unknown"
        const val UI_SETTLED = "ui-settled"
        const val UI_LIST_UNAVAILABLE = "ui-list-unavailable"
        const val APPROVAL_LIST_UNAVAILABLE = "approval-list-unavailable"
        const val QUEUE_UNAVAILABLE = "queue-unavailable"
        const val SEARCH_UNAVAILABLE = "search-unavailable"
        const val FILE_REFERENCES_UNAVAILABLE = "file-references-unavailable"
        const val FILE_STAGE_UNAVAILABLE = "file-stage-unavailable"
        const val FILES_UNAVAILABLE = "files-unavailable"
        const val INTERNAL = "internal"
        const val FRAME_TOO_LARGE = "frame-too-large"
        const val MALFORMED = "malformed"
        const val DIRECTION_VIOLATION = "direction-violation"
    }
}
