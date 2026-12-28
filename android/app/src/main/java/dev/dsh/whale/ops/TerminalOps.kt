package dev.dsh.whale.ops

import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Minimal pure-Kotlin VT100/xterm screen interpreter for terminal.frame snapshot.screen and output.data. */
class AnsiScreenBuffer(var cols: Int = 80, var rows: Int = 24) {
    private val MAX_DIM = 2000
    private var grid: Array<CharArray>
    private var x: Int = 0
    private var y: Int = 0
    private var savedX: Int = 0
    private var savedY: Int = 0

    private enum class ParseState { GROUND, ESC, CHARSET, CSI, OSC, OSC_ESC }
    private var parseState: ParseState = ParseState.GROUND
    private val csiParams = StringBuilder()

    init {
        cols = cols.coerceIn(2, MAX_DIM)
        rows = rows.coerceIn(1, MAX_DIM)
        grid = Array(rows) { CharArray(cols) { ' ' } }
    }

    val cursorColumn: Int get() = x + 1
    val cursorRow: Int get() = y + 1

    fun resize(newCols: Int, newRows: Int) {
        val nc = newCols.coerceIn(2, MAX_DIM)
        val nr = newRows.coerceIn(1, MAX_DIM)
        if (nc == cols && nr == rows) return
        val next = Array(nr) { CharArray(nc) { ' ' } }
        for (r in 0 until minOf(rows, nr)) {
            for (c in 0 until minOf(cols, nc)) next[r][c] = grid[r][c]
        }
        grid = next
        cols = nc
        rows = nr
        x = x.coerceIn(0, cols - 1)
        y = y.coerceIn(0, rows - 1)
    }

    fun reset() {
        for (r in 0 until rows) java.util.Arrays.fill(grid[r], ' ')
        x = 0; y = 0
        parseState = ParseState.GROUND
        csiParams.setLength(0)
    }

