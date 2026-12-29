package dev.dsh.whale.ops

import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.string
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.JobsBox
import dev.dsh.whale.session.model.JobsRequest
import java.nio.charset.StandardCharsets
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object JobOpsLimits {
    const val DEFAULT_MAX_BYTES = 64 * 1024
    const val MAX_PAGE_BYTES = 256 * 1024
    const val DEFAULT_BUFFER_CHARS = 262_144
    const val FOLLOW_INTERVAL_MS = 1_200L
}

data class JobOutputChunk(
    val at: Long,
    val text: String,
    val channel: String? = null,
    val gapBefore: Boolean = false,
) {
    val utf8Count: Int get() = text.toByteArray(StandardCharsets.UTF_8).size

    companion object {
        fun parse(json: JsonObject): JobOutputChunk? {
            val at = json.long("at") ?: return null
            if (at < 0) return null
            val text = json.string("text") ?: return null
            return JobOutputChunk(at = at, text = text, channel = json.string("channel"), gapBefore = json.bool("gapBefore") == true)
        }
    }
}

data class JobOutputPage(
    val jobId: String,
    val from: Long,
    val next: Long,
    val chunks: List<JobOutputChunk>,
    val text: String,
    val bytes: Long,
    val eof: Boolean,
    val lossy: Boolean,
    val job: JobView?,
) {
    companion object {
        fun parse(json: JsonObject): JobOutputPage? {
            val jobId = json.string("jobId")?.takeIf { it.isNotEmpty() } ?: return null
            val from = json.long("from")?.takeIf { it >= 0 } ?: return null
            val next = json.long("next")?.takeIf { it >= from } ?: return null
            val chunks = json.array("chunks")?.mapNotNull { (it as? JsonObject)?.let(JobOutputChunk::parse) }
                ?: emptyList()
            val bytes = json.long("bytes") ?: chunks.sumOf { it.utf8Count.toLong() }
            return JobOutputPage(
                jobId = jobId, from = from, next = next, chunks = chunks,
                text = json.string("text") ?: chunks.joinToString("") { it.text },
                bytes = bytes, eof = json.bool("eof") == true, lossy = json.bool("lossy") == true,
                job = json.obj("job")?.let(JobView::parse),
            )
        }
    }
}

object JobOutputRequest {
    fun payload(jobId: String, sessionId: String?, from: Long?, maxBytes: Int = JobOpsLimits.DEFAULT_MAX_BYTES): JsonObject =
        buildJsonObject {
            put("jobId", jobId)
            if (!sessionId.isNullOrEmpty()) put("sessionId", sessionId)
            if (from != null && from >= 0) put("from", from)
            put("maxBytes", maxBytes.coerceIn(1, JobOpsLimits.MAX_PAGE_BYTES))
        }

    fun killPayload(jobId: String, sessionId: String): JsonObject = buildJsonObject {
        put("jobId", jobId)
        put("sessionId", sessionId)
    }
}

/** Drops leading UTF-8 bytes and advances past any continuation bytes so no broken character survives. */
fun droppingLeadingUtf8Bytes(count: Long, text: String): String {
    if (count <= 0L) return text
    val bytes = text.toByteArray(StandardCharsets.UTF_8)
    if (count >= bytes.size) return ""
    var index = count.toInt()
    while (index < bytes.size && (bytes[index].toInt() and 0xC0) == 0x80) index++
    return if (index >= bytes.size) "" else String(bytes, index, bytes.size - index, StandardCharsets.UTF_8)
}

/** Pure cursor accumulator over byte-offset pages; overlapping chunks never duplicate text. */
class JobOutputBuffer(private val maxCharacters: Int = JobOpsLimits.DEFAULT_BUFFER_CHARS) {
    var text: String = ""
        private set
    var nextCursor: Long? = null
        private set
    var eof: Boolean = false
        private set
    var lossy: Boolean = false
        private set
    var gapDetected: Boolean = false
        private set
    var appliedPages: Int = 0
        private set

