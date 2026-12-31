package dev.dsh.whale

import android.content.Context
import android.net.Uri
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AccountApiException
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AndroidKeystoreCipher
import dev.dsh.whale.account.BridgeCredentialBinder
import dev.dsh.whale.account.EncryptedHostSecretVault
import dev.dsh.whale.account.EncryptedVaultKeyStore
import dev.dsh.whale.account.HostLedger
import dev.dsh.whale.account.HostMatch
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.PairingEntry
import dev.dsh.whale.account.PairingHandshakeVault
import dev.dsh.whale.account.PairingVault
import dev.dsh.whale.account.PairingVaultTransport
import dev.dsh.whale.account.PrefsPairingDeletionStore
import dev.dsh.whale.account.PrefsPairingOriginStore
import dev.dsh.whale.account.PrefsServiceAddressVault
import dev.dsh.whale.account.PushEnvironment
import dev.dsh.whale.account.ServiceAddressStore
import dev.dsh.whale.account.SharedPreferencesKeyValuePrefs
import dev.dsh.whale.account.VaultBridge
import dev.dsh.whale.cache.FileBoardLaunchCache
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.PairingService
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.RouteSelection
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.host.BridgeClientPoolLink
import dev.dsh.whale.host.HostDeepLinks
import dev.dsh.whale.host.HostPoolLink
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.HostRuntimeRegistry
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.SquadsStore
import dev.dsh.whale.platform.FcmPushRegistrar
import dev.dsh.whale.platform.LiveSessionService
import dev.dsh.whale.platform.NotificationController
import dev.dsh.whale.platform.PreferenceStatus
import dev.dsh.whale.platform.ShortcutSession
import dev.dsh.whale.platform.WidgetSession
import dev.dsh.whale.platform.WidgetSnapshot
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.wire.CredentialStoreVault
import dev.dsh.whale.team.KeystoreTeamHubCredentialVault
import dev.dsh.whale.team.TeamHubAccount
import dev.dsh.whale.team.TeamHubAccountState
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamPushRegistration
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AndroidServices(
    context: Context,
    val core: CoreContainer,
) {
    private val appContext = context.applicationContext
    private val prefs = SharedPreferencesKeyValuePrefs(appContext.getSharedPreferences("whale.domain.v1", Context.MODE_PRIVATE))
    private val cipher = AndroidKeystoreCipher()

    private var hostStoreOrigin: String = core.origin
    @Volatile private var hostStores = createHostStores()
    val board: BoardStore get() = hostStores.board
    val squads: SquadsStore get() = hostStores.squads
    val session: SessionStore get() = hostStores.session
    val agents: AgentDirectoryStore get() = hostStores.agents
    val hostRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val hostJobs = mutableListOf<Job>()

    val serviceAddresses = ServiceAddressStore(PrefsServiceAddressVault(prefs), core.log)
    val account = AccountStore(
        initialApi = runCatching { AccountAPI(serviceAddresses.accountService) }.getOrNull(),
        vault = AccountStore.defaultVault(appContext),
        log = core.log,
    )
    val hosts = HostLedger(prefs, EncryptedHostSecretVault(prefs, cipher), PrefsPairingOriginStore(prefs))

    val fcmPush = FcmPushRegistrar(
        core.fcmState, appContext.packageName, core.scope, core.log,
        hosts = { hosts.hosts }, activeId = { hosts.activeId }, transportFor = ::transportForHost,
        relayTicket = { token ->
            if (account.isSignedIn) account.fcmRelayToken(token, appContext.packageName, core.identity.publicKeySPKI())
            else null
        },
    )

    /** Coordinates non-active foreground pool links, multi-host overview, and hostTag mapping. */
    val hostRuntime: HostRuntimeRegistry = HostRuntimeRegistry(
        ledger = hosts,
        scope = core.scope,
        activeTransportProvider = { BridgeClientOpsTransport(core.bridge) },
        poolLinkFactory = { host ->
            BridgeClientPoolLink(createPoolBridgeClient(host), tokenStamp(hosts.token(host.id)))
        },
        initialActiveState = { hostStores.session.state.value },
        credentialStampFor = { id -> tokenStamp(hosts.token(id)) },
        onPoolHostLive = { id ->
            core.pushSync.syncAllPairedHostsSoon()
            fcmPush.invalidate(id)
        },
        onPoolEvent = { hostId, signal -> handlePoolNotificationEvent(hostId, signal) },
    )
    private val poolQuestionNotificationIds = mutableMapOf<String, MutableSet<String>>()
    private val credentialBinder = BridgeCredentialBinder(core.credentials) { core.identity.kind.wireName }
    private val legacyCredentials = PairingHandshakeVault()
    private val legacyOrigins = PrefsPairingOriginStore(prefs)

    val pairingVault = PairingVault(
        transport = DynamicAccountVaultTransport(account),
        keys = EncryptedVaultKeyStore(prefs, cipher),
        credentials = legacyCredentials,
        origins = legacyOrigins,
        deletions = PrefsPairingDeletionStore(prefs),
        accountScope = { account.user?.id },
    )
    val vaultBridge = VaultBridge(pairingVault, core.log)

    val teamAccount = TeamHubAccount(
        baseUrl = serviceAddresses.teamHub,
        vault = KeystoreTeamHubCredentialVault(prefs, cipher),
        log = core.log,
        scope = core.scope,
    )
    val team = TeamHubStore(teamAccount, core.log)
    @Volatile private var started = false
    private var lastWidgetSnapshot: WidgetSnapshot? = null
    private var liveServiceKey = ""
    private var liveServiceStartedAt = 0L
    private var lastAccountRefreshToken = ""

    private fun currentTrustedHostIdentity(): String? =
        core.bridge.activeHostIdentity.value ?: runCatching { core.credentials.load()?.hostIdentity }.getOrNull()

    private fun hostStoreCacheKey(storeOrigin: String): String {
        val hostIdentity = currentTrustedHostIdentity()
        if (!hostIdentity.isNullOrBlank()) return "host:$hostIdentity"
        return runCatching { BridgeClient.normalizeOrigin(storeOrigin) }.getOrDefault(storeOrigin)
    }

    private fun createHostStores(storeOrigin: String = hostStoreOrigin): HostStores {
        val storeCacheKey = hostStoreCacheKey(storeOrigin)
        val sessionStore = SessionStore.create(
            appContext, core.bridge, core.scope, core.log,
            storageNamespace = hostStorageKey(storeCacheKey),
        )
        return HostStores(
            board = BoardStore(core.bridge, core.log, core.scope, cache = FileBoardLaunchCache(appContext) { storeCacheKey }),
            squads = SquadsStore(core.bridge, core.log, core.scope),
            session = sessionStore,
            agents = AgentDirectoryStore(core.bridge, core.log) { id -> sessionStore.open(id) },
        )
    }

    private fun createPoolBridgeClient(host: PairedHost): BridgeClient {
        val normalizedOrigin = BridgeClient.normalizeOrigin(host.origin)
        val relay = host.relayOrigin?.let { raw -> runCatching { BridgeClient.normalizeOrigin(raw) }.getOrNull() }
        return BridgeClient(
            originProvider = { normalizedOrigin },
            edgeContext = appContext,
            fcmEnabled = fcmPush.enabled,
            officialRouteAllowed = { hosts.officialRouteAllowed(host.id) },
            tokenProvider = { hosts.token(host.id) },
            log = core.log,
            scope = core.scope,
            candidateProvider = {
                RouteSelection.legacyCandidates(
                    directOrigins = listOf(normalizedOrigin),
                    relayOrigin = relay,
                    fallbackOrigin = normalizedOrigin,
                )
            },
            credentialProvider = {
                hosts.token(host.id)?.let { currentToken ->
                    DeviceCredential(
                        deviceToken = currentToken,
                        deviceId = host.deviceId.ifEmpty { "unknown" },
                        signerKind = core.identity.kind.wireName,
                        origin = normalizedOrigin,
                    )
                }
            },
            deviceIdentityProvider = { core.identity },
            secureStore = core.credentials,
            networkGenerationProvider = { core.networkMonitor.generation },
            networkContextKeyProvider = {
                core.networkMonitor.currentSnapshot?.networkContextKey ?: "network-context-pending"
            },
            lanContextAvailableProvider = { core.networkMonitor.currentSnapshot?.lanContextAvailable ?: true },
            discoveredCandidatesProvider = null,
            rendezvousBaseUrlProvider = { poolRendezvousBaseUrl(relay) },
            routeRacer = dev.dsh.whale.core.RouteRacer(
                maxInFlight = 4,
                staggerMs = 100L,
                tierGraceMs = 400L,
                attemptTimeoutMs = 5_000L,
            ),
            relayFallbackAfterMillis = 400L,
            upgradeInitialDelayMillis = 250L,
            upgradeRetryDelayMillis = 5_000L,
            customStunServersProvider = { core.customStunServers() },
            lowPowerModeProvider = { core.isLowPowerMode() },
        )
    }

    private fun poolRendezvousBaseUrl(relay: String?): String? {
        val uri = relay?.let { runCatching { URI.create(it) }.getOrNull() } ?: return null
        val scheme = when (uri.scheme?.lowercase()) {
            "wss" -> "https"
            "ws" -> "http"
            "https" -> "https"
            else -> return null
        }
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://${uri.host}$port"
    }

    private fun tokenStamp(token: String?): String {
        if (token.isNullOrEmpty()) return ""
        return java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(16)
    }

    private fun hostStorageKey(storeCacheKey: String): String {
        return java.security.MessageDigest.getInstance("SHA-256").digest(storeCacheKey.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(20)
    }

    private fun startHostStores() {
        val current = hostStores
        current.session.adoptStoredCredential(CredentialStoreVault(core.credentials))
        current.session.start()
        current.agents.start(core.scope, core.bridge.link)
        hostJobs += core.scope.launch {
            current.board.hydrateFromCache()
        }
        hostJobs += core.scope.launch { current.squads.refresh() }
        hostJobs += core.scope.launch {
            current.session.hydrateRosterFromCache()
            current.session.refreshSessions()
        }
    }

    @Synchronized
    private fun rebuildHostStores(origin: String) {
        val normalized = BridgeClient.normalizeOrigin(origin)
        stopHostStores()
        core.setExplicitRoute(normalized)
        startNewHostStores(normalized)
    }

    private fun stopHostStores() {
        core.bridge.stop()
        hostJobs.forEach { it.cancel() }
        hostJobs.clear()
        hostStores.session.stop()
        hostStores.board.stop()
        hostStores.agents.stop()
        hostStores.squads.stop()
        LiveSessionService.stop(appContext)
        liveServiceKey = ""
    }

    private fun startNewHostStores(storeOrigin: String) {
        hostStoreOrigin = storeOrigin
        hostStores = createHostStores(storeOrigin)
        hostRevision.value += 1
        lastWidgetSnapshot = null
        liveServiceKey = ""
        startHostStores()
        if (started) hostRuntime.updateActiveSessionState(hostStores.session.state.value)
    }

    @Synchronized
    fun snapshotForPairing(): PairingHostSnapshot = PairingHostSnapshot(
        routes = core.snapshotRoutes(),
        credential = core.credentials.load(),
        storeOrigin = hostStoreOrigin,
        selectedSessionId = hostStores.session.state.value.selectedSessionId,
        activeHostId = hosts.active?.id,
        ledgerHostIds = hosts.hosts.map { it.id }.toSet(),
    )

    @Synchronized
    fun beginPairingRoute(parsed: BootstrapToken) {
        val targetOrigin = parsed.origin?.let { BridgeClient.normalizeOrigin(it) }
        val updateRoutes = parsed.candidates.isNotEmpty() || parsed.relayOrigin != null || targetOrigin != null
        val nextDirect = if (updateRoutes) parsed.directOrigins else core.directOrigins
        val nextRelay = if (updateRoutes) parsed.relayOrigin else core.relayOrigin
        val nextOrigin = targetOrigin ?: core.origin
        val routesChanged = nextOrigin != core.origin || nextDirect != core.directOrigins || nextRelay != core.relayOrigin
        if (routesChanged) {
            stopHostStores()
            if (updateRoutes) core.updatePairingRoutes(nextDirect, nextRelay)
            if (targetOrigin != null) core.origin = targetOrigin
            core.credentials.clear()
            startNewHostStores(core.origin)
            // PairingAttempt installed the bootstrap secret. This is the explicit, unpaired dial.
            core.bridge.start()
        } else {
            core.credentials.clear()
            // Even a live anonymous LAN socket must re-dial with the bootstrap AEAD secret.
            // restart() publishes Closed synchronously; awaitLive cannot read the pre-clear Live socket.
            core.bridge.restart()
        }
    }

    @Synchronized
    fun restorePairingSnapshot(snapshot: PairingHostSnapshot) {
        stopHostStores()
        core.restoreRoutes(snapshot.routes)
        val credential = snapshot.credential
        if (credential != null) {
            try {
                core.credentials.save(credential)
            } catch (error: Exception) {
                core.log.write("WARN", "pairing rollback credential restore failed: " + error.javaClass.simpleName)
                core.credentials.clear()
            }
        } else {
            core.credentials.clear()
        }
        runCatching {
            val addedIds = hosts.hosts.map { it.id }.toSet() - snapshot.ledgerHostIds
            for (id in addedIds) hosts.forget(id)
            val activeId = snapshot.activeHostId
            if (activeId != null && hosts.hosts.any { it.id == activeId }) {
                hosts.setActive(activeId)
            }
        }
        startNewHostStores(snapshot.storeOrigin)
        val selected = snapshot.selectedSessionId
        if (selected != null) {
            val restoredSession = hostStores.session
            core.scope.launch {
                try {
                    restoredSession.open(selected)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                }
            }
        }
    }

    fun pairingAttemptHooks(): PairingAttemptHooks = object : PairingAttemptHooks {
        override fun snapshot(): PairingHostSnapshot = snapshotForPairing()
        override fun isLivePaired(): Boolean = (core.bridge.link.value as? LinkState.Live)?.paired == true
        override fun setPairingBootstrapToken(token: String?) = core.bridge.setPairingBootstrapToken(token)
        override fun applyPairingRoute(parsed: BootstrapToken) = beginPairingRoute(parsed)
        override suspend fun awaitLive(timeoutMillis: Long): LinkState.Live =
            core.bridge.link.awaitPairingLink(timeoutMillis)
        override suspend fun preparePairing(parsed: BootstrapToken) = this@AndroidServices.preparePairing(parsed)
        override suspend fun pair(rawToken: String): PairingOutcome =
            PairingService.pair(core.bridge, rawToken, core.identity, core.log)
        override fun persistPairedCredential(outcome: PairingOutcome) {
            core.credentials.save(DeviceCredential(outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, core.origin))
        }
        override suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?) =
            this@AndroidServices.rememberPairing(outcome, relayOrigin)
        override fun reconnectAfterPairing() =
            hostStores.session.adoptStoredCredential(CredentialStoreVault(core.credentials), reconnect = true)
        override fun restore(snapshot: PairingHostSnapshot) = restorePairingSnapshot(snapshot)
    }

    @Synchronized
    fun switchOrigin(raw: String) {
        val normalized = BridgeClient.normalizeOrigin(raw)
        if (normalized == core.origin) {
            if (core.credentials.load() != null) core.bridge.restart()
            return
        }
        val active = hosts.active
        if (core.credentials.load() != null) {
            require(active != null && normalized in listOfNotNull(active.origin, active.relayOrigin).mapNotNull(HostMatch::dialable)) {
                appContext.getString(R.string.host_new_address)
            }
            core.updatePairingRoutes(listOf(active.origin), active.relayOrigin)
        }
        rebuildHostStores(normalized)
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        core.officialRouteAllowed = { hosts.officialRouteAllowed(hosts.activeId) }
        startHostStores()
        hostRuntime.start()
        if (fcmPush.enabled) startCloudPush()
        core.pushSync.configureMultiHost(
            hosts = { hosts.hosts },
            activeHostId = { hosts.activeId },
            mainTransport = { BridgeClientOpsTransport(core.bridge) },
            poolTransport = { id -> hostRuntime.poolTransportFor(id) },
        )

        core.scope.launch {
            hostRevision.flatMapLatest { hostStores.session.state }.collect { state ->
                hostRuntime.updateActiveSessionState(state)
                val rows = state.sessions.sortedByDescending { it.updatedAt }.take(6).map { item ->
                    val title = state.titles[item.id]?.takeIf { it.isNotBlank() } ?: item.title.ifBlank { item.id }
                    WidgetSession(item.id, title, item.agentRunning)
                }
                val snapshot = WidgetSnapshot(rows, state.approvals.size + state.questions.size)
                if ((state.rosterAsked || state.rosterIsCached || rows.isNotEmpty()) && snapshot != lastWidgetSnapshot) {
                    try {
                        core.widgetSnapshots.write(snapshot)
                        core.shortcuts.publish(rows.map { ShortcutSession(it.id, it.title, it.running) })
                        lastWidgetSnapshot = snapshot
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        core.log.write("WIDGET", "snapshot update failed: ${error.javaClass.simpleName}")
                    }
                }
                val running = state.sessions.firstOrNull { it.agentRunning }?.let { item ->
                    WidgetSession(item.id, state.titles[item.id]?.takeIf { it.isNotBlank() } ?: item.title.ifBlank { item.id }, true)
                }
                val nextKey = running?.let { it.id + "|" + it.title }.orEmpty()
                val restartBeforeTimeout = running != null && System.currentTimeMillis() - liveServiceStartedAt > 5 * 60 * 60 * 1000L
                if (nextKey != liveServiceKey || restartBeforeTimeout) {
                    if (running == null) {
                        LiveSessionService.stop(appContext)
                        liveServiceKey = ""
                        liveServiceStartedAt = 0L
                    } else {
                        try {
                            LiveSessionService.start(appContext, running.id, running.title, "A DSH session is running")
                            liveServiceKey = nextKey
                            liveServiceStartedAt = System.currentTimeMillis()
                        } catch (error: Exception) {
                            core.log.write("LIVE", "ongoing notification unavailable: ${error.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
        core.scope.launch {
            serviceAddresses.addresses.collect { addresses ->
                account.adoptServiceOrigin(addresses.accountService)
                teamAccount.adoptBaseUrl(addresses.teamHub.toHttpUrlOrNull())
            }
        }
        core.scope.launch {
            account.state.collect { state ->
                val signedIn = state is AccountState.SignedIn
                if (signedIn && lastAccountRefreshToken != account.sessionToken.orEmpty()) {
                    lastAccountRefreshToken = account.sessionToken.orEmpty()
                    try { account.refresh() } catch (cancel: CancellationException) { throw cancel } catch (error: Exception) { core.log.write("ACCOUNT", "startup account refresh failed: ${error.javaClass.simpleName}") }
                }
                if (!signedIn) lastAccountRefreshToken = ""
            }
        }
    }

    private fun startCloudPush() {
        fcmPush.start()
        core.scope.launch {
            core.bridge.link.collect { link ->
                if (link is LinkState.Live && link.paired) fcmPush.invalidate(hosts.activeId)
            }
        }
        core.scope.launch {
            account.state.map { (it as? AccountState.SignedIn)?.session?.token }
                .distinctUntilChanged().collect { fcmPush.invalidate() }
        }
        core.scope.launch {
            combine(teamAccount.state, fcmPush.token) { state, token ->
                if (state is TeamHubAccountState.SignedIn && token != null) teamAccount.baseUrl to token else null
            }.distinctUntilChanged().collect { registration ->
                if (registration == null) return@collect
                try {
                    teamAccount.reauthorized { client ->
                        client.registerPushToken(TeamPushRegistration(deviceToken = registration.second,
                            bundleId = appContext.packageName, environment = PushEnvironment.PRODUCTION))
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    core.log.write("TEAM", "push token registration failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    suspend fun rememberPairing(outcome: PairingOutcome, relayOrigin: String?) {
        val existing = hosts.hosts.firstOrNull { HostMatch.sameHost(it, core.origin, relayOrigin, outcome.deviceId) }
        val now = System.currentTimeMillis() / 1000
        val host = PairedHost(
            id = existing?.id ?: PairedHost.mintId(),
            alias = existing?.alias ?: PairedHost.defaultAlias(core.origin),
            origin = core.origin,
            relayOrigin = relayOrigin ?: core.relayOrigin,
            deviceId = outcome.deviceId,
            pairedAtEpochSeconds = existing?.pairedAtEpochSeconds ?: now,
            lastUsedAtEpochSeconds = now,
            lastSessionId = existing?.lastSessionId,
            vaultHostId = existing?.vaultHostId?.ifEmpty { null } ?: PairedHost.mintVaultHostId(),
        )
        hosts.add(host, outcome.deviceToken)
        try {
            pairingVault.save(PairingEntry(host.vaultHostId, core.origin, outcome.deviceToken, outcome.deviceId, host.relayOrigin, host.alias, now))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            core.log.write("VAULT", "multi-host vault save failed: ${error.javaClass.simpleName}")
        }
    }

    private fun preparePairing(parsed: BootstrapToken) {
        val origin = parsed.origin ?: core.origin
        val relay = if (parsed.origin == null) core.relayOrigin else parsed.relayOrigin
        hosts.checkPairing(origin, relay)
    }

    @Synchronized
    fun selectHost(id: String) {
        if (hosts.host(id) == null) return
        if (id != hosts.activeId) hostRuntime.beforeActiveHostSwitch(id)
        hosts.setActive(id)
        val targetHost = hosts.active
        val origin = credentialBinder.apply(hosts) ?: return
        if (targetHost != null) {
            core.updatePairingRoutes(emptyList(), targetHost.relayOrigin)
        }
        rebuildHostStores(origin)
        hostRuntime.afterActiveHostSwitch()
        hostRuntime.updateActiveSessionState(hostStores.session.state.value)
        core.pushSync.syncAllPairedHostsSoon()
        fcmPush.invalidate(id)
    }

    @Synchronized
    fun unpairCurrentHost() {
        val active = hosts.active
        if (active != null && HostMatch.sameHost(active, core.origin, active.relayOrigin, null)) {
            hosts.forget(active.id)
            hostRuntime.hostForgotten(active.id)
            core.pushSync.hostForgotten(active.id)
            fcmPush.invalidate(active.id)
        }
        core.credentials.clear()
        val next = hosts.active
        if (next != null) selectHost(next.id) else rebuildHostStores(core.origin)
        hostRuntime.afterActiveHostSwitch()
    }

    /** Unpairs any saved host; retires its pool socket and removes notification sync state. */
    fun forgetPairedHost(hostId: String, deleteCloudVault: Boolean = true) {
        val target = hosts.host(hostId) ?: return
        val wasActive = hostId == hosts.activeId
        if (wasActive) {
            unpairCurrentHost()
        } else {
            hosts.forget(hostId)
            hostRuntime.hostForgotten(hostId)
            core.pushSync.hostForgotten(hostId)
        fcmPush.invalidate(hostId)
            hostRuntime.refreshPoolAlignment()
        }
        if (deleteCloudVault && target.vaultHostId.isNotBlank()) {
            core.scope.launch {
                try {
                    pairingVault.delete(target.vaultHostId)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    core.log.write("VAULT", "multi-host vault delete pending/failed: " + error.javaClass.simpleName)
                }
            }
        }
    }

    // ---------------- Multi-host & notification public surface ----------------

    val hostPushStatuses: StateFlow<Map<String, PreferenceStatus>> get() = core.pushSync.hostStates
    val pushPreferences: StateFlow<HostPushPreferences> get() = core.pushSync.preferences
    val hostOverview get() = hostRuntime.overview

    fun setAppForeground(foreground: Boolean) {
        hostRuntime.setForeground(foreground)
    }

    fun setPushPreferences(value: HostPushPreferences) {
        core.pushSync.setPreferences(value)
    }

    fun hostIdForPushTag(hostTag: String?): String? = hosts.hostIdForTag(hostTag)

    fun poolTransportFor(hostId: String): OpsTransport? = hostRuntime.poolTransportFor(hostId)

    /** Non-blocking transport for the given host: main transport when active, pool transport otherwise. */
    fun transportForHost(hostId: String): OpsTransport? =
        if (hostId == hosts.activeId) BridgeClientOpsTransport(core.bridge) else hostRuntime.poolTransportFor(hostId)

    suspend fun liveTransportForHost(hostId: String, timeoutMs: Long = 0L): OpsTransport? =
        hostRuntime.liveTransportForHost(hostId, timeoutMs)

    suspend fun refreshHostSummary(hostId: String) {
        if (hostId == hosts.activeId) {
            session.refreshSessions()
            session.refreshPendingApprovals("multi-host overview")
            session.refreshPendingQuestions("multi-host overview")
        } else {
            hostRuntime.refreshHost(hostId)
        }
    }

    /** Resolves hostId/hostTag on an external whale://session deep link before WhaleAppRoot opens it. */
    @Synchronized
    fun routeExternalDeepLink(raw: String): String {
        val parsed = Uri.parse(raw)
        if (parsed.scheme != "whale" || parsed.host?.lowercase() !in setOf("session", "answer")) return raw
        if (!HostDeepLinks.hasQueryParameter(raw, "hostId") && !HostDeepLinks.hasQueryParameter(raw, "hostTag")) return raw
        val resolution = hostRuntime.resolveSessionDeepLink(raw)
        if (resolution == null) {
            core.log.write("DEEP", "deep link host target could not be verified; ignored")
            return "whale://root"
        }
        if (resolution.shouldSwitchHost) selectHost(resolution.hostId)
        hosts.recordLanding(resolution.sessionId, resolution.hostId)
        if (resolution.questionKey != null) {
            return "whale://answer?session=" + HostDeepLinks.percentEncode(resolution.sessionId) +
                "&key=" + HostDeepLinks.percentEncode(resolution.questionKey)
        }
        return resolution.cleanedUrl
    }

    /** Opens a session on a specific saved host, switching the active host first when needed. */
    suspend fun openSessionOnHost(
        hostId: String,
        sessionId: String,
        approvalId: String? = null,
        questionKey: String? = null,
    ): Boolean {
        if (hosts.host(hostId) == null) return false
        val rawUrl = HostDeepLinks.sessionUrl(sessionId, hostId = hostId, approvalId = approvalId, questionKey = questionKey)
            ?: return false
        val target = routeExternalDeepLink(rawUrl)
        session.handleDeepLink(target)
        return true
    }

    /** Single-attempt remote device revoke on a chosen host; never blindly retried. */
    suspend fun revokeDeviceOnHost(hostId: String, deviceId: String): Pair<Boolean, String?> =
        performDeviceRevoke(transportForHost(hostId), deviceId)

    fun onPushReceived(hostId: String?, hostTag: String?, sessionId: String) {
        val resolvedId = hostId ?: hostIdForPushTag(hostTag)
        core.scope.launch {
            if (resolvedId == null || resolvedId == hosts.activeId) {
                session.refreshPendingApprovals("push arrival")
                session.refreshPendingQuestions("push arrival")
            } else if (hostRuntime.isForeground()) {
                hostRuntime.refreshHost(resolvedId)
            }
        }
    }

    private fun handlePoolNotificationEvent(hostId: String, signal: BridgeSignal.Event) {
        val payload = signal.payload as? JsonObject ?: return
        val hostTag = hosts.hostTag(hostId) ?: hostId
        when (signal.topic) {
            ProtocolV1.Topic.APPROVAL_REQUEST -> {
                val sessionId = payload.string("sessionId") ?: return
                val id = payload.string("id") ?: return
                val key = NotificationController.approvalKey(id, hostId)
                if (payload.string("state") == "settled") {
                    core.notifications.cancel(key)
                    return
                }
                if (isVisibleActiveSession(hostId, sessionId)) return
                val prefs = core.pushSync.preferences.value
                if (!PushPreferencesWire.shouldDeliverLocally(prefs, "approval", sessionId)) return
                core.notifications.showApproval(
                    sessionId = sessionId,
                    id = id,
                    summary = payload.string("summary") ?: "A tool needs approval",
                    toolName = payload.string("toolName") ?: "DSH",
                    hostId = hostId,
                    hostTag = hostTag,
                )
            }
            ProtocolV1.Topic.QUESTION_REQUEST -> {
                val sessionId = payload.string("sessionId") ?: return
                val callId = payload.string("callId") ?: return
                val callKey = "$hostId|$sessionId/$callId"
                val rows = payload.array("questions")?.mapNotNull { it as? JsonObject }.orEmpty()
                if (payload.string("state") == "settled") {
                    val keys = synchronized(poolQuestionNotificationIds) {
                        poolQuestionNotificationIds.remove(callKey)?.toSet() ?: emptySet()
                    }
                    keys.forEach(core.notifications::cancel)
                    return
                }
                if (isVisibleActiveSession(hostId, sessionId)) return
                if (!PushPreferencesWire.shouldDeliverLocally(core.pushSync.preferences.value, "question", sessionId)) return
                rows.forEach { q ->
                    val qid = q.string("id") ?: return@forEach
                    val options = q.array("options")?.mapNotNull { (it as? JsonObject)?.string("label") }.orEmpty()
                    val multi = q.bool("multiSelect") == true
                    val quick = rows.size == 1 && !multi && options.isNotEmpty() && options.size <= 2
                    val notifKey = NotificationController.questionNotificationKey(sessionId, callId, qid, hostId)
                    synchronized(poolQuestionNotificationIds) {
                        poolQuestionNotificationIds.getOrPut(callKey) { mutableSetOf() }.add(notifKey)
                    }
                    core.notifications.showQuestion(
                        sessionId = sessionId,
                        callId = callId,
                        questionId = qid,
                        question = q.string("question").orEmpty(),
                        options = options,
                        actionsEnabled = quick || options.isEmpty(),
                        hostId = hostId,
                        hostTag = hostTag,
                    )
                }
            }
        }
    }

    private fun isVisibleActiveSession(hostId: String, sessionId: String): Boolean {
        if (hostId != hosts.activeId) return false
        val state = session.state.value
        return state.selectedSessionId == sessionId
    }
}

private data class HostStores(
    val board: BoardStore,
    val squads: SquadsStore,
    val session: SessionStore,
    val agents: AgentDirectoryStore,
)

private class DynamicAccountVaultTransport(private val account: AccountStore) : PairingVaultTransport {
    private fun session(): AccountAPI {
        val api = account.api ?: throw AccountApiException.ServiceNotConfigured
        val token = account.sessionToken ?: throw AccountApiException.MissingSession
        return api.session(token)
    }
    override suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String) = session().uploadVault(ciphertext, nonce, keyId)
    override suspend fun fetchVault() = session().fetchVault()
    override suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) = session().uploadVault(hostId, ciphertext, nonce, keyId)
    override suspend fun fetchVaults() = session().fetchVaults()
    override suspend fun deleteVault(hostId: String) = session().deleteVault(hostId)
}

/** Only an explicit host `revoked: true` confirms revocation (`ok: true` alone never does). */
internal fun deviceRevokeConfirmed(body: JsonObject): Boolean = body.bool("revoked") == true

/** Single-attempt revoke against an explicit transport; shared with JVM tests via fake transports. */
internal suspend fun performDeviceRevoke(transport: OpsTransport?, deviceId: String): Pair<Boolean, String?> {
    transport ?: return false to "Host link is not available (only live foreground links can revoke)."
    val link = transport.link.value
    if (link !is LinkState.Live || !link.paired) return false to "Host link is not live."
    val caps = transport.capabilities.value
    if (caps.isNotEmpty() && "host.ops.v1" !in caps) return false to "This host does not expose device management (host.ops.v1)."
    return try {
        val body = transport.request(OpsMethod.DEVICES_REVOKE, buildJsonObject { put("deviceId", deviceId) })
        val revoked = deviceRevokeConfirmed(body)
        if (revoked) Pair(true, null) else Pair(false, "Host reported device was not found")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        val info = OpsErrorInfo.from(error)
        Pair(false, info.code ?: "revoke-failed")
    }
}