    fun feed(text: String) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when (parseState) {
                ParseState.GROUND -> when (ch) {
                    '\u001b' -> parseState = ParseState.ESC
                    '\n' -> lineFeed()
                    '\r' -> x = 0
                    '\b' -> if (x > 0) x--
                    '\t' -> x = minOf(cols - 1, ((x / 8) + 1) * 8)
                    else -> if (ch.code >= 32 && ch.code != 127) putChar(ch)
                }
                ParseState.ESC -> when (ch) {
                    '[' -> { parseState = ParseState.CSI; csiParams.setLength(0) }
                    ']' -> parseState = ParseState.OSC
                    '(', ')' -> parseState = ParseState.CHARSET
                    '7' -> { savedX = x; savedY = y; parseState = ParseState.GROUND }
                    '8' -> { x = savedX.coerceIn(0, cols - 1); y = savedY.coerceIn(0, rows - 1); parseState = ParseState.GROUND }
                    'D' -> { lineFeed(); parseState = ParseState.GROUND }
                    'E' -> { x = 0; lineFeed(); parseState = ParseState.GROUND }
                    'M' -> { y = maxOf(0, y - 1); parseState = ParseState.GROUND }
                    'c' -> { reset() }
                    else -> parseState = ParseState.GROUND
                }
                ParseState.CHARSET -> parseState = ParseState.GROUND
                ParseState.OSC -> {
                    if (ch == '\u0007') parseState = ParseState.GROUND
                    else if (ch == '\u001b') parseState = ParseState.OSC_ESC
                }
                ParseState.OSC_ESC -> {
                    parseState = if (ch == '\\') ParseState.GROUND else ParseState.OSC
                }
                ParseState.CSI -> {
                    val code = ch.code
                    if (code in 0x40..0x7E) {
                        dispatchCsi(ch, csiParams.toString())
                        csiParams.setLength(0)
                        parseState = ParseState.GROUND
                    } else if (csiParams.length < 128) {
                        csiParams.append(ch)
                    }
                }
            }
            i++
        }
    }

    private fun putChar(ch: Char) {
        if (x >= cols) {
            x = 0
            lineFeed()
        }
        grid[y][x] = ch
        x++
        if (x >= cols) x = cols - 1
    }

    private fun lineFeed() {
        if (y >= rows - 1) scrollUp(1) else y++
    }

    private fun scrollUp(count: Int) {
        val n = count.coerceIn(1, rows)
        repeat(n) {
            for (r in 0 until rows - 1) grid[r] = grid[r + 1]
            grid[rows - 1] = CharArray(cols) { ' ' }
        }
    }

    private fun clearRowRange(row: Int, from: Int, toInclusive: Int) {
        if (row !in 0 until rows) return
        val a = from.coerceIn(0, cols - 1)
        val b = toInclusive.coerceIn(a, cols - 1)
        for (c in a..b) grid[row][c] = ' '
    }

    private fun firstParam(raw: String, default: Int): Int =
        raw.split(';').firstOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: default

    private fun paramAt(raw: String, index: Int, default: Int): Int =
        raw.split(';').getOrNull(index)?.toIntOrNull()?.takeIf { it >= 0 } ?: default

    private fun dispatchCsi(final: Char, rawParams: String) {
        val isPrivate = rawParams.startsWith("?") || rawParams.startsWith(">") || rawParams.startsWith("=")
        val clean = if (isPrivate) rawParams.drop(1) else rawParams
        val n = firstParam(clean, 1)
        when (final) {
            'H', 'f' -> {
                val row = paramAt(clean, 0, 1).coerceIn(1, rows)
                val col = paramAt(clean, 1, 1).coerceIn(1, cols)
                y = row - 1; x = col - 1
            }
            'A' -> y = maxOf(0, y - n)
            'B' -> y = minOf(rows - 1, y + n)
            'C' -> x = minOf(cols - 1, x + n)
            'D' -> x = maxOf(0, x - n)
            'E' -> { x = 0; y = minOf(rows - 1, y + n) }
            'F' -> { x = 0; y = maxOf(0, y - n) }
            'G', '`' -> x = (paramAt(clean, 0, 1).coerceIn(1, cols) - 1)
            'd' -> y = (paramAt(clean, 0, 1).coerceIn(1, rows) - 1)
            'J' -> when (paramAt(clean, 0, 0)) {
                0 -> {
                    clearRowRange(y, x, cols - 1)
                    for (r in y + 1 until rows) clearRowRange(r, 0, cols - 1)
                }
                1 -> {
                    for (r in 0 until y) clearRowRange(r, 0, cols - 1)
                    clearRowRange(y, 0, x)
                }
                else -> for (r in 0 until rows) clearRowRange(r, 0, cols - 1)
            }
            'K' -> when (paramAt(clean, 0, 0)) {
                0 -> clearRowRange(y, x, cols - 1)
                1 -> clearRowRange(y, 0, x)
                else -> clearRowRange(y, 0, cols - 1)
            }
            'X' -> clearRowRange(y, x, minOf(cols - 1, x + n - 1))
            's' -> { savedX = x; savedY = y }
            'u' -> { x = savedX.coerceIn(0, cols - 1); y = savedY.coerceIn(0, rows - 1) }
            'S' -> scrollUp(n)
            'h', 'l', 'm' -> Unit
            else -> Unit
        }
    }

    /** Exact fixed-height rows, trailing spaces trimmed per line. */
    fun gridLines(): List<String> = (0 until rows).map { r -> String(grid[r]).trimEnd() }

    fun renderScreen(): String {
        val lines = gridLines()
        var last = lines.size - 1
        while (last >= 0 && lines[last].isEmpty()) last--
        return if (last < 0) "" else lines.subList(0, last + 1).joinToString("\n")
    }
}

data class TerminalShell(val path: String, val args: List<String>, val name: String) {
    companion object {
        fun parse(json: JsonObject): TerminalShell? {
            val path = json.string("path")?.takeIf { it.isNotEmpty() } ?: return null
            val name = json.string("name")?.takeIf { it.isNotEmpty() } ?: path.substringAfterLast('/').substringAfterLast('\\')
            val args = json.array("args")?.mapNotNull { it.stringOrNull } ?: emptyList()
            return TerminalShell(path, args, name)
        }
    }
}