    val effectiveMaxCharacters: Int = maxCharacters.coerceAtLeast(1024)

    @Synchronized
    fun apply(page: JobOutputPage) {
        var cursor = nextCursor ?: page.from
        val ordered = page.chunks.sortedBy { it.at }
        for (chunk in ordered) {
            if (chunk.gapBefore) {
                gapDetected = true
                lossy = true
            }
            val endAt = chunk.at + chunk.utf8Count.toLong()
            if (endAt <= cursor) continue
            if (chunk.at > cursor) {
                gapDetected = true
                lossy = true
            }
            val piece = if (chunk.at < cursor) droppingLeadingUtf8Bytes(cursor - chunk.at, chunk.text) else chunk.text
            text += piece
            if (endAt > cursor) cursor = endAt
        }
        if (page.next > cursor) cursor = page.next
        nextCursor = maxOf(nextCursor ?: page.from, cursor)
        lossy = lossy || page.lossy
        eof = eof || page.eof
        appliedPages += 1
        if (text.length > effectiveMaxCharacters) {
            var start = text.length - effectiveMaxCharacters
            if (start < text.length && Character.isLowSurrogate(text[start])) start++
            text = text.substring(start)
        }
    }

    fun snapshotText(): String = synchronized(this) { text }
}

data class JobKillReceipt(val jobId: String, val sessionId: String, val outcome: String, val atMillis: Long = System.currentTimeMillis()) {
    val summary: String
        get() = when (outcome) {
            "requested" -> "Stop requested on the host"
            "already-finished" -> "Job had already finished"
            else -> "Host returned $outcome"
        }
}

data class JobOpsState(
    val rosterAvailability: OpsAvailability = OpsAvailability.Unknown,
    val outputAvailability: OpsAvailability = OpsAvailability.Unknown,
    val killAvailability: OpsAvailability = OpsAvailability.Unknown,
    val scope: JobScope = JobScope.SESSION,
    val scopeSessionId: String? = null,
    val jobs: List<JobView> = emptyList(),
    val rosterLoading: Boolean = false,
    val rosterError: String? = null,
    val selectedJob: JobView? = null,
    val outputSessionId: String? = null,
    val outputText: String = "",
    val nextCursor: Long? = null,
    val outputEof: Boolean = false,
    val outputLossy: Boolean = false,
    val outputGap: Boolean = false,
    val outputPages: Int = 0,
    val outputLoading: Boolean = false,
    val outputLoadingMore: Boolean = false,
    val outputError: String? = null,
    val following: Boolean = false,
    val killInFlight: Boolean = false,
    val killNotice: String? = null,
    val killError: String? = null,
    val lastKillReceipt: JobKillReceipt? = null,
) {
    val activeCount: Int get() = jobs.count { it.isActive }
}

