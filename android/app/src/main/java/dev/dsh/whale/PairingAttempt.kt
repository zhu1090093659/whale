package dev.dsh.whale

import dev.dsh.whale.account.HostMatch
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.RelaySuffixes
import dev.dsh.whale.core.RouteCandidate
import dev.dsh.whale.security.DeviceCredential
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class RouteSnapshot(
    val origin: String,
    val directOrigins: List<String>,
    val relayOrigin: String?,
    /** Raw [relayProvider, publicOrigin, routeId, relayPin] strings when non-null, for exact rollback. */
    val rawStandalone: List<String?>? = null,
) {
    internal val isPlaceholder: Boolean
        get() = origin == CoreContainer.DEFAULT_ORIGIN && directOrigins.isEmpty() && relayOrigin == null
}

internal class PairingAddressRequired : Exception()
internal class PairingLinkUnavailable(val gatewayStatus: Int?, val reason: String? = null) : Exception(reason)

/** A local dial deadline is a pairing failure; cancellation by the caller must still propagate. */
internal suspend fun StateFlow<LinkState>.awaitPairingLink(timeoutMillis: Long): LinkState.Live {
    var gatewayStatus: Int? = null
    val result = withTimeoutOrNull(timeoutMillis) {
        first { state ->
            if (state is LinkState.Retrying || state is LinkState.Failed) gatewayStatus = state.gatewayStatus
            state is LinkState.Live || state is LinkState.Failed
        }
    }
    val failedReason = (result as? LinkState.Failed)?.reason
    return result as? LinkState.Live ?: throw PairingLinkUnavailable(gatewayStatus, failedReason)
}

data class PairingHostSnapshot(
    val routes: RouteSnapshot,
    val credential: DeviceCredential?,
    val storeOrigin: String,
    val selectedSessionId: String?,
    val activeHostId: String?,
    val ledgerHostIds: Set<String> = emptySet(),
    val ledgerRows: List<PairedHost> = emptyList(),
    val ledgerTokens: Map<String, String> = emptyMap(),
)

interface PairingAttemptHooks {
    fun snapshot(): PairingHostSnapshot
    fun isLivePaired(): Boolean
    fun setPairingBootstrapToken(token: String?)
    fun applyPairingRoute(parsed: BootstrapToken)
    suspend fun awaitLive(timeoutMillis: Long): LinkState.Live
    suspend fun preparePairing(parsed: BootstrapToken)
    suspend fun pair(rawToken: String): PairingOutcome
    fun persistPairedCredential(outcome: PairingOutcome)
    suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?)
    fun reconnectAfterPairing()
    fun restore(snapshot: PairingHostSnapshot)
}

/** Thrown before any route/store mutation when a host switch or pairing is paused by unconfirmed write RPCs. */
class PendingWritesBlockSwitchException :
    IllegalStateException("host switch or pairing paused: unconfirmed write operations")

/**
 * Local ledger commit is the point of no return: once [persistLocal] succeeds, route/credential alignment runs before
 * cloud vault sync and inside [NonCancellable] so cancelling or failing cloud sync can never roll back the committed
 * local host or leave hosts.activeId mixed with the previous host's route/credentials.
 */
internal suspend fun commitLocalPairingBeforeCloudSync(
    persistLocal: () -> Unit,
    alignRouteAndCredentials: () -> Unit,
    syncCloudVault: suspend () -> Unit,
    onCloudSyncIssue: (Throwable) -> Unit,
) {
    persistLocal()
    alignRouteAndCredentials()
    withContext(NonCancellable) {
        try {
            syncCloudVault()
        } catch (cancel: CancellationException) {
            onCloudSyncIssue(cancel)
        } catch (error: Exception) {
            onCloudSyncIssue(error)
        } finally {
            alignRouteAndCredentials()
        }
    }
}

/** A manual relay belongs to this one bare ticket; never redirect a QR code or a saved credential. */
internal fun BootstrapToken.withPrivateRelay(address: String): BootstrapToken? {
    if (address.isBlank()) return this
    if (origin != null || relayOrigin != null || candidates.isNotEmpty()) return null
    val uri = runCatching { URI(address.trim()) }.getOrNull() ?: return null
    if (!uri.scheme.equals("wss", ignoreCase = true) || uri.host == null || uri.rawUserInfo != null ||
        uri.rawPath !in listOf("", "/") || uri.rawQuery != null || uri.rawFragment != null ||
        (uri.port != -1 && uri.port !in 1..65535) || RelaySuffixes.isOfficialRelayHost(uri.host)) return null
    val candidate = RouteCandidate.legacyRelay(uri.toString()) ?: return null
    return copy(origin = candidate.origin, relayOrigin = candidate.origin, candidates = listOf(candidate))
}

/** Adding a host must never send a route-less ticket to the currently selected host. */
internal enum class AddHostIssue { MISSING_ADDRESS, ALREADY_PAIRED }

internal fun additionalHostIssue(parsed: BootstrapToken, hosts: List<PairedHost>): AddHostIssue? {
    if (parsed.standalone != null) {
        // Same triple may be intentionally re-scanned (token refresh / pin rotation); different routes on a shared
        // origin are distinct hosts and never report ALREADY_PAIRED or collide.
        if (parsed.publicOrigin == null || parsed.routeId == null) return AddHostIssue.MISSING_ADDRESS
        return null
    }
    val origin = parsed.origin ?: return AddHostIssue.MISSING_ADDRESS
    if (hosts.any { HostMatch.sameHost(it, origin, parsed.relayOrigin, null) }) return AddHostIssue.ALREADY_PAIRED
    return null
}

suspend fun runPairingAttempt(
    rawToken: String,
    parsed: BootstrapToken,
    alreadyPairedMessage: String,
    hooks: PairingAttemptHooks,
) {
    val snapshot = hooks.snapshot()
    val changesRoute = parsed.origin != null || parsed.candidates.isNotEmpty() || parsed.relayOrigin != null || parsed.standalone != null
    if (!changesRoute && hooks.isLivePaired()) {
        throw IllegalStateException(alreadyPairedMessage)
    }
    if (!changesRoute && snapshot.credential == null && snapshot.routes.isPlaceholder) {
        throw PairingAddressRequired()
    }
    hooks.preparePairing(parsed) // Validate before publishing a ticket, stopping stores or dialling.
    var routeMutationAttempted = false
    try {
        routeMutationAttempted = true
        hooks.setPairingBootstrapToken(parsed.token)
        hooks.applyPairingRoute(parsed)
        val live = hooks.awaitLive(12_000)
        if (live.paired) throw IllegalStateException(alreadyPairedMessage)
        val outcome = hooks.pair(rawToken)
        hooks.persistPairedCredential(outcome)
        hooks.onPaired(outcome, parsed.relayOrigin)
        hooks.setPairingBootstrapToken(null)
        hooks.reconnectAfterPairing()
    } catch (failure: Throwable) {
        if (routeMutationAttempted) {
            withContext(NonCancellable) {
                hooks.setPairingBootstrapToken(null)
                try {
                    hooks.restore(snapshot)
                } catch (restoreFailure: Throwable) {
                    failure.addSuppressed(restoreFailure)
                }
            }
        }
        throw failure
    }
}