data class WebTerminalInfo(
    val id: String,
    val title: String,
    val cwd: String,
    val cols: Int,
    val rows: Int,
    val state: String,
    val exitCode: Int?,
    val shellPath: String?,
    val shellName: String?,
    val control: String?,
    val origin: String?,
    val agentReleased: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): WebTerminalInfo? {
            val id = json.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            val shell = json.obj("shell")
            val shellPath = shell?.string("path")
            return WebTerminalInfo(
                id = id,
                title = json.string("title")?.takeIf { it.isNotEmpty() } ?: id,
                cwd = json.string("cwd") ?: "",
                cols = json.int("cols") ?: 80,
                rows = json.int("rows") ?: 24,
                state = json.string("state") ?: "running",
                exitCode = json.int("exitCode"),
                shellPath = shellPath,
                shellName = shell?.string("name"),
                control = json.string("control") ?: json.obj("control")?.string("kind"),
                origin = json.string("origin") ?: json.obj("origin")?.string("kind"),
                agentReleased = json.bool("agentReleased") == true,
            )
        }
    }
}

data class TerminalInputWindow(val maxBytes: Int, val frameOverheadBytes: Int) {
    companion object {
        fun parse(json: JsonObject?): TerminalInputWindow? {
            if (json == null) return null
            val maxBytes = json.int("maxBytes") ?: return null
            return TerminalInputWindow(maxBytes, json.int("frameOverheadBytes") ?: 0)
        }
    }
}

data class TerminalAttachmentState(
    val id: String,
    val sessionId: String,
    val attaching: Boolean = false,
    val attached: Boolean = false,
    val info: WebTerminalInfo? = null,
    val writable: Boolean = true,
    val inputWindow: TerminalInputWindow? = null,
    val lastSequence: Long = -1L,
    val clientSequence: Long = 0L,
    val ackClientSequence: Long? = null,
    val inputRefusal: String? = null,
    val screenText: String = "",
    val cursorRow: Int = 1,
    val cursorCol: Int = 1,
    val cols: Int = 80,
    val rows: Int = 24,
    val ended: Boolean = false,
    val endReason: String? = null,
    val endDetail: String? = null,
    val notice: String? = null,
)

data class TerminalOpsState(
    val availability: OpsAvailability = OpsAvailability.Unknown,
    val terminals: List<WebTerminalInfo> = emptyList(),
    val shells: List<TerminalShell> = emptyList(),
    val listLoading: Boolean = false,
    val listError: String? = null,
    val creating: Boolean = false,
    val attachments: Map<String, TerminalAttachmentState> = emptyMap(),
    val activeTerminalId: String? = null,
    val busyIds: Set<String> = emptySet(),
    val notice: String? = null,
) {
    val activeAttachment: TerminalAttachmentState? get() = activeTerminalId?.let { attachments[it] }
}

