package dev.dsh.whale.core

import android.content.Context
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import kotlin.coroutines.resume

// Optional direct W1 carrier. It never changes the paired identity or single writer: the
// host bridge keeps the authenticated WebSocket as primary and only RouteBond promotes this lane.
internal class WebRtcDirect(
    context: Context,
    private val bond: RouteBond,
    private val iceServers: List<PeerConnection.IceServer>,
    private val maySignal: () -> Boolean,
    private val log: (String) -> Unit = {},
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val offerId = ByteArray(18).also(SecureRandom()::nextBytes)
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    @Volatile private var closed = false
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var lane: BondLane? = null
    private var disconnectJob: Job? = null
    @Volatile private var gathering: CompletableDeferred<Unit>? = null
    private val frames = WebRtcFrameAssembler()

    fun start(exchange: suspend (JsonObject) -> JsonObject) {
        scope.launch {
            try {
                // Native-library initialization can throw LinkageError (for example
                // UnsatisfiedLinkError). Keep that failure inside the optional lane;
                // the relay and all existing paths must remain usable.
                prepare(appContext)
                negotiate(exchange)
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Throwable) { close("negotiate-${error.javaClass.simpleName}") }
        }
    }

    private suspend fun negotiate(exchange: suspend (JsonObject) -> JsonObject) {
        if (closed || !maySignal()) return
        val factory = nativeFactory()
        val configuration = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            iceCandidatePoolSize = 0
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val connection = factory.createPeerConnection(configuration, observer)
            ?: return close("create-failed")
        synchronized(lock) { if (closed) return else pc = connection }
        val dataChannel = connection.createDataChannel(WEBRTC_LABEL, DataChannel.Init().apply {
            ordered = true
            maxRetransmits = -1
            maxRetransmitTimeMs = -1
            protocol = "whale-w1"
        }) ?: return close("channel-create-failed")
        synchronized(lock) { if (closed) return else channel = dataChannel }
        dataChannel.registerObserver(channelObserver)

        val created = awaitSdp { connection.createOffer(it, MediaConstraints()) }
        awaitSetSdp { connection.setLocalDescription(it, created) }
        val complete = gathering ?: CompletableDeferred<Unit>().also { gathering = it }
        if (connection.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) complete.complete(Unit)
        // Responsive STUN servers must not be held back by one unreachable server. After the
        // bounded wait, the local description carries whatever candidates were gathered so far.
        withTimeoutOrNull(WEBRTC_GATHER_TIMEOUT_MS) { complete.await() }
        if (closed || !maySignal()) return close("signal-unavailable")
        val local = connection.localDescription ?: return close("local-description-missing")
        if (local.description.isEmpty() || local.description.length > WEBRTC_MAX_SDP_CHARS) return close("sdp-too-large")
        val answer = exchange(buildJsonObject {
            put("op", "offer")
            put("id", offerId)
            put("sdp", local.description)
        })
        if (answer.string("id") != offerId) return close("answer-id-mismatch")
        val remote = answer.string("sdp") ?: return close("answer-missing")
        if (!remote.startsWith("v=0\r\n") || remote.length > WEBRTC_MAX_SDP_CHARS) return close("answer-invalid")
        awaitSetSdp { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, remote)) }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathering?.complete(Unit)
        }
        override fun onIceCandidate(candidate: IceCandidate) = Unit // complete candidates ride the SDP answer/offer
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) {
            // Dispose native objects away from the signaling-thread callback.
            scope.launch { runCatching { channel.close(); channel.dispose() } }
        }
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
        override fun onRemoveTrack(receiver: RtpReceiver) = Unit
        override fun onTrack(transceiver: RtpTransceiver) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.FAILED) closeLater("ice-failed")
            if (state == PeerConnection.IceConnectionState.DISCONNECTED) armDisconnectGrace()
            if (state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED) clearDisconnectGrace()
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.CLOSED) closeLater("pc-$state")
            if (state == PeerConnection.PeerConnectionState.DISCONNECTED) armDisconnectGrace()
            if (state == PeerConnection.PeerConnectionState.CONNECTED) clearDisconnectGrace()
        }
    }

    private val channelObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() {
            val current = synchronized(lock) { channel } ?: return
            when (current.state()) {
                DataChannel.State.OPEN -> promote(current)
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> closeLater("channel-closed")
                else -> Unit
            }
        }
        override fun onMessage(message: DataChannel.Buffer) {
            if (closed || !message.binary) {
                closeLater("non-binary-frame")
                return
            }
            val bytes = ByteArray(message.data.remaining())
            message.data.get(bytes)
            val delivered = synchronized(frames) { frames.accept(bytes) }
            val owned = synchronized(lock) { lane } ?: return
            if (synchronized(frames) { frames.broken }) {
                closeLater("frame-protocol")
                return
            }
            if (delivered != null) bond.receive(owned, delivered)
        }
    }

    private fun promote(current: DataChannel) {
        val newLane = synchronized(lock) {
            if (closed || lane != null || channel !== current) return
            frames.reset()
            BondLane(kind = "webrtc", datagramLimit = WEBRTC_MAX_MESSAGE_BYTES,
                retire = { close("retired") }, send = { packet -> send(current, packet) })
                .also { lane = it }
        }
        bond.up(newLane)
    }

    private fun send(current: DataChannel, packet: String): Boolean {
        if (closed || lane == null || channel !== current || current.state() != DataChannel.State.OPEN) return false
        val frames = encodeWebRtcFrames(packet)
        if (frames.isEmpty()) return false
        val bytes = frames.sumOf { it.size.toLong() }
        if (current.bufferedAmount() + bytes > WEBRTC_SEND_BUFFER_LIMIT) return false
        for (frame in frames) {
            if (!current.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))) { close("send-failed"); return false }
        }
        return true
    }

    private fun armDisconnectGrace() {
        synchronized(lock) {
            if (closed || disconnectJob?.isActive == true) return
            disconnectJob = scope.launch {
                delay(WEBRTC_DISCONNECT_GRACE_MS)
                val state = pc?.connectionState()
                if (state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    state == PeerConnection.PeerConnectionState.FAILED) close("disconnected")
            }
        }
    }

    private fun clearDisconnectGrace() {
        synchronized(lock) { disconnectJob?.cancel(); disconnectJob = null }
    }

    private suspend fun awaitSdp(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { continuation ->
        start(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                if (continuation.isActive) continuation.resume(description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException(error.take(120))))
            }
            override fun onSetFailure(error: String) = Unit
        })
    }

    private suspend fun awaitSetSdp(start: (SdpObserver) -> Unit) = suspendCancellableCoroutine<Unit> { continuation ->
        start(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onSetSuccess() { if (continuation.isActive) continuation.resume(Unit) }
            override fun onCreateFailure(error: String) = Unit
            override fun onSetFailure(error: String) {
                if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException(error.take(120))))
            }
        })
    }

    private fun close(reason: String) {
        val ownedLane: BondLane?
        val ownedChannel: DataChannel?
        val ownedConnection: PeerConnection?
        synchronized(lock) {
            if (closed) return
            closed = true
            disconnectJob?.cancel(); disconnectJob = null
            ownedLane = lane; lane = null
            ownedChannel = channel; channel = null
            ownedConnection = pc; pc = null
        }
        if (ownedLane != null) bond.down(ownedLane)
        scope.cancel()
        log("webrtc path closed: $reason")
        runCatching { ownedChannel?.unregisterObserver() }
        runCatching { ownedChannel?.close() }
        runCatching { ownedChannel?.dispose() }
        runCatching { ownedConnection?.close() }
        runCatching { ownedConnection?.dispose() }
    }

    // Observer callbacks run on WebRTC's native signaling thread. Disposing a
    // PeerConnection/DataChannel in that callback can re-enter the native thread
    // and abort the process. Hand cleanup to our supervisor-backed IO scope.
    private fun closeLater(reason: String) {
        scope.launch { close(reason) }
    }

    override fun close() { close("local-close") }

    companion object {
        private const val WEBRTC_GATHER_TIMEOUT_MS = 6_000L
        private const val WEBRTC_DISCONNECT_GRACE_MS = 5_000L
        private const val WEBRTC_MAX_SDP_CHARS = 128 * 1024
        @Volatile private var sharedFactory: PeerConnectionFactory? = null
        @Volatile private var libraryInitialized = false

        private fun nativeFactory(): PeerConnectionFactory {
            synchronized(this) {
                sharedFactory?.let { return it }
                if (!libraryInitialized) {
                    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(
                        checkNotNull(initializeContext) { "WebRtcDirect.prepare must run first" }).createInitializationOptions())
                    libraryInitialized = true
                }
                return PeerConnectionFactory.builder().createPeerConnectionFactory().also { sharedFactory = it }
            }
        }

        // Set once by the app-facing caller before start(); kept separate from per-peer work.
        @Volatile private var initializeContext: Context? = null
        fun prepare(context: Context) {
            initializeContext = context.applicationContext
            nativeFactory()
        }

        fun iceServers(custom: List<StunEndpoint>): List<PeerConnection.IceServer> {
            val endpoints = (DEFAULT_STUN_SERVERS.map { StunEndpoint(it.first, it.second) } + custom)
                .distinctBy { it.host.lowercase() + ":" + it.port }.take(12)
            return endpoints.map { PeerConnection.IceServer.builder("stun:${it.host}:${it.port}").createIceServer() }
        }
    }
}
