package dev.dsh.whale

import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.security.DeviceCredential
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

data class RouteSnapshot(
    val origin: String,
    val directOrigins: List<String>,
    val relayOrigin: String?,
)

data class PairingHostSnapshot(
    val routes: RouteSnapshot,
    val credential: DeviceCredential?,
    val storeOrigin: String,
    val selectedSessionId: String?,
    val activeHostId: String?,
    val ledgerHostIds: Set<String> = emptySet(),
)

interface PairingAttemptHooks {
    fun snapshot(): PairingHostSnapshot
    fun isLivePaired(): Boolean
    fun setPairingBootstrapToken(token: String?)
    fun applyPairingRoute(parsed: BootstrapToken)
    suspend fun awaitLive(timeoutMillis: Long): LinkState.Live
    suspend fun preparePairing(relayOrigin: String?)
    suspend fun pair(rawToken: String): PairingOutcome
    fun persistPairedCredential(outcome: PairingOutcome)
    suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?)
    fun reconnectAfterPairing()
    fun restore(snapshot: PairingHostSnapshot)
}

suspend fun runPairingAttempt(
    rawToken: String,
    parsed: BootstrapToken,
    alreadyPairedMessage: String,
    hooks: PairingAttemptHooks,
) {
    val snapshot = hooks.snapshot()
    val changesRoute = parsed.origin != null || parsed.candidates.isNotEmpty() || parsed.relayOrigin != null
    if (!changesRoute && hooks.isLivePaired()) {
        throw IllegalStateException(alreadyPairedMessage)
    }
    var routeMutationAttempted = false
    try {
        routeMutationAttempted = true
        hooks.setPairingBootstrapToken(parsed.token)
        hooks.applyPairingRoute(parsed)
        val live = hooks.awaitLive(12_000)
        if (live.paired) throw IllegalStateException(alreadyPairedMessage)
        hooks.preparePairing(parsed.relayOrigin)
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
