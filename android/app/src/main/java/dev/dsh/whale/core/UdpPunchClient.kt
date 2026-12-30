package dev.dsh.whale.core

import android.net.Network
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.zip.CRC32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val STUN_MAGIC_COOKIE: Int = 0x2112A442
const val STUN_HEADER_BYTES: Int = 20
const val STUN_TRANSACTION_ID_BYTES: Int = 12
const val STUN_TYPE_BINDING_REQUEST: Int = 0x0001
const val STUN_TYPE_BINDING_SUCCESS: Int = 0x0101
const val STUN_TYPE_BINDING_ERROR: Int = 0x0111
const val STUN_ATTR_MAPPED_ADDRESS: Int = 0x0001
const val STUN_ATTR_ERROR_CODE: Int = 0x0009
const val STUN_ATTR_XOR_MAPPED_ADDRESS: Int = 0x0020
const val STUN_ATTR_PUNCH_COOKIE: Int = 0xC001
const val STUN_ATTR_FINGERPRINT: Int = 0x8028
const val STUN_FINGERPRINT_XOR: Int = 0x5354554E

const val UDP_PUNCH_COOKIE_BYTES: Int = 32
const val UDP_PUNCH_PACKET_BYTES: Int = 40
const val UDP_PUNCH_VERSION: Int = 1
const val UDP_PUNCH_DEFAULT_KEEPALIVE_MS: Long = 25_000L
val UDP_PUNCH_CAPABILITIES: Set<String> = emptySet()

private val UDP_PUNCH_MAGIC: ByteArray = byteArrayOf('W'.code.toByte(), 'H'.code.toByte(), 'L'.code.toByte(), 'P'.code.toByte())

enum class UdpPunchPacketKind(val wireCode: Int) {
    CHECK(1),
    ECHO(2),
    ;

    companion object {
        fun fromWireCode(code: Int): UdpPunchPacketKind? = entries.firstOrNull { it.wireCode == code }
    }
}

enum class UdpPunchWireFormat {
    WHLP,
    RAW_COOKIE,
    STUN_COOKIE,
}

enum class UdpPunchStatus {
    VERIFIED,
    TIMEOUT,
    CANCELLED,
    FAILED,
}

data class UdpPunchResult(
    val status: UdpPunchStatus,
    val kind: String = "udp-punch",
    val transport: String = "udp",
    val experimental: Boolean = true,
    val generation: Long,
    val target: InetSocketAddress,
    val candidateId: String? = null,
    val reason: String? = null,
    val verifiedAtMs: Long? = null,
    val rttMs: Long? = null,
) {
    val verified: Boolean get() = status == UdpPunchStatus.VERIFIED
}

data class VerifiedUdpPunchPair(
    val target: InetSocketAddress,
    val candidateId: String? = null,
    val generation: Long,
    val verifiedAtMs: Long,
    val lastEchoAtMs: Long,
    val rttMs: Long,
)

sealed interface StunBindingResult {
    data class Success(
        val mappedAddress: InetSocketAddress,
        val transactionId: ByteArray,
        val rttMs: Long,
        val source: InetSocketAddress,
        val echoedPunchCookie: ByteArray? = null,
    ) : StunBindingResult

    data object Timeout : StunBindingResult

    data class ErrorResponse(val code: Int?, val reason: String?) : StunBindingResult

    data class Cancelled(val reason: String) : StunBindingResult

    data class Failed(val cause: Throwable) : StunBindingResult
}

class UdpPunchPacket(val kind: UdpPunchPacketKind, val cookie: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is UdpPunchPacket && kind == other.kind && cookie.contentEquals(other.cookie)

    override fun hashCode(): Int = 31 * kind.hashCode() + cookie.contentHashCode()
}

class ParsedStunDatagram(
    val type: Int,
    val transactionId: ByteArray,
    val hasFingerprint: Boolean,
    val fingerprintValid: Boolean,
    val mappedAddress: InetSocketAddress?,
    val punchCookie: ByteArray?,
    val errorCode: Int?,
    val errorReason: String?,
)

fun encodeUdpPunchPacket(kind: UdpPunchPacketKind, cookie: ByteArray): ByteArray {
    require(cookie.size == UDP_PUNCH_COOKIE_BYTES) { "UDP punch cookie must be 32 bytes" }
    val out = ByteArray(UDP_PUNCH_PACKET_BYTES)
    UDP_PUNCH_MAGIC.copyInto(out, 0)
    out[4] = kind.wireCode.toByte()
    out[5] = UDP_PUNCH_VERSION.toByte()
    out[6] = 0
    out[7] = 0
    cookie.copyInto(out, 8)
    return out
}

fun parseUdpPunchPacket(packet: ByteArray): UdpPunchPacket? {
    if (packet.size != UDP_PUNCH_PACKET_BYTES) return null
    for (i in 0..3) if (packet[i] != UDP_PUNCH_MAGIC[i]) return null
    val kind = UdpPunchPacketKind.fromWireCode(packet[4].toInt() and 0xFF) ?: return null
    if ((packet[5].toInt() and 0xFF) != UDP_PUNCH_VERSION) return null
    if ((packet[6].toInt() and 0xFF) != 0 || (packet[7].toInt() and 0xFF) != 0) return null
    return UdpPunchPacket(kind, packet.copyOfRange(8, UDP_PUNCH_PACKET_BYTES))
}

