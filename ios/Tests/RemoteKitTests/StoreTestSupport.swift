import Foundation
@testable import RemoteKit
@MainActor
func makeTestStore(
  stem: String = "test", origin: String = "ws://127.0.0.1:1", log: EventLog = EventLog(),
  secrets: SecretStore = SecretStore(service: "dev.dsh.Whale.tests"), credentialVault: (any DeviceCredentialVault)? = nil,
  cache: TranscriptCache? = nil, launchCache: LaunchCache? = nil, createTransport: (any SessionCreateTransport)? = nil,
  titlesTransport: (any SessionTitlesTransport)? = nil, workspacesTransport: (any SessionWorkspacesTransport)? = nil,
  adminTransport: (any SessionAdminTransport)? = nil, rosterTransport: (any SessionListTransport)? = nil,
  readTransport: (any SessionReadTransport)? = EmptyBaseline(), answerTransport: (any PendingCardAnswerTransport)? = nil,
  forkTransport: (any SessionForkTransport)? = nil, presetsTransport: (any SessionPresetsTransport)? = nil,
  commandTransport: (any SessionCommandTransport)? = nil, promptTransport: (any SessionPromptTransport)? = nil,
  questionListTransport: (any QuestionListTransport)? = nil, uiTransport: (any UISurfaceTransport)? = nil,
  pushTransport: (any PushRegistrationTransport)? = nil, usageTransport: (any UsageTransport)? = nil,
  toolImageTransport: (any ToolImageTransport)? = nil, composerTransport: (any ComposerTransport)? = nil,
  topicThreadDefaults: UserDefaults? = nil, now: @escaping () -> Date = { Date() },
  streamTicker: (any StreamTickScheduling)? = nil, turnWatchTicker: (any StreamTickScheduling)? = nil,
  opsTransport: (any SessionOpsTransport)? = nil
) -> SessionStore {
  SessionStore(
    client: BridgeClient(configuration: BridgeConfiguration(origin: URL(string: origin)!), log: log),
    log: log, secrets: secrets, credentialVault: credentialVault, cache: cache, launchCache: launchCache,
    createTransport: createTransport, titlesTransport: titlesTransport, workspacesTransport: workspacesTransport,
    adminTransport: adminTransport, rosterTransport: rosterTransport, readTransport: readTransport,
    answerTransport: answerTransport, forkTransport: forkTransport, presetsTransport: presetsTransport,
    commandTransport: commandTransport, promptTransport: promptTransport, questionListTransport: questionListTransport,
    uiTransport: uiTransport, pushTransport: pushTransport, usageTransport: usageTransport,
    toolImageTransport: toolImageTransport, composerTransport: composerTransport,
    topicThreadDefaults: topicThreadDefaults ?? scratchDefaults(stem), now: now,
    streamTicker: streamTicker, turnWatchTicker: turnWatchTicker, opsTransport: opsTransport
  )
}
@MainActor func reconnectStore(_ store: SessionStore) async {
  await store.adoptLink(.retrying(attempt: 1, delaySeconds: 1, reason: "socket was cut"))
  await store.adoptLink(.live(paired: true))
}
struct FnReadTransport: SessionReadTransport {
  let fn: @Sendable (String, JSONValue) async throws -> JSONValue
  init(_ fn: @escaping @Sendable (String, JSONValue) async throws -> JSONValue) { self.fn = fn }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue { try await fn(method, payload) }
}
struct FnListTransport: SessionListTransport {
  let fn: @Sendable (String?) async throws -> WireAnswer
  init(_ fn: @escaping @Sendable (String?) async throws -> WireAnswer) { self.fn = fn }
  func sessionList(since: String?) async throws -> WireAnswer { try await fn(since) }
}
struct FnPromptTransport: SessionPromptTransport {
  let fn: @Sendable (JSONValue) async throws -> JSONValue
  init(_ fn: @escaping @Sendable (JSONValue) async throws -> JSONValue = { _ in .object(["ok": .bool(true)]) }) { self.fn = fn }
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue { try await fn(payload) }
}
struct FnAnswerTransport: PendingCardAnswerTransport {
  let fn: @Sendable (String, JSONValue) async throws -> JSONValue
  init(_ fn: @escaping @Sendable (String, JSONValue) async throws -> JSONValue = { _, _ in .object(["ok": .bool(true)]) }) { self.fn = fn }
  func request(_ method: String, payload: JSONValue) async throws -> JSONValue { try await fn(method, payload) }
}
struct FnForkTransport: SessionForkTransport {
  let fn: @Sendable (String, Int?) async throws -> JSONValue
  init(_ fn: @escaping @Sendable (String, Int?) async throws -> JSONValue) { self.fn = fn }
  func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue { try await fn(sessionID, atSeq) }
}
struct FnCreateTransport: SessionCreateTransport {
  let fn: @Sendable (JSONValue) async throws -> JSONValue
  init(_ fn: @escaping @Sendable (JSONValue) async throws -> JSONValue) { self.fn = fn }
  func createSession(request: JSONValue) async throws -> JSONValue { try await fn(request) }
}
struct FnTitlesTransport: SessionTitlesTransport {
  let fn: @Sendable ([String]) async throws -> JSONValue
  init(_ fn: @escaping @Sendable ([String]) async throws -> JSONValue) { self.fn = fn }
  func sessionTitles(ids: [String]) async throws -> JSONValue { try await fn(ids) }
}
struct FnWorkspacesTransport: SessionWorkspacesTransport {
  let fn: @Sendable () async throws -> JSONValue
  init(_ fn: @escaping @Sendable () async throws -> JSONValue) { self.fn = fn }
  func listWorkspaces() async throws -> JSONValue { try await fn() }
}
struct FnQuestionListTransport: QuestionListTransport {
  let fn: @Sendable () async throws -> JSONValue
  init(_ fn: @escaping @Sendable () async throws -> JSONValue) { self.fn = fn }
  func listPendingQuestions() async throws -> JSONValue { try await fn() }
}
final class InMemCredentials: DeviceCredentialVault, @unchecked Sendable {
  private let lock = NSLock()
  private var tok: String?; private var dev: String?; private var forgets = 0
  init(token: String? = nil, deviceID: String? = nil) { self.tok = token; self.dev = deviceID }
  var token: String? { lock.withLock { tok } }
  var deviceID: String? { lock.withLock { dev } }
  var forgetCount: Int { lock.withLock { forgets } }
  func loadDeviceToken() throws -> String? { lock.withLock { tok } }
  func loadDeviceID() throws -> String? { lock.withLock { dev } }
  func saveDeviceToken(_ token: String, deviceID: String) throws { lock.withLock { tok = token; dev = deviceID } }
  func forgetDeviceCredentials() throws { lock.withLock { tok = nil; dev = nil; forgets += 1 } }
}
actor InMemVaultTransport: PairingVaultTransport {
  var records: [PairingVaultHostRecord] = []
  func uploadVault(ciphertext: String, nonce: String, keyID: String) async throws {}
  func fetchVault() async throws -> PairingVaultRecord? { nil }
  func uploadVault(hostID: String, ciphertext: String, nonce: String, keyID: String) async throws {
    records.removeAll { $0.hostID == hostID }
    records.append(PairingVaultHostRecord(hostID: hostID, ciphertext: ciphertext, nonce: nonce, keyID: keyID, updatedAt: Date()))
  }
  func fetchVaults() async throws -> [PairingVaultHostRecord] { records }
  func deleteVault(hostID: String) async throws { records.removeAll { $0.hostID == hostID } }
}
final class InMemVaultKey: VaultKeyStoring, @unchecked Sendable {
  private let lock = NSLock()
  private var key: Data?; private var deletes = 0
  init(_ key: Data? = Data(repeating: 0x42, count: 32)) { self.key = key }
  var stored: Data? { lock.withLock { key } }
  var deleteCount: Int { lock.withLock { deletes } }
  func loadKey() throws -> Data? { lock.withLock { key } }
  func saveKey(_ data: Data) throws { lock.withLock { key = data } }
  func deleteKey() throws { lock.withLock { key = nil; deletes += 1 } }
}
final class InMemDeletions: PairingDeletionStore, @unchecked Sendable {
  private let lock = NSLock()
  private var items: [PairingDeletion] = []
  func pendingDeletions() -> [PairingDeletion] { lock.withLock { items } }
  func rememberDeletion(_ deletion: PairingDeletion) { lock.withLock { items.removeAll { $0.hostID == deletion.hostID }; items.append(deletion) } }
  func clearDeletion(_ hostID: String) { lock.withLock { items.removeAll { $0.hostID == hostID } } }
}
final class InMemSecrets: HostSecretVault, @unchecked Sendable {
  private let lock = NSLock()
  private var map: [String: String] = [:]
  var failSave: Error?; var failLoad: Error?; var failRemove: Error?
  func loadString(account: String) throws -> String? { if let failLoad { throw failLoad }; return lock.withLock { map[account] } }
  func storeString(_ value: String, account: String) throws { if let failSave { throw failSave }; lock.withLock { map[account] = value } }
  func removeString(account: String) throws { if let failRemove { throw failRemove }; lock.withLock { map.removeValue(forKey: account) } }
  var keys: Set<String> { lock.withLock { Set(map.keys) } }
}
final class InMemOrigin: PairingOriginStore, @unchecked Sendable {
  private let lock = NSLock()
  private var value: String?
  init(_ value: String? = nil) { self.value = value }
  func loadOrigin() -> String? { lock.withLock { value } }
  func storeOrigin(_ origin: String) { lock.withLock { value = origin } }
}
