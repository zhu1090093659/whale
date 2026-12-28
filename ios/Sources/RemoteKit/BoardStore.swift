import Foundation
import Observation

public protocol BoardTransport: Sendable {
  func boardSnapshot() async throws -> JSONValue
  func boardOptions() async throws -> JSONValue
  func applyBoard(_ command: BoardCommand) async throws -> JSONValue
  func boardSnapshot(since: String?) async throws -> WireAnswer
}

extension BoardTransport {
  public func boardSnapshot(since: String?) async throws -> WireAnswer {
    let payload = try await boardSnapshot()
    let bytes = (try? Envelope.encode(payload).utf8.count) ?? 0
    return WireAnswer(payload: payload, bytes: bytes)
  }
}

extension BridgeClient: BoardTransport {
  public func boardSnapshot() async throws -> JSONValue {
    try await request(ProtocolV1.Method.boardSnapshot, payload: .object([:]))
  }
  public func boardSnapshot(since: String?) async throws -> WireAnswer {
    try await requestMeasured(ProtocolV1.Method.boardSnapshot, payload: SincePayload.make(since))
  }
  public func boardOptions() async throws -> JSONValue {
    try await request(ProtocolV1.Method.boardOptions, payload: .object([:]))
  }
  public func applyBoard(_ command: BoardCommand) async throws -> JSONValue {
    try await request(ProtocolV1.Method.boardApply, payload: command.payload)
  }
}

@MainActor
@Observable
public final class BoardStore {
  public enum Availability: Sendable, Equatable {
    case unknown
    case available
    case unavailable(String)
    public var isUnavailable: Bool {
      if case .unavailable = self { return true }
      return false
    }
  }
  public private(set) var snapshot: BoardSnapshot?
  public private(set) var options: BoardOptions?
  public private(set) var availability: Availability = .unknown
  public private(set) var loading = false
  public private(set) var loadingOptions = false
  public private(set) var applying = false
  public private(set) var errorMessage: String?
  public private(set) var snapshotIsCached = false
  public var query = BoardQuery()
  private let transport: any BoardTransport
  private let log: EventLog
  private var latestEventRevision = 0
  @ObservationIgnored private let launchCache: LaunchCache?
  private var cachedSnapshotBody: [String: JSONValue]?
  private var cachedRows: WireRows?
  @ObservationIgnored private var adoptedToken: String?
  @ObservationIgnored private var boardWrite: Task<Void, Never>?
  @ObservationIgnored private var writeQueue: [QueuedWrite] = []
  @ObservationIgnored private var drainingWrites = false
  private struct QueuedWrite {
    let action: BoardAction
    let continuation: CheckedContinuation<Bool, Never>
  }
  @ObservationIgnored private var memoizedGroupsKey: (snapshot: BoardSnapshot, query: BoardQuery)?
  @ObservationIgnored private var memoizedGroupsValue: [BoardGroup] = []
  public init(
    transport: any BoardTransport,
    log: EventLog = EventLog(),
    launchCache: LaunchCache? = nil
  ) {
    self.transport = transport
    self.log = log
    self.launchCache = launchCache
  }

  // MARK: - Read side
  public var isLoaded: Bool { snapshot != nil }
  public var revision: Int? { snapshot?.revision }
  public var groups: [BoardGroup] {
    guard let snapshot else {
      memoizedGroupsKey = nil
      memoizedGroupsValue = []
      return []
    }
    let currentQuery = query
    if let cached = memoizedGroupsKey, cached.snapshot == snapshot, cached.query == currentQuery {
      return memoizedGroupsValue
    }
    let computed = snapshot.groups(currentQuery)
    memoizedGroupsKey = (snapshot, currentQuery)
    memoizedGroupsValue = computed
    return computed
  }
  public var onBoardCount: Int { snapshot?.onBoardTasks.count ?? 0 }
  public var archivedCount: Int { snapshot?.archivedTasks.count ?? 0 }
  public var power: BoardPower? { snapshot?.power }
  public var scheduler: BoardScheduler? { snapshot?.scheduler }
  public var sessionDefaultPermission: String? {
    options?.sessionDefaultPermission ?? snapshot?.sessionDefaultPermission
  }
  public var cardDefaults: BoardCardDefaults? {
    options?.cardDefaults ?? snapshot?.cardDefaults
  }
  public var maxSubtaskDepth: Int? {
    options?.maxSubtaskDepth ?? snapshot?.maxSubtaskDepth
  }
  public var teamRunAvailable: Bool? {
    options?.teamRunAvailable ?? snapshot?.teamRunAvailable
  }
  public var goalRunEnabled: Bool? {
    options?.goalRunEnabled ?? snapshot?.goalRunEnabled
  }
  public var catalog: BoardModelCatalog? { options?.catalog }
  public var permissionChoices: [BoardPermissionChoice] {
    BoardRules.permissionChoices(sessionDefault: sessionDefaultPermission)
  }
  public var modelOptions: [BoardModelOption] {
    BoardRules.modelOptions(catalog)
  }
  public func effortOptions(provider: String, model: String) -> [BoardEffortOption] {
    BoardRules.effortOptions(catalog, provider: provider, model: model)
  }
  public func task(id: String) -> BoardTask? { snapshot?.task(id: id) }
  public func clearError() { errorMessage = nil }