fun isStunDatagram(packet: ByteArray): Boolean =
    packet.size >= STUN_HEADER_BYTES &&
        (packet[0].toInt() and 0xC0) == 0 &&
        (packet[4].toInt() and 0xFF) == 0x21 &&
        (packet[5].toInt() and 0xFF) == 0x12 &&
        (packet[6].toInt() and 0xFF) == 0xA4 &&
        (packet[7].toInt() and 0xFF) == 0x42

fun stunCrc32(data: ByteArray, length: Int = data.size): Int {
    val crc = CRC32()
    crc.update(data, 0, length)
    return crc.value.toInt()
}

fun buildStunBindingRequestPacket(
    transactionId: ByteArray,
    punchCookie: ByteArray? = null,
    fingerprint: Boolean = true,
): ByteArray {
    require(transactionId.size == STUN_TRANSACTION_ID_BYTES) { "transactionId must be 12 bytes" }
    if (punchCookie != null) require(punchCookie.size == UDP_PUNCH_COOKIE_BYTES) { "punchCookie must be 32 bytes" }
    val attrs = ArrayList<Pair<Int, ByteArray>>()
    if (punchCookie != null) attrs.add(STUN_ATTR_PUNCH_COOKIE to punchCookie.copyOf())
    return encodeStunMessage(STUN_TYPE_BINDING_REQUEST, transactionId, attrs, fingerprint)
}

fun buildStunBindingResponsePacket(transactionId: ByteArray, mappedAddress: InetSocketAddress): ByteArray {
    require(transactionId.size == STUN_TRANSACTION_ID_BYTES) { "transactionId must be 12 bytes" }
    val address = mappedAddress.address ?: throw IllegalArgumentException("mappedAddress must be resolved")
    val rawIp = address.address
    val value = when (rawIp.size) {
        4 -> ByteArray(8).also { out ->
            out[0] = 0
            out[1] = 1
            writeU16(out, 2, mappedAddress.port xor 0x2112)
            for (i in 0..3) out[4 + i] = (rawIp[i].toInt() xor ((STUN_MAGIC_COOKIE ushr ((3 - i) * 8)) and 0xFF)).toByte()
        }
        16 -> ByteArray(20).also { out ->
            out[0] = 0
            out[1] = 2
            writeU16(out, 2, mappedAddress.port xor 0x2112)
            val mask = ByteArray(16).also { m ->
                writeU32(m, 0, STUN_MAGIC_COOKIE.toLong())
                transactionId.copyInto(m, 4)
            }
            for (i in 0..15) out[4 + i] = (rawIp[i].toInt() xor (mask[i].toInt() and 0xFF)).toByte()
        }
        else -> throw IllegalArgumentException("unsupported mapped IP size")
    }
    return encodeStunMessage(STUN_TYPE_BINDING_SUCCESS, transactionId, listOf(STUN_ATTR_XOR_MAPPED_ADDRESS to value), true)
}

private fun encodeStunMessage(
    type: Int,
    transactionId: ByteArray,
    attrs: List<Pair<Int, ByteArray>>,
    fingerprint: Boolean,
): ByteArray {
    var bodySize = 0
    for ((_, value) in attrs) bodySize += 4 + ((value.size + 3) and -4)
    val total = STUN_HEADER_BYTES + bodySize + if (fingerprint) 8 else 0
    val out = ByteArray(total)
    writeU16(out, 0, type)
    writeU16(out, 2, total - STUN_HEADER_BYTES)
    writeU32(out, 4, STUN_MAGIC_COOKIE.toLong())
    transactionId.copyInto(out, 8)
    var offset = STUN_HEADER_BYTES
    for ((attrType, value) in attrs) {
        writeU16(out, offset, attrType)
        writeU16(out, offset + 2, value.size)
        value.copyInto(out, offset + 4)
        offset += 4 + ((value.size + 3) and -4)
    }
    if (fingerprint) {
        writeU16(out, offset, STUN_ATTR_FINGERPRINT)
        writeU16(out, offset + 2, 4)
        val crc = stunCrc32(out, offset) xor STUN_FINGERPRINT_XOR
        writeU32(out, offset + 4, crc.toLong() and 0xFFFF_FFFFL)
    }
    return out
}

fun parseStunDatagram(packet: ByteArray): ParsedStunDatagram? = parseStunDatagram(packet, discovery = false)

