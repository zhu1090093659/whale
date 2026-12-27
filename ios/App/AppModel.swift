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
  let team: TeamHubModel
  private(set) var launchCache: LaunchCache?
  private(set) var activeOrigin: URL
  private(set) var relayOrigin: URL
  private(set) var lanOrigin: URL?
  var originDraft: String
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
    let resolved = Self.resolveOrigin()
    let pair = Self.pair(stored: resolved, relay: Self.recordedRelay(hosts))
    activeOrigin = resolved
    originDraft = resolved.absoluteString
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
      credentialVault: HostCredentialVault(hostID: hosts.activeID, secrets: secrets),
      launchCache: cache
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
  private static func resolveOrigin() -> URL {
    if let value = UserDefaults.standard.string(forKey: originKey),
       let url = normalise(value) { return url }
    if let value = ProcessInfo.processInfo.environment["DSH_REMOTE_ORIGIN"],
       let url = normalise(value) { return url }
    return defaultOrigin
  }
  private static func storeOrigin(_ url: URL) { UserDefaults.standard.set(url.absoluteString, forKey: originKey) }
  var pair: OriginFailover { OriginFailover(relay: relayOrigin, lan: lanOrigin) }
  private static func pair(stored: URL, relay: URL?) -> OriginFailover {
    OriginFailover.standard(stored: stored, relay: relay, launched: launchedOrigin())
  }
  private static func recordedRelay(_ hosts: HostLedger) -> URL? {
    guard let active = hosts.active else { return OriginLedger.relay() ?? defaultOrigin }
    return active.relayOrigin.flatMap(normalise)
  }
  private static func launchedOrigin() -> URL? {
    let arguments = ProcessInfo.processInfo.arguments
    if let index = arguments.firstIndex(of: "-WhaleOrigin"), index + 1 < arguments.count,
       let url = normalise(arguments[index + 1]) { return url }
    if let value = ProcessInfo.processInfo.environment["DSH_REMOTE_ORIGIN"],
       let url = normalise(value) { return url }
    return nil
  }
  private static func normalise(_ text: String) -> URL? {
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
      if let legacy = ledger.hosts.first(where: { $0.vaultHostID.isEmpty }) {
        do {
          try HostCredentialVault(hostID: legacy.id, secrets: secrets)
            .saveDeviceToken(snapshot.deviceToken, deviceID: snapshot.deviceID)
        } catch {
          log.write("VAULT", "the account's pairing was not kept for \(legacy.alias): "
            + Self.sentence(for: error))
        }
      }
      await store.adoptStoredToken()
      let adoption = VaultAdoption(relay: relayOrigin, lan: lanOrigin, vault: snapshot.origin, launched: Self.launchedOrigin())
      log.write("VAULT", adoption.sentence)
      guard adoption.reason == .adoptedAsLan, adoption.lan != lanOrigin else {
        Self.storeOrigin(activeOrigin)
        return
      }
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
        savedAt: Date()))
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
    guard account.followsRelayAnnouncement, let announcement = rendezvousForThisHost() else { return }
    await bridge.adoptAnnouncement(announcement)
    log.write("APP", "host rendezvous \(announcement.origin.absoluteString) from the ledger; "
      + "the next connection epoch dials it")
  }
  private func rendezvousForThisHost() -> RelayAnnouncement? {
    guard let announcement = OriginLedger.announcement(),
          RelayAnnouncement.namesSameHost(pair.relay, announcement.origin) else { return nil }
    return announcement
  }
  private func relayRelaunchIfCold() async {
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
    guard let url = Self.normalise(originDraft) else {
      originError = String(
        localized: "That address can't be used. Enter one like wss://<id>.dsh-market.com or ws://localhost:19395.")
      log.write("ERROR", "rejected origin \(originDraft)")
      return
    }
    originError = nil
    originDraft = url.absoluteString
    if LaunchCache.namesSameHost(activeOrigin, url) {
      let pair = Self.pair(stored: url, relay: Self.recordedRelay(ledger))
      relayOrigin = pair.relay
      lanOrigin = pair.lan
      log.write("APP", "origin names the same host (\(url.absoluteString)); reconnecting, saved copies kept")
      await store.adoptLANAddress(pair.lan)
      store.reconnect()
      return
    }
    if let known = ledger.hosts.first(where: { host in
      Self.normalise(host.origin).map { LaunchCache.namesSameHost($0, url) } ?? false
    }), known.id != ledger.activeID {
      log.write("APP", "\(url.absoluteString) names \(known.alias); switching to it")
      await switchHost(to: known.id)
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
  var hostLimit: Int? { HostQuota.limit(for: account.entitlement?.tier ?? .free) }
  var canAddAnotherHost: Bool {
    _ = ledgerRevision
    return HostQuota.canAdd(hostCount: ledger.hosts.count, tier: account.entitlement?.tier ?? .free)
  }
  func renameHost(_ id: String, to alias: String) {
    ledger.rename(id, to: alias)
    ledgerWrote()
  }
  func switchHost(to id: String, landing: HostSwitchLanding = .remembered) async {
    await move(to: id, leaving: ledger.active, landing: landing)
  }
  private func move(to id: String, leaving: PairedHost?, landing: HostSwitchLanding = .remembered) async {
    guard let target = ledger.host(id: id) else {
      log.write("HOST", "switch to \(id) ignored: this phone holds no such host")
      return
    }
    rebuildGeneration &+= 1
    let generation = rebuildGeneration
    if leaving?.id != id { rememberLandingOfActiveHost() }
    do {
      try ledger.setActive(id)
      ledgerWrote()
    } catch {
      log.write("HOST", "switch to \(target.alias) failed: \(Self.sentence(for: error))")
      return
    }
    OriginLedger.setRelay(target.relayOrigin.flatMap(Self.normalise))
    let pair = Self.pair(for: target)
    relayOrigin = pair.relay
    lanOrigin = pair.lan
    activeOrigin = Self.normalise(target.origin) ?? activeOrigin
    originDraft = activeOrigin.absoluteString
    log.write("HOST", "switched to \(target.alias) (\(target.id)) at \(target.origin);"
      + " the socket is rebuilt on it"
      + (target.relayOrigin.map { ", relay \($0)" } ?? ", no relay of its own"))
    await rebuildStores(
      pair: pair,
      credentialVault: HostCredentialVault(hostID: id, secrets: secrets),
      cache: cacheRoot?.forHost(id),
      generation: generation,
      reason: "host switched")
    guard generation == rebuildGeneration else { return }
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
  }
  func pairHost(origin: String, token: String, relayOrigin: String?) async throws {
    guard let address = Self.normalise(origin) else { throw HostPairingError.unusableOrigin(origin) }
    let relay = relayOrigin.flatMap(Self.normalise)
    try requireRoomForOneMoreHost(at: address, relay: relay)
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
    probe.start()
    defer {
      probe.stop()
      Task { await client.setPairingBootstrapToken(nil) }
    }
    guard await linkIsLive(probe, within: 25) else { throw HostPairingError.noLink(origin: address.absoluteString) }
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
    rememberLandingOfActiveHost()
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
    try ledger.add(host, token: credential)
    ledgerWrote()
    log.write("HOST", "paired with \(host.alias) (\(host.id)) as device \(host.deviceID)")
    await rememberPairing()
    await move(to: host.id, leaving: previous)
  }
  func pairHost(withCode raw: String) async throws {
    let parsed = BootstrapToken.parse(raw)
    try await pairHost(
      origin: (parsed?.origin ?? activeOrigin).absoluteString,
      token: raw,
      relayOrigin: parsed?.relayOrigin?.absoluteString)
  }
  func forgetHost(_ id: String) async {
    guard let host = ledger.host(id: id) else { return }
    if ledger.activeID == id, let successor = ledger.hosts.first(where: { $0.id != id }) { await switchHost(to: successor.id) }
    do {
      try ledger.forget(id)
    } catch {
      log.write("HOST", "forgetting \(host.alias) failed at the Keychain: \(Self.sentence(for: error))")
      return
    }
    ledgerWrote()
    log.write("HOST", "forgot \(host.alias) (\(id)); its row and both Keychain items are gone")
    guard !host.vaultHostID.isEmpty else { return }
    do {
      try await pairingVault.delete(hostID: host.vaultHostID)
      log.write("VAULT", "removed the account's record for \(host.alias)")
    } catch {
      log.write("VAULT", "the account's record for \(host.alias) was not removed: "
        + Self.sentence(for: error))
    }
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
      let host = PairedHost(
        id: PairedHost.mintID(),
        alias: entry.alias ?? PairedHost.defaultAlias(forOrigin: entry.origin.absoluteString),
        origin: entry.origin.absoluteString,
        relayOrigin: entry.relayOrigin?.absoluteString,
        deviceID: entry.deviceID,
        pairedAt: entry.savedAt,
        lastUsedAt: entry.savedAt,
        vaultHostID: entry.hostID)
      do {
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
    guard held == nil, let first = ledger.activeID else { return }
    await switchHost(to: first)
  }
  private func rebuildStores(
    pair: OriginFailover,
    credentialVault: any DeviceCredentialVault,
    cache: LaunchCache?,
    generation: Int,
    reason: String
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
      launchCache: cache)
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
    let relay = host.relayOrigin.flatMap(normalise)
    let stored = normalise(host.origin) ?? relay ?? defaultOrigin
    let launched = launchedOrigin().flatMap { named in
      LaunchCache.namesSameHost(named, stored) ? named : nil
    }
    return OriginFailover.standard(stored: stored, relay: relay, launched: launched)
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
    launchCache: LaunchCache?
  ) -> (
    sessions: SessionStore, board: BoardStore, jobs: JobsStore, squads: SquadsStore,
    client: BridgeClient
  ) {
    let client = BridgeClient(configuration: BridgeConfiguration(origin: relay, lanOrigin: lan, pinnedOrigin: pinnedOrigin), log: log, relayTier: relayTier)
    let sessions = SessionStore(
      client: client,
      log: log,
      secrets: secrets,
      credentialVault: credentialVault,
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
      if link.link.isLive { return true }
      try? await Task.sleep(for: .milliseconds(200))
    }
    return link.link.isLive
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
      }
    }
  }
  func open(url: URL) {
    let link: DeepLink
    do {
      link = try DeepLink.parse(url)
    } catch {
      log.write("DEEP", "ignored \(url.absoluteString): \(error)")
      return
    }
    log.write("DEEP", "\(url.absoluteString) -> \(link)")
    land(link)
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
  private static let createWorkspaceKey = "WhaleCreateWorkspace"
  private static let createPresetKey = "WhaleCreatePreset"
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
  case unusableOrigin(String)
  case noLink(origin: String)
  case refused(String)
  case noToken
  var errorDescription: String? {
    switch self {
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
