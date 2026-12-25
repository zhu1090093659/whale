package dev.dsh.whale

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.content.Context
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.RouteSelection
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.stringOrNull
import dev.dsh.whale.update.ApkUpdateInstaller
import dev.dsh.whale.update.GitHubReleaseSource
import dev.dsh.whale.update.SharedPreferencesUpdatePreferences
import dev.dsh.whale.update.UpdateController
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import dev.dsh.whale.platform.NotificationController
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class CoreContainer(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val log = EventLog()
    val credentials = CredentialStore(appContext)
    val identity = DeviceIdentity()
    val notifications = NotificationController(appContext)
    val widgetSnapshots = dev.dsh.whale.platform.WidgetSnapshotStore(appContext)
    val fcmTokens = dev.dsh.whale.platform.FcmTokenStore(appContext)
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

    fun updatePairingRoutes(direct: List<String>, relay: String?) {
        val normalizedDirect = direct.mapNotNull { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrNull()
        }.distinct()
        val normalizedRelay = relay?.let { runCatching { BridgeClient.normalizeOrigin(it) }.getOrNull() }
        preferences.edit()
            .putString(KEY_DIRECT_ORIGINS, JsonArray(normalizedDirect.map { JsonPrimitive(it) }).toString())
            .apply { if (normalizedRelay != null) putString(KEY_RELAY_ORIGIN, normalizedRelay) else remove(KEY_RELAY_ORIGIN) }
            .apply()
    }

    fun updateRelayRoute(relay: String) {
        val normalized = runCatching { BridgeClient.normalizeOrigin(relay) }.getOrNull() ?: return
        preferences.edit().putString(KEY_RELAY_ORIGIN, normalized).apply()
    }

    @Synchronized
    fun snapshotRoutes(): RouteSnapshot = RouteSnapshot(
        origin = origin,
        directOrigins = directOrigins,
        relayOrigin = relayOrigin,
    )

    @Synchronized
    fun restoreRoutes(snapshot: RouteSnapshot) {
        val restoredOrigin = runCatching { BridgeClient.normalizeOrigin(snapshot.origin) }.getOrDefault(snapshot.origin)
        val restoredDirect = snapshot.directOrigins.map { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrDefault(raw)
        }.distinct()
        val restoredRelay = snapshot.relayOrigin?.let { raw ->
            runCatching { BridgeClient.normalizeOrigin(raw) }.getOrDefault(raw)
        }
        preferences.edit()
            .putString(KEY_ORIGIN, restoredOrigin)
            .putString(KEY_DIRECT_ORIGINS, JsonArray(restoredDirect.map { JsonPrimitive(it) }).toString())
            .apply {
                if (restoredRelay != null) putString(KEY_RELAY_ORIGIN, restoredRelay)
                else remove(KEY_RELAY_ORIGIN)
            }
            .apply()
    }

    fun setExplicitRoute(target: String) {
        val normalized = BridgeClient.normalizeOrigin(target)
        val candidate = dev.dsh.whale.core.RouteCandidate.legacyAuto(normalized)
        val existingDirect = directOrigins
        val existingRelay = relayOrigin
        if (candidate?.candidateType == dev.dsh.whale.core.CandidateType.RELAY) {
            updatePairingRoutes(existingDirect.filter { it != normalized }, normalized)
        } else if (normalized in existingDirect) {
            updatePairingRoutes(existingDirect, existingRelay)
        } else {
            updatePairingRoutes(listOf(normalized), existingRelay?.takeIf { it != normalized })
        }
        origin = normalized
    }

    val bridge = BridgeClient(
        originProvider = { origin },
        tokenProvider = { credentials.load()?.deviceToken },
        log = log,
        scope = scope,
        candidateProvider = {
            RouteSelection.legacyCandidates(
                directOrigins = directOrigins,
                relayOrigin = relayOrigin,
                fallbackOrigin = origin,
            )
        },
    )
    val images = dev.dsh.whale.platform.RemoteImageStore(bridge, scope)
    val notificationCoordinator = dev.dsh.whale.platform.NotificationCoordinator(bridge, notifications, scope)
    val shareDrafts = dev.dsh.whale.platform.ShareDraftStore(appContext)
    val shortcuts = dev.dsh.whale.platform.ShortcutController(appContext)
    val fcmPush = dev.dsh.whale.platform.FcmPushRegistrar(appContext, bridge, scope, log, fcmTokens)

    companion object {
        const val DEFAULT_ORIGIN = "wss://8957f5eb13560cdc.dsh-market.com"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_DIRECT_ORIGINS = "directOrigins"
        private const val KEY_RELAY_ORIGIN = "relayOrigin"
    }
}

class WhaleApplication : Application() {
    lateinit var core: CoreContainer
        private set
    lateinit var services: AndroidServices
        private set
    private var foregroundActivity: Activity? = null
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        core = CoreContainer(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                foregroundActivity = activity
                core.updates.onActivityResumed()
            }
            override fun onActivityPaused(activity: Activity) { if (foregroundActivity === activity) foregroundActivity = null }
            override fun onActivityDestroyed(activity: Activity) { if (foregroundActivity === activity) foregroundActivity = null }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities += 1
                if (startedActivities == 1) {
                    core.notificationCoordinator.setAppForeground(true)
                    core.updates.onAppForeground()
                }
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) core.notificationCoordinator.setAppForeground(false)
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        services = AndroidServices(this, core) { foregroundActivity }
        services.start()
        core.fcmPush.start()
    }
}
