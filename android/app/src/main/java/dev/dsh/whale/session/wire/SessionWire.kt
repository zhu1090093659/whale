package dev.dsh.whale.session.wire

import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.EnvelopeException
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.array
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.core.int
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceIdentity
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobsRequest
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.Questions
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.SessionCommandsRequest
import dev.dsh.whale.session.model.SessionFork
import dev.dsh.whale.session.model.SessionHistory
import dev.dsh.whale.session.model.SessionPermissions
import dev.dsh.whale.session.model.SessionTitles
import dev.dsh.whale.session.model.ToolImageReply
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Transport abstraction over core BridgeClient so SessionStore never opens another WebSocket and tests can substitute a fake. */
interface SessionBridge {
    val link: StateFlow<LinkState>
    val hostCapabilities: StateFlow<Set<String>>
    val signals: Flow<BridgeSignal>
    /** Stable per-host key for scoping local drafts/caches; null on legacy fakes. */
    val hostKey: String? get() = null
    val viaRelay: Boolean get() = false

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject
    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement
    fun start()
    fun stop()
    fun reconnectNow(reason: String)
    fun setPairingBootstrapToken(token: String?) {}
}

class BridgeClientSessionBridge(private val client: BridgeClient) : SessionBridge {
    override val link: StateFlow<LinkState> get() = client.link
    override val hostCapabilities: StateFlow<Set<String>> get() = client.hostCapabilities
    override val signals: Flow<BridgeSignal> get() = client.signals
    override val hostKey: String? get() = client.activeHostIdentity.value ?: client.route.value?.origin
    override val viaRelay: Boolean get() = client.route.value?.tier == 3

    override suspend fun request(method: String, payload: JsonObject): JsonObject = client.request(method, payload)
    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement = client.requestElement(method, payload)
    override fun start() = client.start()
    override fun stop() = client.stop()
    override fun reconnectNow(reason: String) = client.reconnectNow(reason)
    override fun setPairingBootstrapToken(token: String?) = client.setPairingBootstrapToken(token)
}

object SessionWireCapabilities {
    const val OMIT_ARCHIVED = "session.list.omit-archived.v1"
}

fun Throwable.bridgeFailureOrNull(): BridgeFailure? = (this as? BridgeRequestFailure.Refused)?.failure
fun Throwable.bridgeCodeOrNull(): String? = bridgeFailureOrNull()?.code

fun isUnknownMethodFailure(error: Throwable): Boolean =
    error.bridgeCodeOrNull() == ProtocolV1.Code.UNKNOWN_METHOD

fun isNotSentOutboxFailure(error: Throwable): Boolean = when (error) {
    is CancellationException -> false
    BridgeRequestFailure.NotConnected, is BridgeRequestFailure.NotSent -> true
    else -> false
}

fun failureDetail(error: Throwable): String =
    error.bridgeFailureOrNull()?.let { "${it.code} — ${it.message}" } ?: (error.message ?: error.javaClass.simpleName)

fun actionError(action: String, error: Throwable): String = "$action: ${failureDetail(error)}"

interface SessionDeviceSigner {
    val kindName: String
    fun publicKeySPKI(): ByteArray
    fun sign(message: ByteArray): ByteArray
}

class DeviceIdentitySigner(private val identity: DeviceIdentity) : SessionDeviceSigner {
    override val kindName: String get() = identity.kind.wireName
    override fun publicKeySPKI(): ByteArray = identity.publicKeySPKI()
    override fun sign(message: ByteArray): ByteArray = identity.sign(message)
}

interface DeviceCredentialVault {
    fun load(): DeviceCredential?
    fun save(credential: DeviceCredential)
    fun clear()
}

class CredentialStoreVault(
    private val store: CredentialStore,
    private val originProvider: (() -> String)? = null,
) : DeviceCredentialVault {
    override fun load(): DeviceCredential? = originProvider?.let { store.load(it()) } ?: store.load()
    override fun save(credential: DeviceCredential) {
        val bound = if (credential.origin == null) originProvider?.invoke() else credential.origin
        store.save(credential.copy(origin = bound))
    }
    override fun clear() = store.clear()
}

data class WireAnswer(val payload: JsonObject, val bytes: Int)

object SincePayload {
    fun make(token: String?): JsonObject = buildJsonObject {
        if (!token.isNullOrEmpty()) put("since", token)
    }
}

data class DeltaFrame(val mode: Mode, val token: String, val revision: Int? = null) {
    enum class Mode { RESET, DELTA }

