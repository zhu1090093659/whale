import Foundation

public struct HostRosterProbe: Sendable {
  public static let defaultBudget: Duration = .seconds(6)
  private let secrets: SecretStore
  private let log: EventLog
  private let budget: Duration
  public init(
    secrets: SecretStore,
    log: EventLog,
    budget: Duration = HostRosterProbe.defaultBudget
  ) { self.secrets = secrets; self.log = log; self.budget = budget }
  @MainActor
  public func answer(for host: PairedHost, session: String) async -> SessionHome.Answer {
    guard let stored = HostMatch.dialable(host.origin) else {
      log.write("HOST", "probe of \(host.id) skipped: this phone cannot dial \(host.origin)")
      return .unreachable
    }
    let relay = host.relayOrigin.flatMap(HostMatch.dialable)
    let pair = OriginFailover.standard(stored: stored, relay: relay)
    let client = BridgeClient(
      configuration: BridgeConfiguration(origin: pair.relay, lanOrigin: pair.lan), log: log)
    let store = SessionStore(
      client: client,
      log: log,
      secrets: secrets,
      credentialVault: HostCredentialVault(hostID: host.id, secrets: secrets),
      cache: nil,
      launchCache: nil)
    defer { store.stop() }
    await store.adoptStoredToken()
    store.start()
    let deadline = ContinuousClock.now + budget
    while !store.link.isLive, ContinuousClock.now < deadline { try? await Task.sleep(for: .milliseconds(150)) }
    guard store.link.isLive else {
      log.write("HOST", "probe of \(host.alias) (\(host.id)) found no link in time")
      return .unreachable
    }
    guard !Task.isCancelled else {
      log.write("HOST", "probe of \(host.alias) (\(host.id)) gave up: another Mac answered first")
      return .unreachable
    }
    await store.refreshSessions()
    guard store.link.isLive, store.errorMessage == nil else {
      log.write("HOST", "probe of \(host.alias) (\(host.id)) could not read the roster")
      return .unreachable
    }
    let holds = store.sessions.contains { $0.id == session }
    log.write("HOST", "probe of \(host.alias) (\(host.id)) holds \(session): \(holds)")
    return holds ? .holds : .absent
  }
}
