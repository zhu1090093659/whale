import Foundation
import Observation
import RemoteKit
import UIKit
import WidgetKit
@MainActor
@Observable
final class AppModel {
  static let defaultOrigin = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!
  private static let originKey = "WhaleOrigin"
  static let loadFromCacheKey = "WhaleLoadFromCacheOnLaunch"
  static var loadsFromCacheOnLaunch: Bool { (UserDefaults.standard.object(forKey: loadFromCacheKey) as? Bool) ?? true }
  let log: EventLog
  private(set) var store: SessionStore
  @ObservationIgnored private var bridge: BridgeClient
  private(set) var board: BoardStore
  private(set) var jobs: JobsStore
  private(set) var squads: SquadsStore
  private(set) var hostAggregation: HostAggregationStore?
  private(set) var hostSummaries: [String: HostAggregateSummary] = [:]
  private(set) var longRunReadinessReport: LongRunReadinessReport?
  private var aggregationLifecycleWired = false
  let team: TeamHubModel
  private(set) var launchCache: LaunchCache?
  private(set) var activeOrigin: URL
  private(set) var relayOrigin: URL
  private(set) var lanOrigin: URL?
  var originDraft: String
  var customStunServersDraft: String
  private(set) var originError: String?
  private var coldLinkLiveAt: Date?
  private var relayRelaunchSpent = false
  var pendingSessionPush: String?
  var pendingCreateSeed: CreateSeed?
  var pendingAnswerKey: String?
  var deepLinkNotice: AppNotice?
  var questionNotice: AppNotice?
  private static let questionGoneSentence = AppNotice(
    kind: .notice, failure: DSFailure(title: "That question is no longer open"))
  var runningRequest: RunningRequest?
  struct RunningRequest: Equatable, Sendable {
    let focus: String?
    let id = UUID()
  }
  private var rebuildGeneration = 0
  @ObservationIgnored private var pairingAttemptGeneration: UInt64 = 0
  @ObservationIgnored private var lastPairingCommitError: (any Error)?
  var hostSwitchNotice: String?
  var lastHostSwitch: HostSwitch?
  var showRosterRequest = false
  var shareNotice: AppNotice?
  private let secrets: SecretStore
  private let ledger: HostLedger
  private let cacheRoot: LaunchCache?
  let account: AccountStore
  let billing: BillingStore
  let serviceAddresses: ServiceAddressStore
  private var accountAPI: AccountAPI { account.api }
  private(set) var pairingVault: PairingVault
  private(set) var vaultBridge: VaultBridge
  private let accountGate = AccountSessionGate()
  var connectionSheetRequest = false
  init() {
    let stamp = Date().formatted(.iso8601.year().month().day().dateSeparator(.dash))
      + "-" + String(Int(Date().timeIntervalSince1970))
    log = EventLog(fileStem: "dsh-remote-\(stamp)")
    secrets = SecretStore(service: SecretStore.appService)
    let hosts = HostLedger(secrets: secrets)
    ledger = hosts
    #if DEBUG
      DebugLaunchHooks.seedHostsIfAsked(ledger: hosts, log: log)
      DebugLaunchHooks.standOnStaleHostIfAsked(ledger: hosts, log: log)
    #endif
    let plan = OriginFailover.ledgerPlan(
      active: hosts.active,
      storedOrigin: UserDefaults.standard.string(forKey: Self.originKey),
      relayInDefaults: OriginLedger.relay(),
      defaultOrigin: Self.defaultOrigin,
      launchedOrigin: Self.launchedOrigin())
    let resolved = plan.activeOrigin
    let pair = plan.pair
    activeOrigin = resolved
    originDraft = hosts.active == nil && resolved == Self.defaultOrigin ? "" : resolved.absoluteString
    let storedCustomStun = UserDefaults.standard.string(forKey: Self.customStunServersKey) ?? ""
    customStunServersDraft = storedCustomStun
    Self.storeOrigin(resolved)
    OriginLedger.setRelay(pair.relay)
    relayOrigin = pair.relay
    lanOrigin = pair.lan
    let root = LaunchCache.makeDefault()
    cacheRoot = root
    let cache = root?.forHost(hosts.activeID)
    launchCache = cache
    let addresses = ServiceAddressStore(log: log)
    serviceAddresses = addresses
    let api = AccountAPI(baseURL: addresses.accountService)
    let whaleAccount = AccountStore(api: api, vault: KeychainAccountVault(), log: log)
    account = whaleAccount
    billing = BillingStore(log: log, onEntitlement: { [weak whaleAccount] updated in
      whaleAccount?.adoptEntitlement(updated)
    })
    let vault = PairingVault(
      transport: SessionBoundVaultTransport(api: api, gate: accountGate),
      accountScope: { [weak whaleAccount] in
        await MainActor.run { whaleAccount?.session?.user.id }
      })
    pairingVault = vault
    vaultBridge = VaultBridge(vault: vault, log: log)
    let wired = Self.makeStores(
      relay: pair.relay,
      lan: pair.lan,
      pinnedOrigin: pair.pinned,
      relayTier: Self.relayTierPolicy(account: whaleAccount),
      log: log,
      secrets: secrets,
      credentialVault: HostCredentialVault(hostID: plan.credentialHostID, secrets: secrets),
      launchCache: cache,
      customStunServers: parseCustomStunServers(storedCustomStun),
      standalone: plan.standalone,
      bindingBlocked: plan.bindingBlocked,
      cacheHostID: hosts.activeID
    )
    store = wired.sessions
    board = wired.board
    jobs = wired.jobs
    squads = wired.squads
    bridge = wired.client
    team = TeamHubModel(addresses: addresses, whaleAccount: whaleAccount, log: log)
    log.write("APP", "Whale up, setting=\(resolved.absoluteString) relay=\(pair.relay.absoluteString)"
      + (pair.lan.map { ", lan=\($0.absoluteString)" } ?? ", no lan address")
      + (OriginLedger.effective().map { ", last live on \($0.absoluteString)" } ?? ""))
    log.write("APP", "log file: \(log.fileURL.path)")
    attachBilling()
    accountGate.attach(account)
  }
  private static func storeOrigin(_ url: URL) { UserDefaults.standard.set(url.absoluteString, forKey: originKey) }
  var pair: OriginFailover { OriginFailover(relay: relayOrigin, lan: lanOrigin) }
  private static func pair(stored: URL, relay: URL?) -> OriginFailover {
    OriginFailover.standard(stored: stored, relay: relay, launched: launchedOrigin())
  }
  private static func launchedOrigin() -> URL? {
    let arguments = ProcessInfo.processInfo.arguments
    if let index = arguments.firstIndex(of: "-WhaleOrigin"), index + 1 < arguments.count,
       let url = normalise(arguments[index + 1]) { return url }
    if let value = ProcessInfo.processInfo.environment["DSH_REMOTE_ORIGIN"],
       let url = normalise(value) { return url }
    return nil
  }
  // Pure string work, so the transport factory below can call it off the main actor.
  private nonisolated static func normalise(_ text: String) -> URL? {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return nil }
    if let parsed = BootstrapToken.parse(trimmed), let origin = parsed.origin { return origin }
    guard let url = URL(string: trimmed), let scheme = url.scheme?.lowercased(),
          ["ws", "wss", "http", "https"].contains(scheme) else { return nil }
    var components = URLComponents()
    components.scheme = url.scheme
    components.host = url.host(percentEncoded: false)
    components.port = url.port
    return components.url
  }
  func start() async {
    account.restoreFromVault()
    attachBilling()
    adoptVault()
    probeAccount()
    billing.startTransactionObserver()
    await store.adoptStoredToken()
    await paintFromCache()
    await observeColdLink(bridge)
    store.start()
    setupHostAggregation()
    wirePushMultiHost()
    hostAggregation?.start()
    Task { await hostAggregation?.sync(hosts: hosts, activeID: ledger.activeID) }
    await team.start()
    beginSharedSnapshot()
    observeInterruptForeground()
    Task { await drainLiveInterrupts(reason: "launch") }
    #if DEBUG
    Automation.run(model: self)
    Task { await DebugLaunchHooks.switchHostsIfAsked(model: self) }
    Task { await DebugLaunchHooks.openURLIfAsked(model: self) }
    #endif
  }
  private func paintFromCache() async {
    guard launchCache != nil, Self.loadsFromCacheOnLaunch else { return }
    let started = Date()
    let rows = store.hydrateRoster()
    let cards = await board.hydrateFromCache()
    guard rows || cards else { return }
    log.write("CACHE", String(
      format: "painted from disk in %.0fms: roster %d row(s), board %@",
      Date().timeIntervalSince(started) * 1000,
      store.sessions.count,
      cards ? "\(board.snapshot?.tasks.count ?? 0) card(s)" : "not cached"))
  }
  var cacheMeta: LaunchCacheMeta { launchCache?.meta() ?? .empty }
  func clearCache() {
    let before = cacheMeta
    launchCache?.clear()
    store.forgetCachedRoster()
    board.forgetCachedSnapshot()
    log.write("CACHE", "cache cleared: \(before.entries.count) scope(s), \(before.totalBytes) byte(s) removed")
  }
  func signIn(identityToken: String, nonce: String) async throws {
    try await account.signIn(identityToken: identityToken, nonce: nonce)
    await finishSignIn()
  }
  func signInWithGitHub(code: String, redirectURI: String) async throws {
    try await account.signInWithGitHub(code: code, redirectURI: redirectURI)
    await finishSignIn()
  }
  private func finishSignIn() async {
    attachBilling()
    adoptVault()
    await adoptStoredRendezvous()
    await relayRelaunchIfCold()
  }
  func linkGitHub(code: String, redirectURI: String) async throws {
    try await account.linkGitHub(code: code, redirectURI: redirectURI)
  }
  func linkApple(identityToken: String, nonce: String) async throws {
    try await account.linkApple(identityToken: identityToken, nonce: nonce)
  }
  func unlinkIdentity(_ provider: AccountIdentity.Provider) async throws { try await account.unlink(provider) }
  func saveServiceAddresses(accountService: String, teamHub: String, force: Bool = false) async throws {
    let before = serviceAddresses.addresses
    let candidate = ServiceAddresses(
      accountService: try ServiceOrigin(accountService).url,
      teamHub: try ServiceOrigin(teamHub).url)
    let gate = ServiceSaveGate(before: before, candidate: candidate)
    var forced: String?
    if gate.probes {
      let verdict = await ServiceProbe(origin: candidate.accountService).run()
      switch gate.outcome(verdict, force: force) {
      case .write: break
      case .forced(let line): forced = line
      case .refuse(let refusal):
        let reason = refusal.errorDescription ?? "-"
        log.write("ACCOUNT", "account service refused at \(refusal.host): \(reason)")
        throw refusal
      }
    }
    let saved = try serviceAddresses.save(accountService: accountService, teamHub: teamHub)
    guard saved != before else { return }
    if let forced { log.write("ACCOUNT", forced) }
    if saved.accountService != before.accountService {
      let hadSession = account.adopt(serviceOrigin: saved.accountService)
      rebuildAccountTransport()
      attachBilling()
      vaultBridge.reset()
      forgetAccountState()
      log.write("APP", "account service moved to \(saved.accountService.absoluteString)"
        + (hadSession ? "; the session it minted was dropped" : ""))
    }
    if saved.teamHub != before.teamHub { team.adoptHub(saved.teamHub) }
  }
  private func rebuildAccountTransport() {
    let whaleAccount = account
    pairingVault = PairingVault(
      transport: SessionBoundVaultTransport(api: account.api, gate: accountGate),
      accountScope: { [weak whaleAccount] in
        await MainActor.run { whaleAccount?.session?.user.id }
      })
    vaultBridge = VaultBridge(vault: pairingVault, log: log)
    accountGate.attach(account)
  }
  func signOut() async {
    await account.signOut()
    attachBilling()
    vaultBridge.reset()
    forgetAccountState()
  }
  func deleteAccount() async throws {
    try await account.deleteAccount()
    attachBilling()
    vaultBridge.reset()
    forgetAccountState()
  }
  private func adoptVault() {
    guard account.isSignedIn else { return }
    Task { @MainActor in
      await adoptHostsFromAccount()
      guard case .restored(let snapshot) = await vaultBridge.adopt() else { return }
      let target: PairedHost? = OriginFailover.hostMatchingVaultOrigin(snapshot.origin, in: ledger.hosts)
        ?? (ledger.hosts.count == 1 ? ledger.hosts.first(where: { $0.vaultHostID.isEmpty && !$0.hasRelayBindingMetadata }) : nil)
      if let target {
        do {
          try HostCredentialVault(hostID: target.id, secrets: secrets)
            .saveDeviceToken(snapshot.deviceToken, deviceID: snapshot.deviceID)
        } catch {
          log.write("VAULT", "the account's pairing was not kept for \(target.alias): "
            + Self.sentence(for: error))
        }
      } else {
        log.write("VAULT", "the account's legacy pairing names no saved host; no host credential overwritten")
      }
      // A vault address only becomes LAN on a store serving that same host; never cross-dial on another host's token.
      guard let active = ledger.active, OriginFailover.host(active, matches: snapshot.origin) else {
        await store.adoptStoredToken()
        log.write("VAULT", "saved vault address is not the active host; main link origin kept on \(ledger.active?.alias ?? "ledger")")
        return
      }
      await store.adoptStoredToken()
      let adoption = VaultAdoption(relay: relayOrigin, lan: lanOrigin, vault: snapshot.origin, launched: Self.launchedOrigin())
      log.write("VAULT", adoption.sentence)
      guard adoption.reason == .adoptedAsLan, adoption.lan != lanOrigin else { return }
      lanOrigin = adoption.lan
      if let lan = adoption.lan {
        activeOrigin = lan
        originDraft = lan.absoluteString
      }
      await store.adoptLANAddress(adoption.lan)
    }
  }
  func retryVault() {
    vaultBridge.reset()
    adoptVault()
  }
  private func rememberPairing() async {
    guard let host = ledger.active else {
      log.write("VAULT", "pairing not uploaded: this phone is on no host, so there is none to name")
      return
    }
    let vault = HostCredentialVault(hostID: host.id, secrets: secrets)
    guard let token = (try? vault.loadDeviceToken()) ?? nil, !token.isEmpty else {
      log.write("VAULT", "pairing not uploaded: this phone has no device token for \(host.alias)")
      return
    }
    let deviceID = (try? vault.loadDeviceID()) ?? nil
    guard !host.vaultHostID.isEmpty else {
      guard !host.hasRelayBindingMetadata else {
        log.write("VAULT", "personal relay pairing without a vault id was not written to the legacy vault slot")
        return
      }
      await vaultBridge.remember(origin: relayOrigin, token: token, deviceID: deviceID ?? "")
      return
    }
    guard let origin = URL(string: host.origin) else {
      log.write("VAULT", "pairing not uploaded: \(host.alias) has no readable address")
      return
    }
    do {
      try await pairingVault.save(PairingEntry(
        hostID: host.vaultHostID,
        origin: origin,
        relayOrigin: host.relayOrigin.flatMap(URL.init(string:)),
        token: token,
        deviceID: deviceID ?? "",
        alias: host.alias,
        savedAt: Date(),
        relayProvider: host.relayProvider,
        publicOrigin: host.publicOrigin,
        routeId: host.routeId,
        relayPin: host.relayPin))
      log.write("VAULT", "pairing sealed and uploaded for \(host.alias)")
    } catch {
      log.write("VAULT", "pairing for \(host.alias) not saved to the account: "
        + Self.sentence(for: error))
    }
  }
  private func probeAccount() {
    guard account.isSignedIn else { return }
    Task { @MainActor in
      do {
        try await account.refresh()
      } catch {
      }
      attachBilling()
      await adoptStoredRendezvous()
      await relayRelaunchIfCold()
    }
  }
  private func adoptStoredRendezvous() async {
    guard account.followsRelayAnnouncement, activeHost?.hasRelayBindingMetadata != true, let announcement = rendezvousForThisHost() else { return }
    await bridge.adoptAnnouncement(announcement)
    log.write("APP", "host rendezvous \(announcement.origin.absoluteString) from the ledger; "
      + "the next connection epoch dials it")
  }
  private func rendezvousForThisHost() -> RelayAnnouncement? {
    guard activeHost?.hasRelayBindingMetadata != true,
          let announcement = OriginLedger.announcement(),
          RelayAnnouncement.namesSameHost(pair.relay, announcement.origin) else { return nil }
    return announcement
  }
  private func relayRelaunchIfCold() async {
    guard activeHost?.hasRelayBindingMetadata != true else { return }
    let plan = RelayRelaunchSwitch(
      signedIn: account.isSignedIn,
      tier: account.entitlement?.tier,
      announcement: rendezvousForThisHost(),
      dialled: pair.relay,
      launched: Self.launchedOrigin(),
      liveAt: coldLinkLiveAt,
      wrotePrompt: await bridge.hasWrittenPrompt(),
      alreadySwitched: relayRelaunchSpent,
      now: Date())
    guard plan.verdict == .switchNow, let announcement = plan.announcement, let age = plan.age else { return }
    guard !relayRelaunchSpent else { return }
    if await bridge.currentConnectionOrigin() != pair.relay {
      await bridge.adoptAnnouncement(announcement)
      return
    }
    guard !(await bridge.hasPendingBusinessWrite()) else { return }
    relayRelaunchSpent = true
    await bridge.adoptAnnouncement(announcement)
    log.write("APP", String(format:
      "cold start: the account says %@ and the host announced %@, so this launch rebuilds its"
      + " socket %.2fs after the first link came up on %@",
      plan.tier?.rawValue ?? "unknown",
      announcement.origin.absoluteString,
      age,
      plan.dialled.absoluteString))
    await bridge.reconnectNow(reason: "the announced rendezvous")
  }
  private func coldLinkCameUp(_ at: Date) async {
    guard coldLinkLiveAt == nil else { return }
    coldLinkLiveAt = at
    await relayRelaunchIfCold()
  }
  private func observeColdLink(_ client: BridgeClient) async {
    await client.onBecomeLive { [weak self] at in
      Task { @MainActor in await self?.coldLinkCameUp(at) }
    }
  }
  private func attachBilling() {
    let session = account.session
    billing.attach(
      api: session.map { accountAPI.session($0.token) },
      appAccountToken: session.map { $0.user.resolvedAppAccountToken })
  }
  private func forgetAccountState() {
    let before = cacheMeta
    launchCache?.clear()
    store.forgetCachedRoster()
    board.forgetCachedSnapshot()
    log.write(
      "APP",
      "account signed out locally: \(before.entries.count) saved scope(s) cleared, paired host credentials kept")
  }
  func clearOriginError() { originError = nil }
  func applyOrigin() async {
    if let active = ledger.active, active.hasRelayBindingMetadata {
      let trimmedStun = customStunServersDraft.trimmingCharacters(in: .whitespacesAndNewlines)
      customStunServersDraft = trimmedStun
      UserDefaults.standard.set(trimmedStun, forKey: Self.customStunServersKey)
      originDraft = active.standaloneBinding?.publicOrigin ?? active.publicOrigin ?? originDraft
      originError = nil
      guard let binding = active.standaloneBinding else { return }
      activeOrigin = binding.originURL
      lanOrigin = active.standaloneLANOrigin
      relayOrigin = binding.originURL
      let client = bridge
      Task { await client.updateCustomStunServers(parseCustomStunServers(trimmedStun)) }
      store.reconnect(reason: "personal relay settings")
      return
    }
    guard let url = Self.normalise(originDraft) else {
      originError = String(
        localized: "That address can't be used. Enter one like wss://<id>.dsh-market.com or ws://localhost:19395.")
      log.write("ERROR", "rejected origin \(originDraft)")
      return
    }
    originError = nil
    originDraft = url.absoluteString
    let trimmedStun = customStunServersDraft.trimmingCharacters(in: .whitespacesAndNewlines)
    customStunServersDraft = trimmedStun
    UserDefaults.standard.set(trimmedStun, forKey: Self.customStunServersKey)
    if let known = ledger.hosts.first(where: { OriginFailover.host($0, matches: url) }), known.id != ledger.activeID {
      log.write("APP", "\(url.absoluteString) names \(known.alias); switching to it")
      await switchHost(to: known.id)
      return
    }
    if let active = ledger.active, OriginFailover.host(active, matches: url) {
      ledger.updateOrigin(url.absoluteString, for: active.id)
      ledgerWrote()
      let updated = ledger.host(id: active.id) ?? active
      let pair = Self.pair(for: updated)
      relayOrigin = pair.relay
      lanOrigin = pair.lan
      activeOrigin = url
      Self.storeOrigin(url)
      log.write("APP", "origin of \(active.alias) updated to \(url.absoluteString); credential stays on \(active.id)")
      rebuildGeneration &+= 1
      await rebuildStores(
        pair: pair,
        credentialVault: HostCredentialVault(hostID: active.id, secrets: secrets),
        cache: cacheRoot?.forHost(active.id),
        generation: rebuildGeneration,
        reason: "active host origin updated", cacheHostID: active.id)
      return
    }
    let pair = Self.pair(stored: url, relay: nil)
    relayOrigin = pair.relay
    lanOrigin = pair.lan
    Self.storeOrigin(url)
    activeOrigin = url
    log.write("APP", "origin switched to \(url.absoluteString), rebuilding the client"
      + (pair.lan.map { " with \($0.absoluteString) as the fast path" } ?? ""))
    let cache = cacheRoot
    cache?.clear()
    rebuildGeneration &+= 1
    await rebuildStores(
      pair: pair,
      credentialVault: HostCredentialVault(hostID: nil, secrets: secrets),
      cache: cache,
      generation: rebuildGeneration,
      reason: "origin changed")
  }
  private(set) var ledgerRevision = 0
  private func ledgerWrote() { ledgerRevision &+= 1 }
  var hosts: [PairedHost] {
    _ = ledgerRevision
    return ledger.hosts
  }
  var activeHost: PairedHost? {
    _ = ledgerRevision
    return ledger.active
  }
  func hostDisplayName(_ host: PairedHost) -> String {
    _ = ledgerRevision
    let fallback = PairedHost.defaultAlias(forOrigin: host.origin)
    if !host.alias.isEmpty, host.alias != fallback { return host.alias }
    if let tag = ledger.hostTag(for: host.id)?.trimmingCharacters(in: .whitespacesAndNewlines), !tag.isEmpty { return tag }
    return fallback
  }

  var hostLimit: Int? { HostQuota.limit(for: account.entitlement?.tier ?? .free) }
  var canAddAnotherHost: Bool {
    _ = ledgerRevision
    return HostQuota.canAdd(hostCount: ledger.hosts.count, tier: account.entitlement?.tier ?? .free)
  }
  func renameHost(_ id: String, to alias: String) {
    ledger.rename(id, to: alias)
    ledgerWrote()
  }
  private struct StandaloneCommitRequest: Sendable {
    let host: PairedHost
    let token: String
    let replacingID: String?
    let attemptGeneration: UInt64
    let startingActiveID: String?
  }
  private struct LeavingStandaloneLegacyCommit: Sendable {
    let host: PairedHost
    let token: String
    let replacingID: String?
    let attemptGeneration: UInt64
    let startingActiveID: String?
  }

  private static var standalonePendingWriteSentence: String {
    String(localized: "Messages on this host are still waiting for confirmation. Stay on this host until they are confirmed, then switch hosts or pair again.")
  }
  private static var standaloneContextChangedSentence: String {
    String(localized: "The active host or another pairing changed while this code was being checked. Nothing on this phone was overwritten; scan the code again to pair.")
  }

  @discardableResult
  func switchHost(to id: String, landing: HostSwitchLanding = .remembered) async -> Bool {
    pairingAttemptGeneration &+= 1
    return await move(to: id, leaving: ledger.active, landing: landing)
  }
  @discardableResult
  private func move(
    to id: String,
    leaving: PairedHost?,
    landing: HostSwitchLanding = .remembered,
    forceFreshClient: Bool = false,
    standaloneCommit: StandaloneCommitRequest? = nil,
    localRowCommit: LeavingStandaloneLegacyCommit? = nil
  ) async -> Bool {
    guard let initialTarget = ledger.host(id: id) ?? standaloneCommit?.host ?? localRowCommit?.host else {
      log.write("HOST", "switch to \(id) ignored: this phone holds no such host")
      lastPairingCommitError = HostPairingError.standalone(.incompleteBinding)
      return false
    }
    lastPairingCommitError = nil
    var target = initialTarget
    let activeAtEntry = ledger.activeID
    let requestGeneration = pairingAttemptGeneration
    let touchesStandalone = StandaloneRelay.switchNeedsPendingWriteClearance(from: leaving, to: target)

    // First pending-write check runs BEFORE any pool side effects (prepareForSwitch / removeHost).
    if touchesStandalone, await bridge.hasPendingBusinessWrite() {
      let sentence = Self.standalonePendingWriteSentence
      if standaloneCommit == nil, localRowCommit == nil { hostSwitchNotice = sentence }
      lastPairingCommitError = HostPairingError.refused(sentence)
      log.write("HOST", "switch to \(id) refused before pool prep: unconfirmed business writes on current host")
      return false
    }
    guard ledger.activeID == activeAtEntry, pairingAttemptGeneration == requestGeneration, !Task.isCancelled else {
      if Task.isCancelled { lastPairingCommitError = CancellationError() }
      else { lastPairingCommitError = HostPairingError.refused(Self.standaloneContextChangedSentence) }
      log.write("HOST", "switch to \(id) dropped after early write check: context or generation changed")
      return false
    }

    // Pool preparation runs while activeID and business stores still point to the outgoing host.
    let handedClient: BridgeClient?
    if forceFreshClient {
      await hostAggregation?.removeHost(id)
      handedClient = nil
    } else {
      handedClient = await hostAggregation?.prepareForSwitch(
        targetActiveID: id, outgoingHost: leaving?.id == id ? nil : leaving, hosts: hosts)
    }

    guard ledger.activeID == activeAtEntry, pairingAttemptGeneration == requestGeneration, !Task.isCancelled else {
      if let handedClient { Task { await handedClient.stop() } }
      if Task.isCancelled { lastPairingCommitError = CancellationError() }
      else { lastPairingCommitError = HostPairingError.refused(Self.standaloneContextChangedSentence) }
      log.write("HOST", "switch to \(id) dropped: context changed or cancelled during pool preparation")
      return false
    }

    // Pre-commit pending-write recheck; immediately after its await we re-verify generation and activeID.
    if touchesStandalone, await bridge.hasPendingBusinessWrite() {
      if let handedClient { Task { await handedClient.stop() } }
      let sentence = Self.standalonePendingWriteSentence
      if standaloneCommit == nil, localRowCommit == nil { hostSwitchNotice = sentence }
      lastPairingCommitError = HostPairingError.refused(sentence)
      log.write("HOST", "switch to \(id) refused at commit gate: unconfirmed business writes on current host")
      return false
    }

    rebuildGeneration &+= 1
    let generation = rebuildGeneration
    do {
      // From here to rebuildStores assigning new stores below there is zero await: activeID and
      // business stores never diverge for a cloud upload or another MainActor turn.
      try Task.checkCancellation()
      guard pairingAttemptGeneration == requestGeneration, ledger.activeID == activeAtEntry else {
        throw HostPairingError.refused(Self.standaloneContextChangedSentence)
      }
      if let commit = localRowCommit {
        guard pairingAttemptGeneration == commit.attemptGeneration,
              StandaloneRelay.pairingCommitContextValid(
                attemptGeneration: commit.attemptGeneration, currentGeneration: pairingAttemptGeneration,
                startingActiveID: commit.startingActiveID, currentActiveID: ledger.activeID),
              commit.host.id != commit.startingActiveID else {
          throw HostPairingError.refused(Self.standaloneContextChangedSentence)
        }
        let freshRowAtID = ledger.host(id: commit.host.id)
        guard freshRowAtID?.id == commit.replacingID else { throw StandaloneRelayError.identityConflict }
        try ledger.add(commit.host, token: commit.token, activate: false)
        target = ledger.host(id: id) ?? commit.host
      }
      if let commit = standaloneCommit {
        guard let binding = commit.host.standaloneBinding else { throw StandaloneRelayError.incompleteBinding }
        guard StandaloneRelay.pairingCommitContextValid(
          attemptGeneration: commit.attemptGeneration, currentGeneration: pairingAttemptGeneration,
          startingActiveID: commit.startingActiveID, currentActiveID: ledger.activeID) else {
          throw HostPairingError.refused(Self.standaloneContextChangedSentence)
        }
        // Identity and quota decisions use the latest persisted ledger inside this synchronous block.
        let freshMatches = ledger.hosts.filter { HostMatch.sameStandaloneBinding($0, binding) }
        let freshExisting = freshMatches.count == 1 ? freshMatches[0] : nil
        guard freshMatches.count <= 1, freshExisting?.id == commit.replacingID else {
          throw StandaloneRelayError.identityConflict
        }
        if let freshExisting,
           HostMatch.standaloneIdentityConflict(
             existing: freshExisting, newDeviceID: commit.host.deviceID,
             newHostPublicKey: commit.host.hostPublicKey, newHostIdentity: commit.host.hostIdentity) {
          log.write("HOST", "standalone pairing commit refused: latest ledger identity conflicts")
          throw StandaloneRelayError.identityConflict
        }
        try requireRoomForStandalone(binding: binding)
        try ledger.addStandalone(commit.host, token: commit.token, makeActive: false)
        target = ledger.host(id: id) ?? commit.host
      }
      try ledger.setActive(id)
      ledgerWrote()
      if let leaving, leaving.id != id { ledger.recordLanding(sessionID: store.selectedSessionID, for: leaving.id) }
    } catch {
      if let handedClient { Task { await handedClient.stop() } }
      lastPairingCommitError = error
      if standaloneCommit == nil, localRowCommit == nil, let error = error as? StandaloneRelayError { hostSwitchNotice = error.errorDescription }
      log.write("HOST", "switch to \(target.alias) aborted before active commit: \(Self.sentence(for: error))")
      return false
    }
    OriginLedger.setRelay(target.relayOrigin.flatMap(Self.normalise))
    let pair = Self.pair(for: target)
    relayOrigin = pair.relay
    lanOrigin = pair.lan
    if let binding = target.standaloneBinding {
      OriginLedger.setRelay(binding.originURL)
      relayOrigin = binding.originURL
      lanOrigin = target.standaloneLANOrigin
      activeOrigin = binding.originURL
      originDraft = binding.publicOrigin
    } else {
      activeOrigin = Self.normalise(target.origin) ?? pair.relay
      originDraft = activeOrigin.absoluteString
    }
    log.write("HOST", "switched to \(target.alias) (\(target.id)) at \(target.origin);"
      + " the socket is rebuilt on it"
      + (target.relayOrigin.map { ", relay \($0)" } ?? ", no relay of its own"))
    if forceFreshClient {
      // Never leave an old main socket authenticated with the previous token alive in background.
      let outgoingMainClient = bridge
      Task { await outgoingMainClient.stop() }
    }
    await rebuildStores(
      pair: pair,
      credentialVault: HostCredentialVault(hostID: id, secrets: secrets),
      cache: cacheRoot?.forHost(id),
      generation: generation,
      reason: "host switched",
      reusingClient: forceFreshClient ? nil : handedClient,
      standalone: target.standaloneBinding,
      bindingBlocked: target.standaloneGroup.isInvalid,
      cacheHostID: id)
    wirePushMultiHost()
    guard generation == rebuildGeneration, ledger.activeID == id else { return false }
    showRosterRequest = true
    if leaving?.id != id { lastHostSwitch = HostSwitch(from: leaving?.alias, to: target.alias) }
    switch landing {
    case .remembered:
      if let remembered = target.lastSessionID, !remembered.isEmpty {
        pendingSessionPush = remembered
        log.write("HOST", "landing on \(remembered): this phone's last session on \(target.alias)")
      }
    case .session(let session):
      guard !session.isEmpty else { break }
      pendingSessionPush = session
      log.write("HOST", "landing on \(session): the session this entry named")
    case .none: log.write("HOST", "no landing from the switch: the caller names the page itself")
    }
    return true
  }
  func pairHost(origin: String, token: String, relayOrigin: String?) async throws {
    pairingAttemptGeneration &+= 1
    let attemptGeneration = pairingAttemptGeneration
    let startingActiveID = ledger.activeID
    let leavingStandalone = ledger.active?.hasRelayBindingMetadata == true
    guard let address = Self.normalise(origin) else { throw HostPairingError.unusableOrigin(origin) }
    let relay = relayOrigin.flatMap(Self.normalise)
    try requireRoomForOneMoreHost(at: address, relay: relay)
    if leavingStandalone {
      // Leaving a standalone binding for a legacy/official code: verify no pending business write and
      // unchanged initiating context BEFORE the pairing handshake opens.
      if await bridge.hasPendingBusinessWrite() {
        throw HostPairingError.refused(Self.standalonePendingWriteSentence)
      }
      try Task.checkCancellation()
      guard pairingAttemptGeneration == attemptGeneration, ledger.activeID == startingActiveID else {
        throw HostPairingError.refused(Self.standaloneContextChangedSentence)
      }
    }
    let pair = OriginFailover.standard(
      stored: address,
      relay: relay,
      launched: Self.launchedOrigin().flatMap { named in
        LaunchCache.namesSameHost(named, address) ? named : nil
      })
    let handshake = PairingHandshakeVault()
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: pair.relay, lanOrigin: pair.lan, pinnedOrigin: pair.pinned),
      log: log,
      relayTier: Self.relayTierPolicy(account: account))
    let probe = SessionStore(
      client: client, log: log, secrets: secrets, credentialVault: handshake,
      cache: nil, launchCache: nil)
    await client.setPairingBootstrapToken(BootstrapToken.parse(token)?.token)
    log.write("HOST", "pairing with \(address.absoluteString)"
      + (relay.map { ", relay \($0.absoluteString)" } ?? ", no relay named")
      + "; the handshake runs on a link of its own")
    probe.start(forPairing: true)
    defer {
      probe.stop()
      Task { await client.setPairingBootstrapToken(nil) }
    }
    guard await linkIsLive(probe, within: 25) else {
      try Task.checkCancellation()
      if let failure = probe.linkFailure, failure.gatewayStatus != nil {
        throw HostPairingError.refused(failure.sentence)
      }
      throw HostPairingError.noLink(origin: address.absoluteString)
    }
    guard await probe.pair(bootstrapToken: token) else {
      throw HostPairingError.refused(probe.errorMessage ?? String(localized: "The host did not take this code."))
    }
    guard let credential = (try? handshake.loadDeviceToken()) ?? nil, !credential.isEmpty else {
      throw HostPairingError.noToken
    }
    let deviceID = (try? handshake.loadDeviceID()) ?? nil
    probe.stop()
    try requireRoomForOneMoreHost(at: address, relay: relay)
    let previous = ledger.active
    let known = ledger.hosts.first { HostMatch.sameHost($0, as: address, relay: relay, deviceID: deviceID) }
    let host = PairedHost(
      id: known?.id ?? PairedHost.mintID(),
      alias: known?.alias ?? PairedHost.defaultAlias(forOrigin: address.absoluteString),
      origin: address.absoluteString,
      relayOrigin: relay?.absoluteString ?? known?.relayOrigin,
      deviceID: deviceID ?? "",
      pairedAt: known?.pairedAt ?? Date(),
      lastUsedAt: Date(),
      lastSessionID: known?.lastSessionID,
      vaultHostID: known?.vaultHostID ?? PairedHost.mintVaultHostID())
    if leavingStandalone {
      // Pre-commit check while original ledger is still untouched.
      if await bridge.hasPendingBusinessWrite() {
        throw HostPairingError.refused(Self.standalonePendingWriteSentence)
      }
      try Task.checkCancellation()
      guard pairingAttemptGeneration == attemptGeneration, ledger.activeID == startingActiveID else {
        throw HostPairingError.refused(Self.standaloneContextChangedSentence)
      }
      guard host.id != startingActiveID else { throw StandaloneRelayError.identityConflict }
      try requireRoomForOneMoreHost(at: address, relay: relay)
      let localCommit = LeavingStandaloneLegacyCommit(
        host: host, token: credential, replacingID: known?.id,
        attemptGeneration: attemptGeneration, startingActiveID: startingActiveID)
      // Local row write happens inside move's synchronous commit block with activate: false; store and
      // activeID switch together before rememberPairing() cloud upload runs. Never report move refusal as success.
      let switched = await move(
        to: host.id, leaving: previous, landing: .remembered,
        forceFreshClient: true, localRowCommit: localCommit)
      guard lastPairingCommitError == nil, switched, ledger.activeID == host.id else {
        if let failure = lastPairingCommitError {
          if failure is CancellationError { throw CancellationError() }
          throw failure
        }
        throw HostPairingError.refused(Self.standaloneContextChangedSentence)
      }
      log.write("HOST", "paired with \(host.alias) (\(host.id)) from personal relay host")
      await rememberPairing()
      return
    }
    rememberLandingOfActiveHost()
    try ledger.add(host, token: credential)
    ledgerWrote()
    log.write("HOST", "paired with \(host.alias) (\(host.id)) as device \(host.deviceID)")
    await rememberPairing()
    await move(to: host.id, leaving: previous)
  }
  var pairingFallbackOrigin: URL? {
    if ledger.active == nil, activeOrigin == Self.defaultOrigin, Self.launchedOrigin() == nil { return nil }
    return activeOrigin
  }
  func pairHost(withCode raw: String) async throws {
    switch BootstrapToken.classifyPairingInput(raw) {
    case .invalidStandalone(let error):
      throw HostPairingError.standalone(error)
    case .standalone(let parsed):
      guard let binding = parsed.standaloneBinding else {
        throw HostPairingError.standalone(.incompleteBinding)
      }
      try await pairStandalone(binding: binding, bootstrapToken: parsed.token)
    case .other:
      guard let parsed = BootstrapToken.parse(raw) else { throw HostPairingError.missingAddress }
      if parsed.origin == nil, ledger.active?.hasRelayBindingMetadata == true {
        // A bare ticket never guesses a route or server identity on a standalone binding.
        throw HostPairingError.missingAddress
      }
      guard let address = parsed.origin ?? pairingFallbackOrigin else {
        throw HostPairingError.missingAddress
      }
      try await pairHost(
        origin: address.absoluteString,
        token: raw,
        relayOrigin: parsed.relayOrigin?.absoluteString)
    }
  }

  func pairStandalone(binding: StandaloneRelayBinding, bootstrapToken: String) async throws {
    guard StandaloneRelay.normalizePublicOrigin(binding.publicOrigin) == binding.publicOrigin,
            StandaloneRelay.isValidRouteId(binding.routeId) else {
      throw StandaloneRelayError.incompleteBinding
    }
    let token = bootstrapToken.trimmingCharacters(in: .whitespacesAndNewlines)
    guard StandaloneRelay.isValidToken(token) else { throw StandaloneRelayError.invalidToken }
    try requireRoomForStandalone(binding: binding)
    pairingAttemptGeneration &+= 1
    let attemptGeneration = pairingAttemptGeneration
    let startingActiveID = ledger.activeID
    if await bridge.hasPendingBusinessWrite() {
      log.write("HOST", "standalone pairing deferred before handshake: unconfirmed business writes on current host")
      throw HostPairingError.refused(Self.standalonePendingWriteSentence)
    }
    try Task.checkCancellation()

    // Handshake runs on an isolated socket and in-memory vault bound to this standalone WSS entry.
    // The current host, main link, ledger and Keychain are not touched unless everything succeeds.
    let handshake = PairingHandshakeVault()
    let client = BridgeClient(
      configuration: BridgeConfiguration(
        origin: binding.originURL, token: nil, lanOrigin: nil, pinnedOrigin: false,
        standalone: binding, bindingBlocked: false),
      log: log,
      relayTier: .inert,
      secureOptions: SecureBridgeOptions(
        deviceID: nil, hostPublicKey: nil, hostIdentity: nil,
        securePinned: false, autoDiscoverPairing: false,
        trustStore: InMemoryHostTrustStore()))
    let probe = SessionStore(
      client: client, log: log, secrets: secrets, credentialVault: handshake,
      cache: nil, launchCache: nil)
    await client.setPairingBootstrapToken(token)
    log.write("HOST", "pairing with personal relay at \(binding.publicOrigin); handshake isolated on its WSS entry")
    probe.start(forPairing: true)
    defer {
      probe.stop()
      Task {
        await client.setPairingBootstrapToken(nil)
        await client.stop()
      }
    }
    try Task.checkCancellation()
    guard await linkIsLive(probe, within: 25) else {
      try Task.checkCancellation()
      if let failure = probe.linkFailure {
        throw HostPairingError.refused(failure.sentence)
      }
      throw HostPairingError.noLink(origin: binding.publicOrigin)
    }
    try Task.checkCancellation()
    guard await probe.pair(bootstrapToken: token) else {
      try Task.checkCancellation()
      if let failure = probe.linkFailure,
         failure.standaloneFailure != nil || failure.kind.isAddressFault
         || failure.kind == .unauthorized || failure.kind == .refused {
        throw HostPairingError.refused(failure.sentence)
      }
      throw HostPairingError.refused(String(localized: "The host did not accept this pairing code. The one-time code may have expired or already been used. Get a fresh code from the host and scan it again."))
    }
    try Task.checkCancellation()
    guard let credential = (try? handshake.loadDeviceToken()) ?? nil, !credential.isEmpty else {
      throw HostPairingError.noToken
    }
    guard let deviceID = (try? handshake.loadDeviceID()) ?? nil, !deviceID.isEmpty, deviceID != "unknown" else {
      throw HostPairingError.noToken
    }
    probe.stop()
    await client.stop()

    // Re-handshake with the new device token on the standalone origin before trusting the
    // pairing (§41.3 auth == "paired"), and collect only in-memory verified host trust pins.
    let initialRouteMatches = ledger.hosts.filter { HostMatch.sameStandaloneBinding($0, binding) }
    let pinHint = initialRouteMatches.count == 1 ? initialRouteMatches[0] : nil
    let verifyTrustStore = InMemoryHostTrustStore()
    let verifyClient = BridgeClient(
      configuration: BridgeConfiguration(
        origin: binding.originURL, token: credential, lanOrigin: nil, pinnedOrigin: false,
        deviceID: deviceID, hostPublicKey: pinHint?.hostPublicKey, hostIdentity: pinHint?.hostIdentity,
        standalone: binding, bindingBlocked: false),
      log: log,
      requestTimeout: .seconds(8),
      relayTier: .inert,
      secureOptions: SecureBridgeOptions(
        deviceID: deviceID, hostPublicKey: pinHint?.hostPublicKey, hostIdentity: pinHint?.hostIdentity,
        securePinned: false, autoDiscoverPairing: false, trustStore: verifyTrustStore))
    defer { Task { await verifyClient.stop() } }
    await verifyClient.start()
    let verifyDeadline = Date().addingTimeInterval(12)
    var deviceLinkVerified = false
    while Date() < verifyDeadline {
      try Task.checkCancellation()
      let state = await verifyClient.state()
      if case .live(let paired) = state, paired { deviceLinkVerified = true; break }
      if case .failed = state { break }
      try? await Task.sleep(for: .milliseconds(100))
    }
    guard deviceLinkVerified else {
      try Task.checkCancellation()
      if let failure = await verifyClient.lastLinkFailure() {
        throw HostPairingError.refused(failure.sentence)
      }
      throw HostPairingError.noLink(origin: binding.publicOrigin)
    }
    let verifiedPin = verifyTrustStore.load(deviceID: deviceID, hostIdentity: nil)
    let observedIdentity = await verifyClient.observedHostIdentity()
    await verifyClient.stop()

    // Pre-check against latest ledger, then re-verify synchronously inside move right before commit.
    try Task.checkCancellation()
    if await bridge.hasPendingBusinessWrite() {
      throw HostPairingError.refused(Self.standalonePendingWriteSentence)
    }
    try Task.checkCancellation()
    guard pairingAttemptGeneration == attemptGeneration, ledger.activeID == startingActiveID else {
      throw HostPairingError.refused(Self.standaloneContextChangedSentence)
    }
    let freshRouteMatches = ledger.hosts.filter { HostMatch.sameStandaloneBinding($0, binding) }
    guard freshRouteMatches.count <= 1 else { throw StandaloneRelayError.identityConflict }
    let existing = freshRouteMatches.first
    if let existing,
       HostMatch.standaloneIdentityConflict(
         existing: existing, newDeviceID: deviceID,
         newHostPublicKey: verifiedPin?.hostPublicKey,
         newHostIdentity: verifiedPin?.hostIdentity ?? observedIdentity) {
      log.write("HOST", "standalone pairing refused: device or host pin conflicts with saved host record")
      throw StandaloneRelayError.identityConflict
    }
    try requireRoomForStandalone(binding: binding)
    let previous = ledger.active
    let keptVaultID: String = {
      guard let value = existing?.vaultHostID, !value.isEmpty else { return PairedHost.mintVaultHostID() }
      return value
    }()
    let storedDialOrigin = binding.lanURL?.absoluteString ?? binding.publicOrigin
    let host = PairedHost(
      id: existing?.id ?? PairedHost.mintID(),
      alias: existing?.alias ?? PairedHost.defaultAlias(forOrigin: binding.publicOrigin),
      origin: storedDialOrigin,
      relayOrigin: binding.publicOrigin,
      deviceID: deviceID,
      pairedAt: existing?.pairedAt ?? Date(),
      lastUsedAt: Date(),
      lastSessionID: existing?.lastSessionID,
      vaultHostID: keptVaultID,
      hostPublicKey: verifiedPin?.hostPublicKey ?? existing?.hostPublicKey,
      hostIdentity: verifiedPin?.hostIdentity ?? existing?.hostIdentity,
      securePinned: verifiedPin?.securePinned ?? existing?.securePinned ?? false,
      relayProvider: StandaloneRelay.provider,
      publicOrigin: binding.publicOrigin,
      routeId: binding.routeId,
      relayPin: binding.pin)
    let commitRequest = StandaloneCommitRequest(
      host: host, token: credential, replacingID: existing?.id,
      attemptGeneration: attemptGeneration, startingActiveID: startingActiveID)
    let switched = await move(
      to: host.id, leaving: previous, landing: .remembered,
      forceFreshClient: true, standaloneCommit: commitRequest)
    guard lastPairingCommitError == nil,
          let committedHost = ledger.host(id: host.id) else {
      if let failure = lastPairingCommitError {
        if failure is CancellationError { throw CancellationError() }
        throw failure
      }
      throw HostPairingError.refused(Self.standaloneContextChangedSentence)
    }
    log.write("HOST", "paired with \(committedHost.alias) (\(committedHost.id)) on personal relay route")
    // Local store switch is already committed; vault upload targets this explicit host snapshot only.
    await rememberStandalonePairing(for: committedHost, token: credential, deviceID: deviceID)
    if !switched {
      log.write("HOST", "personal relay pairing committed on \(committedHost.id), but a newer switch superseded landing")
    }
  }

  private func rememberStandalonePairing(for host: PairedHost, token: String, deviceID: String) async {
    guard !host.vaultHostID.isEmpty, case .valid = host.standaloneGroup,
          let origin = URL(string: host.origin), let publicOrigin = host.publicOrigin,
          !token.isEmpty, !deviceID.isEmpty, deviceID != "unknown" else {
      log.write("VAULT", "personal relay vault upload skipped: committed host snapshot incomplete")
      return
    }
    do {
      try await pairingVault.save(PairingEntry(
        hostID: host.vaultHostID,
        origin: origin,
        relayOrigin: host.relayOrigin.flatMap(URL.init(string:)) ?? URL(string: publicOrigin),
        token: token,
        deviceID: deviceID,
        alias: host.alias,
        savedAt: Date(),
        hostPublicKey: host.hostPublicKey,
        hostIdentity: host.hostIdentity,
        securePinned: host.securePinned,
        relayProvider: host.relayProvider,
        publicOrigin: host.publicOrigin,
        routeId: host.routeId,
        relayPin: host.relayPin))
      log.write("VAULT", "personal relay pairing sealed and uploaded for \(host.alias)")
    } catch {
      log.write("VAULT", "personal relay pairing for \(host.alias) not saved to the account: \(Self.sentence(for: error))")
    }
  }

  private func requireRoomForStandalone(binding: StandaloneRelayBinding) throws {
    let tier = account.entitlement?.tier ?? .free
    let replacing = ledger.hosts.contains { HostMatch.sameStandaloneBinding($0, binding) }
    let beside = ledger.hosts.count - (replacing ? 1 : 0)
    guard HostQuota.canAdd(hostCount: beside, tier: tier) else {
      throw HostQuotaError.needsSubscription(limit: HostQuota.limit(for: tier) ?? 0)
    }
  }
  @discardableResult
  func forgetHost(_ id: String) async -> Bool {
    guard let host = ledger.host(id: id) else { return false }
    let wasActive = ledger.activeID == id
    if wasActive, let successor = ledger.hosts.first(where: { $0.id != id }) {
      let switched = await switchHost(to: successor.id)
      guard switched, ledger.activeID == successor.id, ledger.activeID != id else {
        // Switch was refused: never forget credentials while still standing on that active host.
        log.write("HOST", "forget deferred: active host did not move to successor; local credentials kept")
        return false
      }
    }
    do {
      try ledger.forget(id)
    } catch {
      log.write("HOST", "forgetting \(host.alias) failed at the Keychain: \(Self.sentence(for: error))")
      return false
    }
    ledgerWrote()
    await hostAggregation?.removeHost(id)
    pushRegistrar?.hostForgotten(id)
    pushRegistrar?.syncAllPairedHostsSoon()
    log.write("HOST", "forgot \(host.alias) (\(id)) locally; its row and both Keychain items are gone (no remote devices.revoke was sent)")
    if wasActive, ledger.activeID == nil {
      rebuildGeneration &+= 1
      if host.hasRelayBindingMetadata {
        let pair = OriginFailover(relay: Self.defaultOrigin)
        relayOrigin = pair.relay; lanOrigin = nil; activeOrigin = Self.defaultOrigin; originDraft = ""
        OriginLedger.setRelay(nil)
        await rebuildStores(
          pair: pair, credentialVault: PairingHandshakeVault(), cache: nil,
          generation: rebuildGeneration, reason: "last personal relay forgotten locally",
          bindingBlocked: false, cacheHostID: nil)
      } else {
        let pair = Self.pair(for: host)
        await rebuildStores(
          pair: pair, credentialVault: PairingHandshakeVault(), cache: nil,
          generation: rebuildGeneration, reason: "last host forgotten locally",
          cacheHostID: nil)
      }
    }
    guard !host.vaultHostID.isEmpty else { return true }
    do {
      try await pairingVault.delete(hostID: host.vaultHostID)
      log.write("VAULT", "removed the account's record for \(host.alias)")
    } catch {
      log.write("VAULT", "the account's record for \(host.alias) was not removed: "
        + Self.sentence(for: error))
    }
    return true
  }
  private func adoptHostsFromAccount() async {
    guard account.isSignedIn else { return }
    let entries: [PairingEntry]
    do {
      entries = try await pairingVault.restoreAll()
    } catch {
      log.write("VAULT", "the account's hosts were not read: \(Self.sentence(for: error))")
      return
    }
    let missing = VaultAdoption.missing(entries, local: ledger.hosts)
    guard !missing.isEmpty else { return }
    let held = ledger.activeID
    var adopted = 0
    for entry in missing {
      let fallbackAliasOrigin = entry.publicOrigin ?? entry.origin.absoluteString
      let host = PairedHost(
        id: PairedHost.mintID(),
        alias: entry.alias ?? PairedHost.defaultAlias(forOrigin: fallbackAliasOrigin),
        origin: entry.origin.absoluteString,
        relayOrigin: entry.relayOrigin?.absoluteString,
        deviceID: entry.deviceID,
        pairedAt: entry.savedAt,
        lastUsedAt: entry.savedAt,
        vaultHostID: entry.hostID,
        hostPublicKey: entry.hostPublicKey,
        hostIdentity: entry.hostIdentity,
        securePinned: entry.securePinned,
        relayProvider: entry.relayProvider,
        publicOrigin: entry.publicOrigin,
        routeId: entry.routeId,
        relayPin: entry.relayPin)
      do {
        if HostMatch.standaloneVaultEntryConflict(entry: entry, local: ledger.hosts) {
          log.write("VAULT", "vault host \(host.alias) skipped: device identity conflicts with a saved route; local credential kept")
          continue
        }
        try ledger.add(host, token: entry.token)
        adopted += 1
      } catch {
        log.write("VAULT", "host \(host.alias) was not kept: \(Self.sentence(for: error))")
      }
    }
    if let held { try? ledger.setActive(held) }
    ledgerWrote()
    log.write("VAULT", "adopted \(adopted) host(s) from the account; "
      + (held != nil ? "the active host stands" : "this phone had none, so the first is its address"))
    guard held == nil,
          let first = ledger.hosts.first(where: { !$0.standaloneGroup.isInvalid })?.id
            ?? ledger.activeID else { return }
    await switchHost(to: first)
  }
  private func rebuildStores(
    pair: OriginFailover,
    credentialVault: any DeviceCredentialVault,
    cache: LaunchCache?,
    generation: Int,
    reason: String,
    reusingClient: BridgeClient? = nil,
    standalone: StandaloneRelayBinding? = nil,
    bindingBlocked: Bool = false,
    cacheHostID: String? = nil
  ) async {
    store.stop()
    pushRegistrar?.hostChanged()
    OriginLedger.setAnnouncement(nil)
    let wired = Self.makeStores(
      relay: pair.relay,
      lan: pair.lan,
      pinnedOrigin: pair.pinned,
      relayTier: Self.relayTierPolicy(account: account),
      log: log,
      secrets: secrets,
      credentialVault: credentialVault,
      launchCache: cache,
      customStunServers: parseCustomStunServers(customStunServersDraft),
      existingClient: reusingClient,
      standalone: standalone,
      bindingBlocked: bindingBlocked,
      cacheHostID: cacheHostID)
    store = wired.sessions
    board = wired.board
    jobs = wired.jobs
    squads = wired.squads
    bridge = wired.client
    launchCache = cache
    await observeColdLink(bridge)
    guard generation == rebuildGeneration else { return }
    await store.adoptStoredToken()
    guard generation == rebuildGeneration else { return }
    store.start()
    if let reusingClient, await reusingClient.state().isLive {
      await store.adoptExternalLink(await reusingClient.state())
      await store.refreshSessions()
    }
    await hostAggregation?.sync(hosts: hosts, activeID: ledger.activeID)
    wirePushMultiHost()
    pushRegistrar?.syncAllPairedHostsSoon()
    rebindSharedSnapshot(reason: reason)
  }
  private func rememberLandingOfActiveHost() {
    guard let active = ledger.activeID else { return }
    if let landing = store.selectedSessionID {
      log.write("HOST", "noting \(active) was left on \(landing)")
    }
    ledger.recordLanding(sessionID: store.selectedSessionID, for: active)
  }
  private func requireRoomForOneMoreHost(at address: URL, relay: URL?) throws {
    let tier = account.entitlement?.tier ?? .free
    let replacing = ledger.hosts.contains { HostMatch.sameHost($0, as: address, relay: relay, deviceID: nil) }
    let beside = ledger.hosts.count - (replacing ? 1 : 0)
    guard HostQuota.canAdd(hostCount: beside, tier: tier) else {
      let limit = HostQuota.limit(for: tier) ?? 0
      log.write("HOST", "pairing refused: this phone keeps \(limit) host(s) on \(tier.rawValue)"
        + " and already holds \(ledger.hosts.count)")
      throw HostQuotaError.needsSubscription(limit: limit)
    }
  }
  private static func pair(for host: PairedHost) -> OriginFailover {
    OriginFailover.forHost(host, launched: launchedOrigin(), fallback: defaultOrigin)
  }
  private var pushRegistrar: PushRegistrar? { PushRegistrar.current }
  private static func sentence(for error: any Error) -> String {
    (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription
  }
  var boardRunningCount: Int {
    let tasks = board.snapshot?.tasks ?? []
    return tasks.filter { $0.isOnBoard && ($0.column == .running || $0.hasOpenExecution) }.count
  }
  private static func makeStores(
    relay: URL,
    lan: URL?,
    pinnedOrigin: Bool = false,
    relayTier: RelayTierPolicy,
    log: EventLog,
    secrets: SecretStore,
    credentialVault: any DeviceCredentialVault,
    launchCache: LaunchCache?,
    customStunServers: [StunEndpoint] = [],
    existingClient: BridgeClient? = nil,
    standalone: StandaloneRelayBinding? = nil,
    bindingBlocked: Bool = false,
    cacheHostID: String? = nil
  ) -> (
    sessions: SessionStore, board: BoardStore, jobs: JobsStore, squads: SquadsStore,
    client: BridgeClient
  ) {
    let effectiveStandalone = bindingBlocked ? nil : standalone.map { $0.with(lanHint: lan?.absoluteString) }
    let client = existingClient ?? BridgeClient(
      configuration: BridgeConfiguration(
        origin: relay, lanOrigin: bindingBlocked ? nil : lan,
        pinnedOrigin: bindingBlocked ? true : pinnedOrigin, customStunServers: customStunServers,
        standalone: effectiveStandalone, bindingBlocked: bindingBlocked),
      log: log, relayTier: (effectiveStandalone != nil || bindingBlocked) ? .inert : relayTier,
      routeRaceConfig: RouteRaceConfig(
        maxInFlightProbes: 4, maxSameOriginInFlight: 1,
        staggerMs: 100, tierGraceMs: 400, dialBudgetMs: 5_000, cooldownMs: 10_000,
        relayFallbackAfterMs: 400))
    let sessions = SessionStore(
      client: client,
      log: log,
      secrets: secrets,
      credentialVault: credentialVault,
      cache: TranscriptCache.forHost(cacheHostID),
      launchCache: launchCache,
      usageTransport: usageTransport(log: log)
    )
    #if DEBUG
      sessions.armUsageFixtureFromLaunch()
    #endif
    let board = BoardStore(transport: client, log: log, launchCache: launchCache)
    let jobs = JobsStore(transport: jobsTransport(log: log) ?? client, log: log)
    let squads = SquadsStore(
      transport: client,
      capabilities: { sessions.hostCapabilities },
      log: log)
    sessions.attachBoard(board)
    sessions.attachJobs(jobs)
    return (sessions, board, jobs, squads, client)
  }
  private static func relayTierPolicy(account: AccountStore) -> RelayTierPolicy {
    RelayTierPolicy(
      follows: { await account.followsRelayAnnouncement },
      grant: { await account.relayGrant() })
  }
  private static func usageTransport(log: EventLog) -> (any UsageTransport)? {
    #if DEBUG
    return UsageFixture.armedTransport(log: log)
    #else
    return nil
    #endif
  }
  private static func jobsTransport(log: EventLog) -> (any JobsTransport)? {
    #if DEBUG
    return JobsFixture.armedTransport(log: log)
    #else
    return nil
    #endif
  }
  func pair(withCode raw: String) async -> Bool {
    do {
      try await pairHost(withCode: raw)
      return true
    } catch {
      log.write("PAIR", "not paired: \(Self.sentence(for: error))")
      return false
    }
  }
  private func linkIsLive(_ link: SessionStore, within seconds: Double) async -> Bool {
    let deadline = Date().addingTimeInterval(seconds)
    while Date() < deadline {
      if Task.isCancelled { return false }
      if link.link.isLive { return true }
      if case .failed = link.link { return false }
      try? await Task.sleep(for: .milliseconds(200))
      if Task.isCancelled { return false }
    }
    return !Task.isCancelled && link.link.isLive
  }
  private func linkIsLive(within seconds: Double) async -> Bool { await linkIsLive(store, within: seconds) }
  private let sharedSnapshots = SharedSnapshotStore()
  private var lastSharedSnapshot: SharedSnapshot?
  private var sharedSnapshotWatch = WatchBinding()
  private var sharedSnapshotTask: Task<Void, Never>?
  private static let sharedSnapshotDelay = Duration.milliseconds(750)
  func beginSharedSnapshot() { rebindSharedSnapshot(reason: "launch") }
  private func rebindSharedSnapshot(reason: String) {
    sharedSnapshotWatch.disarm()
    sharedSnapshotTask?.cancel()
    sharedSnapshotTask = nil
    writeSharedSnapshot(reason: reason, force: true)
    armSharedSnapshotWatch()
    ActivityDriver.shared.start(
      store: store, log: log, jobs: { [weak self] in self?.jobs.jobs ?? [] })
  }
  func flushSharedSnapshot(reason: String) {
    sharedSnapshotTask?.cancel()
    sharedSnapshotTask = nil
    writeSharedSnapshot(reason: reason)
  }
  private func armSharedSnapshotWatch() {
    let observed = store
    guard sharedSnapshotWatch.needsArming(for: observed) else { return }
    sharedSnapshotWatch.armed(observed)
    withObservationTracking {
      _ = observed.sessions
      _ = observed.questions
      _ = observed.link
    } onChange: { [weak self] in
      Task { @MainActor in
        self?.sharedSnapshotWatch.release(observed)
        self?.scheduleSharedSnapshot()
      }
    }
  }
  private func scheduleSharedSnapshot() {
    armSharedSnapshotWatch()
    guard sharedSnapshotTask == nil else { return }
    sharedSnapshotTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: Self.sharedSnapshotDelay)
      guard let self, !Task.isCancelled else { return }
      self.sharedSnapshotTask = nil
      self.writeSharedSnapshot(reason: "state changed")
    }
  }
  private func writeSharedSnapshot(reason: String, force: Bool = false) {
    let snapshot = SharedSnapshot(roster: store.sessions, questions: store.questions, link: store.link, names: store.titles)
    if !force, let last = lastSharedSnapshot,
       last.sessions == snapshot.sessions,
       last.questions == snapshot.questions,
       last.connection == snapshot.connection { return }
    do {
      try sharedSnapshots.write(snapshot)
      lastSharedSnapshot = snapshot
      log.write("SNAP", String(
        format: "wrote the shared snapshot (%@): %d session(s), %d question(s), link %@",
        reason,
        snapshot.sessions.count,
        snapshot.questions.count,
        snapshot.connection.state.rawValue))
      WidgetCenter.shared.reloadTimelines(ofKind: "WhaleLock")
      WidgetCenter.shared.reloadTimelines(ofKind: "WhaleRoster")
      ControlCenter.shared.reloadControls(ofKind: "WhaleOpen")
    } catch {
      log.write("SNAP", "shared snapshot NOT written (\(reason)): \(error)")
    }
  }
  private var interruptDrainInFlight = false
  private var interruptForeground: (any NSObjectProtocol)?
  func drainLiveInterrupts(reason: String) async {
    guard !interruptDrainInFlight else { return }
    interruptDrainInFlight = true
    defer { interruptDrainInFlight = false }
    await LiveInterruptDrain.run(log: log, reason: reason)
  }
  private func observeInterruptForeground() {
    guard interruptForeground == nil else { return }
    interruptForeground = NotificationCenter.default.addObserver(
      forName: UIApplication.didBecomeActiveNotification,
      object: nil,
      queue: .main
    ) { [weak self] _ in
      Task { @MainActor in
        await self?.drainLiveInterrupts(reason: "foreground")
        self?.hostAggregation?.setForeground(true)
        self?.pushRegistrar?.syncAllPairedHostsSoon()
      }
    }
    NotificationCenter.default.addObserver(
      forName: UIApplication.didEnterBackgroundNotification,
      object: nil, queue: .main
    ) { [weak self] _ in
      Task { @MainActor in self?.hostAggregation?.setForeground(false) }
    }
  }
  func open(url: URL) {
    let requestedHostID = HostDeepLink.hostID(from: url)
    let requestedHostTag = HostDeepLink.hostTag(from: url)
    let requestedAID = HostDeepLink.approvalID(from: url)
    let requestedKey = HostDeepLink.questionKey(from: url)
    let hostRouted = requestedHostID != nil || requestedHostTag != nil
    let parseURL = hostRouted ? HostDeepLink.urlRemovingApprovalAndHost(url) : url
    let link: DeepLink
    do {
      link = try DeepLink.parse(parseURL)
    } catch {
      log.write("DEEP", "ignored \(url.absoluteString): \(error)")
      return
    }
    log.write("DEEP", "\(url.absoluteString) -> \(link)")
    if case .session(let id) = link, hostRouted {
      Task {
        await self.landOnHostRoutedSession(
          sessionID: id, requestedHostID: requestedHostID, hostTag: requestedHostTag,
          approvalID: requestedAID, questionKey: requestedKey)
      }
      return
    }
    land(link)
  }

  private func landOnHostRoutedSession(
    sessionID: String, requestedHostID: String?, hostTag: String?,
    approvalID: String?, questionKey: String?
  ) async {
    var targetHostID: String? = nil
    if let requestedHostID {
      guard ledger.host(id: requestedHostID) != nil else {
        deepLinkNotice = AppNotice(kind: .notice, failure: DSFailure(
          title: "That device is no longer paired on this phone"))
        return
      }
      targetHostID = requestedHostID
    } else if let hostTag {
      targetHostID = await resolveHostID(forTag: hostTag, sessionID: sessionID)
    }
    guard let target = targetHostID else {
      if let questionKey { pendingAnswerKey = questionKey }
      if let approvalID, let url = DeepLink.approvalURL(sessionID: sessionID, approvalID: approvalID) {
        _ = try? DeepLink.parse(url)
      }
      await landOnSession(sessionID, why: "hostTag link")
      return
    }
    if target != activeHost?.id {
      await switchHost(to: target, landing: .none)
      guard activeHost?.id == target else { return }
    }
    if !store.link.isLive { _ = await linkIsLive(within: 10) }
    if !store.sessions.contains(where: { $0.id == sessionID }) { await store.refreshSessions() }
    guard store.sessions.contains(where: { $0.id == sessionID }) else {
      let alias = activeHost?.alias ?? target
      deepLinkNotice = AppNotice(kind: .notice, failure: DSFailure(
        title: "That session is not on \(alias)"))
      log.write("DEEP", "host-routed link: \(sessionID) is not in \(target)'s roster; not opening another Mac's session")
      return
    }
    if let questionKey { pendingAnswerKey = questionKey }
    if let approvalID, let url = DeepLink.approvalURL(sessionID: sessionID, approvalID: approvalID) {
      // DeepLink.parse records the exact aid in ApprovalDeepLinkInbox synchronously before navigation.
      _ = try? DeepLink.parse(url)
    }
    pendingSessionPush = sessionID
  }

  private func resolveHostID(forTag tag: String, sessionID: String) async -> String? {
    if let byLedger = ledger.hostID(forTag: tag) { return byLedger }
    let tagged = [activeHostSummary] + Array(hostSummaries.values)
    let matches = Array(Set(tagged.filter { $0.hostTag == tag }.map(\.hostID)))
    if matches.count == 1 { return matches[0] }
    let holders = [activeHostSummary] + Array(hostSummaries.values)
    let bySession = holders.filter { summary in summary.sessions.contains { $0.sessionID == sessionID } }.map(\.hostID)
    if bySession.count == 1 { return bySession[0] }
    await hostAggregation?.refreshAll(manual: true)
    let after = [activeHostSummary] + Array(hostSummaries.values)
    let refreshed = Array(Set(after.filter { summary in
      (tag.isEmpty ? false : summary.hostTag == tag) || summary.sessions.contains { $0.sessionID == sessionID }
    }.map(\.hostID)))
    if refreshed.count == 1 { return refreshed[0] }
    return nil
  }
  private func land(_ link: DeepLink) {
    switch link {
    case .root:
      if let held = pendingAnswerKey {
        pendingAnswerKey = nil
        log.write("DEEP", "dropped the held answer key \(held): this link names no page")
      }
      if runningRequest != nil {
        runningRequest = nil
        log.write("DEEP", "dropped the held running request: this link names no list")
      }
      log.write("DEEP", "root link: back to the roster, no further navigation")
      showRosterRequest = true
    case .running(let focus):
      runningRequest = RunningRequest(focus: focus)
      showRosterRequest = true
      log.write("DEEP", "running list requested, focus \(focus ?? "-")")
      if let focus, store.link.isLive, !store.sessions.contains(where: { $0.id == focus }) {
        Task { await followFocusToItsHost(focus) }
      }
    case .session(let id): openSession(id, why: "session link")
    case .new(let workspace, let preset): seedCreateSheet(workspace: workspace, preset: preset)
    case .answer(let sessionID, let key):
      pendingAnswerKey = key
      openSession(sessionID, why: "answer link")
      log.write("DEEP", "question \(key) is on that page")
    case .send(let draft): deliverShare(draftID: draft)
    }
  }
  private func seedCreateSheet(workspace: String?, preset: String?) {
    if let workspace { UserDefaults.standard.set(workspace, forKey: Self.createWorkspaceKey) }
    if let preset { UserDefaults.standard.set(preset, forKey: Self.createPresetKey) }
    pendingCreateSeed = CreateSeed(workspace: workspace, preset: preset)
    log.write("DEEP", "create sheet seeded: workspace=\(workspace ?? "-") preset=\(preset ?? "-")")
  }
  private func openSession(_ id: String, why: String) {
    Task { await landOnSession(id, why: why) }
  }
  private func landOnSession(_ id: String, why: String) async {
    if !store.link.isLive {
      let live = await linkIsLive(within: 10)
      log.write("DEEP", "\(why): link \(live ? "live" : "still down"), landing \(id)")
    }
    if !store.sessions.contains(where: { $0.id == id }) {
      await store.refreshSessions()
      if !store.sessions.contains(where: { $0.id == id }) {
        let asked = await askOtherHosts(about: id)
        if case .there(let hostID) = asked.verdict {
          log.write("DEEP", "\(why): \(id) is on \(hostID); switching there instead of stating its loss")
          await switchHost(to: hostID, landing: .none)
          guard activeHost?.id == hostID else { return }
          if !store.link.isLive {
            let live = await linkIsLive(within: 10)
            log.write("DEEP", "\(why): switched to \(hostID); link "
              + "\(live ? "live" : "still down") when the page was pushed")
          }
        } else {
          let rosterAnswered = store.link.isLive && store.errorMessage == nil
          if rosterAnswered {
            deepLinkNotice = AppNotice(kind: .notice, failure: DSFailure(title: "That session is no longer on the host"))
            log.write("DEEP", "\(why): \(id) is not on this Mac (\(asked.summary)); stated instead of opened")
            return
          }
        }
      }
    }
    let retired = await store.refreshPendingQuestions(reason: "link landing")
    if retired.contains(where: { $0.hasPrefix("\(id)/") }) {
      questionNotice = Self.questionGoneSentence
      log.write("DEEP", "\(why): the question this phone held for \(id) is gone from the host")
    }
    pendingSessionPush = id
    log.write("DEEP", "\(why): pushing \(id); the page opens it")
  }
  private struct OthersAsked {
    let count: Int
    let verdict: SessionHome.Verdict
    var summary: String {
      switch verdict {
      case .there(let hostID): return "another Mac (\(hostID)) holds it"
      case .nowhere:
        return count == 0 ? "this phone remembers no other Mac" : "\(count) other Mac(s) do not hold it"
      case .unknown(let silent): return "\(silent.count) other Mac(s) did not answer"
      }
    }
  }
  private func askOtherHosts(about session: String) async -> OthersAsked {
    let active = activeHost?.id
    let others = hosts.filter { $0.id != active }
    guard !others.isEmpty else { return OthersAsked(count: 0, verdict: .nowhere) }
    if let pool = hostAggregation {
      await pool.sync(hosts: hosts, activeID: active)
      var built: [String: any OpsTransport] = [:]
      for host in others { if let transport = pool.transport(for: host.id) { built[host.id] = transport } }
      // The resolver runs its probe concurrently, so it may only capture an immutable map.
      let transports = built
      let verdict = await SessionHome.resolve(in: others.map(\.id)) { hostID in
        guard let transport = transports[hostID] else { return .unreachable }
        if let client = transport as? BridgeClient {
          let deadline = ContinuousClock.now + .seconds(5)
          while !(await client.state().isLive) {
            if Task.isCancelled || ContinuousClock.now >= deadline { return .unreachable }
            try? await Task.sleep(for: .milliseconds(120))
          }
        }
        do {
          let body = try await transport.opsRequest(ProtocolV1.Method.sessionList, payload: .object([:]))
          return RemoteSession.list(from: body).contains { $0.id == session } ? .holds : .absent
        } catch { return .unreachable }
      }
      log.write("HOST", "asked \(others.count) other Mac(s) via persistent pool links about \(session): \(verdict)")
      return OthersAsked(count: others.count, verdict: verdict)
    }
    let probe = HostRosterProbe(secrets: secrets, log: log)
    let verdict = await SessionHome.resolve(in: others.map(\.id)) { [probe] hostID in
      guard let host = others.first(where: { $0.id == hostID }) else { return .unreachable }
      return await probe.answer(for: host, session: session)
    }
    log.write("HOST", "asked \(others.count) other Mac(s) about \(session): \(verdict)")
    return OthersAsked(count: others.count, verdict: verdict)
  }
  func hostHolding(_ session: String) async -> PairedHost? {
    guard case .there(let hostID) = await askOtherHosts(about: session).verdict else { return nil }
    return hosts.first { $0.id == hostID }
  }
  private func followFocusToItsHost(_ id: String) async {
    await store.refreshSessions()
    guard store.link.isLive, !store.sessions.contains(where: { $0.id == id }) else { return }
    let asked = await askOtherHosts(about: id)
    guard case .there(let hostID) = asked.verdict, hostID != activeHost?.id else { return }
    log.write("DEEP", "running focus \(id) is on \(hostID); switching there")
    await switchHost(to: hostID, landing: .none)
    guard activeHost?.id == hostID else {
      log.write("DEEP", "focus switch to \(hostID) refused; staying on current host")
      return
    }
  }
  func readFactsAfterPush(_ reading: PushRefresh.Reading) async {
    if reading.roster { await store.refreshSessions() }
    if reading.questions {
      let retired = await store.refreshPendingQuestions(reason: "push arrival")
      if !retired.isEmpty {
        log.write("PUSH", "the host no longer holds \(retired.count) card(s) this phone had "
          + "(\(retired.prefix(3).joined(separator: ", "))); they left the ledger")
      }
    }
    if reading.page { await store.refreshTranscript() }
  }
  private func awaitOpenSession(_ id: String, within seconds: Double) async -> Bool {
    let deadline = Date().addingTimeInterval(seconds)
    while Date() < deadline {
      if store.selectedSessionID == id { return true }
      try? await Task.sleep(for: .milliseconds(120))
    }
    return store.selectedSessionID == id
  }
  private static let shareExpiredSentence = AppNotice(
    kind: .action,
    failure: DSFailure(title: String(localized: "That share expired"), detail: shareAgain))
  private static let shareAgain = String(localized: "Share it again from the app it came from.")
  private func deliverShare(draftID: String) {
    Task { await landOnShare(draftID) }
  }
  private func landOnShare(_ draftID: String) async {
    let drafts = ShareDraftStore()
    let draft: ShareDraft
    do {
      guard let found = try drafts.read(draftID: draftID) else {
        log.write("DEEP", "share \(draftID) is not in the container")
        deepLinkNotice = Self.shareExpiredSentence
        return
      }
      draft = found
    } catch {
      log.write("DEEP", "share \(draftID) cannot be read: \(error)")
      deepLinkNotice = Self.shareExpiredSentence
      return
    }
    guard !ShareDraftStore.isExpired(draft) else {
      log.write("DEEP", "share \(draftID) expired")
      deepLinkNotice = Self.shareExpiredSentence
      return
    }
    let text = [draft.text, draft.url]
      .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
      .filter { !$0.isEmpty }.joined(separator: "\n")
    let directory = drafts.directoryURL
    var attachments: [DraftAttachment] = []
    var unreadable: [String] = []
    for image in draft.images {
      if let directory,
        let attachment = AttachmentLoader.draft(fromFile: directory.appendingPathComponent(image.fileName))
      {
        attachments.append(attachment)
      } else { unreadable.append(image.fileName) }
    }
    guard unreadable.isEmpty else {
      deepLinkNotice = AppNotice(
        kind: .failure,
        failure: DSFailure(
          title: String(localized: "That share's images couldn't be read"),
          detail: Self.shareAgain))
      log.write("DEEP", "share \(draftID): \(unreadable.count) image(s) unreadable; nothing was sent")
      return
    }
    guard !text.isEmpty || !attachments.isEmpty else {
      log.write("DEEP", "share \(draftID) carried nothing to send")
      deepLinkNotice = AppNotice(kind: .notice, failure: DSFailure(title: "That share was empty"))
      return
    }
    await landOnSession(draft.sessionID, why: "share link")
    guard await awaitOpenSession(draft.sessionID, within: 10) else {
      reportShareFailure(DSFailure(title: String(localized: "That share's session didn't open"), detail: Self.shareAgain))
      log.write("DEEP", "share \(draftID): \(draft.sessionID) never opened; nothing was sent")
      return
    }
    for attachment in attachments { store.addAttachment(attachment) }
    guard store.pendingAttachments.count == attachments.count else {
      reportShareFailure(DSFailure(title: String(localized: "That share's images didn't attach"), detail: Self.shareAgain))
      log.write("DEEP", "share \(draftID): attachments refused by the composer; nothing was sent")
      return
    }
    let readiness = await preflightLongRunReadiness()
    guard readiness.canProceed else {
      reportShareFailure(DSFailure(title: "Host is not ready for a long run", detail: readiness.summary))
      return
    }
    guard await store.send(text) else {
      let reason = store.errorMessage ?? store.composerError ?? "the host did not take it"
      reportShareFailure(DSFailure(title: String(localized: "That share didn't send"), detail: Self.shareAgain, raw: reason))
      log.write("DEEP", "share \(draftID) was not sent: \(reason)")
      return
    }
    deleteShareDraft(draft)
    log.write("DEEP", "share \(draftID) sent to \(draft.sessionID) with \(attachments.count) attachment(s)")
  }
  private func reportShareFailure(_ failure: DSFailure) {
    let notice = AppNotice(kind: .failure, failure: failure)
    if store.selectedSessionID == nil {
      deepLinkNotice = notice
    } else { shareNotice = notice }
  }
  private func deleteShareDraft(_ draft: ShareDraft) {
    let drafts = ShareDraftStore()
    guard let directory = drafts.directoryURL else { return }
    let files = FileManager.default
    try? files.removeItem(at: directory.appendingPathComponent(draft.id + ShareDraft.fileNameSuffix))
    for image in draft.images { try? files.removeItem(at: directory.appendingPathComponent(image.fileName)) }
  }
  // MARK: - Multi-host foreground aggregation & readiness
  var activeHostSummary: HostAggregateSummary {
    let hostID = activeHost?.id ?? ""
    let tag = activeHost.flatMap { ledger.hostTag(for: $0.id) }
    return HostAggregateSummary.build(
      hostID: hostID, isLive: store.link.isLive, linkWord: store.link.word,
      sessions: store.sessions, approvals: store.pendingApprovalPrompts, questions: store.questions,
      jobs: jobs.jobs, hostTag: tag, lastUpdatedAt: Date(),
      failureText: store.link.isLive ? nil : store.errorMessage)
  }
  var hostOverview: MultiHostOverview {
    let activeID = activeHost?.id
    var all = hostSummaries.values.filter { $0.hostID != activeID }
    if activeHost != nil { all.append(activeHostSummary) }
    var aliases: [String: String] = [:]
    for host in hosts { aliases[host.id] = hostDisplayName(host) }
    return MultiHostAggregator.overview(
      summaries: Array(all), aliases: aliases, preferredOrder: hosts.map(\.id))
  }
  func openHostTodo(_ item: HostTodoItem) async {
    if let url = item.deepLinkURL {
      open(url: url)
    } else if ledger.host(id: item.hostID) != nil, item.hostID != activeHost?.id {
      let switched = await switchHost(to: item.hostID, landing: .none)
      guard switched, activeHost?.id == item.hostID else { return }
    } else if item.hostID == activeHost?.id {
      showRosterRequest = true
    }
  }
  func hostSummary(for id: String) -> HostAggregateSummary {
    if id == activeHost?.id { return activeHostSummary }
    return hostSummaries[id] ?? HostAggregateSummary(
      hostID: id, isLive: false, linkWord: String(localized: "remembered"), hostTag: ledger.hostTag(for: id))
  }

  private func setupHostAggregation() {
    guard hostAggregation == nil else { return }
    let relayPolicy = Self.relayTierPolicy(account: account)
    let vaultSecrets = secrets
    let poolLog = log
    let customStun = parseCustomStunServers(UserDefaults.standard.string(forKey: Self.customStunServersKey) ?? "")
    let pool = HostAggregationStore(
      policy: HostRefreshPolicy(autoInterval: 20, eventMinimumGap: 10), log: log
    ) { host in
      let vault = HostCredentialVault(hostID: host.id, secrets: vaultSecrets)
      guard let token = try vault.loadDeviceToken(), !token.isEmpty else { throw HostPairingError.noToken }
      if host.standaloneGroup == .invalid {
        throw HostPairingError.standalone(.incompleteBinding)
      }
      if !host.hasRelayBindingMetadata, Self.normalise(host.origin) == nil {
        throw HostPairingError.unusableOrigin(host.origin)
      }
      let configuration = BridgeConfiguration.forHost(host, token: token, customStunServers: customStun)
      let policy = host.hasRelayBindingMetadata ? RelayTierPolicy.inert : relayPolicy
      return BridgeClient(
        configuration: configuration,
        log: poolLog, requestTimeout: .seconds(12), relayTier: policy,
        secureOptions: SecureBridgeOptions.forHost(host))
    }
    pool.onSummariesChanged = { [weak self] map in self?.hostSummaries = map }
    pool.onHostTag = { [weak self] hostID, tag in
      guard let self else { return }
      self.ledger.recordHostTag(tag, for: hostID)
      self.ledgerWrote()
    }
    pool.onLinksBecameLive = { [weak self] in self?.pushRegistrar?.syncAllPairedHostsSoon() }
    hostAggregation = pool
    pool.start()
    Task {
      await pool.sync(hosts: hosts, activeID: ledger.activeID)
      await recordActiveHostTagIfNeeded()
    }
  }

  private func wirePushMultiHost() {
    pushRegistrar?.configureMultiHost(
      hosts: { [weak self] in self?.hosts ?? [] },
      activeHostID: { [weak self] in self?.ledger.activeID },
      hostIDForTag: { [weak self] tag in self?.ledger.hostID(forTag: tag) },
      mainTransport: { [weak self] in self?.jobs.opsTransport },
      poolTransport: { [weak self] hostID in self?.hostAggregation?.transport(for: hostID) },
      livePoolTransport: { [weak self] hostID, seconds in
        await self?.hostAggregation?.transportIfLive(for: hostID, within: seconds)
      },
      refreshHostAggregate: { [weak self] hostID in
        await self?.hostAggregation?.refresh(hostID: hostID, manual: true)
      })
    Task { await recordActiveHostTagIfNeeded() }
  }

  private var activeTagAttemptAt: Date?
  private func recordActiveHostTagIfNeeded() async {
    guard let active = activeHost, store.link.isLive,
          let transport = jobs.opsTransport else { return }
    if ledger.hostTag(for: active.id) != nil { return }
    let now = Date()
    if let last = activeTagAttemptAt, now.timeIntervalSince(last) < 30 { return }
    activeTagAttemptAt = now
    if !store.hostCapabilities.isEmpty, !store.hostCapabilities.contains(ProtocolV1.hostOpsCapability) { return }
    if let body = try? await transport.opsRequest(ProtocolV1.Method.hostReadiness, payload: .object([:])),
       let readiness = HostReadiness.parse(body), let tag = readiness.hostTag, !tag.isEmpty {
      ledger.recordHostTag(tag, for: active.id)
      ledgerWrote()
    }
  }

  func refreshAllHosts(manual: Bool = true) async {
    await store.refreshSessions()
    if store.approvalListAvailable { _ = await store.refreshPendingApprovals(reason: "multi-host refresh") }
    _ = await store.refreshPendingQuestions(reason: "multi-host refresh")
    await hostAggregation?.refreshAll(manual: manual)
    await recordActiveHostTagIfNeeded()
  }

  @discardableResult
  func preflightLongRunReadiness(
    forHostID hostID: String? = nil, requiredDomains: Set<String> = ["session"], requirePush: Bool = false
  ) async -> LongRunReadinessReport {
    let target = hostID ?? activeHost?.id
    let isMain = target == activeHost?.id || target == nil
    let report: LongRunReadinessReport
    if isMain {
      if let transport = jobs.opsTransport {
        report = await LongRunReadinessGate.check(
          transport: transport, linkIsLive: store.link.isLive,
          requiredDomains: requiredDomains, requirePush: requirePush)
      } else {
        report = LongRunReadinessGate.evaluate(readiness: nil, linkIsLive: store.link.isLive)
      }
    } else if let target, let poolTransport = hostAggregation?.transport(for: target) {
      let linkLive = await self.hostAggregation?.transportIfLive(for: target, within: 2) != nil
      report = await LongRunReadinessGate.check(
        transport: poolTransport, linkIsLive: linkLive, requiredDomains: requiredDomains, requirePush: requirePush)
    } else {
      report = LongRunReadinessGate.evaluate(readiness: nil, linkIsLive: false)
    }
    longRunReadinessReport = report
    log.write("HOST", "long-run readiness preflight (\(target ?? "-")): \(report.summary)")
    return report
  }

  func handleSelfRevokedRemotely() async {
    if let id = activeHost?.id { await forgetHost(id) }
  }

  func revokeCurrentPhoneOnHost() async -> (ok: Bool, sentence: String) {
    guard let host = activeHost, let transport = jobs.opsTransport else {
      return (false, String(localized: "This phone is not connected to a paired host."))
    }
    if !store.hostCapabilities.isEmpty, !store.hostCapabilities.contains(ProtocolV1.hostOpsCapability) {
      return (false, String(localized: "This host bridge does not support remote device revoke (host.ops.v1). Local forget is still available."))
    }
    let vaultID = try? HostCredentialVault(hostID: host.id, secrets: secrets).loadDeviceID()
    let deviceID = (vaultID ?? host.deviceID).trimmingCharacters(in: .whitespacesAndNewlines)
    guard !deviceID.isEmpty else { return (false, String(localized: "This phone's device id is missing.")) }
    do {
      let body = try await transport.opsRequest(ProtocolV1.Method.devicesRevoke, payload: .object([
        "deviceId": .string(deviceID),
      ]))
      guard DeviceRevokeConfirmation.isConfirmed(body) else {
        return (false, String(localized: "Host did not confirm this phone was revoked (revoked:true missing). Local pairing was kept and nothing was forgotten on this phone; refresh the paired device list on the host to confirm before trying again."))
      }
      await forgetHost(host.id)
      return (true, String(localized: "Revoked this phone on the host and removed its local pairing."))
    } catch {
      let info = OpsErrorInfo.from(error)
      return (false, "devices.revoke: \(info.message) (not retried automatically)")
    }
  }
  private static let createWorkspaceKey = "WhaleCreateWorkspace"
  private static let createPresetKey = "WhaleCreatePreset"
  private static let customStunServersKey = "whale.customStunServers"
}
struct HostSwitch: Identifiable, Equatable {
  let from: String?
  let to: String
  let id = UUID()
}
enum HostSwitchLanding: Equatable {
  case remembered
  case session(String)
  case none
}
enum HostPairingError: Error, Equatable, LocalizedError {
  case missingAddress
  case unusableOrigin(String)
  case noLink(origin: String)
  case refused(String)
  case noToken
  case standalone(StandaloneRelayError)
  var errorDescription: String? {
    switch self {
    case .standalone(let error): return error.errorDescription
    case .missingAddress: return String(localized: "Use a full pairing link or QR code that includes the host address.")
    case .unusableOrigin(let text):
      return String(
        format: NSLocalizedString("%@ is not an address this phone can dial. Scan or paste the code again.", comment: ""),
        text)
    case .noLink(let origin):
      return String(
        format: NSLocalizedString(
          "%@ didn't answer. Check that the Mac is running and reachable, then pair again.",
          comment: ""),
        origin)
    case .refused(let sentence): return sentence
    case .noToken: return String(localized: "The host took the code and sent no device token back. Pair again from the Mac.")
    }
  }
}
struct CreateSeed: Identifiable, Equatable {
  let id = UUID()
  let workspace: String?
  let preset: String?
}
struct AppNotice: Equatable {
  let kind: DSBanner.Kind
  let failure: DSFailure
}