    companion object {
        fun parse(payload: JsonObject): DeltaFrame = DeltaFrame(
            mode = if (payload.string("mode") == "delta") Mode.DELTA else Mode.RESET,
            token = payload.string("token") ?: "",
            revision = payload.int("revision"),
        )

        fun removedIDs(payload: JsonObject): List<String> =
            payload.array("removed")?.mapNotNull { it.stringOrNull } ?: emptyList()
    }
}

data class RosterAnswer(val frame: DeltaFrame, val body: Body) {
    sealed interface Body {
        data class Reset(val rows: List<RemoteSession>) : Body
        data class Delta(val changed: List<RemoteSession>, val removed: List<String>) : Body
    }

    companion object {
        fun parse(payload: JsonObject): RosterAnswer {
            val frame = DeltaFrame.parse(payload)
            val body = when (frame.mode) {
                DeltaFrame.Mode.RESET -> Body.Reset(RemoteSession.list(payload))
                DeltaFrame.Mode.DELTA -> Body.Delta(
                    RemoteSession.rows(payload.array("changed")),
                    DeltaFrame.removedIDs(payload),
                )
            }
            return RosterAnswer(frame, body)
        }
    }
}

/** Typed protocol requests for the session domain. Method names and payload keys are frozen by protocol-v1. */
class SessionWireApi(private val bridge: SessionBridge) {
    private val methods = ProtocolV1.Method
    val viaRelay: Boolean get() = bridge.viaRelay

    suspend fun sessionList(since: String?): WireAnswer {
        val el = bridge.requestElement(methods.SESSION_LIST, SincePayload.make(since))
        val obj = el as? JsonObject ?: throw EnvelopeException.Malformed("session.list answered with a non-object result")
        return WireAnswer(obj, obj.toString().toByteArray(StandardCharsets.UTF_8).size)
    }

    suspend fun sessionTitles(ids: List<String>): JsonObject = bridge.request(methods.SESSION_TITLES, SessionTitles.request(ids))
    suspend fun sessionSnapshot(sessionId: String, maxBytes: Int, sinceSeq: Long? = null): JsonObject =
        bridge.request(methods.SESSION_SNAPSHOT, SessionHistory.snapshotRequest(sessionId, maxBytes, sinceSeq))

    suspend fun sessionHistory(sessionId: String, before: JsonElement?, maxBytes: Int, deep: Boolean): JsonObject =
        bridge.request(
            if (deep) methods.SESSION_HISTORY_DEEP else methods.SESSION_HISTORY,
            SessionHistory.request(sessionId, before, maxBytes),
        )

    suspend fun promptPayload(payload: JsonObject): JsonObject = bridge.request(methods.SESSION_PROMPT, payload)

    suspend fun prompt(
        sessionId: String,
        text: String,
        requestId: String,
        attachments: List<DraftAttachment> = emptyList(),
        fileReceipts: List<String> = emptyList(),
    ): JsonObject =
        promptPayload(dev.dsh.whale.session.model.SessionPromptRequest.payload(sessionId, text, requestId, attachments, fileReceipts))

    suspend fun interrupt(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_INTERRUPT, buildJsonObject { put("sessionId", sessionId) })

    suspend fun permissions(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_PERMISSIONS, SessionPermissions.request(sessionId))

    suspend fun setPermission(sessionId: String, id: String): JsonObject =
        bridge.request(methods.SESSION_SET_PERMISSION, SessionPermissions.setRequest(sessionId, id))

    suspend fun models(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_MODELS, ModelCatalog.request(sessionId))

    suspend fun setModel(sessionId: String, provider: String, model: String, effort: String?): JsonObject =
        bridge.request(methods.SESSION_SET_MODEL, ModelCatalog.setRequest(sessionId, provider, model, effort))

    suspend fun setEffort(sessionId: String, provider: String, model: String, effort: String): JsonObject =
        bridge.request(ModelCatalog.SET_EFFORT_METHOD, ModelCatalog.setEffortRequest(sessionId, provider, model, effort))

    suspend fun attachment(sessionId: String, attachmentId: String): JsonObject =
        bridge.request(methods.SESSION_ATTACHMENT, dev.dsh.whale.session.model.SessionAttachment.request(sessionId, attachmentId))

    suspend fun attachmentPath(sessionId: String, path: String): JsonObject =
        bridge.request(methods.SESSION_ATTACHMENT_PATH, ToolImageReply.request(sessionId, path))

    suspend fun rename(sessionId: String, title: String): JsonObject =
        bridge.request(methods.SESSION_RENAME, buildJsonObject { put("sessionId", sessionId); put("title", title) })

    suspend fun pin(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_PIN, buildJsonObject { put("sessionId", sessionId) })

    suspend fun unpin(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_UNPIN, buildJsonObject { put("sessionId", sessionId) })

