package dev.dsh.whale.host

import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.ops.OpsTransport
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPoolPendingWritesTest {

    private val dummyTransport: OpsTransport = Proxy.newProxyInstance(
        OpsTransport::class.java.classLoader,
        arrayOf(OpsTransport::class.java),
    ) { _, method, _ -> error("not called in pending-write test: " + method.name) } as OpsTransport

    private fun host(id: String) = PairedHost(
        id = id, alias = id, origin = "wss://203.0.113.10:8443", relayOrigin = null,
        deviceId = "dev-" + id, pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1, vaultHostId = "vh-" + id,
    )

    private class FakeLink(
        override val hasPendingWrites: Boolean,
    ) : HostPoolLink {
        override val transport: OpsTransport get() = error("not used")
        override fun start() = Unit
        override fun stop() = Unit
    }

    @Test fun poolHasPendingWritesReflectsTargetHostLinkAndClearsAfterRetire() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val links = mutableMapOf<String, FakeLink>()
        val store = HostAggregationStore(
            scope = scope,
            linkFactory = { h ->
                FakeLink(false).also { links[h.id] = it }
            },
        )
        try {
            store.setForeground(false)
            store.sync(listOf(host("h-target")), activeHostId = "h-active")
            assertFalse(store.hasPendingWritesFor("h-target"))
            // Re-sync with a link reporting an unconfirmed write.
            val store2 = HostAggregationStore(
                scope = scope,
                linkFactory = { h -> FakeLink(hasPendingWrites = true) },
            )
            try {
                store2.setForeground(false)
                store2.sync(listOf(host("h-target")), activeHostId = "h-active")
                assertTrue(store2.hasPendingWritesFor("h-target"))
                assertFalse(store2.hasPendingWritesFor("h-active"))
                store2.retirePoolForHost("h-target")
                assertFalse(store2.hasPendingWritesFor("h-target"))
            } finally {
                store2.close()
            }
        } finally {
            store.close()
            scope.cancel()
        }
    }
}