  // MARK: - Launch cache
  @discardableResult
  public func hydrateFromCache() async -> Bool {
    guard snapshot == nil, let launchCache, let envelope = launchCache.read(.board) else {
      return false
    }
    guard let parsed = await BoardStore.parseSnapshotOffMainActor(envelope.payload) else {
      log.write("WARN", "cached board had no usable revision; nothing was adopted")
      return false
    }
    guard adopt(parsed) else { return false }
    cachedSnapshotBody = envelope.payload["snapshot"]?.objectValue
    cachedRows = WireRows(BoardStore.rawRows(in: envelope.payload))
    snapshotIsCached = true
    log.write("CACHE", "board painted from disk: revision \(parsed.revision), "
      + "\(parsed.tasks.count) task(s), saved \(Self.stamp(envelope.savedAt))")
    return true
  }
  public func forgetCachedSnapshot() {
    guard snapshotIsCached else { return }
    snapshot = nil
    snapshotIsCached = false
  }
  private func persistBoardBody(token: String) {
    adoptedToken = token.isEmpty ? nil : token
    guard let launchCache else { return }
    guard var object = cachedSnapshotBody,
          let revision = snapshot?.revision,
          let order = snapshot.map({ $0.tasks.map(\.id) }),
          let rows = cachedRows?.array(ordered: order)
    else {
      log.write("WARN", "board cache not written: a card on screen was never on the wire")
      return
    }
    object["revision"] = .int(revision)
    object["tasks"] = .array(rows)
    let count = rows.count
    let payload = JSONValue.object(["snapshot": .object(object)])
    let log = self.log
    let previous = boardWrite
    boardWrite = Task.detached(priority: .utility) {
      await previous?.value
      let started = Date()
      guard let bytes = launchCache.writeReturningBytes(.board, payload: payload, rows: count, token: token) else {
        log.write("WARN", "board cache write failed; this launch keeps no copy")
        return
      }
      log.write("CACHE", String(
        format: "board cache saved: %d task(s), %d byte(s) in %.0fms",
        count, bytes, Date().timeIntervalSince(started) * 1000))
    }
  }
  func flushBoardWrites() async {
    await boardWrite?.value
  }
  private static func stamp(_ date: Date) -> String {
    date.formatted(.iso8601.year().month().day().dateSeparator(.dash)
      .time(includingFractionalSeconds: false))
  }