    suspend fun archive(sessionId: String, stopActivity: Boolean): JsonObject =
        bridge.request(methods.SESSION_ARCHIVE, buildJsonObject {
            put("sessionId", sessionId)
            if (stopActivity) put("stopActivity", true)
        })

    suspend fun unarchive(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_UNARCHIVE, buildJsonObject { put("sessionId", sessionId) })

    suspend fun workspaceList(): JsonObject = bridge.request(methods.WORKSPACE_LIST, emptyPayload())
    suspend fun presetsList(): JsonObject = bridge.request(methods.PRESETS_LIST, emptyPayload())
    suspend fun createSession(request: JsonObject): JsonObject = bridge.request(methods.SESSION_CREATE, request)
    suspend fun forkSession(sessionId: String, atSeq: Long?): JsonObject =
        bridge.request(methods.SESSION_FORK, SessionFork.payload(sessionId, atSeq))

    suspend fun approvalResolve(id: String, decision: String): JsonObject =
        bridge.request(methods.APPROVAL_RESOLVE, buildJsonObject { put("id", id); put("decision", decision) })

    suspend fun approvalList(): JsonObject = bridge.request(methods.APPROVAL_LIST, emptyPayload())

    suspend fun sessionQueue(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_QUEUE, buildJsonObject { put("sessionId", sessionId) })

    suspend fun sessionQueueUpdate(sessionId: String, itemId: String, action: String, text: String? = null): JsonObject =
        bridge.request(methods.SESSION_QUEUE_UPDATE, buildJsonObject {
            put("sessionId", sessionId)
            put("itemId", itemId)
            put("action", action)
            if (text != null) put("text", text)
        })

    suspend fun sessionQueueResume(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_QUEUE_RESUME, buildJsonObject { put("sessionId", sessionId) })

    suspend fun searchGlobal(query: String, cursor: String? = null, limit: Int = 50, includeArchived: Boolean = false): JsonObject =
        bridge.request(methods.SEARCH_GLOBAL, buildJsonObject {
            put("query", query)
            if (!cursor.isNullOrEmpty()) put("cursor", cursor)
            put("limit", limit.coerceIn(1, 200))
            if (includeArchived) put("archived", "include")
        })

    suspend fun fileReferences(agentId: String, query: String): JsonObject =
        bridge.request(methods.SESSION_FILE_REFERENCES, buildJsonObject {
            put("agentId", agentId)
            put("query", query)
        })

    suspend fun fileStage(sessionId: String, dataBase64: String, name: String): JsonObject =
        bridge.request(methods.SESSION_FILE_STAGE, buildJsonObject {
            put("sessionId", sessionId)
            put("data", dataBase64)
            put("name", name)
        })

    suspend fun questionAnswer(sessionId: String, callId: String, answers: List<QuestionAnswer>): JsonObject =
        bridge.request(methods.QUESTION_ANSWER, Questions.answerRequest(sessionId, callId, answers))

    suspend fun questionList(): JsonObject = bridge.request(methods.QUESTION_LIST, Questions.listRequest)
    suspend fun jobsList(scope: JobScope, sessionId: String?): JsonObject =
        bridge.request(methods.JOBS_LIST, JobsRequest.payload(scope, sessionId))

    suspend fun commands(sessionId: String): JsonObject =
        bridge.request(methods.SESSION_COMMANDS, SessionCommandsRequest.listPayload(sessionId))

    suspend fun command(sessionId: String, line: String): JsonObject =
        bridge.request(methods.SESSION_COMMAND, SessionCommandsRequest.commandPayload(sessionId, line))

    suspend fun usageSession(sessionId: String): JsonObject =
        bridge.request(methods.USAGE_SESSION, buildJsonObject { put("sessionId", sessionId) })

    suspend fun usageBalance(provider: String): JsonObject =
        bridge.request(methods.USAGE_BALANCE, buildJsonObject { put("provider", provider) })

    suspend fun usageStats(days: Int?): JsonObject = bridge.request(
        methods.USAGE_STATS,
        buildJsonObject { if (days != null) put("days", days.coerceIn(1, 60)) },
    )

    suspend fun uiEvent(payload: JsonObject): JsonObject = bridge.request(methods.UI_EVENT, payload)
    suspend fun uiList(): JsonObject = bridge.request(methods.UI_LIST, dev.dsh.whale.session.model.UISurfaces.listRequest)

    suspend fun pairBegin(token: String): JsonObject =
        bridge.request(methods.PAIR_BEGIN, buildJsonObject { put("token", token) })

    suspend fun pairFinish(devicePubKey: String, signature: String): JsonObject =
        bridge.request(methods.PAIR_FINISH, buildJsonObject {
            put("devicePubKey", devicePubKey)
            put("signature", signature)
        })

}
