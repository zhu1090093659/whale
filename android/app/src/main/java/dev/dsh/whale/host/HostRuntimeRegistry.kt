package dev.dsh.whale.host

import dev.dsh.whale.account.HostLedger
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.ops.HostReadiness
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.DeepLinkParser
import dev.dsh.whale.session.store.SessionState
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

data class HostDeepLinkResolution(
    val hostId: String,
    val shouldSwitchHost: Boolean,
    val cleanedUrl: String,
    val sessionId: String,
    val approvalId: String?,
    val questionKey: String?,
)

/**
 * Multi-host runtime coordinator.
 * Owns the non-active foreground pool and combines its summaries with the active main SessionStore summary.
 * Strict invariants: one socket per host (target pool link retired before main switch; main excluded from pool),
 * per-host origin/token providers only, and hostId/hostTag deep links never open on an unverified active host.
 */
class HostRuntimeRegistry(
    val ledger: HostLedger,
    private val scope: CoroutineScope,
    private val activeTransportProvider: () -> OpsTransport,
    private val poolLinkFactory: (PairedHost) -> HostPoolLink,
    private val initialActiveState: () -> SessionState = { SessionState() },
    private val credentialStampFor: (String) -> String = { "" },
    private val onPoolHostLive: (String) -> Unit = {},
    private val onPoolEvent: (String, BridgeSignal.Event) -> Unit = { _, _ -> },
) {
    private val activeSessionState = MutableStateFlow(initialActiveState())

    private val pool = HostAggregationStore(
        scope = scope,
        linkFactory = poolLinkFactory,
        onHostTag = { hostId, tag -> ledger.noteHostTag(hostId, tag) },
        onLinksBecameLive = { id -> onPoolHostLive(id) },
        onPoolEvent = onPoolEvent,
    )

    private val _overview = MutableStateFlow(computeOverview())
    val overview: StateFlow<MultiHostOverview> = _overview.asStateFlow()
    val poolSummaries: StateFlow<Map<String, HostAggregateSummary>> get() = pool.summaries

    private var collectorsStarted = false

    fun start() {
        pool.start()
        val shouldStartCollectors = synchronized(this) {
            if (collectorsStarted) false else { collectorsStarted = true; true }
        }
        if (shouldStartCollectors) {
            scope.launch { ledger.revision.collect { refreshPoolAlignment(); recompute() } }
            scope.launch { pool.summaries.collect { recompute() } }
            scope.launch { activeSessionState.collect { recompute() } }
            scope.launch { activeTransportProvider().link.collect { state -> if (state is LinkState.Live && state.paired) readActiveHostTag() } }
        }
        refreshPoolAlignment()
        recompute()
    }

    fun updateActiveSessionState(state: SessionState) {
        activeSessionState.value = state
    }

    private suspend fun readActiveHostTag() {
        val transport = activeTransportProvider()
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && OpsCapability.HOST_OPS !in caps) return
        val activeId = ledger.activeId ?: return
        try {
            val body = transport.request(OpsMethod.HOST_READINESS, JsonObject(emptyMap()))
            val tag = HostReadiness.parse(body).hostTag?.takeIf { it.isNotBlank() }
            if (tag != null) ledger.noteHostTag(activeId, tag)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Old host without host.readiness: origin/alias label still used.
        }
    }

    fun refreshPoolAlignment() {
        pool.sync(ledger.hosts, ledger.activeId, credentialStamps(ledger.hosts))
    }

    private fun credentialStamps(hosts: List<PairedHost>): Map<String, String> =
        hosts.associate { it.id to credentialStampFor(it.id) }

    fun setForeground(foreground: Boolean) = pool.setForeground(foreground)

    fun isForeground(): Boolean = pool.isForeground()

    /** Called BEFORE AndroidServices tears down/rebuilds main stores for targetHostId. */
    fun beforeActiveHostSwitch(targetHostId: String) {
        pool.retirePoolForHost(targetHostId)
    }

    /** Called AFTER main stores are rebuilt and connected to targetHostId. */
    fun afterActiveHostSwitch() {
        refreshPoolAlignment()
        recompute()
    }

    fun hostForgotten(hostId: String) {
        pool.removeHost(hostId)
        recompute()
    }

    suspend fun refreshHost(hostId: String) {
        if (hostId == ledger.activeId) return // Active host refreshes via its main SessionStore.
        pool.refresh(hostId, manual = true)
    }

    suspend fun refreshAllNonActive() = pool.refreshAll(manual = true)

    /** Non-blocking pool transport for a non-active host (or null if it is active / unknown / not pooled). */
    fun poolTransportFor(hostId: String): OpsTransport? = pool.poolTransport(hostId)

    /** True when a non-active host's pool link is about to be retired with an unconfirmed write on it. */
    fun hasPendingPoolWrites(hostId: String): Boolean = pool.hasPendingWritesFor(hostId)

    suspend fun liveTransportForHost(hostId: String, timeoutMs: Long = 0L): OpsTransport? {
        if (hostId == ledger.activeId) {
            val transport = activeTransportProvider()
            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
            while (true) {
                val link = transport.link.value
                if (link is LinkState.Live && link.paired) return transport
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return null
                delay(minOf(120L, remaining))
            }
        }
        return pool.liveTransportFor(hostId, timeoutMs)
    }

    fun hostIdForTag(tag: String?): String? = ledger.hostIdForTag(tag)

    /** Pure resolution of a whale:// deep link: verifies target host exists before any switch. */
    fun resolveSessionDeepLink(rawUrl: String): HostDeepLinkResolution? {
        val parsed = DeepLinkParser.parseOrNull(rawUrl)
        val sessionId = when (parsed) {
            is DeepLink.Session -> parsed.id
            is DeepLink.Answer -> parsed.sessionId
            else -> return null
        }
        val explicitHostId = HostDeepLinks.hostIdFrom(rawUrl)
        val hostTag = HostDeepLinks.hostTagFrom(rawUrl)
        if (HostDeepLinks.hasQueryParameter(rawUrl, "hostId") && explicitHostId == null) return null
        if (HostDeepLinks.hasQueryParameter(rawUrl, "hostTag") && hostTag == null) return null
        val targetHostId = when {
            explicitHostId != null -> ledger.host(explicitHostId)?.id ?: return null
            hostTag != null -> ledger.hostIdForTag(hostTag) ?: return null
            else -> ledger.activeId ?: return null
        }
        return HostDeepLinkResolution(
            hostId = targetHostId,
            shouldSwitchHost = targetHostId != ledger.activeId,
            cleanedUrl = HostDeepLinks.stripHostRouting(rawUrl),
            sessionId = sessionId,
            approvalId = (parsed as? DeepLink.Session)?.approvalId,
            questionKey = HostDeepLinks.queryValue(rawUrl, "key"),
        )
    }

    fun computeOverview(): MultiHostOverview {
        val hosts = ledger.hosts
        val activeId = ledger.activeId
        val activeState = activeSessionState.value
        val summaries = mutableListOf<HostAggregateSummary>()
        val activeHost = activeId?.let { id -> hosts.firstOrNull { it.id == id } }
        if (activeHost != null) {
            val isLive = activeState.link is LinkState.Live && activeState.link.paired
            val titledSessions = activeState.sessions.map { s ->
                val t = activeState.titles[s.id]
                if (!t.isNullOrBlank() && t != s.title) s.copy(title = t) else s
            }
            summaries += HostAggregateSummary.build(
                hostId = activeHost.id,
                isLive = isLive,
                linkWord = activeLinkWord(activeState.link),
                rawSessions = titledSessions,
                rawApprovals = activeState.approvals,
                rawQuestions = activeState.questions.filter { it.key !in activeState.hiddenQuestionKeys },
                rawJobs = emptyList(),
                hostTag = ledger.hostTag(activeHost.id),
                lastUpdatedAtMs = activeState.lastSnapshotAt ?: System.currentTimeMillis(),
                failureText = null,
            )
        }
        val poolMap = pool.summaries.value
        for (host in hosts) {
            if (host.id == activeId) continue
            val summary = poolMap[host.id] ?: HostAggregateSummary(
                hostId = host.id, isLive = false,
                linkWord = if (pool.isForeground()) "connecting" else "paused",
                hostTag = ledger.hostTag(host.id),
            )
            summaries += summary.copy(hostTag = summary.hostTag ?: ledger.hostTag(host.id))
        }
        val preferred = listOfNotNull(activeId) + hosts.map { it.id }.filter { it != activeId }
        return MultiHostAggregator.overview(
            summaries = summaries,
            aliases = hosts.associate { it.id to it.displayName(ledger.hostTag(it.id)) },
            preferredOrder = preferred,
        )
    }

    fun close() = pool.close()

    private fun recompute() {
        _overview.value = computeOverview()
    }

    private fun activeLinkWord(link: LinkState): String = when (link) {
        LinkState.Idle -> "idle"
        LinkState.Connecting -> "connecting"
        is LinkState.Live -> if (link.paired) "live" else "unpaired"
        is LinkState.Retrying -> "retrying"
        is LinkState.Failed -> "failed"
        LinkState.Closed -> "closed"
    }
}
