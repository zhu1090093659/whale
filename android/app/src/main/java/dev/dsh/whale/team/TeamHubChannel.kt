package dev.dsh.whale.team

import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string

enum class TeamHubEventName(val wire: String) {
    ISSUE_CREATED("issue.created"),
    ISSUE_UPDATED("issue.updated"),
    ISSUE_STATUS_CHANGED("issue.status_changed"),
    ISSUE_CLAIMED("issue.claimed"),
    ISSUE_REWORK("issue.rework"),
    COMMENT_CREATED("comment.created"),
    COMMENT_MENTIONED("comment.mentioned"),
    QUESTION_CREATED("question.created"),
    QUESTION_ANSWERED("question.answered"),
    QUESTION_EXPIRED("question.expired"),
    QUESTION_WITHDRAWN("question.withdrawn"),
    HOST_STATUS_CHANGED("host.status_changed");

    companion object {
        fun fromWire(raw: String?): TeamHubEventName? = entries.firstOrNull { it.wire == raw }
    }
}

data class TeamHubEvent(
    val name: TeamHubEventName?,
    val rawName: String,
    val seq: Long,
    val payload: JsonElement,
    val timestampEpochMs: Long,
)

sealed interface TeamHubChannelUpdate {
    data class Event(val event: TeamHubEvent) : TeamHubChannelUpdate
    data class ResyncRequired(val reason: String, val latestSeq: Long) : TeamHubChannelUpdate
    data class Pong(val timestampEpochMs: Long) : TeamHubChannelUpdate
    data class Ignored(val type: String) : TeamHubChannelUpdate
}

object TeamHubFrameCodec {
    fun ping(timestampEpochMs: Long): String = buildJsonObject {
        put("t", "ping")
        put("ts", timestampEpochMs)
    }.toString()

    fun resume(sinceSeq: Long): String = buildJsonObject {
        put("t", "resume")
        put("since_seq", maxOf(sinceSeq, 0L))
    }.toString()

    fun decode(text: String): TeamHubChannelUpdate {
        val obj = try {
            WireJson.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
                ?: throw TeamHubException.Malformed("frame is not a JSON object")
        } catch (e: TeamHubException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TeamHubException.Malformed("frame is not JSON")
        }
        return when (val type = obj.string("t")) {
            null -> throw TeamHubException.Malformed("frame has no type")
            "event" -> {
                val seq = obj.long("seq") ?: throw TeamHubException.Malformed("event frame has no seq")
                val name = obj.string("event") ?: throw TeamHubException.Malformed("event frame has no name")
                TeamHubChannelUpdate.Event(
                    TeamHubEvent(
                        name = TeamHubEventName.fromWire(name),
                        rawName = name,
                        seq = seq,
                        payload = obj["payload"] ?: kotlinx.serialization.json.JsonObject(emptyMap()),
                        timestampEpochMs = obj.long("ts") ?: 0L,
                    ),
                )
            }
            "resync_required" -> TeamHubChannelUpdate.ResyncRequired(
                reason = obj.string("reason") ?: "",
                latestSeq = obj.long("latest_seq") ?: 0L,
            )
            "pong" -> TeamHubChannelUpdate.Pong(obj.long("ts") ?: 0L)
            else -> TeamHubChannelUpdate.Ignored(type)
        }
    }
}

/** Team-hub sequence cursor. Completely independent from bridge socket SeqTracker. */
class TeamHubCursor(initialLastSeq: Long = 0L) {
    sealed interface Outcome {
        data object Applied : Outcome
        data object Duplicate : Outcome
        data class Gap(val expected: Long, val received: Long) : Outcome
    }

    @Volatile
    var lastSeq: Long = maxOf(0L, initialLastSeq)
        private set
    @Volatile
    var resyncCount: Int = 0
        private set
    @Volatile
    var lastOutcome: Outcome? = null
        private set

