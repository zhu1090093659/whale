package dev.dsh.whale.core

/** Priority lanes defined by §46.3 plus a strict causal FIFO for business writes. */
enum class RelayScheduleLane {
    HEARTBEAT_CONTROL,
    INTERACTIVE,
    REALTIME_OUTPUT,
    HISTORY_ATTACHMENTS,
    BACKGROUND_SYNC,
    BUSINESS_WRITES,
}

data class ScheduledPiece(
    val text: String,
    val requestId: Long?,
    val method: String?,
    val firstOfItem: Boolean,
    val lastOfItem: Boolean,
)

/**
 * Pre-encryption, pre-sequence-number uplink scheduler for negotiated standalone sessions (§46.3).
 *
 * Peer budget & safety invariants:
 * - At most ONE large message is in fragment emission at any moment, so the peer assembler never holds
 *   more than 1 unfinished pkt id (hard peer limit: 8) and never retains more than a single frame budget
 *   (<= ProtocolV1.MAX_FRAME_BYTES, below the peer cumulative retained-chars cap).
 * - Small unfragmented frames (heartbeats, short controls, short reads/writes) and chunks of the one active
 *   large message rotate over a bounded 12-slot schedule, so independent short tasks always insert between
 *   chunks and every small lane gets bounded wait (at most one cycle of 12 unit slots) and minimum share.
 * - All business writes (small or large) share one FIFO queue (BUSINESS_WRITES) and never pass one another.
 * - Enqueue admission is atomic: an item rejected for queue overflow has 0 pieces queued and 0 bytes sent
 *   (honest not_sent). Partially sent items are never cancelled/dropped mid-frame; failures close the socket
 *   so the peer releases assembler state, and W1 retransmission only resends already-sealed ciphertext.
 */