class TerminalOpsStore(
    private val transport: OpsTransport,
    private val defaultCols: Int = 100,
    private val defaultRows: Int = 30,
    private val maxInputBytes: Int = 65_536,
) {
    private class Runtime(
        var buffer: AnsiScreenBuffer,
        val generation: Long,
        val sessionId: String,
        var clientSeq: Long = 0L,
        var lastSequence: Long = -1L,
    )

    private val lock = Any()
    private val runtimes = LinkedHashMap<String, Runtime>()
    private val reattachWanted = LinkedHashSet<String>()
    private var generationCounter = 0L
    private var observeJob: Job? = null
    private var linkJob: Job? = null
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(TerminalOpsState())
    val state: StateFlow<TerminalOpsState> = _state.asStateFlow()

    fun preflight(): Boolean {
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && OpsCapability.TERMINAL !in caps) {
            _state.update { it.copy(availability = OpsAvailability.Unavailable(OpsCapability.TERMINAL), listLoading = false) }
            return false
        }
        return !_state.value.availability.isUnavailable || caps.contains(OpsCapability.TERMINAL)
    }

    fun start(scope: CoroutineScope = storeScope) {
        preflight()
        if (observeJob?.isActive != true) {
            observeJob = scope.launch {
                transport.signals.collect { signal ->
                    if (signal is BridgeSignal.Event && signal.topic == OpsTopic.TERMINAL_FRAME) {
                        (signal.payload as? JsonObject)?.let(::handleFrame)
                    }
                }
            }
        }
        if (linkJob?.isActive != true) {
            linkJob = scope.launch {
                var sawDisconnect = false
                transport.link.collect { link ->
                    if (link is LinkState.Live && link.paired) {
                        if (sawDisconnect) {
                            sawDisconnect = false
                            reconnectAttachments()
                        }
                    } else {
                        sawDisconnect = true
                        onLinkDropped()
                    }
                }
            }
        }
    }

    private fun onLinkDropped() {
        synchronized(lock) {
            if (runtimes.isEmpty()) return
            for (id in runtimes.keys.toList()) {
                val rt = runtimes[id] ?: continue
                reattachWanted.add(id)
                runtimes[id] = rt.copyRuntime()
            }
        }
        _state.update { s ->
            s.copy(
                attachments = s.attachments.mapValues { (_, a) ->
                    if (a.ended) a else a.copy(
                        attached = false, attaching = false,
                        notice = "Connection dropped. Screen will be recovered from a fresh snapshot on reconnect; unsent input is never replayed.",
                    )
                }
            )
        }
    }

    private fun Runtime.copyRuntime(): Runtime {
        generationCounter++
        return Runtime(AnsiScreenBuffer(cols = buffer.cols, rows = buffer.rows), generationCounter, sessionId, clientSeq = 0L, lastSequence = -1L)
    }

    private fun reconnectAttachments() {
        if (OpsCapability.TERMINAL !in transport.capabilities.value && transport.capabilities.value.isNotEmpty()) return
        val targets = synchronized(lock) { reattachWanted.toList() }
        storeScope.launch {
            for (id in targets) {
                val att = _state.value.attachments[id] ?: continue
                if (att.ended) { synchronized(lock) { reattachWanted.remove(id) }; continue }
                attach(att.sessionId, id, att.cols, att.rows)
                synchronized(lock) { reattachWanted.remove(id) }
            }
        }
    }

    /** Handles terminal.frame synchronously in memory; never logs screen or output bodies. */
    fun handleFrame(payload: JsonObject) {
        val id = payload.string("id")?.takeIf { it.isNotEmpty() } ?: return
        val type = payload.string("type") ?: return
        synchronized(lock) {
            val rt = runtimes[id] ?: return
            val cur = _state.value.attachments[id] ?: return
            when (type) {
                "snapshot" -> {
                    val info = payload.obj("info")?.let(WebTerminalInfo::parse) ?: cur.info
                    val cols = (info?.cols ?: cur.cols).coerceIn(2, 2000)
                    val rows = (info?.rows ?: cur.rows).coerceIn(1, 2000)
                    val buf = AnsiScreenBuffer(cols, rows)
                    payload.string("screen")?.let { buf.feed(it) }
                    rt.buffer = buf
                    rt.lastSequence = payload.long("sequence") ?: 0L
                    val writable = payload.bool("writable") ?: true
                    val next = cur.copy(
                        info = info, writable = writable,
                        inputWindow = TerminalInputWindow.parse(payload.obj("inputWindow")) ?: cur.inputWindow,
                        lastSequence = rt.lastSequence,
                        screenText = buf.renderScreen(), cursorRow = buf.cursorRow, cursorCol = buf.cursorColumn,
                        cols = cols, rows = rows, ended = false, endReason = null, endDetail = null,
                    )
                    updateAttachmentLocked(id, next)
                    if (info != null) upsertTerminalInList(info)
                }
                "output" -> {
                    val seq = payload.long("sequence")
                    if (seq != null && seq <= rt.lastSequence) return
                    val data = payload.string("data").orEmpty()
                    if (data.isNotEmpty()) rt.buffer.feed(data)
                    if (seq != null) rt.lastSequence = maxOf(rt.lastSequence, seq)
                    updateAttachmentLocked(id, cur.copy(
                        lastSequence = rt.lastSequence, screenText = rt.buffer.renderScreen(),
                        cursorRow = rt.buffer.cursorRow, cursorCol = rt.buffer.cursorColumn,
                    ))
                }
                "state" -> {
                    val info = payload.obj("info")?.let(WebTerminalInfo::parse) ?: cur.info
                    val cols = info?.cols ?: cur.cols
                    val rows = info?.rows ?: cur.rows
                    rt.buffer.resize(cols, rows)
                    val writable = payload.bool("writable") ?: cur.writable
                    updateAttachmentLocked(id, cur.copy(
                        info = info, writable = writable,
                        screenText = rt.buffer.renderScreen(), cursorRow = rt.buffer.cursorRow, cursorCol = rt.buffer.cursorColumn,
                        cols = rt.buffer.cols, rows = rt.buffer.rows,
                    ))
                    if (info != null) upsertTerminalInList(info)
                }
                "ack" -> {
                    val refusal = payload.string("refusal")
                    updateAttachmentLocked(id, cur.copy(
                        ackClientSequence = payload.long("clientSequence") ?: cur.ackClientSequence,
                        inputRefusal = refusal,
                    ))
                }
                "end" -> {
                    val reason = payload.string("reason") ?: "ended"
                    val code = payload.string("code")
                    val msg = payload.string("msg")
                    runtimes.remove(id)
                    updateAttachmentLocked(id, cur.copy(
                        attached = false, attaching = false, ended = true,
                        endReason = reason,
                        endDetail = listOfNotNull(code, msg).joinToString(": ").ifEmpty { null },
                    ))
                }
            }
        }
    }

    private fun updateAttachmentLocked(id: String, next: TerminalAttachmentState) {
        _state.update { it.copy(attachments = it.attachments + (id to next)) }
    }

    private fun upsertTerminalInList(info: WebTerminalInfo) {
        _state.update { s ->
            val list = if (s.terminals.any { it.id == info.id }) s.terminals.map { if (it.id == info.id) info else it } else listOf(info) + s.terminals
            s.copy(terminals = list)
        }
    }

    suspend fun list(sessionId: String): List<WebTerminalInfo> {
        if (!preflight()) return emptyList()
        _state.update { it.copy(listLoading = true, listError = null) }
        return try {
            val result = transport.requestElement(OpsMethod.TERMINAL_LIST, buildJsonObject { put("sessionId", sessionId) })
            val arr = result as? JsonArray
            val items = arr?.mapNotNull { (it as? JsonObject)?.let(WebTerminalInfo::parse) } ?: emptyList()
            if (arr == null) {
                _state.update { it.copy(listLoading = false, listError = "terminal.list: unreadable reply") }
            } else {
                _state.update { s ->
                    val merged = (items + s.terminals.filter { old -> items.none { it.id == old.id } && s.attachments[old.id]?.attached == true })
                    s.copy(terminals = merged, listLoading = false, availability = OpsAvailability.Available, listError = null)
                }
            }
            items
        } catch (e: CancellationException) {
            _state.update { it.copy(listLoading = false) }
            throw e
        } catch (e: Throwable) {
            settleError(e, "terminal.list")
            emptyList()
        }
    }

    suspend fun loadShells(sessionId: String): List<TerminalShell> {
        if (!preflight()) return emptyList()
        return try {
            val result = transport.requestElement(OpsMethod.TERMINAL_SHELLS, buildJsonObject { put("agentId", sessionId) })
            val items = (result as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(TerminalShell::parse) }.orEmpty()
            _state.update { it.copy(shells = items) }
            items
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            settleError(e, "terminal.shells")
            emptyList()
        }
    }

    suspend fun create(sessionId: String, id: String, cols: Int = defaultCols, rows: Int = defaultRows, shellPath: String? = null): WebTerminalInfo? {
        if (!preflight()) return null
        if (!Regex("^[A-Za-z0-9_-]{1,128}$").matches(id)) {
            _state.update { it.copy(listError = "Terminal id must be 1–128 letters, digits, _ or -.") }; return null
        }
        if (cols < 2 || rows < 1) {
            _state.update { it.copy(listError = "Terminal size needs cols >= 2 and rows >= 1.") }; return null
        }
        _state.update { it.copy(creating = true, listError = null) }
        return try {
            val payload = buildJsonObject {
                put("agentId", sessionId)
                put("id", id)
                put("cols", cols)
                put("rows", rows)
                if (!shellPath.isNullOrBlank()) put("shellPath", shellPath)
            }
            val result = transport.requestElement(OpsMethod.TERMINAL_CREATE, payload)
            val info = (result as? JsonObject)?.let(WebTerminalInfo::parse)
            _state.update { it.copy(creating = false) }
            if (info != null) upsertTerminalInList(info)
            else _state.update { it.copy(listError = "terminal.create: unreadable reply") }
            info
        } catch (e: CancellationException) {
            _state.update { it.copy(creating = false) }
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(creating = false) }
            settleError(e, "terminal.create")
            null
        }
    }

    /**
     * Registers the attachment slot before awaiting RPC because snapshot frames can arrive before attach response.
     * Fresh snapshot resets sequences and never replays prior input.
     */
    suspend fun attach(sessionId: String, id: String, cols: Int = defaultCols, rows: Int = defaultRows): Boolean {
        if (!preflight()) return false
        val gen: Long
        synchronized(lock) {
            generationCounter++
            gen = generationCounter
            runtimes[id] = Runtime(AnsiScreenBuffer(cols.coerceIn(2, 2000), rows.coerceIn(1, 2000)), gen, sessionId)
            _state.update { s ->
                val placeholder = TerminalAttachmentState(
                    id = id, sessionId = sessionId, attaching = true, attached = false,
                    cols = cols, rows = rows,
                )
                s.copy(attachments = s.attachments + (id to placeholder), activeTerminalId = id, listError = null)
            }
        }
        return try {
            val result = transport.requestElement(OpsMethod.TERMINAL_ATTACH, buildJsonObject {
                put("agentId", sessionId)
                put("id", id)
            })
            val obj = result as? JsonObject
            val ok = obj?.bool("ok") == true && obj.bool("attached") != false
            synchronized(lock) {
                val rt = runtimes[id]
                if (rt == null || rt.generation != gen) return false
                val cur = _state.value.attachments[id] ?: return false
                if (!ok) {
                    runtimes.remove(id)
                    updateAttachmentLocked(id, cur.copy(attaching = false, attached = false, endReason = "attach-failed", notice = "Host did not attach this terminal"))
                    return false
                }
                updateAttachmentLocked(id, cur.copy(
                    attaching = false,
                    attached = !cur.ended,
                ))
            }
            _state.update { it.copy(availability = OpsAvailability.Available) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            synchronized(lock) {
                val rt = runtimes[id]
                if (rt != null && rt.generation == gen) {
                    runtimes.remove(id)
                    val cur = _state.value.attachments[id]
                    if (cur != null) updateAttachmentLocked(id, cur.copy(
                        attaching = false, attached = false,
                        endDetail = "${info.code ?: ""} ${info.message}".trim(),
                        notice = "Attach failed (${info.code ?: "error"}); input will not be sent.",
                    ))
                }
            }
            if (info.isCapabilityGap(OpsCode.TERMINAL_UNAVAILABLE)) {
                _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.TERMINAL_UNAVAILABLE)) }
            }
            false
        }
    }

    /** Full-duplex write: one attempt, monotonic per-attachment client sequence, never queued for replay. */
    suspend fun sendInput(id: String, data: String, typed: Boolean? = null): Boolean {
        if (data.isEmpty()) return false
        val seq: Long
        val rt: Runtime
        synchronized(lock) {
            val existing = runtimes[id]
            val cur = _state.value.attachments[id]
            if (existing == null || cur == null || !cur.attached || cur.ended) {
                _state.update { s ->
                    val c = s.attachments[id] ?: return@update s
                    s.copy(attachments = s.attachments + (id to c.copy(notice = "Not attached to a live terminal — input was not sent.")))
                }
                return false
            }
            val byteCount = data.toByteArray(StandardCharsets.UTF_8).size
            val budget = minOf(maxInputBytes, cur.inputWindow?.let { (it.maxBytes - it.frameOverheadBytes).coerceAtLeast(1) } ?: maxInputBytes)
            if (byteCount > budget) {
                _state.update { s ->
                    val c = s.attachments[id] ?: return@update s
                    s.copy(attachments = s.attachments + (id to c.copy(notice = "Input is $byteCount bytes, over the $budget byte limit — nothing was sent.")))
                }
                return false
            }
            existing.clientSeq += 1
            seq = existing.clientSeq
            rt = existing
        }
        val payload = buildJsonObject {
            put("id", id)
            put("type", "write")
            put("data", data)
            put("sequence", seq)
            if (typed != null) put("typed", typed)
        }
        return try {
            transport.requestElement(OpsMethod.TERMINAL_INPUT, payload)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            handleInputFailure(id, rt.generation, e)
            false
        }
    }

    suspend fun resize(id: String, cols: Int, rows: Int): Boolean {
        if (cols < 2 || rows < 1 || cols > 2000 || rows > 2000) {
            setAttachmentNotice(id, "Invalid resize dimensions $cols×$rows")
            return false
        }
        val seq: Long
        val rt: Runtime
        synchronized(lock) {
            rt = runtimes[id] ?: return false
            val cur = _state.value.attachments[id]
            if (cur == null || !cur.attached || cur.ended) return false
            rt.clientSeq += 1
            seq = rt.clientSeq
        }
        val payload = buildJsonObject {
            put("id", id)
            put("type", "resize")
            put("cols", cols)
            put("rows", rows)
            put("sequence", seq)
        }
        return try {
            transport.requestElement(OpsMethod.TERMINAL_INPUT, payload)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            handleInputFailure(id, rt.generation, e)
            false
        }
    }

    private fun handleInputFailure(id: String, expectedGeneration: Long, error: Throwable) {
        val info = OpsErrorInfo.from(error)
        synchronized(lock) {
            val rt = runtimes[id] ?: return
            if (rt.generation != expectedGeneration) return
            val cur = _state.value.attachments[id] ?: return
            val message = when (info.code) {
                OpsCode.RATE_LIMITED -> "Input rate limit reached — this input was not sent and will not be retried automatically."
                OpsCode.TERMINAL_INPUT_OVERFLOW -> "Terminal input buffer is full — this input was not sent; wait for acks and send again explicitly."
                OpsCode.TERMINAL_NOT_ATTACHED -> "Terminal attachment closed — input was not sent and will not be replayed."
                OpsCode.DISCONNECTED, OpsCode.TIMEOUT, OpsCode.NOT_CONNECTED -> "Connection interrupted — input delivery is unknown and is never replayed automatically."
                else -> "Input refused (${info.code ?: "error"}) — not sent; ${info.message}"
            }
            val markDetached = info.code in setOf(OpsCode.TERMINAL_NOT_ATTACHED, OpsCode.DISCONNECTED, OpsCode.NOT_CONNECTED)
            if (markDetached) runtimes.remove(id)
            updateAttachmentLocked(id, cur.copy(
                attached = if (markDetached) false else cur.attached,
                notice = message,
            ))
        }
    }

    fun setAttachmentNotice(id: String, message: String?) {
        _state.update { s ->
            val cur = s.attachments[id] ?: return@update s
            s.copy(attachments = s.attachments + (id to cur.copy(notice = message)))
        }
    }

    fun clearAttachmentNotice(id: String) = setAttachmentNotice(id, null)

    /** Idempotent detach: drops local input state and closes only this attachment; host shell survives. */
    suspend fun detach(id: String): Boolean {
        synchronized(lock) {
            runtimes.remove(id)
            reattachWanted.remove(id)
        }
        _state.update { s ->
            val cur = s.attachments[id]
            val nextMap = s.attachments - id
            val nextActive = if (s.activeTerminalId == id) nextMap.keys.firstOrNull() else s.activeTerminalId
            s.copy(attachments = nextMap, activeTerminalId = nextActive)
        }
        return try {
            transport.requestElement(OpsMethod.TERMINAL_DETACH, buildJsonObject { put("id", id) })
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            if (info.code != OpsCode.TERMINAL_NOT_ATTACHED) _state.update { it.copy(notice = "Detach reported ${info.code ?: "an error"} (local attachment already closed)") }
            true
        }
    }

    fun setActiveTerminal(id: String?) {
        _state.update { it.copy(activeTerminalId = id) }
    }

    suspend fun closeTerminal(sessionId: String, id: String): Boolean {
        markBusy(id, true)
        return try {
            transport.requestElement(OpsMethod.TERMINAL_CLOSE, buildJsonObject {
                put("agentId", sessionId)
                put("id", id)
            })
            synchronized(lock) { runtimes.remove(id); reattachWanted.remove(id) }
            _state.update { s ->
                val nextMap = s.attachments - id
                s.copy(
                    attachments = nextMap,
                    activeTerminalId = if (s.activeTerminalId == id) null else s.activeTerminalId,
                    notice = "Terminal process closed on host.",
                )
            }
            list(sessionId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            settleError(e, "terminal.close")
            false
        } finally {
            markBusy(id, false)
        }
    }

    suspend fun rename(sessionId: String, id: String, title: String): Boolean {
        val clean = title.trim()
        if (clean.isEmpty() || clean.length > 120) {
            _state.update { it.copy(listError = "Title must be 1–120 characters.") }
            return false
        }
        markBusy(id, true)
        return try {
            transport.requestElement(OpsMethod.TERMINAL_RENAME, buildJsonObject {
                put("agentId", sessionId)
                put("id", id)
                put("title", title)
            })
            _state.update { s ->
                val updated = s.terminals.map { if (it.id == id) it.copy(title = clean) else it }
                val att = s.attachments[id]
                val nextAtt = if (att?.info != null) att.copy(info = att.info.copy(title = clean)) else att
                s.copy(
                    terminals = updated,
                    attachments = if (nextAtt != null) s.attachments + (id to nextAtt) else s.attachments,
                )
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            settleError(e, "terminal.rename")
            false
        } finally {
            markBusy(id, false)
        }
    }

    suspend fun handBack(sessionId: String, id: String, confirmed: Boolean = false): String? {
        markBusy(id, true)
        return try {
            val result = transport.requestElement(OpsMethod.TERMINAL_HANDBACK, buildJsonObject {
                put("agentId", sessionId)
                put("id", id)
                put("confirmed", confirmed)
            })
            val outcome = result.stringOrNull ?: (result as? JsonObject)?.let { it.string("outcome") ?: it.string("result") } ?: result.toString()
            _state.update { it.copy(notice = "Hand back: $outcome") }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            settleError(e, "terminal.handBack")
            null
        } finally {
            markBusy(id, false)
        }
    }

    private fun markBusy(id: String, busy: Boolean) {
        _state.update { s -> s.copy(busyIds = if (busy) s.busyIds + id else s.busyIds - id) }
    }

    private fun settleError(error: Throwable, label: String) {
        val info = OpsErrorInfo.from(error)
        if (info.isCapabilityGap(OpsCode.TERMINAL_UNAVAILABLE)) {
            _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.TERMINAL_UNAVAILABLE), listLoading = false, listError = null) }
        } else {
            _state.update { it.copy(listLoading = false, listError = "$label (${info.code ?: "error"}): ${info.message}") }
        }
    }

    fun clearMessages() { _state.update { it.copy(listError = null, notice = null) } }

    fun close() {
        val ids = synchronized(lock) { runtimes.keys.toList() }
        runCatching {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                withTimeoutOrNull(2_000L) {
                    for (id in ids) {
                        runCatching { transport.requestElement(OpsMethod.TERMINAL_DETACH, buildJsonObject { put("id", id) }) }
                    }
                }
            }
        }
        observeJob?.cancel()
        linkJob?.cancel()
        storeScope.cancel()
    }
}