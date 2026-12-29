package dev.dsh.whale.platform

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationManagerCompat
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.string
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.PushPreferenceTier
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.OpsTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private class PrefTransport(initialCaps: Set<String>, live: Boolean = true) : OpsTransport {
    override val capabilities = MutableStateFlow(initialCaps)
    override val link = MutableStateFlow<LinkState>(if (live) LinkState.Live(true) else LinkState.Closed)
    override val signals: Flow<BridgeSignal> = MutableSharedFlow()
    val calls = mutableListOf<String>()
    val payloads = mutableListOf<JsonObject>()
    override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
        calls += method
        payloads += payload
        if (method == PushPreferencesWire.METHOD) return buildJsonObject { put("preferences", payload) }
        return JsonObject(emptyMap())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationAndPushSettingsTest {

    private fun grantNotifications(context: Application) {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `approval notification content intent and actions carry exact aid and hostId`() {
        val context = RuntimeEnvironment.getApplication()
        grantNotifications(context)
        val controller = NotificationController(context)
        controller.showApproval("s-1", "aid-9", "Allow tool", "bash", hostId = "h-2", hostTag = "studio")

        val sysMgr = context.getSystemService(NotificationManager::class.java)
        val active = shadowOf(sysMgr).activeNotifications
        assertEquals(1, active.size)
        assertEquals(NotificationController.approvalKey("aid-9", "h-2"), active[0].tag)
        val notif = active[0].notification
        val content = shadowOf(notif.contentIntent).savedIntent
        assertEquals("whale://session/s-1?aid=aid-9&hostId=h-2&hostTag=studio", content.data?.toString())
        assertEquals(2, notif.actions.size)
        val allow = shadowOf(notif.actions[0].actionIntent).savedIntent
        assertEquals("aid-9", allow.getStringExtra(NotificationController.EXTRA_ID))
        assertEquals("s-1", allow.getStringExtra(NotificationController.EXTRA_SESSION_ID))
        assertEquals("h-2", allow.getStringExtra(NotificationController.EXTRA_HOST_ID))
        assertEquals("allowed-once", allow.getStringExtra(NotificationController.EXTRA_DECISION))
        val reject = shadowOf(notif.actions[1].actionIntent).savedIntent
        assertEquals("aid-9", reject.getStringExtra(NotificationController.EXTRA_ID))
        assertEquals("rejected", reject.getStringExtra(NotificationController.EXTRA_DECISION))
    }

    @Test
    fun `missing approval aid renders no action buttons and per-host keys never overwrite`() {
        val context = RuntimeEnvironment.getApplication()
        grantNotifications(context)
        val controller = NotificationController(context)
        controller.showApproval("s-1", "", "Approval update", "DSH", hostId = "h-1")
        controller.showApproval("s-2", "aid-x", "A", "bash", hostId = "h-1")
        controller.showApproval("s-2", "aid-x", "B", "bash", hostId = "h-2")

        val sysMgr = context.getSystemService(NotificationManager::class.java)
        val active = shadowOf(sysMgr).activeNotifications.associateBy { it.tag }
        assertEquals(3, active.size)
        val noAid = active.getValue(NotificationController.approvalKey("", "h-1")).notification
        assertTrue(noAid.actions.isNullOrEmpty())
        assertEquals("whale://session/s-1?hostId=h-1", shadowOf(noAid.contentIntent).savedIntent.data?.toString())
        val h1 = active.getValue(NotificationController.approvalKey("aid-x", "h-1")).notification
        val h2 = active.getValue(NotificationController.approvalKey("aid-x", "h-2")).notification
        assertNotEquals(h1.contentIntent, h2.contentIntent)
    }

    private fun paired(id: String) = PairedHost(id, id, "wss://$id.example", deviceId = "device-$id",
        pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)

    @Test fun `standalone and missing Play services never request or forward a push token`() = runTest {
        val wire = PrefTransport(setOf(ProtocolV1.Capability.PUSH_FCM))
        for (availability in listOf(FcmAvailability.NOT_CONFIGURED, FcmAvailability.NO_PLAY_SERVICES)) {
            val registration = FcmPushRegistrar(availability, "dev.dsh.whale", backgroundScope, EventLog(),
                { listOf(paired("a")) }, { "a" }, { wire }, { error("no ticket expected") })
            registration.start()
            registration.onToken("ignored")
            registration.sync()
            assertNull(registration.token.value)
            assertEquals(availability, registration.availability.value)
            assertTrue(wire.calls.isEmpty())
        }
    }

    @Test fun `registers on live capable main and pool hosts once and refreshes rotated tokens`() = runTest {
        val cap = setOf(ProtocolV1.Capability.PUSH_FCM)
        val links = mapOf("a" to PrefTransport(cap), "b" to PrefTransport(cap),
            "old" to PrefTransport(setOf(ProtocolV1.Capability.PUSH_PREFS)), "offline" to PrefTransport(cap, live = false))
        var requests = 0
        val registration = FcmPushRegistrar(FcmAvailability.REQUESTING, "dev.dsh.whale", backgroundScope, EventLog(),
            { links.keys.map(::paired) }, { "a" }, { links[it] }, { requests++; "ticket" })
        registration.onToken("bad token")
        assertEquals(FcmAvailability.TOKEN_FAILED, registration.availability.value)
        registration.onToken("Opaque:Case-Sensitive")
        registration.sync()
        registration.sync()
        assertEquals(1, requests)
        for (id in listOf("a", "b")) {
            val wire = links.getValue(id)
            assertEquals(listOf("push.register"), wire.calls)
            val body = wire.payloads.single()
            assertEquals("android", body.string("platform"))
            assertEquals("Opaque:Case-Sensitive", body.string("deviceToken"))
            assertEquals("production", body.string("environment"))
            assertEquals("dev.dsh.whale", body.string("bundle"))
            assertEquals("ticket", body.string("relayToken"))
            assertEquals(FcmRegistration.REGISTERED, registration.registrations.value[id])
        }
        assertTrue(links.getValue("old").calls.isEmpty())
        assertTrue(links.getValue("offline").calls.isEmpty())
        assertEquals(FcmRegistration.UNSUPPORTED, registration.registrations.value["old"])
        registration.invalidate("b")
        registration.sync()
        assertEquals(1, links.getValue("a").calls.size)
        assertEquals(2, links.getValue("b").calls.size)
        registration.onToken("rotated")
        registration.sync()
        assertEquals("rotated", links.getValue("a").payloads.last().string("deviceToken"))
        assertEquals("rotated", links.getValue("b").payloads.last().string("deviceToken"))
    }

    @Test fun `a failed account ticket cannot downgrade registration and a switch discards stale work`() = runTest {
        val wire = PrefTransport(setOf(ProtocolV1.Capability.PUSH_FCM))
        var selected = "a"
        var attempt = 0
        val registration = FcmPushRegistrar(FcmAvailability.REQUESTING, "dev.dsh.whale", backgroundScope, EventLog(),
            { listOf(paired(selected)) }, { selected }, { wire }, {
                when (++attempt) {
                    1 -> throw java.io.IOException("offline")
                    2 -> { selected = "b"; "outdated" }
                    else -> null // signed out, direct push is still permitted
                }
            })
        registration.onToken("sample")
        registration.sync()
        assertEquals(FcmRegistration.FAILED, registration.registrations.value["a"])
        registration.sync()
        assertTrue(wire.calls.isEmpty())
        registration.sync()
        assertEquals(listOf("push.register"), wire.calls)
        assertFalse(wire.payloads.single().containsKey("relayToken"))
    }

    @Test
    fun `per host push prefs sync only to capable live hosts without registering push tokens`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val dummyClient = BridgeClient(
            originProvider = { "wss://active.example.com" },
            tokenProvider = { null }, log = EventLog(), scope = scope,
        )
        val registrar = HostPreferenceSync(context, dummyClient, scope, EventLog())
        val prefsCap = PushPreferencesWire.CAPABILITY
        val mainT = PrefTransport(setOf(prefsCap))
        val h1 = PrefTransport(setOf(prefsCap, ProtocolV1.Capability.USAGE))
        val h2NoPrefs = PrefTransport(setOf(ProtocolV1.Capability.USAGE))
        val h3Offline = PrefTransport(setOf(prefsCap), live = false)
        val hostA = PairedHost("A", "A", "wss://a", deviceId = "dA", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        val host1 = PairedHost("1", "One", "wss://one", deviceId = "d1", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        val host2 = PairedHost("2", "Two", "wss://two", deviceId = "d2", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        val host3 = PairedHost("3", "Three", "wss://three", deviceId = "d3", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        val map = mapOf("1" to h1, "2" to h2NoPrefs, "3" to h3Offline)
        registrar.configureMultiHost(
            hosts = { listOf(hostA, host1, host2, host3) },
            activeHostId = { "A" },
            mainTransport = { mainT },
            poolTransport = { id -> map[id] },
        )
        registrar.setPreferences(HostPushPreferences(tier = PushPreferenceTier.DECISIONS))
        registrar.syncAllPairedHostsNow()

        assertTrue(mainT.calls.contains(PushPreferencesWire.METHOD))
        assertTrue(h1.calls.contains(PushPreferencesWire.METHOD))
        assertFalse(h2NoPrefs.calls.contains(PushPreferencesWire.METHOD))
        assertFalse(h3Offline.calls.contains(PushPreferencesWire.METHOD))
        assertEquals(PreferenceStatus.SYNCED, registrar.hostStates.value["1"])
        assertEquals(PreferenceStatus.UNSUPPORTED, registrar.hostStates.value["2"])
        assertEquals(PreferenceStatus.OFFLINE, registrar.hostStates.value["3"])
        assertTrue((mainT.calls + h1.calls).all { it == PushPreferencesWire.METHOD })
        scope.cancel()
    }
}