internal fun parseStunDatagram(packet: ByteArray, discovery: Boolean): ParsedStunDatagram? {
    if (!isStunDatagram(packet)) return null
    val type = readU16(packet, 0)
    val bodyLength = readU16(packet, 2)
    if ((bodyLength and 3) != 0 || STUN_HEADER_BYTES + bodyLength != packet.size) return null
    val end = STUN_HEADER_BYTES + bodyLength
    val attrs = ArrayList<Pair<Int, ByteArray>>()
    var offset = STUN_HEADER_BYTES
    while (offset < end) {
        if (end - offset < 4) return null
        val attrType = readU16(packet, offset)
        val attrLength = readU16(packet, offset + 2)
        val padded = (attrLength + 3) and -4
        if (offset + 4 + padded > end) return null
        attrs.add(attrType to packet.copyOfRange(offset + 4, offset + 4 + attrLength))
        offset += 4 + padded
    }
    if (offset != end) return null

    val fpIndices = attrs.indices.filter { attrs[it].first == STUN_ATTR_FINGERPRINT }
    if (fpIndices.size > 1) return null
    var hasFingerprint = false
    var fingerprintValid = false
    if (fpIndices.isNotEmpty()) {
        val fpIndex = fpIndices[0]
        if (fpIndex != attrs.size - 1 || attrs[fpIndex].second.size != 4) return null
        hasFingerprint = true
        val tlvOffset = end - 8
        val expected = readU32(packet, tlvOffset + 4)
        val actual = (stunCrc32(packet, tlvOffset) xor STUN_FINGERPRINT_XOR).toLong() and 0xFFFF_FFFFL
        if (expected != actual) return null
        fingerprintValid = true
    }

    val txId = packet.copyOfRange(8, 20)
    val xorAttr = attrs.firstOrNull { it.first == STUN_ATTR_XOR_MAPPED_ADDRESS }
    if (discovery && (xorAttr == null || xorAttr.second.size != 8 || xorAttr.second[0].toInt() != 0 ||
            attrs.count { it.first == STUN_ATTR_XOR_MAPPED_ADDRESS } != 1)) return null
    val mapped: InetSocketAddress? = if (xorAttr != null) {
        decodeXorMappedAddress(xorAttr.second, txId) ?: return null
    } else {
        attrs.firstOrNull { it.first == STUN_ATTR_MAPPED_ADDRESS }?.second?.let { decodeMappedAddress(it) }
    }

    val cookieAttr = attrs.firstOrNull { it.first == STUN_ATTR_PUNCH_COOKIE && it.second.size == UDP_PUNCH_COOKIE_BYTES }
    val errorAttr = attrs.firstOrNull { it.first == STUN_ATTR_ERROR_CODE && it.second.size >= 4 }?.second
    val errorCode = errorAttr?.let { ((it[2].toInt() and 0xFF) * 100) + (it[3].toInt() and 0xFF) }
    val errorReason = errorAttr?.let {
        if (it.size > 4) String(it, 4, it.size - 4, StandardCharsets.UTF_8) else ""
    }
    return ParsedStunDatagram(
        type = type,
        transactionId = txId,
        hasFingerprint = hasFingerprint,
        fingerprintValid = fingerprintValid,
        mappedAddress = mapped,
        punchCookie = cookieAttr?.second?.copyOf(),
        errorCode = errorCode,
        errorReason = errorReason,
    )
}

private fun decodeXorMappedAddress(value: ByteArray, transactionId: ByteArray): InetSocketAddress? {
    if (value.size < 8 || value[0].toInt() != 0 || transactionId.size != STUN_TRANSACTION_ID_BYTES) return null
    val port = readU16(value, 2) xor 0x2112
    val family = value[1].toInt() and 0xFF
    return when (family) {
        1 -> {
            if (value.size != 8) return null
            val raw = ByteArray(4) { i ->
                (value[4 + i].toInt() xor ((STUN_MAGIC_COOKIE ushr ((3 - i) * 8)) and 0xFF)).toByte()
            }
            val addr = runCatching { InetAddress.getByAddress(raw) }.getOrNull() ?: return null
            InetSocketAddress(addr, port)
        }
        2 -> {
            if (value.size != 20) return null
            val mask = ByteArray(16).also {
                writeU32(it, 0, STUN_MAGIC_COOKIE.toLong())
                transactionId.copyInto(it, 4)
            }
            val raw = ByteArray(16) { i -> (value[4 + i].toInt() xor (mask[i].toInt() and 0xFF)).toByte() }
            val addr = runCatching { InetAddress.getByAddress(raw) }.getOrNull() ?: return null
            InetSocketAddress(addr, port)
        }
        else -> null
    }
}

private fun decodeMappedAddress(value: ByteArray): InetSocketAddress? {
    if (value.size < 8 || value[0].toInt() != 0) return null
    val port = readU16(value, 2)
    return when (value[1].toInt() and 0xFF) {
        1 -> {
            if (value.size != 8) return null
            val addr = runCatching { InetAddress.getByAddress(value.copyOfRange(4, 8)) }.getOrNull() ?: return null
            InetSocketAddress(addr, port)
        }
        2 -> {
            if (value.size != 20) return null
            val addr = runCatching { InetAddress.getByAddress(value.copyOfRange(4, 20)) }.getOrNull() ?: return null
            InetSocketAddress(addr, port)
        }
        else -> null
    }
}

private fun writeU16(out: ByteArray, offset: Int, value: Int) {
    out[offset] = ((value ushr 8) and 0xFF).toByte()
    out[offset + 1] = (value and 0xFF).toByte()
}

private fun writeU32(out: ByteArray, offset: Int, value: Long) {
    out[offset] = ((value ushr 24) and 0xFF).toByte()
    out[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    out[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    out[offset + 3] = (value and 0xFF).toByte()
}

private fun readU16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun readU32(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFF) shl 24) or
        ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
        ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
        (bytes[offset + 3].toLong() and 0xFF)

private fun toHex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        sb.append(digits[v ushr 4]).append(digits[v and 0xF])
    }
    return sb.toString()
}