  // MARK: - Reading
  public func load() async {
    await refresh(reason: "load")
  }
  public func loadOptions() async {
    guard !loadingOptions else { return }
    loadingOptions = true
    defer { loadingOptions = false }
    do {
      let payload = try await transport.boardOptions()
      guard let parsed = BoardOptions.parse(payload) else {
        errorMessage = "board.options answered without a usable body."
        log.write("WARN", "board.options body carried no verification block and no meta block")
        return
      }
      options = parsed
      availability = .available
      errorMessage = nil
      let models = parsed.catalog?.groups.reduce(0) { $0 + $1.models.count } ?? 0
      log.write("ACTION", "board.options -> \(parsed.catalog?.groups.count ?? 0) provider group(s), \(models) model(s)")
    } catch {
      noteReadFailure(error, action: "board.options")
    }
  }
  private func refresh(reason: String) async {
    guard !loading else { return }
    loading = true
    defer { loading = false }
    await read(reason: reason)
    await catchUp()
  }
  @discardableResult
  private func read(reason: String) async -> Bool {
    var since = adoptedToken ?? launchCache?.token(.board)
    var reAsked = false
    while true {
      let started = Date()
      let answer: WireAnswer
      do {
        answer = try await transport.boardSnapshot(since: since)
      } catch {
        noteReadFailure(error, action: "board.snapshot")
        return false
      }
      guard let parsed = await BoardStore.parseAnswerOffMainActor(answer.payload) else {
        errorMessage = "board.snapshot answered without a usable snapshot."
        log.write("WARN", "board.snapshot body had no revision; nothing was adopted")
        return false
      }
      let elapsed = Date().timeIntervalSince(started) * 1000
      switch parsed.body {
      case .reset(let incoming):
        let adopted = adopt(incoming)
        availability = .available
        errorMessage = nil
        log.write("ACTION", DeltaLog.action(
          "board.snapshot",
          base: DeltaLog.base(since),
          frame: parsed.frame,
          counts: "rows=\(incoming.tasks.count)",
          bytes: answer.bytes,
          milliseconds: elapsed,
          tail: "revision \(incoming.revision), \(incoming.tasks.count) task(s)"
            + (adopted ? "" : " [kept the newer local snapshot]") + " (\(reason))"
        ))
        if adopted {
          snapshotIsCached = false
          cachedSnapshotBody = answer.payload["snapshot"]?.objectValue
          cachedRows = WireRows(BoardStore.rawRows(in: answer.payload))
          persistBoardBody(token: parsed.frame.token)
        }
        return adopted
      case .delta(let delta):
        log.write("ACTION", DeltaLog.action(
          "board.snapshot",
          base: DeltaLog.base(since),
          frame: parsed.frame,
          counts: "changed=\(delta.changed.count) removed=\(delta.removed.count)",
          bytes: answer.bytes,
          milliseconds: elapsed,
          tail: "revision \(delta.revision.map(String.init) ?? "-"), "
            + "\(snapshot?.tasks.count ?? 0) card(s) (\(reason))"
        ))
        guard let revision = delta.revision else {
          if reAsked {
            log.write("ERROR", "a second board delta arrived with no revision; nothing was adopted")
            errorMessage = "board.snapshot: the host answered a delta with no revision."
            return false
          }
          log.write("WARN", "board delta carried no revision; re-asking for a whole body")
          reAsked = true
          since = nil
          continue
        }
        guard revision >= (snapshot?.revision ?? 0) else {
          log.write("WARN", "board delta revision \(revision) is older than \(snapshot?.revision ?? 0); kept the newer one")
          return false
        }
        guard let current = snapshot else {
          if reAsked {
            log.write("ERROR", "a second board delta arrived with no board to merge into; nothing was adopted")
            errorMessage = "board.snapshot: the host answered a delta this phone has no base for."
            return false
          }
          log.write("WARN", "board delta with no board held; re-asking for a whole body")
          reAsked = true
          since = nil
          continue
        }
        let merged = RowMerge.applyDelta(
          cached: current.tasks,
          changed: delta.changed,
          removed: delta.removed
        )
        guard merged.unknown.isEmpty else {
          let sample = merged.unknown.prefix(3).joined(separator: ",")
          if reAsked {
            log.write("ERROR", "a second board delta named \(merged.unknown.count) unknown id(s) (\(sample)); nothing was adopted")
            errorMessage = "board.snapshot: the host answered a delta this phone cannot apply."
            return false
          }
          log.write("WARN", "board delta named \(merged.unknown.count) id(s) this board does not hold (\(sample)); re-asking without a base")
          reAsked = true
          since = nil
          continue
        }
        snapshot = current.replacing(rows: merged.rows, revision: revision)
        availability = .available
        errorMessage = nil
        snapshotIsCached = false
        cachedRows?.fold(changed: answer.payload["changed"]?.arrayValue ?? [], removed: delta.removed)
        persistBoardBody(token: parsed.frame.token)
        return true
      }
    }
  }
  private static func rawRows(in payload: JSONValue) -> [JSONValue] {
    if let rows = payload["snapshot"]?["tasks"]?.arrayValue { return rows }
    return payload["tasks"]?.arrayValue ?? []
  }
  private func catchUp() async {
    while latestEventRevision > (snapshot?.revision ?? 0) {
      let before = snapshot?.revision ?? 0
      guard await read(reason: "catch-up @\(latestEventRevision)"),
            (snapshot?.revision ?? 0) > before
      else { return }
      log.write("SYNC", "board was behind revision \(latestEventRevision); refetched to \(snapshot?.revision ?? 0)")
    }
  }
  @discardableResult
  private func adopt(_ incoming: BoardSnapshot) -> Bool {
    guard let current = snapshot else {
      snapshot = incoming
      return true
    }
    guard incoming.revision >= current.revision else {
      log.write("WARN", "board snapshot revision \(incoming.revision) is older than \(current.revision); kept the newer one")
      return false
    }
    snapshot = current.merging(incoming)
    return true
  }