    @Synchronized
    fun accept(seq: Long): Outcome {
        val result: Outcome = when {
            seq <= lastSeq -> Outcome.Duplicate
            seq > lastSeq + 1L -> Outcome.Gap(lastSeq + 1L, seq)
            else -> Outcome.Applied
        }
        if (seq > lastSeq) lastSeq = seq
        lastOutcome = result
        return result
    }

    @Synchronized
    fun requireResync() {
        lastSeq = 0L
        resyncCount += 1
    }

    @Synchronized
    fun reset() {
        lastSeq = 0L
    }
}

sealed interface TeamHubSocketMessage {
    data class Text(val text: String) : TeamHubSocketMessage
    data class Binary(val bytes: ByteArray) : TeamHubSocketMessage {
        override fun equals(other: Any?): Boolean = other is Binary && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
    }
    data class Closed(val code: Int?, val reason: String?) : TeamHubSocketMessage
    /** Non-101 HTTP response to WebSocket handshake (OkHttp onFailure with non-null response). */
    data class HttpUpgradeFailure(val status: Int, val detail: String?) : TeamHubSocketMessage
}

enum class TeamHubCloseCode(val wireCode: Int) {
    RATE_LIMITED(1008),
    PAYLOAD_TOO_LARGE(1009),
}

interface TeamHubSocket {
    suspend fun send(text: String)
    suspend fun receive(): TeamHubSocketMessage
    fun close()
}

fun interface TeamHubSocketFactory {
    fun open(request: Request): TeamHubSocket
}