internal class RelayUplinkScheduler(
    private val fragmentThresholdChars: Int = FramePacketAssembler.CHUNK_CHARS,
) {
    class QueueOverflowException : Exception("uplink scheduler queue is full")

    private data class Item(
        val pieces: ArrayDeque<String>,
        val requestId: Long?,
        val method: String?,
        val isLarge: Boolean,
        var emitted: Int = 0,
    )

    private val lock = Any()
    private val queues: Map<RelayScheduleLane, ArrayDeque<Item>> =
        RelayScheduleLane.entries.associateWith { ArrayDeque() }

    // Only the head item of a lane can be large and active; at most one large item across all lanes is active.
    private var activeLarge: Item? = null
    private var activeLargeLane: RelayScheduleLane? = null

    // Every lane appears at least once per cycle; control/interactive/write slots are weighted higher.
    private val scheduleCycle = listOf(
        RelayScheduleLane.HEARTBEAT_CONTROL,
        RelayScheduleLane.INTERACTIVE,
        RelayScheduleLane.BUSINESS_WRITES,
        RelayScheduleLane.REALTIME_OUTPUT,
        RelayScheduleLane.HEARTBEAT_CONTROL,
        RelayScheduleLane.INTERACTIVE,
        RelayScheduleLane.BUSINESS_WRITES,
        RelayScheduleLane.HISTORY_ATTACHMENTS,
        RelayScheduleLane.HEARTBEAT_CONTROL,
        RelayScheduleLane.INTERACTIVE,
        RelayScheduleLane.BUSINESS_WRITES,
        RelayScheduleLane.BACKGROUND_SYNC,
    )
    private var cursor = 0
    private var queuedPieces = 0
    private var queuedChars = 0L

    val pendingPieceCount: Int get() = synchronized(lock) { queuedPieces }

    fun submitRpc(requestId: Long, method: String, text: String, isBusinessWrite: Boolean) {
        submit(text, classifyRpc(method, isBusinessWrite), requestId, method)
    }

    fun submitHeartbeat(text: String) {
        submit(text, RelayScheduleLane.HEARTBEAT_CONTROL, null, null)
    }

    fun submit(
        text: String,
        lane: RelayScheduleLane,
        requestId: Long? = null,
        method: String? = null,
    ) {
        val isLarge = text.length > fragmentThresholdChars
        val frameList: List<String> = try {
            if (isLarge) FramePacketEncoder.fragmentRawUplink(text) else listOf(text)
        } catch (e: FramePacketException) {
            throw IllegalArgumentException("frame cannot be scheduled", e)
        }
        val chars = frameList.sumOf { it.length.toLong() }
        synchronized(lock) {
            if (queuedPieces + frameList.size > MAX_QUEUED_PIECES || queuedChars + chars > MAX_QUEUED_CHARS) {
                throw QueueOverflowException()
            }
            queues[lane]!!.addLast(Item(ArrayDeque(frameList), requestId, method, isLarge))
            queuedPieces += frameList.size
            queuedChars += chars
        }
    }

    fun hasWork(): Boolean = synchronized(lock) { queues.values.any { it.isNotEmpty() } }

    fun pollBatch(maxPieces: Int): List<ScheduledPiece> {
        if (maxPieces <= 0) return emptyList()
        return synchronized(lock) {
            val out = ArrayList<ScheduledPiece>(minOf(maxPieces, 64))
            repeat(maxPieces) {
                val piece = nextUnitLocked() ?: return@synchronized out
                out.add(piece)
            }
            out
        }
    }

    private fun nextUnitLocked(): ScheduledPiece? {
        // 1. Rotate through schedule tokens: pick a lane whose head can emit right now.
        for (offset in scheduleCycle.indices) {
            val idx = (cursor + offset) % scheduleCycle.size
            val lane = scheduleCycle[idx]
            val head = queues[lane]?.firstOrNull() ?: continue
            val actionable = !head.isLarge || activeLarge == null || activeLarge === head
            if (actionable) {
                cursor = (idx + 1) % scheduleCycle.size
                return emitLaneHeadLocked(lane)
            }
        }
        // 2. Only large items queued and a large item is active: advance it so it always finishes.
        val active = activeLarge
        val activeLane = activeLargeLane
        if (active != null && activeLane != null) {
            return popHeadLocked(activeLane)
        }
        // 3. No active large and all non-empty heads are large: admit the first queued large by cursor order.
        for (offset in scheduleCycle.indices) {
            val lane = scheduleCycle[(cursor + offset) % scheduleCycle.size]
            if (queues[lane]?.firstOrNull()?.isLarge == true) {
                cursor = (cursor + offset + 1) % scheduleCycle.size
                return emitLaneHeadLocked(lane)
            }
        }
        return null
    }

    private fun emitLaneHeadLocked(lane: RelayScheduleLane): ScheduledPiece? {
        val head = queues[lane]?.firstOrNull() ?: return null
        if (head.isLarge) {
            if (activeLarge == null) {
                activeLarge = head
                activeLargeLane = lane
            }
            if (activeLarge !== head) return null
        }
        return popHeadLocked(lane)
    }

    private fun popHeadLocked(lane: RelayScheduleLane): ScheduledPiece {
        val q = queues[lane]!!
        val item = q.first()
        val text = item.pieces.removeFirst()
        item.emitted += 1
        queuedPieces -= 1
        queuedChars -= text.length
        val last = item.pieces.isEmpty()
        if (last) {
            q.removeFirst()
            if (activeLarge === item) {
                activeLarge = null
                activeLargeLane = null
            }
        }
        return ScheduledPiece(text, item.requestId, item.method, item.emitted == 1, last)
    }

    /**
     * Removes remaining pieces of a request ONLY when the caller guarantees its first piece never reached
     * the transport (pump calls this solely on a pre-send firstOfItem failure). Peer never saw piece 0, so
     * peer retains zero budget for this id. Mid-frame failures must close the connection instead.
     */
    fun discardRemainingForUnsentFirstItem(requestId: Long): Boolean = synchronized(lock) {
        for (q in queues.values) {
            val target = q.firstOrNull { it.requestId == requestId } ?: continue
            q.remove(target)
            if (activeLarge === target) {
                // Only reachable if piece 0 was popped before ever being sent; nothing of it reached peer.
                activeLarge = null
                activeLargeLane = null
            }
            queuedPieces -= target.pieces.size
            queuedChars -= target.pieces.sumOf { it.length.toLong() }
            return@synchronized true
        }
        false
    }

    fun clear() = synchronized(lock) {
        queues.values.forEach { it.clear() }
        activeLarge = null
        activeLargeLane = null
        queuedPieces = 0
        queuedChars = 0L
        cursor = 0
    }

    companion object {
        const val MAX_QUEUED_PIECES = 2048
        const val MAX_QUEUED_CHARS = 16L * 1024L * 1024L

        fun classifyRpc(method: String, isBusinessWrite: Boolean): RelayScheduleLane {
            if (isBusinessWrite) return RelayScheduleLane.BUSINESS_WRITES
            return when (method) {
                ProtocolV1.Method.TRANSPORT_BOND,
                ProtocolV1.Method.TRANSPORT_WEBRTC,
                "ping", "pong",
                -> RelayScheduleLane.HEARTBEAT_CONTROL

                ProtocolV1.Method.SESSION_HISTORY,
                ProtocolV1.Method.SESSION_HISTORY_DEEP,
                ProtocolV1.Method.SESSION_ATTACHMENT,
                ProtocolV1.Method.SESSION_ATTACHMENT_PATH,
                ProtocolV1.Method.FILES_READ,
                ProtocolV1.Method.FILES_READ_BYTES,
                ProtocolV1.Method.JOBS_OUTPUT,
                -> RelayScheduleLane.HISTORY_ATTACHMENTS

                ProtocolV1.Method.TRANSPORT_ROUTES,
                ProtocolV1.Method.HOST_READINESS,
                ProtocolV1.Method.DEVICES_LIST,
                ProtocolV1.Method.DIAGNOSTICS_LINK,
                ProtocolV1.Method.USAGE_SESSION,
                ProtocolV1.Method.USAGE_BALANCE,
                ProtocolV1.Method.USAGE_STATS,
                ProtocolV1.Method.FILES_LIST,
                ProtocolV1.Method.FILES_STAT,
                ProtocolV1.Method.FILES_SEARCH,
                ProtocolV1.Method.PLUGINS_LIST,
                -> RelayScheduleLane.BACKGROUND_SYNC

                else -> RelayScheduleLane.INTERACTIVE
            }
        }
    }
}