/** Store for jobs.list roster, jobs.output cursor reads and single-attempt jobs.kill. */
class JobOpsStore(
    internal val transport: OpsTransport,
    private val maxBytes: Int = JobOpsLimits.DEFAULT_MAX_BYTES,
    private val bufferMaxCharacters: Int = JobOpsLimits.DEFAULT_BUFFER_CHARS,
    private val followIntervalMillis: Long = JobOpsLimits.FOLLOW_INTERVAL_MS,
) {
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var buffer = JobOutputBuffer(bufferMaxCharacters)
    private var outputGeneration = 0L
    private var followJob: Job? = null
    private var observeJob: Job? = null
    private var withdrawn = setOf<String>()

    private val _state = MutableStateFlow(JobOpsState())
    val state: StateFlow<JobOpsState> = _state.asStateFlow()

    fun preflight() {
        val caps = transport.capabilities.value
        if (caps.isEmpty()) return
        _state.update { s ->
            s.copy(
                rosterAvailability = if (OpsCapability.JOBS !in caps) OpsAvailability.Unavailable(OpsCapability.JOBS) else if (s.rosterAvailability.isUnavailable) s.rosterAvailability else OpsAvailability.Available,
                outputAvailability = when {
                    OpsCapability.JOBS_OUTPUT !in caps || OpsCapability.JOBS_OUTPUT in withdrawn -> OpsAvailability.Unavailable(OpsCapability.JOBS_OUTPUT)
                    s.outputAvailability.isUnavailable -> s.outputAvailability
                    else -> OpsAvailability.Available
                },
                killAvailability = when {
                    OpsCapability.JOBS_KILL !in caps || OpsCapability.JOBS_KILL in withdrawn -> OpsAvailability.Unavailable(OpsCapability.JOBS_KILL)
                    s.killAvailability.isUnavailable -> s.killAvailability
                    else -> OpsAvailability.Available
                },
            )
        }
    }

    fun startObserving(scope: CoroutineScope = storeScope) {
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            transport.signals.collect { signal ->
                when (signal) {
                    is BridgeSignal.Event -> if (signal.topic == OpsTopic.JOBS_CHANGED) onJobsChanged(signal)
                    else -> Unit
                }
            }
        }
    }

    private fun onJobsChanged(signal: BridgeSignal.Event) {
        val obj = signal.payload as? JsonObject ?: return
        val box = JobsBox.parse(obj) ?: return
        val current = _state.value
        val currentKey = JobsBox.key(current.scope, current.scopeSessionId)
        if (box.key == currentKey) {
            _state.update { it.copy(jobs = box.jobs, rosterAvailability = OpsAvailability.Available, rosterError = null) }
        }
        val selected = current.selectedJob
        if (selected != null && box.jobs.none { it.id == selected.id } == false) {
            val fresh = box.jobs.firstOrNull { it.id == selected.id }
            if (fresh != null && fresh != selected) {
                _state.update { it.copy(selectedJob = fresh) }
                if (!fresh.isActive) {
                    synchronized(lock) { followingStopLocked() }
                }
            }
        }
    }

    suspend fun loadJobs(scope: JobScope = _state.value.scope, sessionId: String? = _state.value.scopeSessionId) {
        val targetSession = if (scope == JobScope.SESSION) sessionId else null
        if (scope == JobScope.SESSION && targetSession.isNullOrEmpty()) {
            _state.update { it.copy(rosterError = "Session scope needs a session id.") }
            return
        }
        preflight()
        if (_state.value.rosterAvailability.isUnavailable) return
        _state.update { s ->
            val sameScope = s.scope == scope && s.scopeSessionId == targetSession
            s.copy(scope = scope, scopeSessionId = targetSession, rosterLoading = true, rosterError = null,
                jobs = if (sameScope) s.jobs else emptyList())
        }
        try {
            val body = transport.request(OpsMethod.JOBS_LIST, JobsRequest.payload(scope, targetSession))
            val box = JobsBox.parse(body)
            if (box == null || box.scope != scope || (targetSession != null && box.sessionID != null && box.sessionID != targetSession)) {
                _state.update { s ->
                    if (s.scope != scope || s.scopeSessionId != targetSession) s
                    else s.copy(rosterLoading = false, rosterError = "jobs.list: unreadable reply")
                }
                return
            }
            _state.update { s ->
                if (s.scope != scope || s.scopeSessionId != targetSession) s
                else s.copy(rosterLoading = false, rosterAvailability = OpsAvailability.Available, jobs = box.jobs, rosterError = null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            _state.update { s ->
                if (s.scope != scope || s.scopeSessionId != targetSession) s
                else if (info.isCapabilityGap(OpsCode.JOBS_UNAVAILABLE)) {
                    if (info.code == OpsCode.UNKNOWN_METHOD) withdrawn = withdrawn + OpsCapability.JOBS
                    s.copy(
                        rosterLoading = false, jobs = emptyList(),
                        rosterAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.JOBS_UNAVAILABLE), rosterError = null,
                    )
                }
                else s.copy(rosterLoading = false, rosterError = "${info.code?.let { "$it: " } ?: ""}${info.message}")
            }
        }
    }

    suspend fun openJob(job: JobView, sessionId: String? = null) {
        stopFollowing()
        synchronized(lock) {
            outputGeneration++
            buffer = JobOutputBuffer(bufferMaxCharacters)
        }
        _state.update {
            it.copy(
                selectedJob = job, outputSessionId = sessionId ?: job.ownerSessionID,
                outputText = "", nextCursor = null, outputEof = false, outputLossy = false, outputGap = false,
                outputPages = 0, outputError = null, outputLoading = false, outputLoadingMore = false,
                killNotice = null, killError = null, lastKillReceipt = null,
            )
        }
        preflight()
        reloadOutput()
    }

    fun closeOutput() {
        stopFollowing()
        synchronized(lock) {
            outputGeneration++
            buffer = JobOutputBuffer(bufferMaxCharacters)
        }
        _state.update {
            it.copy(
                selectedJob = null, outputSessionId = null, outputText = "", nextCursor = null,
                outputEof = false, outputLossy = false, outputGap = false, outputPages = 0,
                outputLoading = false, outputLoadingMore = false, outputError = null, killError = null, killNotice = null,
            )
        }
    }

    suspend fun reloadOutput() {
        val jobId = _state.value.selectedJob?.id ?: return
        preflight()
        if (_state.value.outputAvailability.isUnavailable) return
        val gen: Long
        synchronized(lock) {
            outputGeneration++
            gen = outputGeneration
            buffer = JobOutputBuffer(bufferMaxCharacters)
        }
        _state.update { it.copy(outputLoading = true, outputLoadingMore = false, outputError = null) }
        try {
            val sid = _state.value.outputSessionId
            val body = transport.request(OpsMethod.JOBS_OUTPUT, JobOutputRequest.payload(jobId, sid, from = null, maxBytes = maxBytes))
            val page = JobOutputPage.parse(body)
            synchronized(lock) {
                if (gen != outputGeneration || page == null || page.jobId != jobId) {
                    if (gen == outputGeneration) _state.update { it.copy(outputLoading = false, outputError = "jobs.output: unreadable reply") }
                    return
                }
                buffer.apply(page)
                publishBufferLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != outputGeneration) return
                settleOutputError(e)
            }
        }
    }

    suspend fun loadMoreOutput() {
        val current = _state.value
        val jobId = current.selectedJob?.id ?: return
        if (current.outputAvailability.isUnavailable || current.outputLoading || current.outputLoadingMore || current.outputEof) return
        val gen: Long
        val from: Long?
        synchronized(lock) {
            gen = outputGeneration
            from = buffer.nextCursor
        }
        _state.update { it.copy(outputLoadingMore = true) }
        try {
            val sid = current.outputSessionId
            val body = transport.request(OpsMethod.JOBS_OUTPUT, JobOutputRequest.payload(jobId, sid, from = from, maxBytes = maxBytes))
            val page = JobOutputPage.parse(body)
            synchronized(lock) {
                if (gen != outputGeneration || page == null || page.jobId != jobId) return
                buffer.apply(page)
                publishBufferLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != outputGeneration) return
                _state.update { it.copy(outputLoadingMore = false) }
                settleOutputError(e)
            }
        }
    }

    private fun publishBufferLocked() {
        _state.update {
            it.copy(
                outputText = buffer.text, nextCursor = buffer.nextCursor, outputEof = buffer.eof,
                outputLossy = buffer.lossy, outputGap = buffer.gapDetected, outputPages = buffer.appliedPages,
                outputLoading = false, outputLoadingMore = false, outputError = null,
                outputAvailability = OpsAvailability.Available,
                selectedJob = it.selectedJob,
            )
        }
        if (buffer.eof) followingStopLocked()
    }

    private fun settleOutputError(error: Throwable) {
        val info = OpsErrorInfo.from(error)
        if (info.isCapabilityGap(OpsCode.JOBS_UNAVAILABLE)) {
            if (info.code == OpsCode.UNKNOWN_METHOD) withdrawn = withdrawn + OpsCapability.JOBS_OUTPUT
            followingStopLocked()
            _state.update {
                it.copy(
                    outputAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.JOBS_UNAVAILABLE),
                    outputLoading = false, outputLoadingMore = false, outputError = null,
                )
            }
        } else {
            followingStopLocked()
            _state.update {
                it.copy(
                    outputLoading = false, outputLoadingMore = false,
                    outputError = "${info.code?.let { c -> "$c: " } ?: ""}${info.message}",
                )
            }
        }
    }

    private fun followingStopLocked() {
        followJob?.cancel()
        followJob = null
        if (_state.value.following) _state.update { it.copy(following = false) }
    }

    fun setFollowing(enabled: Boolean, scope: CoroutineScope = storeScope) {
        synchronized(lock) {
            followingStopLocked()
            if (!enabled || _state.value.outputAvailability.isUnavailable) return
            _state.update { it.copy(following = true) }
            followJob = scope.launch {
                while (isActive && _state.value.following) {
                    if (!_state.value.outputEof) loadMoreOutput()
                    if (!_state.value.following || !isActive || _state.value.outputEof) break
                    delay(followIntervalMillis)
                }
                if (_state.value.outputEof) _state.update { it.copy(following = false) }
            }
        }
    }

    fun stopFollowing() {
        synchronized(lock) { followingStopLocked() }
    }

    /** Single attempt: never blind-retry a kill whose effect may already have committed on the host. */
    suspend fun kill(sessionIdOverride: String? = null): JobKillReceipt? {
        val s = _state.value
        val jobId = s.selectedJob?.id ?: return null
        if (s.killInFlight || s.killAvailability.isUnavailable) return null
        val effectiveSession = sessionIdOverride ?: s.outputSessionId ?: s.selectedJob.ownerSessionID
        if (effectiveSession.isNullOrEmpty()) {
            _state.update { it.copy(killError = "Stopping this job needs its session id; an unowned job without a session cannot be stopped here.") }
            return null
        }
        _state.update { it.copy(killInFlight = true, killError = null, killNotice = null) }
        return try {
            val body = transport.request(OpsMethod.JOBS_KILL, JobOutputRequest.killPayload(jobId, effectiveSession))
            val outcome = body.string("outcome") ?: if (body.bool("ok") == true) "requested" else null
            if (outcome == null) {
                _state.update { it.copy(killInFlight = false, killError = "jobs.kill: unexpected host reply (not retried)") }
                null
            } else {
                val receipt = JobKillReceipt(jobId, effectiveSession, outcome)
                _state.update {
                    it.copy(
                        killInFlight = false, killAvailability = OpsAvailability.Available,
                        lastKillReceipt = receipt, killNotice = receipt.summary, killError = null,
                    )
                }
                receipt
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(killInFlight = false) }
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            when {
                info.isCapabilityGap(OpsCode.JOBS_UNAVAILABLE) -> _state.update {
                    it.copy(killInFlight = false, killAvailability = OpsAvailability.Unavailable(info.code ?: OpsCode.JOBS_UNAVAILABLE), killError = null)
                }
                info.code == OpsCode.JOB_NOT_FOUND -> _state.update {
                    it.copy(killInFlight = false, killNotice = "The host no longer lists this job.", killError = null)
                }
                else -> _state.update {
                    it.copy(
                        killInFlight = false,
                        killError = "${info.message} (not retried automatically — check job status before trying again)",
                    )
                }
            }
            null
        }
    }

    fun clearFeedback() {
        _state.update { it.copy(killError = null, killNotice = null, rosterError = null, outputError = null) }
    }

    fun close() {
        stopFollowing()
        observeJob?.cancel()
        storeScope.cancel()
    }
}
