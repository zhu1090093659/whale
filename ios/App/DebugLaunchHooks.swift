#if DEBUG
import Foundation
import RemoteKit
enum DebugLaunchHooks {
  static let seedHostsKey = "WhaleSeedHosts"
  static func seedHostsIfAsked(ledger: HostLedger, log: EventLog) {
    let count = UserDefaults.standard.integer(forKey: seedHostsKey)
    guard count > 0 else { return }
    let held = ledger.activeID
    var seeded = 0
    for index in 1...count {
      let origin = "ws://fixture-\(index).invalid:40045"
      guard !ledger.hosts.contains(where: { $0.origin == origin }) else { continue }
      let host = PairedHost(
        id: PairedHost.mintID(),
        alias: "Fixture \(index)",
        origin: origin,
        relayOrigin: origin,
        deviceID: "debug-device-\(index)",
        pairedAt: Date(),
        lastUsedAt: Date(),
        vaultHostID: PairedHost.mintVaultHostID())
      do {
        try ledger.add(host, token: "debug-token-\(index)")
        seeded += 1
      } catch {
        log.write("HOST", "fixture host \(index) was not seeded: \(error)")
      }
    }
    if let held { try? ledger.setActive(held) }
    if held == nil, let active = ledger.active { OriginLedger.setRelay(active.relayOrigin.flatMap(URL.init(string:))) }
    let standing = held == nil ? "this phone had none, so the last fixture is active"
      : "the active host is unchanged"
    log.write("HOST", "seeded \(seeded) fixture host(s) for the multi-host screens; \(standing)"
      + " (\(ledger.hosts.count) row(s) in the ledger)")
  }
  static let staleHostKey = "WhaleStaleHost"
  static func standOnStaleHostIfAsked(ledger: HostLedger, log: EventLog) {
    guard UserDefaults.standard.bool(forKey: staleHostKey) else { return }
    guard let real = ledger.active else {
      log.write("HOST", "stale host asked for, but this phone is paired with no Mac; nothing seeded")
      return
    }
    if let held = ledger.hosts.first(where: { row in
      row.origin == real.origin && row.deviceID.hasPrefix("debug-stale")
    }) {
      do {
        try ledger.setActive(held.id)
        log.write("HOST", "stale host \(held.alias) was already seeded; standing on it again")
      } catch {
        log.write("HOST", "stale host \(held.id) could not be made active: \(error)")
      }
      return
    }
    let stale = PairedHost(
      id: PairedHost.mintID(),
      alias: "Stale Mac",
      origin: real.origin,
      relayOrigin: real.relayOrigin,
      deviceID: "debug-stale-\(PairedHost.mintID())",
      pairedAt: Date(),
      lastUsedAt: Date(),
      vaultHostID: PairedHost.mintVaultHostID())
    do {
      try ledger.add(stale, token: "debug-stale-token")
      log.write("HOST", "seeded stale host \(stale.alias) on \(stale.origin);"
        + " it dials, answers unpaired, and holds no roster")
    } catch {
      log.write("HOST", "stale host was not seeded: \(error)")
    }
  }
  static let openURLKey = "WhaleOpenURL"
  @MainActor
  static func openURLIfAsked(model: AppModel) async {
    let text = UserDefaults.standard.string(forKey: openURLKey) ?? ""
    guard !text.isEmpty else { return }
    guard let url = URL(string: text) else {
      model.log.write("DEEP", "the launch asked to open \(text), which is not a URL; nothing opened")
      return
    }
    model.log.write("DEEP", "launch asked to open \(text) as if a notification had been tapped")
    model.open(url: url)
  }
  static let switchHostsKey = "WhaleSwitchHosts"
  @MainActor
  static func switchHostsIfAsked(model: AppModel) async {
    guard UserDefaults.standard.bool(forKey: switchHostsKey) else { return }
    let targets = model.hosts.map(\.id).filter { $0 != model.activeHost?.id }
    guard targets.count >= 2 else {
      model.log.write("HOST", "switch probe asked for but this phone holds " + "\(model.hosts.count) host(s); nothing switched")
      return
    }
    model.log.write("HOST", "switch probe: two switches fired back to back, " + "\(targets[0]) then \(targets[1])")
    async let first: Void = model.switchHost(to: targets[0])
    async let second: Void = model.switchHost(to: targets[1])
    _ = await (first, second)
    let ledgerRow = model.activeHost
    model.log.write("HOST", "switch probe result: ledger.activeID=\(model.activeHost?.id ?? "-")"
      + " row.origin=\(ledgerRow?.origin ?? "-")"
      + " store.setting=\(model.activeOrigin.absoluteString)" + " store.pair=relay \(model.pair.relay.absoluteString)"
      + (model.pair.lan.map { ", lan \($0.absoluteString)" } ?? ", no lan")
      + " link=\(model.store.link.label)" + " consistent=\(ledgerRow?.origin == model.activeOrigin.absoluteString)")
  }
}
#endif