  // MARK: - Events
  public func noteEvent(topic: String, payload: JSONValue) async {
    guard topic == ProtocolV1.Topic.boardChanged else { return }
    guard let revision = BoardSnapshot.revision(in: payload) else {
      log.write("WARN", "board.changed without a revision; ignored")
      return
    }
    latestEventRevision = max(latestEventRevision, revision)
    guard let snapshot else { return }
    guard revision > snapshot.revision else {
      log.write("WARN", "board.changed revision \(revision) is not ahead of \(snapshot.revision); no refetch")
      return
    }
    await refresh(reason: "board.changed \(revision)")
  }

  // MARK: - Writing
  // Serialize board writes in FIFO order instead of dropping actions while one is in flight.
  // Callers await their own write's outcome; optimistic projection happens when the write starts.
  @discardableResult
  public func apply(_ action: BoardAction) async -> Bool {
    await withCheckedContinuation { continuation in
      writeQueue.append(QueuedWrite(action: action, continuation: continuation))
      guard !drainingWrites else { return }
      drainingWrites = true
      applying = true
      Task { @MainActor in
        await self.drainWrites()
      }
    }
  }
  private func drainWrites() async {
    while !writeQueue.isEmpty {
      let next = writeQueue.removeFirst()
      let succeeded = await performWrite(next.action)
      next.continuation.resume(returning: succeeded)
    }
    drainingWrites = false
    applying = false
  }
  private func performWrite(_ action: BoardAction) async -> Bool {
    let previous = snapshot
    let projectedRevision = previous?.revision
    if let projected = previous?.projecting(action) { snapshot = projected }
    let command = BoardCommand(action: action)
    do {
      let payload = try await transport.applyBoard(command)
      guard let parsed = await BoardStore.parseSnapshotOffMainActor(payload) else {
        rollback(to: previous, ifRevisionIs: projectedRevision)
        errorMessage = "board.apply \(action.kind): the host answered without a usable snapshot."
        log.write("WARN", "board.apply \(action.kind) answered without a snapshot; rolled back")
        return false
      }
      // CE-17: only update splice state and base token when the reply was actually adopted.
      if adopt(parsed) {
        snapshotIsCached = false
        cachedSnapshotBody = payload["snapshot"]?.objectValue
        cachedRows = WireRows(BoardStore.rawRows(in: payload))
        let nextToken = payload["token"]?.stringValue
        adoptedToken = (nextToken?.isEmpty == false) ? nextToken : nil
      }
      availability = .available
      errorMessage = nil
      log.write("ACTION", "board.apply \(action.kind) requestId=\(command.requestID) -> revision \(parsed.revision)")
      await catchUp()
      return true
    } catch {
      rollback(to: previous, ifRevisionIs: projectedRevision)
      noteWriteFailure(error, command: command)
      return false
    }
  }
  private func rollback(to previous: BoardSnapshot?, ifRevisionIs revision: Int?) {
    guard snapshot?.revision == revision else { return }
    snapshot = previous
  }
  private func noteWriteFailure(_ error: any Error, command: BoardCommand) {
    if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
      errorMessage = "board.apply \(command.action.kind): \(failure.code) — \(failure.message)"
    } else {
      errorMessage = "board.apply \(command.action.kind): \(error.localizedDescription)"
    }
    log.write("ERROR", errorMessage ?? "board.apply failed")
  }
  private func noteReadFailure(_ error: any Error, action: String) {
    if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
      if failure.code == ProtocolV1.Code.unknownMethod {
        availability = .unavailable(failure.code)
        log.write("WARN", "\(action) -> unknown-method; this host was never sent board.v1")
        return
      }
      errorMessage = "\(action): \(failure.code) — \(failure.message)"
    } else {
      errorMessage = "\(action): \(error.localizedDescription)"
    }
    log.write("ERROR", errorMessage ?? "\(action) failed")
  }

  // MARK: - Off-main parsing
  nonisolated static func parseSnapshotOffMainActor(_ payload: JSONValue) async -> BoardSnapshot? {
    await Task.detached(priority: .userInitiated) {
      BoardSnapshot.parseResponse(payload)
    }.value
  }
  nonisolated static func parseAnswerOffMainActor(_ payload: JSONValue) async -> BoardAnswer? {
    await Task.detached(priority: .userInitiated) {
      BoardAnswer.parse(payload)
    }.value
  }
}