class UdpPunchClient(
    private val network: Network? = null,
    private val bindAddress: InetAddress? = null,
    private val bindPort: Int = 0,
    private val checkIntervalMs: Long = 500L,
    private val checkTimeoutMs: Long = 5_000L,
    private val keepAliveIntervalMs: Long = UDP_PUNCH_DEFAULT_KEEPALIVE_MS,
    private val autoEcho: Boolean = true,
    private val respondToBindingRequests: Boolean = true,
    private val requireFingerprint: Boolean = true,
    private val maxTrackedTargets: Int = 64,
    private val initialGeneration: Long = 1L,
    private val socketProvider: () -> DatagramSocket = { DatagramSocket(null) },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val random: SecureRandom = SecureRandom(),
) : AutoCloseable {
    private class PendingStun(
        val target: InetSocketAddress,
        val requireFingerprint: Boolean,
        val generation: Long,
        val startedMonoMs: Long,
        val deferred: CompletableDeferred<StunBindingResult> = CompletableDeferred(),
    )

    private class PendingPunch(
        val cookie: ByteArray,
        val target: InetSocketAddress,
        val targetKey: String,
        val candidateId: String?,
        val generation: Long,
        val startedMonoMs: Long,
        val deferred: CompletableDeferred<UdpPunchResult> = CompletableDeferred(),
    )

    private class EchoBucket(var tokens: Double, var updatedAtMs: Long)

    private val lock = Any()
    private val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stunPending = HashMap<String, PendingStun>()
    private val punchPending = LinkedHashMap<String, PendingPunch>()
    private val verified = LinkedHashMap<String, VerifiedUdpPunchPair>()
    private val keepaliveJobs = HashMap<String, Job>()
    private val keepaliveCookies = HashMap<String, String>()
    private val echoBuckets = LinkedHashMap<String, EchoBucket>()

    @Volatile private var socket: DatagramSocket? = null
    private var receiveJob: Job? = null
    @Volatile private var closedState: Boolean = false
    @Volatile private var currentGeneration: Long = initialGeneration

    init {
        require(bindPort in 0..65_535) { "bindPort must be in 0..65535" }
        require(checkIntervalMs > 0 && checkTimeoutMs > 0) { "check intervals and timeouts must be positive" }
        require(keepAliveIntervalMs >= 0) { "keepAliveIntervalMs must be >= 0" }
        require(maxTrackedTargets in 1..1_024) { "maxTrackedTargets must be in 1..1024" }
        require(initialGeneration >= 1L) { "initialGeneration must be >= 1" }
    }

    val capabilities: Set<String> get() = UDP_PUNCH_CAPABILITIES
    val closed: Boolean get() = closedState
    val generation: Long get() = currentGeneration
    val pendingAttemptCount: Int get() = synchronized(lock) { punchPending.size }
    val pendingStunQueryCount: Int get() = synchronized(lock) { stunPending.size }

    fun localEndpoint(): InetSocketAddress? {
        val s = socket ?: return null
        if (s.isClosed || !s.isBound) return null
        return s.localSocketAddress as? InetSocketAddress
    }

    fun verifiedTargets(): List<VerifiedUdpPunchPair> = synchronized(lock) {
        verified.values.filter { it.generation == currentGeneration }
    }

    suspend fun bind(): InetSocketAddress = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (closedState) throw IllegalStateException("UdpPunchClient is closed")
            val existing = socket
            if (existing != null && !existing.isClosed && existing.isBound) {
                return@synchronized existing.localSocketAddress as InetSocketAddress
            }
            val created = socketProvider()
            try {
                created.soTimeout = RECEIVE_POLL_TIMEOUT_MS.toInt()
                val localBind = if (bindAddress != null) InetSocketAddress(bindAddress, bindPort) else InetSocketAddress(bindPort)
                if (network != null) network.bindSocket(created)
                created.bind(localBind)
            } catch (failure: Throwable) {
                runCatching { created.close() }
                throw failure
            }
            socket = created
            receiveJob = clientScope.launch { receiveLoop(created) }
            created.localSocketAddress as InetSocketAddress
        }
    }

    suspend fun queryStunBinding(
        server: InetSocketAddress,
        timeoutMs: Long = 3_000L,
        requireFingerprint: Boolean = this.requireFingerprint,
        punchCookie: ByteArray? = null,
        transactionId: ByteArray? = null,
    ): StunBindingResult {
        require(server.port in 1..65_535 && timeoutMs > 0L) { "invalid STUN server port or timeout" }
        if (punchCookie != null) require(punchCookie.size == UDP_PUNCH_COOKIE_BYTES) { "punchCookie must be 32 bytes" }
        val txId = transactionId?.copyOf() ?: randomBytes(STUN_TRANSACTION_ID_BYTES)
        require(txId.size == STUN_TRANSACTION_ID_BYTES) { "transactionId must be 12 bytes" }
        val target = resolveEndpoint(server) ?: return StunBindingResult.Failed(IOException("unresolved STUN server"))
        val gen = currentGeneration
        if (closedState) return StunBindingResult.Cancelled("closed")
        try {
            bind()
        } catch (ce: CancellationException) {
            throw ce
        } catch (failure: Throwable) {
            return StunBindingResult.Failed(failure)
        }
        if (closedState || gen != currentGeneration) {
            return StunBindingResult.Cancelled(if (closedState) "closed" else "generation-cancelled")
        }
        val key = toHex(txId)
        val entry = PendingStun(target, requireFingerprint, gen, monotonicMs())
        synchronized(lock) {
            if (closedState) return StunBindingResult.Cancelled("closed")
            if (stunPending.containsKey(key)) {
                return StunBindingResult.Failed(IllegalStateException("transactionId already in flight"))
            }
            stunPending[key] = entry
        }
        val request = buildStunBindingRequestPacket(txId, punchCookie, fingerprint = true)
        try {
            sendBytes(request, target)
        } catch (failure: Throwable) {
            synchronized(lock) { stunPending.remove(key, entry) }
            return StunBindingResult.Failed(failure)
        }
        return try {
            val result = withTimeoutOrNull(timeoutMs) { entry.deferred.await() } ?: StunBindingResult.Timeout
            if (closedState && result !is StunBindingResult.Cancelled) {
                StunBindingResult.Cancelled("closed")
            } else if (result is StunBindingResult.Success && gen != currentGeneration) {
                StunBindingResult.Cancelled("generation-cancelled")
            } else {
                result
            }
        } finally {
            synchronized(lock) { stunPending.remove(key, entry) }
        }
    }

    suspend fun discoverMapping(server: InetSocketAddress, timeoutMs: Long = 3_000L): StunBindingResult =
        queryStunBinding(server, timeoutMs)

    suspend fun punch(
        target: InetSocketAddress,
        cookie: ByteArray? = null,
        timeoutMs: Long = checkTimeoutMs,
        intervalMs: Long = checkIntervalMs,
        generation: Long = this.currentGeneration,
        candidateId: String? = null,
        wireFormat: UdpPunchWireFormat = UdpPunchWireFormat.WHLP,
        force: Boolean = false,
    ): UdpPunchResult {
        require(target.port in 1..65_535) { "punch target port must be in 1..65535" }
        require(timeoutMs > 0L && intervalMs > 0L) { "punch timeout and interval must be positive" }
        if (cookie != null) {
            require(cookie.size == UDP_PUNCH_COOKIE_BYTES) { "UDP punch cookie must be 32 bytes" }
            require(cookie.any { it.toInt() != 0 }) { "UDP punch cookie must not be all zero" }
        }
        val gen = when {
            closedState -> generation.coerceAtLeast(currentGeneration)
            generation < currentGeneration -> return punchCancelled(generation, target, candidateId, "generation-cancelled")
            generation > currentGeneration -> {
                setGeneration(generation)
                currentGeneration
            }
            else -> currentGeneration
        }
        if (closedState) return punchCancelled(gen, target, candidateId, "closed")
        val resolved = resolveEndpoint(target)
            ?: return UdpPunchResult(UdpPunchStatus.FAILED, generation = gen, target = target, candidateId = candidateId, reason = "unresolved-target")
        if (resolved.address?.isAnyLocalAddress == true) {
            throw IllegalArgumentException("punch target address must be a specific peer address")
        }
        if (closedState || currentGeneration != gen) {
            return punchCancelled(gen, resolved, candidateId, if (closedState) "closed" else "generation-cancelled")
        }
        try {
            bind()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return UdpPunchResult(UdpPunchStatus.FAILED, generation = gen, target = resolved, candidateId = candidateId, reason = "bind-failed")
        }
        val tKey = endpointKey(resolved)
        if (!force) {
            val existing = synchronized(lock) { verified[tKey] }
            if (existing != null && existing.generation == gen && currentGeneration == gen && !closedState) {
                return UdpPunchResult(
                    status = UdpPunchStatus.VERIFIED,
                    generation = gen,
                    target = existing.target,
                    candidateId = existing.candidateId,
                    verifiedAtMs = existing.verifiedAtMs,
                    rttMs = existing.rttMs,
                )
            }
        }

        val cookieBytes = cookie?.copyOf() ?: nonZeroCookie()
        val cookieHex = toHex(cookieBytes)
        val entry = PendingPunch(cookieBytes, resolved, tKey, candidateId, gen, monotonicMs())
        synchronized(lock) {
            if (closedState) return punchCancelled(gen, resolved, candidateId, "closed")
            if (currentGeneration != gen) return punchCancelled(gen, resolved, candidateId, "generation-cancelled")
            if (punchPending.size >= maxTrackedTargets) {
                return punchCancelled(gen, resolved, candidateId, "limit")
            }
            if (punchPending.containsKey(cookieHex)) {
                return UdpPunchResult(UdpPunchStatus.FAILED, generation = gen, target = resolved, candidateId = candidateId, reason = "duplicate-cookie")
            }
            punchPending[cookieHex] = entry
        }

        val packet = when (wireFormat) {
            UdpPunchWireFormat.WHLP -> encodeUdpPunchPacket(UdpPunchPacketKind.CHECK, cookieBytes)
            UdpPunchWireFormat.RAW_COOKIE -> cookieBytes.copyOf()
            UdpPunchWireFormat.STUN_COOKIE -> buildStunBindingRequestPacket(randomBytes(STUN_TRANSACTION_ID_BYTES), cookieBytes, true)
        }

        return try {
            coroutineScope {
                val sender = launch {
                    while (isActive && currentGeneration == gen && !closedState) {
                        try {
                            sendBytes(packet, resolved)
                        } catch (_: IOException) {
                        }
                        delay(intervalMs)
                    }
                }
                try {
                    withTimeoutOrNull(timeoutMs) { entry.deferred.await() } ?: UdpPunchResult(
                        status = UdpPunchStatus.TIMEOUT,
                        generation = gen,
                        target = resolved,
                        candidateId = candidateId,
                        reason = "timeout",
                    )
                } finally {
                    sender.cancel()
                }
            }
        } finally {
            synchronized(lock) { punchPending.remove(cookieHex, entry) }
        }
    }

    fun cancel(target: InetSocketAddress): Boolean {
        val key = endpointKey(target)
        val cancelledAttempts = ArrayList<PendingPunch>()
        val removedJob: Job?
        synchronized(lock) {
            val it = punchPending.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next().value
                if (endpointKey(entry.target) == key) {
                    cancelledAttempts.add(entry)
                    it.remove()
                }
            }
            val pairRemoved = verified.remove(key) != null
            removedJob = keepaliveJobs.remove(key)
            if (pairRemoved) removeKeepaliveCookiesFor(key)
            if (cancelledAttempts.isEmpty() && !pairRemoved) return false
        }
        removedJob?.cancel()
        for (attempt in cancelledAttempts) {
            attempt.deferred.complete(
                UdpPunchResult(
                    status = UdpPunchStatus.CANCELLED,
                    generation = attempt.generation,
                    target = attempt.target,
                    candidateId = attempt.candidateId,
                    reason = "cancelled",
                )
            )
        }
        return true
    }

    fun setGeneration(nextGeneration: Long) {
        require(nextGeneration >= 1L) { "generation must be >= 1" }
        val cancelledPunches = ArrayList<PendingPunch>()
        val cancelledStuns = ArrayList<PendingStun>()
        val cancelledJobs = ArrayList<Job>()
        synchronized(lock) {
            require(nextGeneration >= currentGeneration) { "generation must never decrease" }
            if (nextGeneration == currentGeneration) return
            currentGeneration = nextGeneration
            val pIt = punchPending.entries.iterator()
            while (pIt.hasNext()) {
                val e = pIt.next().value
                if (e.generation < nextGeneration) {
                    cancelledPunches.add(e)
                    pIt.remove()
                }
            }
            val sIt = stunPending.entries.iterator()
            while (sIt.hasNext()) {
                val e = sIt.next().value
                if (e.generation < nextGeneration) {
                    cancelledStuns.add(e)
                    sIt.remove()
                }
            }
            val vIt = verified.entries.iterator()
            while (vIt.hasNext()) {
                val pair = vIt.next().value
                if (pair.generation < nextGeneration) {
                    keepaliveJobs.remove(pairKey(pair))?.let { cancelledJobs.add(it) }
                    removeKeepaliveCookiesFor(pairKey(pair))
                    vIt.remove()
                }
            }
            keepaliveCookies.clear()
        }
        cancelledJobs.forEach { it.cancel() }
        for (attempt in cancelledPunches) {
            attempt.deferred.complete(
                UdpPunchResult(
                    status = UdpPunchStatus.CANCELLED,
                    generation = attempt.generation,
                    target = attempt.target,
                    candidateId = attempt.candidateId,
                    reason = "generation-cancelled",
                )
            )
        }
        for (query in cancelledStuns) {
            query.deferred.complete(StunBindingResult.Cancelled("generation-cancelled"))
        }
    }

    override fun close() {
        val cancelledPunches = ArrayList<PendingPunch>()
        val cancelledStuns = ArrayList<PendingStun>()
        val jobs = ArrayList<Job>()
        val toCloseSocket: DatagramSocket?
        synchronized(lock) {
            if (closedState) return
            closedState = true
            cancelledPunches.addAll(punchPending.values)
            punchPending.clear()
            cancelledStuns.addAll(stunPending.values)
            stunPending.clear()
            verified.clear()
            keepaliveCookies.clear()
            jobs.addAll(keepaliveJobs.values)
            keepaliveJobs.clear()
            receiveJob?.let { jobs.add(it) }
            receiveJob = null
            toCloseSocket = socket
            socket = null
        }
        for (job in jobs) job.cancel()
        runCatching { toCloseSocket?.close() }
        for (attempt in cancelledPunches) {
            attempt.deferred.complete(
                UdpPunchResult(
                    status = UdpPunchStatus.CANCELLED,
                    generation = attempt.generation,
                    target = attempt.target,
                    candidateId = attempt.candidateId,
                    reason = "closed",
                )
            )
        }
        for (query in cancelledStuns) query.deferred.complete(StunBindingResult.Cancelled("closed"))
        clientScope.cancel()
    }

    private suspend fun receiveLoop(datagramSocket: DatagramSocket) {
        val buffer = ByteArray(MAX_DATAGRAM_BYTES)
        while (clientScope.isActive && !closedState) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                datagramSocket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: SocketException) {
                if (closedState || datagramSocket.isClosed) break
                delay(25L)
                continue
            }
            val address = packet.address ?: continue
            val from = InetSocketAddress(address, packet.port)
            val data = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            runCatching { handleDatagram(data, from) }
        }
    }

    private fun handleDatagram(data: ByteArray, from: InetSocketAddress) {
        if (closedState) return
        if (isStunDatagram(data)) {
            val stun = parseStunDatagram(data) ?: return
            when (stun.type) {
                STUN_TYPE_BINDING_REQUEST -> {
                    if (respondToBindingRequests) {
                        val response = buildStunBindingResponsePacket(stun.transactionId, from)
                        try {
                            sendBytes(response, from)
                        } catch (_: IOException) {
                        }
                    }
                }
                STUN_TYPE_BINDING_SUCCESS, STUN_TYPE_BINDING_ERROR -> {
                    val txKey = toHex(stun.transactionId)
                    var pendingToComplete: PendingStun? = null
                    var completion: StunBindingResult? = null
                    synchronized(lock) {
                        val entry = stunPending[txKey]
                        if (entry != null && from.port == entry.target.port && sameAddress(from.address, entry.target.address)) {
                            val fpOk = !entry.requireFingerprint || (stun.hasFingerprint && stun.fingerprintValid)
                            if (fpOk) {
                                when {
                                    stun.type == STUN_TYPE_BINDING_ERROR -> {
                                        stunPending.remove(txKey, entry)
                                        pendingToComplete = entry
                                        completion = StunBindingResult.ErrorResponse(stun.errorCode, stun.errorReason)
                                    }
                                    stun.type == STUN_TYPE_BINDING_SUCCESS && stun.mappedAddress != null -> {
                                        stunPending.remove(txKey, entry)
                                        pendingToComplete = entry
                                        completion = StunBindingResult.Success(
                                            mappedAddress = stun.mappedAddress,
                                            transactionId = stun.transactionId.copyOf(),
                                            rttMs = (monotonicMs() - entry.startedMonoMs).coerceAtLeast(0L),
                                            source = from,
                                            echoedPunchCookie = stun.punchCookie?.copyOf(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val result = completion
                    if (pendingToComplete != null && result != null) pendingToComplete.deferred.complete(result)
                    if (stun.type == STUN_TYPE_BINDING_SUCCESS && stun.punchCookie != null) {
                        handleCookieEcho(stun.punchCookie, from)
                    }
                }
                else -> Unit
            }
            return
        }
        val whlp = parseUdpPunchPacket(data)
        if (whlp != null) {
            when (whlp.kind) {
                UdpPunchPacketKind.CHECK -> {
                    if (autoEcho && allowEchoFrom(from.address)) {
                        try {
                            sendBytes(encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, whlp.cookie), from)
                        } catch (_: IOException) {
                        }
                    }
                }
                UdpPunchPacketKind.ECHO -> handleCookieEcho(whlp.cookie, from)
            }
            return
        }
        if (data.size == UDP_PUNCH_COOKIE_BYTES) {
            handleCookieEcho(data, from)
        }
    }

    private fun handleCookieEcho(cookie: ByteArray, from: InetSocketAddress) {
        if (cookie.size != UDP_PUNCH_COOKIE_BYTES || closedState) return
        val cookieHex = toHex(cookie)
        var attemptToComplete: PendingPunch? = null
        var attemptResult: UdpPunchResult? = null
        var pairToKeepAlive: VerifiedUdpPunchPair? = null
        synchronized(lock) {
            val attempt = punchPending[cookieHex]
            if (attempt != null && attempt.generation == currentGeneration &&
                from.port == attempt.target.port && sameAddress(from.address, attempt.target.address)
            ) {
                punchPending.remove(cookieHex)
                val now = clockMs()
                val rtt = (monotonicMs() - attempt.startedMonoMs).coerceAtLeast(0L)
                val key = attempt.targetKey
                verified.remove(key)
                keepaliveJobs.remove(key)?.cancel()
                removeKeepaliveCookiesFor(key)
                while (verified.size >= maxTrackedTargets) {
                    val eldestKey = verified.keys.firstOrNull() ?: break
                    verified.remove(eldestKey)
                    keepaliveJobs.remove(eldestKey)?.cancel()
                    removeKeepaliveCookiesFor(eldestKey)
                }
                val pair = VerifiedUdpPunchPair(attempt.target, attempt.candidateId, attempt.generation, now, now, rtt)
                verified[key] = pair
                pairToKeepAlive = pair
                attemptToComplete = attempt
                attemptResult = UdpPunchResult(
                    status = UdpPunchStatus.VERIFIED,
                    generation = attempt.generation,
                    target = attempt.target,
                    candidateId = attempt.candidateId,
                    verifiedAtMs = now,
                    rttMs = rtt,
                )
            } else {
                val keepaliveTargetKey = keepaliveCookies[cookieHex]
                if (keepaliveTargetKey != null) {
                    val pair = verified[keepaliveTargetKey]
                    if (pair != null && pair.generation == currentGeneration &&
                        from.port == pair.target.port && sameAddress(from.address, pair.target.address)
                    ) {
                        keepaliveCookies.remove(cookieHex)
                        verified[keepaliveTargetKey] = pair.copy(lastEchoAtMs = clockMs())
                    }
                }
            }
        }
        attemptResult?.let { result -> attemptToComplete?.deferred?.complete(result) }
        pairToKeepAlive?.let { pair -> startKeepalive(pairKey(pair), pair) }
    }

    private fun startKeepalive(key: String, pair: VerifiedUdpPunchPair) {
        if (keepAliveIntervalMs <= 0L) return
        val job = clientScope.launch {
            while (isActive && !closedState) {
                delay(keepAliveIntervalMs)
                val currentPair = synchronized(lock) { verified[key] } ?: break
                if (closedState || currentPair.generation != currentGeneration || pairKey(currentPair) != key) break
                val kaCookie = nonZeroCookie()
                val kaHex = toHex(kaCookie)
                val stillCurrent = synchronized(lock) {
                    if (verified[key] == currentPair && currentGeneration == pair.generation && !closedState) {
                        keepaliveCookies[kaHex] = key
                        true
                    } else {
                        false
                    }
                }
                if (!stillCurrent) break
                try {
                    sendBytes(encodeUdpPunchPacket(UdpPunchPacketKind.CHECK, kaCookie), currentPair.target)
                } catch (_: IOException) {
                }
                val ttl = minOf(checkTimeoutMs, keepAliveIntervalMs).coerceAtLeast(50L)
                clientScope.launch {
                    delay(ttl)
                    synchronized(lock) { keepaliveCookies.remove(kaHex) }
                }
            }
        }
        synchronized(lock) {
            if (closedState || verified[key] == null || verified[key]?.generation != pair.generation) {
                job.cancel()
            } else {
                keepaliveJobs.put(key, job)?.cancel()
            }
        }
    }

    private fun removeKeepaliveCookiesFor(key: String) {
        val iterator = keepaliveCookies.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value == key) iterator.remove()
        }
    }

    private fun allowEchoFrom(address: InetAddress?): Boolean {
        val ipKey = canonicalIpString(address) ?: return false
        val now = monotonicMs()
        synchronized(lock) {
            if (closedState) return false
            val existing = echoBuckets[ipKey]
            if (existing == null) {
                if (echoBuckets.size >= MAX_ECHO_BUCKETS) {
                    val eldest = echoBuckets.keys.firstOrNull()
                    if (eldest != null) echoBuckets.remove(eldest)
                }
                echoBuckets[ipKey] = EchoBucket(59.0, now)
                return true
            }
            val elapsedSec = ((now - existing.updatedAtMs).coerceAtLeast(0L)).toDouble() / 1_000.0
            existing.tokens = (existing.tokens + elapsedSec * 30.0).coerceAtMost(60.0)
            existing.updatedAtMs = now
            if (existing.tokens < 1.0) return false
            existing.tokens -= 1.0
            return true
        }
    }

    private fun sendBytes(bytes: ByteArray, target: InetSocketAddress) {
        val s = socket ?: throw IOException("UDP socket is not bound")
        if (s.isClosed) throw IOException("UDP socket is closed")
        val packet = DatagramPacket(bytes, bytes.size, target)
        synchronized(s) {
            if (s.isClosed) throw SocketException("Socket closed")
            s.send(packet)
        }
    }

    private suspend fun resolveEndpoint(endpoint: InetSocketAddress): InetSocketAddress? = withContext(Dispatchers.IO) {
        if (endpoint.port !in 1..65_535) return@withContext null
        val addr = endpoint.address ?: runCatching { InetAddress.getByName(endpoint.hostString) }.getOrNull()
            ?: return@withContext null
        InetSocketAddress(addr, endpoint.port)
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    private fun nonZeroCookie(): ByteArray {
        while (true) {
            val candidate = randomBytes(UDP_PUNCH_COOKIE_BYTES)
            if (candidate.any { it.toInt() != 0 }) return candidate
        }
    }

    private fun punchCancelled(
        gen: Long,
        target: InetSocketAddress,
        candidateId: String?,
        reason: String,
    ): UdpPunchResult = UdpPunchResult(
        status = UdpPunchStatus.CANCELLED,
        generation = gen,
        target = target,
        candidateId = candidateId,
        reason = reason,
    )

    companion object {
        private const val RECEIVE_POLL_TIMEOUT_MS: Int = 200
        private const val MAX_DATAGRAM_BYTES: Int = 65_535
        private const val MAX_ECHO_BUCKETS: Int = 2_048

        private fun pairKey(pair: VerifiedUdpPunchPair): String = endpointKey(pair.target)

        private fun endpointKey(endpoint: InetSocketAddress): String {
            val host = canonicalIpString(endpoint.address) ?: endpoint.hostString.lowercase()
            return "${if (':' in host) "6" else "4"}:$host:${endpoint.port}"
        }

        private fun canonicalIpString(address: InetAddress?): String? {
            if (address == null) return null
            val raw = address.address
            if (raw.size == 16 && isIpv4Mapped(raw)) {
                return InetAddress.getByAddress(raw.copyOfRange(12, 16)).hostAddress
            }
            val host = address.hostAddress ?: return null
            return host.substringBefore('%').lowercase()
        }

        private fun sameAddress(a: InetAddress?, b: InetAddress?): Boolean {
            if (a == null || b == null) return false
            if (a == b) return true
            val ca = canonicalIpString(a)
            val cb = canonicalIpString(b)
            return ca != null && ca == cb
        }

        private fun isIpv4Mapped(raw: ByteArray): Boolean {
            for (i in 0 until 10) if (raw[i].toInt() != 0) return false
            return (raw[10].toInt() and 0xFF) == 0xFF && (raw[11].toInt() and 0xFF) == 0xFF
        }
    }
}