class OkHttpTeamHubSocket(
    request: Request,
    private val client: OkHttpClient = defaultSocketClient(),
) : TeamHubSocket {
    private val incoming = Channel<TeamHubSocketMessage>(Channel.UNLIMITED)
    private val listener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            incoming.trySend(TeamHubSocketMessage.Text(text))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            incoming.trySend(TeamHubSocketMessage.Binary(bytes.toByteArray()))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            incoming.trySend(TeamHubSocketMessage.Closed(code, reason))
            incoming.close()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response != null) {
                incoming.trySend(TeamHubSocketMessage.HttpUpgradeFailure(response.code, (t.message ?: "upgrade failed").take(160)))
            } else {
                incoming.trySend(TeamHubSocketMessage.Closed(null, (t.message ?: "socket failed").take(160)))
            }
            incoming.close()
        }
    }

    private val webSocket: WebSocket = client.newWebSocket(request, listener)

    override suspend fun send(text: String) {
        if (!webSocket.send(text)) throw TeamHubException.Transport("channel socket did not accept frame")
    }

    override suspend fun receive(): TeamHubSocketMessage = try {
        incoming.receive()
    } catch (e: ClosedReceiveChannelException) {
        throw TeamHubException.Transport("the channel closed")
    }

    override fun close() {
        webSocket.close(1000, "client closed")
    }

    companion object {
        private fun defaultSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

class TeamHubChannel(
    private val client: TeamHubClient,
    private val teamId: String,
    private val tokenProvider: suspend () -> String,
    sinceSeq: Long = 0L,
    private val socketFactory: TeamHubSocketFactory = TeamHubSocketFactory { request -> OkHttpTeamHubSocket(request) },
    private val log: EventLog? = null,
) {
    constructor(
        client: TeamHubClient,
        teamId: String,
        token: String,
        sinceSeq: Long = 0L,
        socketFactory: TeamHubSocketFactory = TeamHubSocketFactory { request -> OkHttpTeamHubSocket(request) },
        log: EventLog? = null,
    ) : this(client, teamId, { token }, sinceSeq, socketFactory, log)

    private val socketLock = Any()
    private val cursor = TeamHubCursor(sinceSeq)
    private var socket: TeamHubSocket? = null
    private var closedByUser = false
    private var connectEpoch = 0L

    val sinceSeq: Long get() = cursor.lastSeq
    val resyncCount: Int get() = cursor.resyncCount
    val lastAcceptOutcome: TeamHubCursor.Outcome? get() = cursor.lastOutcome
    val isClosed: Boolean get() = synchronized(socketLock) { closedByUser }

    /**
     * Opens the hub channel socket from the current team cursor. Uses socketLock consistently with close();
     * once close() is called on this instance it never reopens (create a new TeamHubChannel instead).
     * Concurrent or close-racing connect() calls cannot leak or overwrite a newer socket.
     */
    suspend fun connect(): String {
        val attempt = synchronized(socketLock) {
            if (closedByUser) throw TeamHubException.Transport("the channel has been closed")
            connectEpoch += 1L
            connectEpoch
        }
        val token = tokenProvider()
        if (token.isBlank()) throw TeamHubException.MissingSession
        val since = cursor.lastSeq
        val request = client.channelRequest(teamId, token, since)
        val opened = socketFactory.open(request)
        var previous: TeamHubSocket? = null
        val accepted = synchronized(socketLock) {
            if (closedByUser || connectEpoch != attempt) {
                false
            } else {
                previous = socket
                socket = opened
                true
            }
        }
        if (!accepted) {
            opened.close()
            throw TeamHubException.Transport("the channel has been closed")
        }
        previous?.close()
        val url = client.channelWebSocketUrl(teamId, since)
        log?.write("TEAM", "channel opening from seq " + since)
        return url
    }

    suspend fun receive(): TeamHubChannelUpdate {
        val current = requireSocket()
        return when (val message = current.receive()) {
            is TeamHubSocketMessage.HttpUpgradeFailure ->
                if (message.status == 401) {
                    throw TeamHubException.Refused(401, TeamHubErrorCode.UNAUTHORIZED, null)
                } else {
                    throw TeamHubException.Transport("channel HTTP upgrade failed with status " + message.status)
                }
            is TeamHubSocketMessage.Closed -> when (message.code) {
                TeamHubCloseCode.RATE_LIMITED.wireCode -> throw TeamHubException.Transport("the hub closed the channel: rate limited")
                TeamHubCloseCode.PAYLOAD_TOO_LARGE.wireCode -> throw TeamHubException.Transport("the hub closed the channel: frame too large")
                else -> throw TeamHubException.Transport(message.reason ?: "the channel closed")
            }
            is TeamHubSocketMessage.Binary -> applyCursor(TeamHubFrameCodec.decode(String(message.bytes, Charsets.UTF_8)))
            is TeamHubSocketMessage.Text -> applyCursor(TeamHubFrameCodec.decode(message.text))
        }
    }

    suspend fun ping(atEpochMs: Long = System.currentTimeMillis()) {
        requireSocket().send(TeamHubFrameCodec.ping(atEpochMs))
    }

    suspend fun resume() {
        requireSocket().send(TeamHubFrameCodec.resume(cursor.lastSeq))
    }

    suspend fun reconnect(): String = connect()

    fun close() {
        val toClose = synchronized(socketLock) {
            closedByUser = true
            connectEpoch += 1L
            val held = socket
            socket = null
            held
        }
        toClose?.close()
    }

    private fun requireSocket(): TeamHubSocket = synchronized(socketLock) {
        if (closedByUser) throw TeamHubException.Transport("the channel has been closed")
        socket ?: throw TeamHubException.Transport("the channel is not connected")
    }

    private fun applyCursor(update: TeamHubChannelUpdate): TeamHubChannelUpdate = when (update) {
        is TeamHubChannelUpdate.Event -> when (val outcome = cursor.accept(update.event.seq)) {
            TeamHubCursor.Outcome.Applied -> update
            TeamHubCursor.Outcome.Duplicate -> TeamHubChannelUpdate.Ignored("duplicate " + update.event.seq)
            is TeamHubCursor.Outcome.Gap -> {
                log?.write("TEAM", "channel seq gap expected=" + outcome.expected + " received=" + outcome.received)
                update
            }
        }
        is TeamHubChannelUpdate.ResyncRequired -> {
            cursor.requireResync()
            log?.write("TEAM", "channel resync required; cursor cleared, latestSeq=" + update.latestSeq)
            update
        }
        is TeamHubChannelUpdate.Pong, is TeamHubChannelUpdate.Ignored -> update
    }
}
