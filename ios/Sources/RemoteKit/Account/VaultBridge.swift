import Foundation
import Observation

public final class AccountSessionGate: @unchecked Sendable {
  private let lock = NSLock()
  private weak var store: AccountStore?
  public init() {}
  public func attach(_ store: AccountStore) {
    lock.withLock { self.store = store }
  }
  public func token() async -> String? {
    let store = lock.withLock { self.store }
    guard let store else { return nil }
    return await store.sessionToken
  }
}

public struct SessionBoundVaultTransport: PairingVaultTransport {
  public let api: AccountAPI
  public let gate: AccountSessionGate
  public init(api: AccountAPI, gate: AccountSessionGate) { self.api = api; self.gate = gate }
  public func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws {
    try await session().uploadVault(ciphertext: ciphertext, nonce: nonce, keyID: keyID)
  }
  public func fetchVault() async throws -> PairingVaultRecord? { try await session().fetchVault() }
  public func uploadVault(
    hostID: String, ciphertext: String, nonce: String, keyID: String
  ) async throws {
    try await session().uploadVault(
      hostID: hostID, ciphertext: ciphertext, nonce: nonce, keyID: keyID)
  }
  public func fetchVaults() async throws -> [PairingVaultHostRecord] { try await session().fetchVaults() }
  public func deleteVault(hostID: String) async throws { try await session().deleteVault(hostID: hostID) }
  private func session() async throws -> AccountAPI {
    guard let token = await gate.token() else { throw AccountAPIError.missingSession }
    return api.session(token)
  }
}

@Observable
@MainActor
public final class VaultBridge {
  public enum State: Equatable, Sendable {
    case idle
    case restored(PairingSnapshot)
    case needsPairing(String)
    case failed(String)
  }
  public private(set) var state: State = .idle
  private let vault: PairingVault
  private let log: EventLog?
  public init(vault: PairingVault, log: EventLog? = nil) { self.vault = vault; self.log = log }
  @discardableResult
  public func adopt() async -> State {
    if case .restored = state { return state }
    switch await vault.keyState() {
    case .missing:
      let reason = PairingVaultError.keyMissing.errorDescription
        ?? "Pair again on this phone."
      state = .needsPairing(reason)
      log?.write("VAULT", "no vault key on this device; the saved pairing stays untouched")
      return state
    case .ready:
      do {
        guard let snapshot = try await vault.restore() else {
          state = .idle
          log?.write("VAULT", "the account has no saved pairing")
          return state
        }
        state = .restored(snapshot)
        log?.write("VAULT", "adopted the pairing saved on the account")
      } catch {
        let reason = (error as? any LocalizedError)?.errorDescription
          ?? error.localizedDescription
        state = Self.needsAPairing(error) ? .needsPairing(reason) : .failed(reason)
        log?.write("VAULT", "restore failed: \(reason) (\(error))")
      }
      return state
    }
  }
  @discardableResult
  public func remember(origin: URL, token: String, deviceID: String) async -> Bool {
    let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else {
      log?.write("VAULT", "pairing kept local only: there is no device token to seal")
      return false
    }
    do {
      try await vault.save(origin: origin, token: trimmed, deviceID: deviceID)
      log?.write("VAULT", "pairing sealed and uploaded for the next device")
      return true
    } catch {
      let reason = (error as? any LocalizedError)?.errorDescription
        ?? error.localizedDescription
      log?.write("VAULT", "pairing not saved to the account: \(reason) (\(error))")
      return false
    }
  }
  public func reset() { state = .idle }
  private static func needsAPairing(_ error: any Error) -> Bool {
    switch error as? PairingVaultError {
    case .keyMissing, .keyMismatch, .badKeyLength: return true
    default: return false
    }
  }
}
