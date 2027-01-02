package dev.dsh.whale

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.NetworkEnvironmentKind
import dev.dsh.whale.core.NetworkGenerationMonitor
import dev.dsh.whale.core.NsdDiscovery
import dev.dsh.whale.core.RelaySuffixes
import dev.dsh.whale.core.StandaloneGroupInspection
import dev.dsh.whale.core.StandaloneOrigin
import dev.dsh.whale.core.StandaloneRelayBinding
import dev.dsh.whale.core.StandaloneSessionState
import dev.dsh.whale.core.inspectStandaloneGroup
import dev.dsh.whale.core.standaloneCandidates
import dev.dsh.whale.core.RouteSelection
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.isLoopbackHost
import dev.dsh.whale.core.stringOrNull
import dev.dsh.whale.platform.FcmAvailability
import dev.dsh.whale.platform.FcmBackend
import dev.dsh.whale.platform.NotificationController
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceIdentity
import dev.dsh.whale.update.ApkUpdateInstaller
import dev.dsh.whale.update.GitHubReleaseSource
import dev.dsh.whale.update.SharedPreferencesUpdatePreferences
import dev.dsh.whale.update.UpdateController
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

class CoreContainer(context: Context, allowLoopbackCandidatesForTesting: Boolean = false) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val log = EventLog()
    val credentials = CredentialStore(appContext)
    val identity = DeviceIdentity()
    val notifications = NotificationController(appContext)
    val widgetSnapshots = dev.dsh.whale.platform.WidgetSnapshotStore(appContext)
    val updates = UpdateController(
        scope = scope,
        source = GitHubReleaseSource(),
        installer = ApkUpdateInstaller(appContext),
        currentVersionName = BuildConfig.VERSION_NAME,
        currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
        prefs = SharedPreferencesUpdatePreferences(appContext),
    )

    var origin: String
        get() = preferences.getString(KEY_ORIGIN, DEFAULT_ORIGIN) ?: DEFAULT_ORIGIN
        set(value) { preferences.edit().putString(KEY_ORIGIN, BridgeClient.normalizeOrigin(value)).apply() }

    val directOrigins: List<String>
        get() = preferences.getString(KEY_DIRECT_ORIGINS, null)?.let { raw ->
            runCatching { WireJson.parseToJsonElement(raw).arrayOrNull?.mapNotNull { it.stringOrNull } }.getOrNull()
        } ?: emptyList()

    val relayOrigin: String?
        get() = preferences.getString(KEY_RELAY_ORIGIN, null)?.takeIf { it.isNotBlank() }

    var customStunServersRaw: String
        get() = preferences.getString(KEY_CUSTOM_STUN_SERVERS, "") ?: ""
        set(value) { preferences.edit().putString(KEY_CUSTOM_STUN_SERVERS, value.trim()).apply() }

    fun customStunServers(): List<dev.dsh.whale.core.StunEndpoint> =
        dev.dsh.whale.core.parseCustomStunServers(customStunServersRaw)

    fun isLowPowerMode(): Boolean = runCatching {
        (appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isPowerSaveMode == true
    }.getOrDefault(false)

    fun updatePairingRoutes(
        direct: List<String>,
        relay: String?,
        standalone: StandaloneRelayBinding? = null,
        lanOrigin: String? = null,
    ) {
        if (standalone != null) {
            applyStandaloneRoute(standalone, lanOrigin ?: direct.firstOrNull())
            return
        }
        val normalizedDirect = direct.mapNotNull { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrNull()
        }.distinct()
        val normalizedRelay = relay?.let { runCatching { BridgeClient.normalizeOrigin(it) }.getOrNull() }
        preferences.edit()
            .putString(KEY_DIRECT_ORIGINS, JsonArray(normalizedDirect.map { JsonPrimitive(it) }).toString())
            .apply { if (normalizedRelay != null) putString(KEY_RELAY_ORIGIN, normalizedRelay) else remove(KEY_RELAY_ORIGIN) }
            .apply {
                remove(KEY_STANDALONE_PROVIDER)
                remove(KEY_STANDALONE_PUBLIC_ORIGIN)
                remove(KEY_STANDALONE_ROUTE_ID)
                remove(KEY_STANDALONE_RELAY_PIN)
            }
            .apply()
    }

    val standaloneState: StandaloneSessionState
        get() {
            val p = preferences.getString(KEY_STANDALONE_PROVIDER, null)
            val o = preferences.getString(KEY_STANDALONE_PUBLIC_ORIGIN, null)
            val r = preferences.getString(KEY_STANDALONE_ROUTE_ID, null)
            val pin = preferences.getString(KEY_STANDALONE_RELAY_PIN, null)
            return when (val group = inspectStandaloneGroup(p, o, r, pin, relayOrigin = o)) {
                is StandaloneGroupInspection.Absent -> StandaloneSessionState.Disabled
                is StandaloneGroupInspection.Valid -> StandaloneSessionState.Active(
                    group.binding,
                    directOrigins.mapNotNull(StandaloneOrigin::normalizeLanHint).firstOrNull(),
                )
                is StandaloneGroupInspection.Invalid -> StandaloneSessionState.Blocked(group.failure)
            }
        }

    fun applyStandaloneRoute(binding: StandaloneRelayBinding, lanOrigin: String?) {
        val checked = binding.validated()
        writeStandalonePreferences(preferences, checked, lanOrigin)
        origin = checked.publicOrigin
    }

    private fun activeStandaloneCredential(): dev.dsh.whale.security.DeviceCredential? {
        val state = standaloneState as? StandaloneSessionState.Active ?: return null
        return runCatching {
            credentials.load(
                relayProvider = state.binding.relayProvider,
                publicOrigin = state.binding.publicOrigin,
                routeId = state.binding.routeId,
            )
        }.getOrNull()
    }

    @Synchronized
    fun snapshotRoutes(): RouteSnapshot {
        val p = preferences.getString(KEY_STANDALONE_PROVIDER, null)
        val o = preferences.getString(KEY_STANDALONE_PUBLIC_ORIGIN, null)
        val r = preferences.getString(KEY_STANDALONE_ROUTE_ID, null)
        val pin = preferences.getString(KEY_STANDALONE_RELAY_PIN, null)
        val raw = if (p == null && o == null && r == null && pin == null) null else listOf(p, o, r, pin)
        return RouteSnapshot(origin, directOrigins, relayOrigin, raw)
    }

    @Synchronized
    fun restoreRoutes(snapshot: RouteSnapshot) {
        val restoredOrigin = runCatching { BridgeClient.normalizeOrigin(snapshot.origin) }.getOrDefault(snapshot.origin)
        val restoredDirect = snapshot.directOrigins.map { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrDefault(raw)
        }.distinct()
        val restoredRelay = snapshot.relayOrigin?.let { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrDefault(raw)
        }
        val raw = snapshot.rawStandalone
        preferences.edit()
            .putString(KEY_ORIGIN, restoredOrigin)
            .putString(KEY_DIRECT_ORIGINS, JsonArray(restoredDirect.map { JsonPrimitive(it) }).toString())
            .apply {
                if (restoredRelay != null) putString(KEY_RELAY_ORIGIN, restoredRelay)
                else remove(KEY_RELAY_ORIGIN)
            }
            .apply {
                if (raw != null && raw.size == 4) {
                    putOrRemove(KEY_STANDALONE_PROVIDER, raw[0])
                    putOrRemove(KEY_STANDALONE_PUBLIC_ORIGIN, raw[1])
                    putOrRemove(KEY_STANDALONE_ROUTE_ID, raw[2])
                    putOrRemove(KEY_STANDALONE_RELAY_PIN, raw[3])
                } else {
                    remove(KEY_STANDALONE_PROVIDER)
                    remove(KEY_STANDALONE_PUBLIC_ORIGIN)
                    remove(KEY_STANDALONE_ROUTE_ID)
                    remove(KEY_STANDALONE_RELAY_PIN)
                }
            }
            .apply()
    }

    fun setExplicitRoute(target: String) {
        val normalized = BridgeClient.normalizeOrigin(target)
        val candidate = dev.dsh.whale.core.RouteCandidate.legacyAuto(normalized)
        val existingDirect = directOrigins
        val existingRelay = relayOrigin
        if (normalized == existingRelay || candidate?.candidateType == dev.dsh.whale.core.CandidateType.RELAY) {
            updatePairingRoutes(existingDirect.filter { it != normalized }, normalized)
        } else if (normalized in existingDirect) {
            updatePairingRoutes(existingDirect, existingRelay)
        } else {
            updatePairingRoutes(listOf(normalized), existingRelay)
        }
        origin = normalized
    }

    val networkMonitor: NetworkGenerationMonitor = NetworkGenerationMonitor(
        context = appContext,
        scope = scope,
        onGenerationChanged = { generation, snapshot ->
            bridge.notifyNetworkGeneration(generation, available = snapshot.kind != NetworkEnvironmentKind.NONE)
            nsdDiscovery.updateNetworkContext(generation, snapshot.networkContextKey)
        },
    )

    val nsdDiscovery = NsdDiscovery(
        context = appContext,
        scope = scope,
        networkGenerationProvider = { networkMonitor.generation },
        onDiagnostic = { code -> log.write("LINK", "nsd: $code") },
        onUpdate = { discovered ->
            val pinnedId = runCatching { credentials.load()?.hostIdentity }.getOrNull()
            val currentGen = networkMonitor.generation
            val nowMs = System.currentTimeMillis()
            val allowed = discovered.filter { item ->
                val txtId = item.txtHint.hostIdentityHint
                item.networkGeneration == currentGen &&
                    (item.candidate.expiresAt == null || item.candidate.expiresAt > nowMs) &&
                    pinnedId != null && txtId == pinnedId
            }.map { item -> item.candidate.copy(hostIdentity = pinnedId) }
            bridge.updateDiscoveredCandidates(allowed)
        },
    )

    private val connectivityLock = Any()
    private var connectivityServicesStarted = false
    private var discoveryForeground = true

    @Volatile var officialRouteAllowed: () -> Boolean = { true }
    val fcmState = FcmBackend.initialState(appContext)
    val bridge: BridgeClient = BridgeClient(
        allowLoopbackCandidates = allowLoopbackCandidatesForTesting,
        fcmEnabled = fcmState == FcmAvailability.REQUESTING,
        edgeContext = appContext,
        officialRouteAllowed = { officialRouteAllowed() },
        originProvider = { origin },
        tokenProvider = {
            if (standaloneState is StandaloneSessionState.Disabled) credentials.load()?.deviceToken
            else activeStandaloneCredential()?.deviceToken
        },
        log = log,
        scope = scope,
        candidateProvider = {
            when (val st = standaloneState) {
                is StandaloneSessionState.Active -> standaloneCandidates(st.binding, st.lanOrigin)
                is StandaloneSessionState.Blocked -> emptyList()
                StandaloneSessionState.Disabled -> RouteSelection.legacyCandidates(
                    directOrigins = directOrigins,
                    relayOrigin = relayOrigin,
                    fallbackOrigin = origin,
                )
            }
        },
        credentialProvider = {
            if (standaloneState is StandaloneSessionState.Disabled) credentials.load() else activeStandaloneCredential()
        },
        deviceIdentityProvider = { identity },
        secureStore = credentials,
        networkGenerationProvider = { networkMonitor.generation },
        networkContextKeyProvider = {
            networkMonitor.currentSnapshot?.networkContextKey ?: "network-context-pending"
        },
        lanContextAvailableProvider = { networkMonitor.currentSnapshot?.lanContextAvailable ?: true },
        rendezvousBaseUrlProvider = {
            if (standaloneState is StandaloneSessionState.Disabled) trustedRendezvousBaseUrl() else null
        },
        standaloneProvider = { standaloneState },
        routeRacer = dev.dsh.whale.core.RouteRacer(
            maxInFlight = 4,
            staggerMs = 100L,
            tierGraceMs = 400L,
            attemptTimeoutMs = 5_000L,
        ),
        relayFallbackAfterMillis = 400L,
        upgradeInitialDelayMillis = 250L,
        upgradeRetryDelayMillis = 5_000L,
        customStunServersProvider = { customStunServers() },
        lowPowerModeProvider = { isLowPowerMode() },
    )

    fun startConnectivityServices() {
        synchronized(connectivityLock) {
            if (!connectivityServicesStarted) {
                connectivityServicesStarted = true
                runCatching { networkMonitor.start() }
            }
            if (discoveryForeground) applyNsdForegroundLocked(true)
        }
    }

    fun setDiscoveryForeground(foreground: Boolean) {
        synchronized(connectivityLock) {
            discoveryForeground = foreground
            if (connectivityServicesStarted) applyNsdForegroundLocked(foreground)
        }
    }

    private fun applyNsdForegroundLocked(foreground: Boolean) {
        if (foreground) {
            runCatching {
                if (networkMonitor.currentSnapshot != null) {
                    nsdDiscovery.updateNetworkContext(
                        networkMonitor.generation,
                        networkMonitor.currentSnapshot?.networkContextKey ?: "initial",
                    )
                }
                nsdDiscovery.start()
            }
        } else {
            runCatching { nsdDiscovery.stop() }
            bridge.updateDiscoveredCandidates(emptyList())
        }
    }

    private fun trustedRendezvousBaseUrl(): String? {
        val explicitRelay = relayOrigin?.let { runCatching { BridgeClient.normalizeOrigin(it) }.getOrNull() }
        val originAsOfficialRelay = origin.takeIf { raw ->
            val host = runCatching { URI.create(BridgeClient.normalizeOrigin(raw)).host }.getOrNull()
            host != null && RelaySuffixes.isOfficialRelayHost(host)
        }
        for (candidate in listOfNotNull(explicitRelay, originAsOfficialRelay)) {
            val uri = runCatching { URI.create(candidate) }.getOrNull() ?: continue
            val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: continue
            val scheme = when (uri.scheme?.lowercase()) {
                "wss" -> "https"
                "ws" -> if (isLoopbackHost(host)) "http" else continue
                else -> continue
            }
            val port = uri.port
            if (port == 0 || port < -1 || port > 65535) continue
            val authorityHost = if (host.contains(':')) "[$host]" else host
            val authority = if (port > 0) "$authorityHost:$port" else authorityHost
            return "$scheme://$authority"
        }
        return null
    }

    val images = dev.dsh.whale.platform.RemoteImageStore(bridge, scope)
    val pushSync = dev.dsh.whale.platform.HostPreferenceSync(appContext, bridge, scope, log)
    val notificationCoordinator = dev.dsh.whale.platform.NotificationCoordinator(bridge, notifications, scope, pushSync)
    val shareDrafts = dev.dsh.whale.platform.ShareDraftStore(appContext)
    val shortcuts = dev.dsh.whale.platform.ShortcutController(appContext)

    companion object {
        const val DEFAULT_ORIGIN = "wss://8957f5eb13560cdc.dsh-market.com"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_DIRECT_ORIGINS = "directOrigins"
        private const val KEY_RELAY_ORIGIN = "relayOrigin"
        private const val KEY_CUSTOM_STUN_SERVERS = "customStunServers"
        internal const val KEY_STANDALONE_PROVIDER = "standaloneRelayProvider"
        internal const val KEY_STANDALONE_PUBLIC_ORIGIN = "standalonePublicOrigin"
        internal const val KEY_STANDALONE_ROUTE_ID = "standaloneRouteId"
        internal const val KEY_STANDALONE_RELAY_PIN = "standaloneRelayPin"

        internal fun writeStandalonePreferences(
            prefs: SharedPreferences,
            binding: StandaloneRelayBinding?,
            lanOrigin: String?,
        ) {
            val editor = prefs.edit()
            if (binding != null) {
                val checked = binding.validated()
                val cleanLan = StandaloneOrigin.normalizeLanHint(lanOrigin)
                editor.putString(KEY_STANDALONE_PROVIDER, checked.relayProvider)
                    .putString(KEY_STANDALONE_PUBLIC_ORIGIN, checked.publicOrigin)
                    .putString(KEY_STANDALONE_ROUTE_ID, checked.routeId)
                    .putString(KEY_ORIGIN, checked.publicOrigin)
                    .putString(KEY_RELAY_ORIGIN, checked.publicOrigin)
                    .putString(
                        KEY_DIRECT_ORIGINS,
                        JsonArray(listOfNotNull(cleanLan).map { JsonPrimitive(it) }).toString(),
                    )
                if (checked.relayPin != null) editor.putString(KEY_STANDALONE_RELAY_PIN, checked.relayPin)
                else editor.remove(KEY_STANDALONE_RELAY_PIN)
            } else {
                editor.remove(KEY_STANDALONE_PROVIDER)
                    .remove(KEY_STANDALONE_PUBLIC_ORIGIN)
                    .remove(KEY_STANDALONE_ROUTE_ID)
                    .remove(KEY_STANDALONE_RELAY_PIN)
            }
            editor.apply()
        }

        private fun SharedPreferences.Editor.putOrRemove(key: String, value: String?): SharedPreferences.Editor =
            if (value != null) putString(key, value) else remove(key)
    }
}

class WhaleApplication : Application() {
    lateinit var core: CoreContainer
        private set
    lateinit var services: AndroidServices
        private set
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        core = CoreContainer(this)
        core.startConnectivityServices()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                core.updates.onActivityResumed()
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities += 1
                if (startedActivities == 1) {
                    core.setDiscoveryForeground(true)
                    core.notificationCoordinator.setAppForeground(true)
                    core.updates.onAppForeground()
                }
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) {
                    core.setDiscoveryForeground(false)
                    core.notificationCoordinator.setAppForeground(false)
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        services = AndroidServices(this, core)
        services.start()
    }
}
