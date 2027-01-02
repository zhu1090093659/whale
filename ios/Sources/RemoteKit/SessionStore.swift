import Foundation
import Observation

#if DEBUG
import os

private enum SessionSignpost {
  static let log = OSLog(subsystem: "dev.dsh.whale.session", category: "frame")
  @inline(__always)
  static func begin(_ name: StaticString, _ metadata: String = "") -> OSSignpostID {
    let id = OSSignpostID(log: log)
    os_signpost(.begin, log: log, name: name, signpostID: id, "%{public}@", metadata)
    return id
  }
  @inline(__always)
  static func end(_ name: StaticString, _ id: OSSignpostID, _ metadata: String = "") {
    os_signpost(.end, log: log, name: name, signpostID: id, "%{public}@", metadata)
  }
}
#endif

public enum SessionCreateOutcome: Sendable, Equatable {
  case created(String), notCreated(String)
  public var sessionID: String? { if case .created(let id) = self { return id }; return nil }
  public var report: String? { if case .notCreated(let text) = self { return text }; return nil }
}

public enum SessionAdminOutcome: Sendable, Equatable {
  case done, refused(String), partiallyArchived(Int)
  public var report: String? {
    switch self {
    case .done: return nil
    case .refused(let text): return text
    case .partiallyArchived(let count):
      return String(format: NSLocalizedString("Session archived. %lld subagent archives could not be confirmed.", comment: ""), count)
    }
  }
}

public protocol PendingCardAnswerTransport: Sendable { func request(_ method: String, payload: JSONValue) async throws -> JSONValue }
public protocol SessionOpsTransport: Sendable { func request(_ method: String, payload: JSONValue) async throws -> JSONValue }
public protocol ComposerTransport: Sendable {
  func sessionModels(_ sessionID: String) async throws -> JSONValue
  func setModel(sessionID: String, provider: String, model: String, effort: String?) async throws -> JSONValue
  func setEffort(sessionID: String, provider: String, model: String, effort: String) async throws -> JSONValue
}
public protocol QuestionListTransport: Sendable { func listPendingQuestions() async throws -> JSONValue }
public protocol UISurfaceTransport: Sendable {
  func uiEvent(payload: JSONValue) async throws -> JSONValue
  func listUISurfaces() async throws -> JSONValue
}
public protocol PushRegistrationTransport: Sendable { func registerForPush(payload: JSONValue) async throws -> JSONValue }
public protocol SessionForkTransport: Sendable { func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue }
public protocol SessionPresetsTransport: Sendable { func listPresets() async throws -> JSONValue }
public protocol SessionCommandTransport: Sendable {
  func sessionCommands(sessionID: String) async throws -> JSONValue
  func runSessionCommand(sessionID: String, line: String) async throws -> JSONValue
}
public protocol SessionPromptTransport: Sendable { func sendPrompt(_ payload: JSONValue) async throws -> JSONValue }
public protocol SessionCreateTransport: Sendable { func createSession(request: JSONValue) async throws -> JSONValue }
public protocol SessionTitlesTransport: Sendable { func sessionTitles(ids: [String]) async throws -> JSONValue }
public protocol SessionAdminTransport: Sendable {
  func renameSession(sessionID: String, title: String) async throws -> JSONValue
  func pinSession(sessionID: String) async throws -> JSONValue
  func unpinSession(sessionID: String) async throws -> JSONValue
  func archiveSession(sessionID: String, stopActivity: Bool) async throws -> JSONValue
  func unarchiveSession(sessionID: String) async throws -> JSONValue
}
public protocol SessionWorkspacesTransport: Sendable { func listWorkspaces() async throws -> JSONValue }

extension BridgeClient: PendingCardAnswerTransport, SessionOpsTransport, SessionForkTransport, SessionPresetsTransport, SessionCommandTransport, SessionCreateTransport {}
extension BridgeClient: ComposerTransport {
  public func setEffort(sessionID: String, provider: String, model: String, effort: String) async throws -> JSONValue {
    try await request(ModelCatalog.setEffortMethod, payload: ModelCatalog.setEffortRequest(sessionID: sessionID, provider: provider, model: model, effort: effort))
  }
}
extension BridgeClient: QuestionListTransport {
  public func listPendingQuestions() async throws -> JSONValue { try await request(ProtocolV1.Method.questionList, payload: Questions.listRequest) }
}
extension BridgeClient: UISurfaceTransport {
  public func uiEvent(payload: JSONValue) async throws -> JSONValue { try await request(ProtocolV1.Method.uiEvent, payload: payload) }
  public func listUISurfaces() async throws -> JSONValue { try await request(ProtocolV1.Method.uiList, payload: UISurfaces.listRequest) }
}
extension BridgeClient: PushRegistrationTransport {
  public func registerForPush(payload: JSONValue) async throws -> JSONValue { try await request(ProtocolV1.Method.pushRegister, payload: payload) }
}
extension BridgeClient: SessionPromptTransport {
  public func sendPrompt(_ payload: JSONValue) async throws -> JSONValue { try await request(ProtocolV1.Method.sessionPrompt, payload: payload) }
}
extension BridgeClient: SessionTitlesTransport {
  public func sessionTitles(ids: [String]) async throws -> JSONValue { try await request(ProtocolV1.Method.sessionTitles, payload: SessionTitles.request(ids: ids)) }
}
extension BridgeClient: SessionAdminTransport {
  public func renameSession(sessionID: String, title: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.sessionRename, payload: .object(["sessionId": .string(sessionID), "title": .string(title)]))
  }
  public func pinSession(sessionID: String) async throws -> JSONValue { try await request(ProtocolV1.Method.sessionPin, payload: .object(["sessionId": .string(sessionID)])) }
  public func unpinSession(sessionID: String) async throws -> JSONValue { try await request(ProtocolV1.Method.sessionUnpin, payload: .object(["sessionId": .string(sessionID)])) }
  public func archiveSession(sessionID: String, stopActivity: Bool) async throws -> JSONValue {
    var p: [String: JSONValue] = ["sessionId": .string(sessionID)]
    if stopActivity { p["stopActivity"] = .bool(true) }
    return try await request(ProtocolV1.Method.sessionArchive, payload: .object(p))
  }
  public func unarchiveSession(sessionID: String) async throws -> JSONValue { try await request(ProtocolV1.Method.sessionUnarchive, payload: .object(["sessionId": .string(sessionID)])) }
}
extension BridgeClient: SessionWorkspacesTransport {
  public func listWorkspaces() async throws -> JSONValue { try await request(ProtocolV1.Method.workspaceList) }
}

public enum SessionForkRefusal: Sendable, Equatable {
  case hostDoesNotServeFork, linkNotLive(word: String), noOpenSession
  case hostAnsweredWithoutChildID(body: String), hostAnsweredUnrecordableChildID(id: String), hostText(String)
}

extension SessionForkRefusal {
  private static let hostSilentTemplate = "This host has not announced %@, so its bridge does not serve session.fork yet and the call would answer unknown-method. Restart the host on a bridge that carries §21 and this control enables itself. Nothing was sent."
  private static let linkTemplate = "The link is %@, so session.fork has nowhere to go. This control needs a live host whose hello announces %@."
  private static let noOpenSessionTemplate = "No session is open, so there is nothing to fork."
  private static let missingChildIDTemplate = "session.fork answered without a sessionId: %@"
  private static let unrecordableChildIDTemplate = "session.fork answered an id this ledger cannot record: %@"
  public var template: String? {
    switch self {
    case .hostDoesNotServeFork: Self.hostSilentTemplate
    case .linkNotLive: Self.linkTemplate
    case .noOpenSession: Self.noOpenSessionTemplate
    case .hostAnsweredWithoutChildID: Self.missingChildIDTemplate
    case .hostAnsweredUnrecordableChildID: Self.unrecordableChildIDTemplate
    case .hostText: nil
    }
  }
  public var arguments: [String] {
    switch self {
    case .hostDoesNotServeFork: [ProtocolV1.forkCapability]
    case .linkNotLive(let word): [word, ProtocolV1.forkCapability]
    case .noOpenSession, .hostText: []
    case .hostAnsweredWithoutChildID(let body): [body]
    case .hostAnsweredUnrecordableChildID(let id): [id]
    }
  }
  public var sentence: String {
    switch self {
    case .hostDoesNotServeFork: String(format: Self.hostSilentTemplate, ProtocolV1.forkCapability)
    case .linkNotLive(let word): String(format: Self.linkTemplate, word, ProtocolV1.forkCapability)
    case .noOpenSession: Self.noOpenSessionTemplate
    case .hostAnsweredWithoutChildID(let body): String(format: Self.missingChildIDTemplate, body)
    case .hostAnsweredUnrecordableChildID(let id): String(format: Self.unrecordableChildIDTemplate, id)
    case .hostText(let text): text
    }
  }
}

public enum SessionForkOutcome: Sendable, Equatable {
  case forked(TopicThread), notForked(SessionForkRefusal)
  public var thread: TopicThread? { if case .forked(let t) = self { return t }; return nil }
  public var report: String? { if case .notForked(let r) = self { return r.sentence }; return nil }
}

public enum SessionForkEntry: String, Sendable { case sessionMenu, messageRow, rosterRow, proseQuote, automation }

@MainActor
@Observable
public final class SessionStore {
  private static let officialBalanceProviders: Set<String> = ["deepseek", "deepseek-official", "deepseek-account"]
  // MARK: - Observable state
  public private(set) var link: LinkState = .idle
  public private(set) var diallingOrigin: URL?
  public private(set) var diallingRole: BridgeAddressRole = .relay
  public private(set) var linkFailure: LinkFailure?
  public private(set) var sessions: [RemoteSession] = []
  public private(set) var titles: [String: String] = [:]
  public private(set) var rosterIsCached = false
  public private(set) var transcript: [TranscriptItem] = [] {
    didSet { transcriptWrites &+= 1 }
  }
  public private(set) var selectedSessionID: String?
  public private(set) var aligning = false
  @ObservationIgnored private var inFlightLoadCount = 0
  @ObservationIgnored private var cardArrivalGen: UInt64 = 0
  @ObservationIgnored private var questionArrivalGen: [String: UInt64] = [:]
  @ObservationIgnored private var uiSurfaceArrivalGen: [String: UInt64] = [:]
  @ObservationIgnored private var streamIndex = TranscriptStreamIndex()
  public private(set) var turnRunning = false
  public private(set) var turnStall: TurnWatch.TurnStall?
  private var turnCursor = TurnCursor()
  @ObservationIgnored private var streamBuffer = StreamBuffer()
  @ObservationIgnored private let streamTicker: any StreamTickScheduling
  @ObservationIgnored private var streamTickPending = false
  @ObservationIgnored private var turnActivity = TurnActivity()
  @ObservationIgnored private let turnWatchTicker: any StreamTickScheduling
  @ObservationIgnored private var turnWatchArmed = false
  @ObservationIgnored var turnWatchInterval: Duration = TurnWatch.silenceInterval
  @ObservationIgnored private var streamTickSeconds: TimeInterval?
  public private(set) var busy = false
  public private(set) var queuedBehindTurn: [TranscriptItem] = []
  public private(set) var outbox: [OutboxEntry] = []
  public private(set) var errorMessage: String?
  public private(set) var paired = false
  public private(set) var credential: CredentialState = .unknown
  public private(set) var hostCapabilities: Set<String> = []
  public private(set) var pushRegistration: PushRegistration.Sink?
  public private(set) var agentPresets: AgentPresetRoster?
  public private(set) var agentPresetFailure: String?
  public private(set) var workspaces: WorkspaceList?
  public private(set) var workspaceFailure: String?
  public private(set) var topicThreads = TopicThreadLedger()
  public private(set) var deviceID: String?
  public private(set) var signerKind: DeviceSignerKind?
  public private(set) var lastSnapshotAt: Date?
  public var approval: ApprovalPrompt? {
    guard let sessionID = selectedSessionID else { return nil }
    return pendingApprovalPrompts.last { $0.sessionID == sessionID }
  }
  public var pendingApprovalPrompts: [ApprovalPrompt] {
    let moment = now()
    return pendingApprovals.filter { !isExpired($0, at: moment) }.map(\.prompt)
  }
  public func pendingApprovals(for sessionID: String) -> [ApprovalPrompt] {
    pendingApprovalPrompts.filter { $0.sessionID == sessionID }
  }
  public var approvalListAvailable: Bool {
    hostCapabilities.contains(ProtocolV1.approvalsQueryCapability) && !unsupportedOpsCapabilities.contains(ProtocolV1.approvalsQueryCapability)
  }
  public var queueAvailable: Bool {
    hostCapabilities.contains(ProtocolV1.queueCapability) && !unsupportedOpsCapabilities.contains(ProtocolV1.queueCapability)
  }
  public var queueEditAvailable: Bool {
    queueAvailable && hostCapabilities.contains(ProtocolV1.queueEditCapability)
  }
  public var globalSearchAvailable: Bool {
    hostCapabilities.contains(ProtocolV1.searchCapability) && !unsupportedOpsCapabilities.contains(ProtocolV1.searchCapability)
  }
  public var fileReferencesAvailable: Bool {
    hostCapabilities.contains(ProtocolV1.fileReferencesCapability) && !unsupportedOpsCapabilities.contains(ProtocolV1.fileReferencesCapability)
  }
  public var promptFilesAvailable: Bool {
    hostCapabilities.contains(ProtocolV1.promptFileCapability) && !unsupportedOpsCapabilities.contains(ProtocolV1.promptFileCapability)
  }
  public private(set) var sessionQueue: SessionQueueSnapshot?
  @ObservationIgnored private var queueRequestGeneration = 0
  public private(set) var queueLoading = false
  public private(set) var queueError: String?
  public private(set) var fileReferenceCandidates: [FileReferenceCandidate] = []
  public private(set) var fileReferencesLoading = false
  public private(set) var fileReferencesError: String?
  public private(set) var pendingFiles: [PendingFileAttachment] = []
  public private(set) var stagingFiles = false
  @ObservationIgnored private var unsupportedOpsCapabilities: Set<String> = []
  @ObservationIgnored private var approvalArrivalGen: [String: UInt64] = [:]
  @ObservationIgnored private var askedApprovalList = false
  @ObservationIgnored private var fileReferenceQueryGen = 0
  @ObservationIgnored private var stagedFileReceipts: [UUID: String] = [:]
  @ObservationIgnored private var stagedFileMeta: [UUID: FileStageReceipt] = [:]
  private struct OptimisticPromptRecord {
    let sessionID: String
    let rowID: UUID
    let text: String
  }
  @ObservationIgnored private var optimisticPrompts: [String: OptimisticPromptRecord] = [:]
  @ObservationIgnored private var optimisticRequestByRowID: [UUID: String] = [:]
  @ObservationIgnored private var liveUserRowIDByMessageID: [String: UUID] = [:]
  private var pendingApprovals: [PendingApproval] = []
  public private(set) var questions: [QuestionRequest] = []
  public private(set) var hiddenQuestionKeys: Set<String> = []
  public private(set) var uiSurfaces: [String: UISurface] = [:]

  // MARK: - Composer state (§10)
  public enum ComposerSupport: Sendable, Equatable {
    case unknown, supported
    case unsupported(String)
    public var isRefused: Bool {
      if case .unsupported = self { return true }
      return false
    }
  }
  public private(set) var permissions: SessionPermissions?
  public private(set) var permissionSupport: ComposerSupport = .unknown
  public private(set) var models: ModelCatalog?
  public private(set) var modelSupport: ComposerSupport = .unknown
  public private(set) var effortSaveSupport: ComposerSupport = .unknown
  public private(set) var usage = UsageTotals()
  public private(set) var transcriptUsage = UsageTotals()
  public private(set) var usageContext: UsageContext?
  public private(set) var usageBalance: UsageBalance?
  public private(set) var usageStats: UsageStats?
  public private(set) var usageDetailLoading = false
  public private(set) var pendingAttachments: [DraftAttachment] = []
  public private(set) var composerError: String?
  @ObservationIgnored private let opsTransport: any SessionOpsTransport
  @ObservationIgnored private let draftStore: DraftStore
  public private(set) var commands: SlashCommandCatalog?
  public private(set) var commandFailure: String?
  public var commandsAvailable: Bool { hostCapabilities.contains(ProtocolV1.commandsCapability) }
  public private(set) var remoteAttachments: [String: Data] = [:]
  public private(set) var attachmentFailures: Set<String> = []
  private var attachmentFetches: Set<String> = []
  private var userMessages = UserMessageLedger()
  @ObservationIgnored private var board: BoardStore?
  @ObservationIgnored private var jobs: JobsStore?
  public func reportComposerFailure(_ text: String) {
    composerError = text
    log.write("ERROR", "composer failure reported (\(text.utf8.count) bytes)")
  }
  public enum HistoryStatus: Sendable, Equatable {
    case loading, ready, unavailable, failed
  }
  public private(set) var historyStatus: HistoryStatus = .loading
  public private(set) var transcriptGap: TranscriptGap?
  public enum TranscriptGap: Sendable, Equatable {
    case answerDidNotArrive, hostWindowMovedPastRows
  }
  public private(set) var historyExplanation: String?
  public private(set) var emptyByDesign = false
  public private(set) var olderHistoryNote: String?
  public var olderHistoryFailed: Bool { olderHistoryNote == Self.olderHistoryFailedNote }
  static let olderHistoryUnavailableNote = "Older history isn't available from this host"
  static let olderHistoryFailedNote = "Older history didn't load. Scroll up to try again."
  public private(set) var threads = SubagentThreads()
  public private(set) var threadNotices: [String: String] = [:]
  public private(set) var historyPrepend = 0
  public private(set) var historyAnchor: UUID?
  public struct ApprovalPrompt: Sendable, Equatable, Identifiable {
    public let id: String
    public let sessionID: String
    public let summary: String
    public let toolName: String
    public let state: String
    public let callID: String?
    public let reason: String?
    public let createdAt: Double?
    public static let openState = "open"
    public static let settledState = "settled"
    public init(
      id: String,
      sessionID: String,
      summary: String,
      toolName: String,
      state: String = ApprovalPrompt.openState,
      callID: String? = nil,
      reason: String? = nil,
      createdAt: Double? = nil
    ) {
      self.id = id; self.sessionID = sessionID; self.summary = summary; self.toolName = toolName
      self.state = state; self.callID = callID; self.reason = reason; self.createdAt = createdAt
    }
    public var isSettled: Bool { state == Self.settledState }
    static func parse(_ payload: JSONValue) -> ApprovalPrompt {
      ApprovalPrompt(
        id: payload["id"]?.stringValue ?? "", sessionID: payload["sessionId"]?.stringValue ?? "",
        summary: payload["summary"]?.stringValue ?? "a tool is asking for permission",
        toolName: payload["toolName"]?.stringValue ?? "",
        state: payload["state"]?.stringValue ?? ApprovalPrompt.openState,
        callID: payload.nonEmpty("callId"), reason: payload.string("reason"),
        createdAt: payload.double("createdAt")
      )
    }
  }
  public struct ApprovalListPage: Sendable, Equatable {
    public let prompts: [ApprovalPrompt]
    public let complete: Bool
    public let unreadable: Int
    public init(prompts: [ApprovalPrompt], complete: Bool, unreadable: Int) {
      self.prompts = prompts; self.complete = complete; self.unreadable = unreadable
    }
    public var isUsableForReconciliation: Bool { complete && unreadable == 0 }
    public var ids: Set<String> { Set(prompts.map(\.id)) }
    public static func parse(_ answer: JSONValue) -> ApprovalListPage? {
      guard let array = answer["approvals"]?.arrayValue else { return nil }
      var prompts: [ApprovalPrompt] = []
      var unreadable = 0
      var seen = Set<String>()
      for raw in array {
        let prompt = ApprovalPrompt.parse(raw)
        guard !prompt.id.isEmpty, !prompt.sessionID.isEmpty, prompt.state != ApprovalPrompt.settledState,
              seen.insert(prompt.id).inserted else { unreadable += 1; continue }
        prompts.append(prompt)
      }
      return ApprovalListPage(prompts: prompts, complete: answer.bool("complete") ?? false, unreadable: unreadable)
    }
  }
  private struct PendingApproval {
    var prompt: ApprovalPrompt
    let arrivedAt: Date
  }
  public static let approvalTimeout: TimeInterval = 120

  // MARK: - Wiring
  private let client: BridgeClient
  private let composerWire: any ComposerTransport
  private let log: EventLog
  private var secrets: SecretStore
  private let credentialVault: any DeviceCredentialVault
  private let now: () -> Date
  private var signalTask: Task<Void, Never>?
  @ObservationIgnored private var hasConnectedPaired = false
  @ObservationIgnored private var preparingOpen = false
  @ObservationIgnored private var automaticLoadGeneration: Int?
  @ObservationIgnored private var latestSnapshot = 0
  private var backgroundedAt: Date?
  private var titlesAsked: Set<String> = []
  private var titleReaskedAtTurnEnd: String?
  private var pager = HistoryPager(oldestCursor: nil, hasMore: false)
  @ObservationIgnored private var historyCheck: Task<Void, Never>?
  private var openInFlightSessionID: String?
  private var paintedPrefix: [TranscriptItem] = []
  private var lastCachedRowCount = -1
  private var lastCachedSeq = -1
  private var historySessionID: String?
  @ObservationIgnored private lazy var threadLoader = ThreadLoader { [weak self] childID, result in
    self?.threadLanded(childID, result)
  }
  #if DEBUG
    @ObservationIgnored private var threadRequestFixture: ThreadLoader.Request?
    @ObservationIgnored private var forkRequestFixture: ((JSONValue) async throws -> JSONValue)?
    @ObservationIgnored private var forkChildBaselines: [String: JSONValue] = [:]
    @ObservationIgnored private var commandWireFixture: (any SessionCommandTransport)?
  #endif
  private static let suspensionThreshold: TimeInterval = 10
  private static let titlePrefetchDistance = 10
  private let cache: TranscriptCache?
  @ObservationIgnored private let launchCache: LaunchCache?
  @ObservationIgnored private let rosterWire: any SessionListTransport
  @ObservationIgnored private let readWire: any SessionReadTransport
  @ObservationIgnored private let answerWire: any PendingCardAnswerTransport
  @ObservationIgnored private let createWire: any SessionCreateTransport
  @ObservationIgnored private let titlesWire: any SessionTitlesTransport
  @ObservationIgnored private let workspaceWire: any SessionWorkspacesTransport
  @ObservationIgnored private let adminWire: any SessionAdminTransport
  @ObservationIgnored private var workspaceRead: Task<Void, Never>?
  @ObservationIgnored private let forkWire: any SessionForkTransport
  @ObservationIgnored private let presetWire: any SessionPresetsTransport
  @ObservationIgnored private let commandWire: any SessionCommandTransport
  @ObservationIgnored private let promptWire: any SessionPromptTransport
  @ObservationIgnored private let usageWire: any UsageTransport
  @ObservationIgnored private let toolImageWire: any ToolImageTransport
  public private(set) var toolImages = ToolImageBook()
  @ObservationIgnored private var usageDetailSession: String?
  @ObservationIgnored private var pendingBalanceSession: String?
  @ObservationIgnored private let questionListWire: any QuestionListTransport
  @ObservationIgnored private let uiWire: any UISurfaceTransport
  @ObservationIgnored private let pushWire: any PushRegistrationTransport
  #if DEBUG
    @ObservationIgnored var usageRouteOverride: String?
    @ObservationIgnored var usageFixtureDeclaresCapability = false
    @ObservationIgnored var usageStatsFixtureDeclaresCapability = false
    @ObservationIgnored private var questionListFixture: (any QuestionListTransport)?
  #endif
  @ObservationIgnored private var askedQuestionList = false
  @ObservationIgnored private var askedUIList = false
  @ObservationIgnored private let topicThreadDefaults: UserDefaults
  @ObservationIgnored var hostCapabilitiesFixture: Set<String>?
  private var legacyHistorySessions: Set<String> = []
  private var rosterBody: WireRows?
  private var lastAlignedSeq = 0
  private var heldBaseline: HeldBaseline?
  private struct HeldBaseline: Equatable {
    var seq: Int
    var marker: UUID?
  }
  private var continuableBaseline: HeldBaseline? {
    guard let held = heldBaseline, let marker = held.marker else { return nil }
    return transcript.contains { $0.id == marker } ? held : nil
  }
  @ObservationIgnored private var resident: ResidentSession?
  private struct PageState {
    var transcript: [TranscriptItem]
    var turnCursor: TurnCursor
    var lastAlignedSeq: Int
    var heldBaseline: HeldBaseline?
    var paintedPrefix: [TranscriptItem]
    var turnRunning: Bool
    var busy: Bool
    var queuedBehindTurn: [TranscriptItem]
    var historyStatus: HistoryStatus
    var historyExplanation: String?
    var emptyByDesign: Bool
    var olderHistoryNote: String?
    var transcriptGap: TranscriptGap?
    var historyAnchor: UUID?
    var pager: HistoryPager
    var historySessionID: String?
    var threads: SubagentThreads
    var threadNotices: [String: String]
    var usage: UsageTotals
    var transcriptUsage: UsageTotals
    var userMessages: UserMessageLedger
  }
  private struct ResidentSession {
    var sessionID: String
    var generation: Int
    var state: PageState
  }
  @ObservationIgnored private var followGeneration = 0
  @ObservationIgnored private var foldingResidentID: String?
  private var rowsOwnerSessionID: String? { foldingResidentID ?? selectedSessionID }
  private var rosterRead: Task<Void, Never>?
  private var agentPresetRead: Task<Void, Never>?
  public init(
    client: BridgeClient,
    log: EventLog,
    secrets: SecretStore,
    credentialVault: (any DeviceCredentialVault)? = nil,
    cache: TranscriptCache? = TranscriptCache.makeDefault(),
    launchCache: LaunchCache? = nil,
    createTransport: (any SessionCreateTransport)? = nil,
    titlesTransport: (any SessionTitlesTransport)? = nil,
    workspacesTransport: (any SessionWorkspacesTransport)? = nil,
    adminTransport: (any SessionAdminTransport)? = nil,
    rosterTransport: (any SessionListTransport)? = nil,
    readTransport: (any SessionReadTransport)? = nil,
    answerTransport: (any PendingCardAnswerTransport)? = nil,
    forkTransport: (any SessionForkTransport)? = nil,
    presetsTransport: (any SessionPresetsTransport)? = nil,
    commandTransport: (any SessionCommandTransport)? = nil,
    promptTransport: (any SessionPromptTransport)? = nil,
    questionListTransport: (any QuestionListTransport)? = nil,
    uiTransport: (any UISurfaceTransport)? = nil,
    pushTransport: (any PushRegistrationTransport)? = nil,
    usageTransport: (any UsageTransport)? = nil,
    toolImageTransport: (any ToolImageTransport)? = nil,
    composerTransport: (any ComposerTransport)? = nil,
    topicThreadDefaults: UserDefaults = .standard,
    now: @escaping () -> Date = { Date() },
    streamTicker: (any StreamTickScheduling)? = nil,
    turnWatchTicker: (any StreamTickScheduling)? = nil,
    opsTransport: (any SessionOpsTransport)? = nil
  ) {
    self.client = client; self.composerWire = composerTransport ?? client
    self.log = log; self.secrets = secrets
    self.credentialVault = credentialVault ?? secrets
    self.cache = cache; self.launchCache = launchCache
    self.rosterWire = rosterTransport ?? client; self.readWire = readTransport ?? client
    self.answerWire = answerTransport ?? client; self.createWire = createTransport ?? client
    self.titlesWire = titlesTransport ?? client; self.workspaceWire = workspacesTransport ?? client
    self.adminWire = adminTransport ?? client; self.forkWire = forkTransport ?? client
    self.presetWire = presetsTransport ?? client; self.commandWire = commandTransport ?? client
    self.promptWire = promptTransport ?? client; self.usageWire = usageTransport ?? client
    self.toolImageWire = toolImageTransport ?? client; self.questionListWire = questionListTransport ?? client
    self.uiWire = uiTransport ?? client; self.pushWire = pushTransport ?? client
    self.topicThreadDefaults = topicThreadDefaults; self.now = now
    self.streamTicker = streamTicker ?? LiveStreamTicker(); self.turnWatchTicker = turnWatchTicker ?? LiveStreamTicker()
    self.topicThreads = TopicThreadLedger.load(from: topicThreadDefaults)
    self.opsTransport = opsTransport ?? client
    self.draftStore = DraftStore(defaults: topicThreadDefaults)
  }
  public var usageServiced: Bool {
    #if DEBUG
      if usageFixtureDeclaresCapability { return true }
    #endif
    return hostCapabilities.contains(ProtocolV1.usageCapability)
  }
  public var usageStatsServiced: Bool {
    #if DEBUG
      if usageStatsFixtureDeclaresCapability { return true }
    #endif
    return hostCapabilities.contains(ProtocolV1.usageStatsCapability)
  }
  public func attachBoard(_ store: BoardStore?) { board = store }
  public func attachJobs(_ store: JobsStore?) { jobs = store }

  // MARK: - Launch cache
  @discardableResult
  public func hydrateRoster() -> Bool {
    guard sessions.isEmpty, let launchCache, let envelope = launchCache.read(.roster) else { return false }
    let rows = RemoteSession.list(from: envelope.payload)
    guard !rows.isEmpty else { return false }
    sessions = rows; rosterIsCached = true; rosterBody = WireRows(envelope.payload["sessions"]?.arrayValue ?? [])
    log.write("CACHE", "roster painted from disk: \(rows.count) row(s), saved " + "\(Self.stamp(envelope.savedAt))")
    return true
  }
  public func forgetCachedRoster() {
    guard rosterIsCached else { return }
    sessions = []; rosterIsCached = false
  }
  func adoptRoster(_ rows: [RemoteSession]) {
    defer { restoreRosterThreads() }
    let wasCached = rosterIsCached
    rosterIsCached = false
    let merged = RowMerge.merge(cached: sessions, incoming: rows)
    if merged.isUnchanged {
      if wasCached { log.write("CACHE", "the live roster matches the cached one; \(rows.count) row(s) kept in place") }
      return
    }
    sessions = merged.rows
    log.write("SYNC", "roster merged: \(merged.added.count) new, \(merged.changed.count) changed, "
      + "\(merged.dropped.count) gone")
    syncTurnWatch()
  }
  private func persistRosterBody(token: String) {
    guard let launchCache else { return }
    guard let body = rosterBody?.array(ordered: sessions.map(\.id)) else {
      log.write("WARN", "roster cache not written: a row on screen was never on the wire")
      return
    }
    let started = Date()
    let landed = launchCache.write(
      .roster, payload: .object(["sessions": .array(body)]), rows: body.count, token: token
    )
    guard landed else { log.write("WARN", "roster cache write failed; this launch keeps no copy"); return }
    let bytes = launchCache.meta().entry(.roster)?.bytes ?? 0
    log.write("CACHE", String(
      format: "roster cache saved: %d row(s), %d byte(s) in %.0fms",
      body.count, bytes, Date().timeIntervalSince(started) * 1000))
  }
  private static func stamp(_ date: Date) -> String {
    date.formatted(.iso8601.year().month().day().dateSeparator(.dash)
      .time(includingFractionalSeconds: false))
  }
  public func routeDiagnostics() async -> RouteDiagnostics { await client.routeDiagnostics() }
  public func selectRouteMode(_ mode: RouteMode) async -> Bool { await client.selectRouteMode(mode) }

  public func start(forPairing: Bool = false) {
    guard signalTask == nil else { return }
    signalTask = Task { [weak self] in
      guard let stream = await self?.clientSignals() else { return }
      for await signal in stream {
        guard let self else { return }
        await self.consume(signal)
      }
    }
    Task {
      await restorePendingCards()
      await restoreOutbox()
      guard signalTask != nil, forPairing || credential == .present else { return }
      await client.start()
    }
  }
  public func stop() {
    cancelHistoryCheck()
    signalTask?.cancel()
    signalTask = nil
    Task { await client.stop() }
  }
  private func clientSignals() async -> AsyncStream<BridgeSignal> { await client.signals() }

  // MARK: - Signal handling
  private func consume(_ signal: BridgeSignal) async {
    switch signal {
    case .link(let state): await adoptLink(state)
    case .event(let seq, let topic, let payload): apply(seq: seq, topic: topic, payload: payload)
    case .gap(let expected, let received):
      log.write("SYNC", "event gap: expected seq=\(expected), got \(received); pulling a fresh baseline")
      await realign(reason: "gap")
    case .notice(let text): log.write("NOTE", text)
    case .dialling(let origin, let role):
      diallingOrigin = origin; diallingRole = role
    case .linkFailure(let failure): linkFailure = failure
    }
  }
  func adoptLink(_ state: LinkState) async {
    let wasLive = link == .live(paired: true)
    link = state
    if state.isLive, let origin = diallingOrigin {
      linkFailure = nil
      OriginLedger.noteLive(origin)
    }
    if !state.isLive {
      turnActivity.closeTurn()
      dropTurnStall("the link is down")
      disarmTurnWatch()
      followGeneration &+= 1
      settleGap()
      if pager.inFlight { pager.fail() }
      loadingOlderHistory = false; olderHistoryNote = nil
      cancelHistoryCheck()
      attachmentFetches.removeAll(); attachmentFailures.removeAll()
      toolImages.onLinkDown()
      if let held = resident {
        log.write("SYNC", "resident \(String(held.sessionID.suffix(8))) dropped: "
          + "the stream it was painted on is gone")
        resident = nil
      }
      hostCapabilities = []; pushRegistration = nil; askedQuestionList = false
      askedUIList = false; agentPresets = nil; agentPresetFailure = nil
      askedApprovalList = false; sessionQueue = nil; queueError = nil; queueLoading = false
      fileReferenceCandidates = []; unsupportedOpsCapabilities = []; fileReferencesError = nil
    } else if let fixture = hostCapabilitiesFixture {
      hostCapabilities = fixture
    } else { hostCapabilities = await client.hostCapabilities() }
    if state.isLive, hostCapabilities.contains(ProtocolV1.questionListCapability), !askedQuestionList {
      askedQuestionList = true
      Task { await self.refreshPendingQuestions(reason: "new socket") }
    }
    if state.isLive, hostCapabilities.contains(ProtocolV1.uiListCapability), !askedUIList {
      askedUIList = true
      Task { await self.refreshUISurfaces(reason: "new socket") }
    }
    if state.isLive, approvalListAvailable, !askedApprovalList {
      askedApprovalList = true
      Task { await self.refreshPendingApprovals(reason: "new socket") }
    }
    if case .live(let isPaired) = state {
      let reconnecting = hasConnectedPaired
      if isPaired { hasConnectedPaired = true }
      paired = isPaired
      if !wasLive, errorMessage != nil {
        log.write("SYNC", "the link is live again; the failure from the old socket is withdrawn")
        errorMessage = nil
      }
      if isPaired, !wasLive, selectedSessionID != nil {
        log.write("SYNC", "connected; re-aligning on the open session")
        await realign(reason: "reconnect")
        // First connection establishes follow; only a replacement restores an existing queue.
        if reconnecting, queueAvailable, let sessionID = selectedSessionID {
          _ = await refreshSessionQueue(sessionID: sessionID)
        }
      }
      if isPaired {
        await pumpOutbox()
      }
    }
    if !state.isLive {
      workspaces = nil; workspaceFailure = nil
    }
    syncTurnWatch()
  }
  func apply(seq: Int, topic: String, payload: JSONValue) {
    guard topic == ProtocolV1.Topic.sessionDelta else {
      if topic == ProtocolV1.Topic.approvalRequest { applyApprovalRequest(ApprovalPrompt.parse(payload)) }
      if topic == ProtocolV1.Topic.questionRequest { applyQuestionRequest(payload) }
      if topic == ProtocolV1.Topic.uiRequest { applyUIRequest(payload) }
      if topic == ProtocolV1.Topic.boardChanged, let board {
        Task { await board.noteEvent(topic: topic, payload: payload) }
      }
      if topic == ProtocolV1.Topic.jobsChanged, let jobs { jobs.noteEvent(topic: topic, payload: payload) }
      return
    }
    let frameSessionID = payload["sessionId"]?.stringValue
    guard frameSessionID == selectedSessionID else {
      if let frameSessionID, frameSessionID == resident?.sessionID {
        foldResident(seq: seq, payload: payload)
      } else {
        log.write("EVENT", "delta for \(frameSessionID.map { String($0.suffix(8)) } ?? "no session") "
          + "ignored; \(selectedSessionID.map { String($0.suffix(8)) } ?? "no session") is open "
          + "and nothing else is held")
      }
      return
    }
    foldSessionDelta(seq: seq, payload: payload)
  }
  private func foldSessionDelta(seq: Int, payload: JSONValue) {
    let kind = payload["kind"]?.stringValue ?? ""
    let delta = SessionDelta.parse(kind: kind, payload: payload)
    // Open the turn first so the activity recorded below is not wiped by a reset openTurn.
    noteLiveTurn(for: delta)
    noteTurnWatchActivity(delta)
    if !delta.isBufferedText { landStreamBuffer(reason: kind) }
    switch delta {
    case .text(let text):
      turnCursor.liveActivity()
      bufferStreaming(kind: .assistant, text: text, turn: turnCursor.current)
    case .reasoning(let text):
      turnCursor.liveActivity()
      bufferStreaming(kind: .reasoning, text: text, turn: turnCursor.current)
    case .toolCall(let callID, let name, let argumentsDelta):
      turnCursor.liveActivity()
      applyToolCall(
        callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turnCursor.current)
    case .toolResult(let callID, let output, let isError, let meta):
      turnCursor.liveActivity()
      streamIndex.applyToolResultDelta(
        in: &transcript, callID: callID, output: output, isError: isError, meta: meta, turn: turnCursor.current)
      if isError, threads.failed(callID: callID) { log.write("EVENT", "thread on call \(callID) marked failed") }
    case .userMessage(let message): applyUserMessage(message, eventSeq: seq)
    case .subagent(let spawn):
      let known = threads.thread(childID: spawn.childID) != nil
      threads.catalog(childID: spawn.childID, callID: spawn.callID, label: spawn.label, mode: spawn.mode, seq: seq)
      log.write("EVENT", "subagent \(String(spawn.childID.suffix(8))) \(known ? "refreshed" : "spawned") "
        + "call=\(spawn.callID ?? "-")")
    case .usage(let update):
      turnCursor.fold(usageTurn: update.turn)
      usage.fold(update)
    case .turnEnd(let reason):
      turnCursor.turnEnded()
      let nextTurnQueued = settleQueuedBehindTurn()
      turnRunning = nextTurnQueued; busy = nextTurnQueued
      settleTurnRows()
      noteTurnEnd(nextTurnQueued: nextTurnQueued)
      persistCache(
        sessionID: rowsOwnerSessionID, lastSeq: lastAlignedSeq, marker: heldBaseline?.marker)
      log.write("EVENT", "turn-end seq=\(seq) reason=\(reason)")
      if foldingResidentID == nil { reaskTitleAtTurnEnd() }
      if foldingResidentID == nil { kickOutboxPump() }
    case .unhandled(let unknown): log.write("EVENT", "ignored session.delta kind=\(unknown) at seq=\(seq)")
    }
  }
  private func applyQuestionRequest(_ payload: JSONValue) {
    guard let request = Questions.parseRequest(payload) else {
      log.write("WARN", "question.request without a session/call id; ignored")
      return
    }
    if request.state == QuestionRequest.settledState {
      let held = questions.contains(where: { $0.key == request.key })
      retireQuestion(request.key)
      if held { log.write("EVENT", "question.request \(request.key) settled; card removed") }
      return
    }
    foldQuestion(request)
    writeQuestionCard(request, payload: payload)
    log.write("EVENT", "question.request \(request.key) state=\(request.state) "
      + "\(request.questions.count) question(s)")
  }
  private func foldQuestion(_ request: QuestionRequest) {
    cardArrivalGen &+= 1
    questionArrivalGen[request.key] = cardArrivalGen
    if let index = questions.firstIndex(where: { $0.key == request.key }) {
      questions[index] = request
    } else { questions.append(request) }
  }
  public func hideQuestion(_ request: QuestionRequest) {
    guard questions.contains(where: { $0.key == request.key }),
          hiddenQuestionKeys.insert(request.key).inserted
    else { return }
    log.write("ACTION", "question \(request.key) card closed; the host is still waiting")
  }
  public func isQuestionHidden(_ request: QuestionRequest) -> Bool { hiddenQuestionKeys.contains(request.key) }
  public func hiddenQuestions(sessionID: String) -> [QuestionRequest] {
    questions.filter { $0.sessionID == sessionID && hiddenQuestionKeys.contains($0.key) }
  }
  @discardableResult
  public func reopenHiddenQuestions(sessionID: String, callID: String = "") -> Int {
    let closed = hiddenQuestions(sessionID: sessionID)
    guard !closed.isEmpty else { return 0 }
    let named = callID.isEmpty ? [] : closed.filter { $0.callID == callID }
    let reopening = named.isEmpty ? closed : named
    for request in reopening { hiddenQuestionKeys.remove(request.key) }
    log.write("ACTION", "question \(reopening.count) card(s) reopened in \(sessionID)")
    return reopening.count
  }
  private func retireQuestion(_ key: String) {
    questions.removeAll { $0.key == key }
    hiddenQuestionKeys.remove(key)
    questionArrivalGen.removeValue(forKey: key)
    deleteQuestionCard(key: key)
  }
  private func fetchCardList(
    method: String, capability: String, reason: String,
    fetch: () async throws -> JSONValue
  ) async -> (answer: JSONValue, startedGen: UInt64)? {
    guard link.isLive else { log.write("CACHE", "\(method) not asked (\(reason)): the link is not live"); return nil }
    guard hostCapabilities.contains(capability) else { log.write("CACHE", "\(method) not asked (\(reason)): this host announced no list"); return nil }
    let startedGen = cardArrivalGen
    do { return (try await fetch(), startedGen) }
    catch {
      let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code ?? error.localizedDescription
      log.write("WARN", "\(method) failed (\(reason)): \(code); every card left where it was")
      return nil
    }
  }
  @discardableResult
  public func refreshPendingQuestions(reason: String) async -> [String] {
    guard let (answer, startedGen) = await fetchCardList(method: "question.list", capability: ProtocolV1.questionListCapability, reason: reason, fetch: { try await self.questionListSource.listPendingQuestions() }) else { return [] }
    guard let list = Questions.parseList(answer) else {
      log.write("WARN", "question.list answered no list (\(reason)); every card left where it was"); return []
    }
    return applyPendingQuestions(list, reason: reason, startedGen: startedGen)
  }
  private func applyPendingQuestions(
    _ list: Questions.PendingList,
    reason: String,
    startedGen: UInt64
  ) -> [String] {
    var adopted = 0
    for row in list.rows where !questions.contains(where: { $0.key == row.request.key }) {
      guard !hiddenQuestionKeys.contains(row.request.key) else { continue }
      foldQuestion(row.request)
      writeQuestionCard(row.request, payload: row.payload)
      adopted += 1
    }
    var retired: [String] = []
    if list.isUsableForReconciliation {
      let listed = list.keys
      let held = Set(questions.map(\.key)).union(hiddenQuestionKeys)
      for key in held.subtracting(listed).sorted() {
        // CE-13 (RK-10): never retire a live card that arrived after question.list was initiated.
        if (questionArrivalGen[key] ?? 0) > startedGen { continue }
        retireQuestion(key)
        retired.append(key)
      }
      log.write("CACHE", "question.list (\(reason)): host holds \(listed.count) question(s), "
        + "\(adopted) card(s) adopted, \(retired.count) retired")
    } else {
      log.write("WARN", "question.list (\(reason)) was partial or carried "
        + "\(list.unreadable) unreadable row(s); \(adopted) card(s) adopted, nothing retired")
    }
    return retired
  }

  // MARK: - Interactive replies (§35)
  public func uiSurface(sessionId: String, callId: String) -> UISurface? { uiSurfaces["\(sessionId)/\(callId)"] }
  private func applyUIRequest(_ payload: JSONValue) {
    guard let surface = UISurfaces.parseRequest(payload) else {
      log.write("WARN", "ui.request without a session/call id, or with a state this build " + "cannot read; ignored")
      return
    }
    if surface.state == .settled {
      let held = uiSurfaces[surface.key] != nil
      retireUISurface(surface.key)
      if held { log.write("EVENT", "ui.request \(surface.key) settled; card removed") }
      return
    }
    foldUISurface(surface)
    writeUISurfaceCard(surface, payload: payload)
    log.write("EVENT", "ui.request \(surface.key) state=\(surface.state.rawValue) "
      + "\(surface.html.utf8.count) html byte(s)")
  }
  private func foldUISurface(_ surface: UISurface) {
    cardArrivalGen &+= 1
    uiSurfaceArrivalGen[surface.key] = cardArrivalGen; uiSurfaces[surface.key] = surface
  }
  private func retireUISurface(_ key: String) {
    uiSurfaces.removeValue(forKey: key)
    uiSurfaceArrivalGen.removeValue(forKey: key)
    deleteUISurfaceCard(key: key)
  }
  private func writeUISurfaceCard(_ surface: UISurface, payload: JSONValue) {
    guard let cache else { return }
    let card = CachedUISurface(key: surface.key, payload: payload)
    enqueueCardWrite { try? cache.saveUISurface(card) }
  }
  private func deleteUISurfaceCard(key: String) {
    guard let cache else { return }
    enqueueCardWrite { try? cache.removeUISurface(key: key) }
  }
  @discardableResult
  public func refreshUISurfaces(reason: String) async -> [String] {
    guard let (answer, startedGen) = await fetchCardList(method: "ui.list", capability: ProtocolV1.uiListCapability, reason: reason, fetch: { try await self.uiWire.listUISurfaces() }) else { return [] }
    guard let list = UISurfaces.parseList(answer) else {
      log.write("WARN", "ui.list answered no list (\(reason)); every card left where it was"); return []
    }
    return applyPendingUISurfaces(list, reason: reason, startedGen: startedGen)
  }
  private func applyPendingUISurfaces(
    _ list: UISurfaces.PendingList,
    reason: String,
    startedGen: UInt64
  ) -> [String] {
    var adopted = 0
    for row in list.rows where uiSurfaces[row.surface.key] == nil {
      foldUISurface(row.surface)
      writeUISurfaceCard(row.surface, payload: row.payload)
      adopted += 1
    }
    guard list.isUsableForReconciliation else {
      log.write("WARN", "ui.list (\(reason)) was partial or carried \(list.unreadable) "
        + "unreadable row(s); \(adopted) adopted, nothing retired")
      return []
    }
    let listed = list.keys
    var retired: [String] = []
    for key in Set(uiSurfaces.keys).subtracting(listed).sorted() {
      // CE-13 (RK-10): never retire a live UI card that arrived after ui.list started.
      if (uiSurfaceArrivalGen[key] ?? 0) > startedGen { continue }
      retireUISurface(key)
      retired.append(key)
    }
    log.write("CACHE", "ui.list (\(reason)): host holds \(listed.count) card(s), "
      + "\(adopted) adopted, \(retired.count) retired")
    return retired
  }
  public func sendUIEvent(
    sessionId: String,
    callId: String,
    type: String,
    payload: JSONValue?
  ) async {
    let key = "\(sessionId)/\(callId)"
    guard hostCapabilities.contains(ProtocolV1.uiCapability) else {
      log.write("CACHE", "ui.event \(key) not sent: this host announced no ui.v1")
      return
    }
    do {
      _ = try await uiWire.uiEvent(payload: UISurfaces.eventRequest(
        sessionId: sessionId, callId: callId, type: type, payload: payload
      ))
      errorMessage = nil
      log.write("ACTION", "ui.event \(key) type=\(type)")
    } catch {
      if UISurfaces.isNoLongerLive(error) {
        retireUISurface(key)
        log.write("EVENT", "ui.event \(key) refused with \(ProtocolV1.Code.uiUnknown): "
          + "the host does not hold it; card removed")
      }
      report(error, action: "ui.event")
    }
  }
  private func applyApprovalRequest(_ prompt: ApprovalPrompt) {
    guard !prompt.id.isEmpty, !prompt.sessionID.isEmpty else {
      log.write("WARN", "approval.request without id/sessionId; ignored")
      return
    }
    if prompt.isSettled {
      let wasHeld = pendingApprovals.contains { $0.prompt.id == prompt.id }
      retireApproval(prompt.id)
      if wasHeld { log.write("EVENT", "approval.request id=\(prompt.id) settled; card removed") }
      return
    }
    pruneExpiredApprovals()
    let held = pendingApprovals.first { $0.prompt.id == prompt.id }
    // A replay updates the card in place and keeps its original arrival, so the approval
    // window still runs from the first announcement instead of restarting on every echo.
    let arrivedAt = held?.arrivedAt ?? now()
    foldApproval(prompt, arrivedAt: arrivedAt)
    writeApprovalCard(prompt, arrivedAt: arrivedAt)
    if held != nil {
      log.write("EVENT", "approval.request id=\(prompt.id) re-announced; card updated in place")
    } else {
      log.write("EVENT", "approval.request id=\(prompt.id) tool=\(prompt.toolName) "
        + "\(pendingApprovals.count) waiting across every session")
    }
  }
  private func foldApproval(_ prompt: ApprovalPrompt, arrivedAt: Date) {
    cardArrivalGen &+= 1
    approvalArrivalGen[prompt.id] = cardArrivalGen
    if let index = pendingApprovals.firstIndex(where: { $0.prompt.id == prompt.id }) {
      pendingApprovals[index] = PendingApproval(prompt: prompt, arrivedAt: arrivedAt)
      return
    }
    pendingApprovals.append(PendingApproval(prompt: prompt, arrivedAt: arrivedAt))
  }
  private func dropApproval(_ id: String) {
    pendingApprovals.removeAll { $0.prompt.id == id }
  }
  private func retireApproval(_ id: String) {
    dropApproval(id)
    approvalArrivalGen.removeValue(forKey: id)
    deleteApprovalCard(id: id)
  }
  private func pruneExpiredApprovals() {
    let moment = now()
    let expired = pendingApprovals.filter { isExpired($0, at: moment) }
    guard !expired.isEmpty else { return }
    let ids = Set(expired.map { $0.prompt.id })
    pendingApprovals.removeAll { ids.contains($0.prompt.id) }
    for entry in expired {
      approvalArrivalGen.removeValue(forKey: entry.prompt.id)
      deleteApprovalCard(id: entry.prompt.id)
    }
  }

  @discardableResult
  public func refreshPendingApprovals(reason: String) async -> [String] {
    guard let (answer, startedGen) = await fetchCardList(
      method: "approval.list", capability: ProtocolV1.approvalsQueryCapability, reason: reason,
      fetch: { try await self.opsTransport.request(ProtocolV1.Method.approvalList, payload: .object([:])) }
    ) else { return [] }
    guard let list = ApprovalListPage.parse(answer) else {
      log.write("WARN", "approval.list answered no list (\(reason)); every card left where it was")
      return []
    }
    return applyPendingApprovals(list, reason: reason, startedGen: startedGen)
  }

  private func applyPendingApprovals(
    _ list: ApprovalListPage,
    reason: String,
    startedGen: UInt64
  ) -> [String] {
    var adopted = 0
    for prompt in list.prompts {
      let existed = pendingApprovals.contains { $0.prompt.id == prompt.id }
      let arrivedAt = now()
      foldApproval(prompt, arrivedAt: arrivedAt)
      writeApprovalCard(prompt, arrivedAt: arrivedAt)
      if !existed { adopted += 1 }
    }
    var retired: [String] = []
    if list.isUsableForReconciliation {
      let listed = list.ids
      for id in pendingApprovals.map({ $0.prompt.id }) where !listed.contains(id) {
        // CE-13: never retire an approval announced after approval.list was initiated.
        if (approvalArrivalGen[id] ?? 0) > startedGen { continue }
        retireApproval(id)
        retired.append(id)
      }
      log.write("CACHE", "approval.list (\(reason)): host holds \(list.prompts.count) approval(s), \(adopted) adopted, \(retired.count) retired")
    } else {
      log.write("WARN", "approval.list (\(reason)) was partial or carried \(list.unreadable) unreadable row(s); \(adopted) adopted, nothing retired")
    }
    return retired
  }
  private func isExpired(_ entry: PendingApproval, at moment: Date) -> Bool {
    moment.timeIntervalSince(entry.arrivedAt) >= Self.approvalTimeout
  }
  var heldApprovalIDs: [String] { pendingApprovals.map(\.prompt.id) }

  // MARK: - The card ledger on disk
  @ObservationIgnored private var cardWrite: Task<Void, Never>?
  private func enqueueCardWrite(_ body: @escaping @Sendable () -> Void) {
    let previous = cardWrite
    cardWrite = Task.detached(priority: .utility) {
      await previous?.value
      body()
    }
  }
  func flushCardWrites() async { await cardWrite?.value }
  private func writeQuestionCard(_ request: QuestionRequest, payload: JSONValue) {
    guard let cache else { return }
    let card = CachedPendingQuestion(key: request.key, payload: payload)
    enqueueCardWrite { try? cache.savePending(question: card) }
  }
  private func deleteQuestionCard(key: String) {
    guard let cache else { return }
    enqueueCardWrite { try? cache.removePendingQuestion(key: key) }
  }
  private func writeApprovalCard(_ prompt: ApprovalPrompt, arrivedAt: Date) {
    guard let cache else { return }
    let card = CachedPendingApproval(
      id: prompt.id, sessionID: prompt.sessionID, summary: prompt.summary, toolName: prompt.toolName,
      arrivedAt: arrivedAt.timeIntervalSince1970
    )
    enqueueCardWrite { try? cache.savePending(approval: card) }
  }
  private func deleteApprovalCard(id: String) {
    guard let cache else { return }
    enqueueCardWrite { try? cache.removePendingApproval(id: id) }
  }
  func restorePendingCards() async {
    guard let cache else { return }
    let stored = await Self.offMainActor { try? cache.loadPendingCards() }
    guard let stored else { log.write("CACHE", "pending cards not restored: the database could not be read"); return }
    var restoredQuestions = 0
    for card in stored.questions {
      guard let request = Questions.parseRequest(card.payload),
            request.state != QuestionRequest.settledState
      else { continue }
      foldQuestion(request)
      restoredQuestions += 1
    }
    var restoredSurfaces = 0
    if let storedSurfaces = await Self.offMainActor({ try? cache.loadUISurfaces() }) {
      for card in storedSurfaces {
        guard let surface = UISurfaces.parseRequest(card.payload),
              surface.state != .settled
        else { continue }
        foldUISurface(surface)
        restoredSurfaces += 1
      }
    }
    let moment = now()
    var restoredApprovals = 0
    var expired: [String] = []
    for card in stored.approvals {
      let arrivedAt = Date(timeIntervalSince1970: card.arrivedAt)
      guard moment.timeIntervalSince(arrivedAt) < Self.approvalTimeout else { expired.append(card.id); continue }
      foldApproval(
        ApprovalPrompt( id: card.id, sessionID: card.sessionID, summary: card.summary, toolName: card.toolName
      ),
        arrivedAt: arrivedAt
      )
      restoredApprovals += 1
    }
    if !expired.isEmpty {
      let rejected = expired
      await Self.offMainActor {
        for id in rejected { try? cache.removePendingApproval(id: id) }
      }
    }
    if restoredSurfaces > 0 { log.write("CACHE", "interactive cards restored: \(restoredSurfaces)") }
    log.write("CACHE", "pending cards restored: \(restoredQuestions) question(s), " + "\(restoredApprovals) approval(s)"
      + (expired.isEmpty ? "" : ", \(expired.count) expired approval(s) dropped"))
  }
  private func forgetAllCards() {
    guard let cache else { return }
    enqueueCardWrite { try? cache.removeAllPendingCards() }
  }
  private func applyUserMessage(_ message: UserMessageDelta, eventSeq: Int) {
    if foldingResidentID == nil, let queue = sessionQueue, queue.sessionID == selectedSessionID, !queue.items.isEmpty {
      let remaining = queue.items.filter { item in
        item.itemID != message.messageID && (item.rpcId == nil || item.rpcId != message.optimisticID)
      }
      if remaining.count != queue.items.count {
        sessionQueue = SessionQueueSnapshot(sessionID: queue.sessionID, running: queue.running, cursor: queue.cursor, items: remaining)
      }
    }
    if let actor = message.actor, let childID = actor.sessionID, actor.kind == .agent {
      let attached = actor.isSettleNotice
        ? threads.settle(childID: childID, seq: eventSeq, text: message.text)
        : threads.reply(childID: childID, seq: eventSeq, text: message.text, actor: actor)
      if attached {
        log.write("EVENT", "user-message \(message.messageID ?? "-") threaded under " + String(childID.suffix(8)))
      }
    }
    if let actor = message.actor, actor.kind == .agent, actor.sessionID == nil, actor.isSettleNotice,
       threads.settleUnattributed(seq: eventSeq, text: message.text) {
      log.write("EVENT", "user-message \(message.messageID ?? "-") settled the only running thread")
    }
    if let task = TaskMessage.inbound(actor: message.actor, form: nil, text: message.text) {
      transcript.appendTaskMessage(task, text: message.text, turn: turnCursor.current)
      log.write("EVENT", "user-message \(message.messageID ?? "-") task line from "
        + (task.peerSessionID.map { String($0.suffix(8)) } ?? "an unnamed session"))
      return
    }
    guard !message.isEmpty else { return }
    let verdict = userMessages.decide(messageID: message.messageID, text: message.text, optimisticId: message.optimisticID)
    let echoedAttachments = message.allAttachments
    if verdict != .duplicate, let optimisticID = message.optimisticID,
       let record = optimisticPrompts[optimisticID], record.sessionID == rowsOwnerSessionID {
      forgetOptimisticPrompt(requestID: optimisticID, cancelLedgerEcho: false)
      if let index = queuedBehindTurn.firstIndex(where: { $0.id == record.rowID }) {
        var row = queuedBehindTurn.remove(at: index)
        if !echoedAttachments.isEmpty { row.attachments = echoedAttachments }
        row.turn = turnCursor.liveUserMessage()
        row.delivery = nil; row.deliveryFailure = nil; row.isError = false; row._outboxEntryID = nil
        streamIndex.settleStreamingRows(in: &transcript)
        transcript.append(row)
        rememberLiveUserRow(messageID: message.messageID, rowID: row.id)
        log.write("EVENT", "user-message \(message.messageID ?? "-") claimed queued row by optimisticId")
        return
      }
      if let index = transcript.firstIndex(where: { $0.id == record.rowID }) {
        if !echoedAttachments.isEmpty { transcript[index].attachments = echoedAttachments }
        transcript[index].delivery = nil; transcript[index].deliveryFailure = nil
        transcript[index].isError = false; transcript[index]._outboxEntryID = nil
        rememberLiveUserRow(messageID: message.messageID, rowID: transcript[index].id)
        log.write("EVENT", "user-message \(message.messageID ?? "-") claimed optimistic row by optimisticId")
        return
      }
    }
    if verdict != .duplicate,
       let index = queuedBehindTurn.lastIndex(where: { $0.kind == .user && $0.text == message.text }) {
      var row = queuedBehindTurn.remove(at: index)
      forgetOptimisticPrompt(forRowID: row.id)
      if !echoedAttachments.isEmpty { row.attachments = echoedAttachments }
      row.turn = turnCursor.liveUserMessage()
      row.delivery = nil; row.deliveryFailure = nil; row.isError = false; row._outboxEntryID = nil
      streamIndex.settleStreamingRows(in: &transcript)
      transcript.append(row)
      rememberLiveUserRow(messageID: message.messageID, rowID: row.id)
      log.write("EVENT", "user-message \(message.messageID ?? "-") landed at its recorded place in the running turn")
      return
    }
    if verdict != .duplicate, let index = transcript.firstIndex(where: { isQueuedRow($0, text: message.text) }) {
      if !echoedAttachments.isEmpty { transcript[index].attachments = echoedAttachments }
      transcript[index].delivery = nil; transcript[index].deliveryFailure = nil; transcript[index].isError = false
      transcript[index]._outboxEntryID = nil
      forgetOptimisticPrompt(forRowID: transcript[index].id)
      rememberLiveUserRow(messageID: message.messageID, rowID: transcript[index].id)
      log.write("EVENT", "user-message \(message.messageID ?? "-") carried the row waiting in the queue")
      return
    }
    switch verdict {
    case .duplicate: log.write("EVENT", "user-message \(message.messageID ?? "-") already placed; skipped")
    case .echo:
      if let index = transcript.lastIndex(where: { $0.kind == .user && $0.text == message.text }) {
        if !echoedAttachments.isEmpty { transcript[index].attachments = echoedAttachments }
        rememberLiveUserRow(messageID: message.messageID, rowID: transcript[index].id)
      } else {
        transcript.appendUserMessage(
          text: message.text, attachments: echoedAttachments,
          fromPerson: message.actor == nil || message.actor?.kind == .human,
          sourceKind: message.actor?.sourceKind ?? "user", turn: turnCursor.liveUserMessage()
        )
        rememberLiveUserRow(messageID: message.messageID, rowID: transcript.last?.id)
      }
      log.write("EVENT", "user-message \(message.messageID ?? "-") folded into the row this phone sent")
    case .append:
      let turn = turnCursor.liveUserMessage()
      transcript.appendUserMessage(
        text: message.text, attachments: echoedAttachments,
        fromPerson: message.actor == nil || message.actor?.kind == .human,
        sourceKind: message.actor?.sourceKind ?? "user", turn: turn
      )
      rememberLiveUserRow(messageID: message.messageID, rowID: transcript.last?.id)
      log.write("EVENT", "user-message \(message.messageID ?? "-") \(message.allAttachments.count) attachment(s)")
    }
  }
  private func applyToolCall(
    callID: String,
    name: String,
    argumentsDelta: String,
    turn: Int? = nil
  ) {
    streamIndex.applyToolCallDelta(
      in: &transcript, callID: callID, name: name, argumentsDelta: argumentsDelta, turn: turn)
  }
  private func bufferStreaming(kind: TranscriptItem.Kind, text: String, turn: Int?) {
    guard !text.isEmpty else { return }
    streamBuffer.append(StreamIncrement(kind: kind, text: text, turn: turn))
    armStreamTick()
  }
  private func armStreamTick() {
    guard !streamTickPending, !streamBuffer.isEmpty else { return }
    let growing = growingCharacters(landing: streamBuffer.firstKind, characters: streamBuffer.characterCount)
    let seconds = StreamCadence.seconds(forStreamingCharacters: growing)
    streamTickPending = true; streamTickSeconds = seconds
    streamTicker.schedule(after: seconds) { [weak self] in
      guard let self else { return }
      self.landStreamBuffer(reason: "tick")
    }
  }
  @discardableResult
  private func landStreamBuffer(reason: String) -> Bool {
    streamTickPending = false
    streamTicker.cancel()
    guard let batch = streamBuffer.drain() else { return false }
    let seconds = streamTickSeconds ?? StreamCadence.seconds(forStreamingCharacters: 0)
    streamTickSeconds = nil
    #if DEBUG
    let characters = batch.reduce(0) { $0 + $1.text.count }
    let flushSignpost = SessionSignpost.begin(
      "stream-flush",
      "reason=\(reason) merged=\(batch.count) chars=\(characters)")
    defer { SessionSignpost.end("stream-flush", flushSignpost) }
    #endif
    streamIndex.applyStreamBatch(batch, in: &transcript)
    #if DEBUG
    let tier = StreamCadence.milliseconds(seconds)
    let row = transcript.last.map { $0.streaming ? $0.text.count : 0 } ?? 0
    log.write("STREAM", "flush reason=\(reason) merged=\(batch.count) chars=\(characters) tier=\(tier)ms row=\(row)")
    #endif
    return true
  }
  private func discardStreamBuffer() {
    streamBuffer.removeAll()
    streamTickPending = false; streamTickSeconds = nil
    streamTicker.cancel()
    streamIndex.invalidate()
  }
  private func growingCharacters(landing kind: TranscriptItem.Kind?, characters: Int) -> Int {
    guard let kind, let last = transcript.last, last.streaming, last.kind == kind else { return characters }
    return last.text.count + characters
  }
  private func rebaseTurnCursor() {
    streamIndex.invalidate()
    turnCursor.rebase(maxTurn: transcript.compactMap(\.turn).max())
  }
  private func recomputeTranscriptUsage() {
    transcriptUsage = transcript.isEmpty ? UsageTotals() : UsageTotals.folded(from: transcript)
  }
  private func settleTurnRows() {
    streamIndex.settleStreamingRows(in: &transcript)
    if let owner = rowsOwnerSessionID, let index = sessions.firstIndex(where: { $0.id == owner && $0.agentRunning }) {
      sessions[index].agentRunning = false
    }
  }
  /// A streaming delta for the open session is proof its turn is running, even when this phone
  /// did not send the prompt (a desktop client, the bridge, or a subagent report). Without it
  /// `turnRunning` stays false for such turns, so the live process group never auto-expands and
  /// its thought window never follows the tail.
  private func noteLiveTurn(for delta: SessionDelta) {
    switch delta {
    case .text, .reasoning, .toolCall, .toolResult:
      guard !turnRunning else { return }
      turnRunning = true
      busy = true
      turnActivity.openTurn(at: now())
      syncTurnWatch()
      titleReaskedAtTurnEnd = nil
    default:
      break
    }
  }

  // MARK: - Actions
  public func clearError() { errorMessage = nil }
  public func refreshSessions() async {
    guard link.isLive else { return }
    if let inFlight = rosterRead {
      await inFlight.value
      return
    }
    let read = Task { await readRoster() }
    rosterRead = read
    await read.value
    rosterRead = nil
  }
  func readRoster() async {
    let generation = followGeneration
    var since = launchCache?.token(.roster)
    var reAsked = false
    while true {
      let started = Date()
      let answer: WireAnswer
      do { answer = try await rosterWire.sessionList(since: since) } catch {
        guard generation == followGeneration else { return }
        if let failure = error as? BridgeRequestFailure {
          switch failure {
          case .notConnected, .disconnected: return
          case .refused, .timeout: break
          }
        }
        report(error, action: "session.list")
        return
      }
      guard generation == followGeneration else { return }
      let parsed = RosterAnswer.parse(answer.payload)
      let elapsed = Date().timeIntervalSince(started) * 1000
      switch parsed.body {
      case .reset(let rows):
        adoptRoster(rows)
        rosterBody = WireRows(answer.payload["sessions"]?.arrayValue ?? [])
        log.write("ACTION", DeltaLog.action(
          "session.list", base: DeltaLog.base(since), frame: parsed.frame, counts: "rows=\(rows.count)",
          bytes: answer.bytes, milliseconds: elapsed, tail: "roster \(sessions.count) row(s)"
        ))
        errorMessage = nil
        persistRosterBody(token: parsed.frame.token)
        return
      case .delta(let changed, let removed):
        let merged = RowMerge.applyDelta(cached: sessions, changed: changed, removed: removed)
        log.write("ACTION", DeltaLog.action(
          "session.list", base: DeltaLog.base(since), frame: parsed.frame,
          counts: "changed=\(changed.count) removed=\(removed.count)", bytes: answer.bytes, milliseconds: elapsed,
          tail: "roster \(merged.rows.count) row(s)"
        ))
        guard merged.unknown.isEmpty else {
          let sample = merged.unknown.prefix(3).joined(separator: ",")
          guard !reAsked else {
            log.write("ERROR", "a second session.list delta named \(merged.unknown.count) unknown id(s) (\(sample)); nothing was adopted")
            errorMessage = "session.list: the host answered a delta this phone cannot apply."
            return
          }
          log.write("WARN", "session.list delta named \(merged.unknown.count) id(s) this roster does not hold (\(sample)); re-asking without a base")
          reAsked = true; since = nil
          continue
        }
        sessions = merged.rows; rosterIsCached = false
        restoreRosterThreads()
        rosterBody?.fold(changed: answer.payload["changed"]?.arrayValue ?? [], removed: removed)
        errorMessage = nil
        persistRosterBody(token: parsed.frame.token)
        return
      }
    }
  }
  public func pageTitles(_ displayed: [String], appearedAt index: Int) async {
    guard link.isLive else { return }
    let frontier = SessionTitles.frontier(displayed, requested: titlesAsked)
    guard index >= frontier - Self.titlePrefetchDistance else { return }
    let batch = SessionTitles.nextBatch(displayed, requested: titlesAsked, startingAt: frontier)
    guard !batch.isEmpty else { return }
    titlesAsked.formUnion(batch)
    await loadTitles(batch)
  }
  public func loadTitles(_ ids: [String]) async {
    let generation = followGeneration
    var seen: Set<String> = []
    let unique = ids.filter { !$0.isEmpty && seen.insert($0).inserted }
    for chunk in unique.chunked(into: SessionTitles.maximumBatch) {
      guard !Task.isCancelled, generation == followGeneration, link.isLive else { return }
      do {
        let started = Date()
        let payload = try await titlesWire.sessionTitles(ids: chunk)
        guard !Task.isCancelled, generation == followGeneration, link.isLive else { return }
        let answered = SessionTitles.parse(payload)
        let requested = Set(chunk)
        let usable = answered.filter { requested.contains($0.key) && !$0.value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        for (id, name) in usable { titles[id] = name }
        log.write("ACTION", String(
          format: "session.titles -> asked %d, named %d, answered %d in %.0fms",
          chunk.count, usable.count, answered.count, Date().timeIntervalSince(started) * 1000))
      } catch {
        log.write("WARN",
          "session.titles failed for \(chunk.count) id(s) (\(error.localizedDescription)); " + "those rows keep their id")
      }
    }
  }
  @discardableResult
  func askTitle(for sessionID: String, after event: String) async -> Bool {
    guard link.isLive else { return false }
    let started = Date()
    do {
      let payload = try await titlesWire.sessionTitles(ids: [sessionID])
      let answered = SessionTitles.parse(payload)
      let name = answered[sessionID] ?? ""
      if !name.isEmpty { titles[sessionID] = name }
      log.write("ACTION", String(
        format: "session.titles -> asked 1, named %d, answered %d in %.0fms reask=%@",
        name.isEmpty ? 0 : 1, answered.count, Date().timeIntervalSince(started) * 1000, event))
      return !name.isEmpty
    } catch {
      log.write("WARN",
        "session.titles failed for 1 id (\(error.localizedDescription)); " + "the header keeps the name it had")
      return false
    }
  }
  private func reaskTitleAtTurnEnd() {
    guard let sessionID = selectedSessionID, titles[sessionID] == nil else { return }
    guard titleReaskedAtTurnEnd != sessionID else { return }
    titleReaskedAtTurnEnd = sessionID
    Task { @MainActor in await self.askTitle(for: sessionID, after: "turn-end") }
  }
  private func resumableResident(for sessionID: String) -> ResidentSession? {
    guard let held = resident, held.sessionID == sessionID else { return nil }
    guard held.generation == followGeneration, link.isLive else {
      log.write("SYNC", "resident \(String(sessionID.suffix(8))) is from a stream that ended; "
        + "the page will be asked for again")
      return nil
    }
    return held
  }
  private func captureResident() -> ResidentSession? {
    guard let sessionID = selectedSessionID else { return nil }
    landStreamBuffer(reason: "resident")
    if pager.inFlight { pager = HistoryPager(oldestCursor: pager.oldestCursor, hasMore: pager.hasMore) }
    return ResidentSession(sessionID: sessionID, generation: followGeneration, state: capturePage())
  }
  private func stashResident() {
    guard let captured = captureResident() else { return }
    resident = captured
    log.write("SYNC", "resident stashed \(String(captured.sessionID.suffix(8))) "
      + "rows=\(captured.state.transcript.count) seq=\(captured.state.lastAlignedSeq)")
  }
  private func capturePage() -> PageState {
    PageState(
      transcript: transcript, turnCursor: turnCursor, lastAlignedSeq: lastAlignedSeq, heldBaseline: heldBaseline,
      paintedPrefix: paintedPrefix, turnRunning: turnRunning, busy: busy, queuedBehindTurn: queuedBehindTurn,
      historyStatus: historyStatus, historyExplanation: historyExplanation, emptyByDesign: emptyByDesign,
      olderHistoryNote: olderHistoryNote, transcriptGap: transcriptGap, historyAnchor: historyAnchor, pager: pager,
      historySessionID: historySessionID, threads: threads, threadNotices: threadNotices, usage: usage,
      transcriptUsage: transcriptUsage, userMessages: userMessages
    )
  }
  private func install(_ state: PageState) {
    transcript = state.transcript; turnCursor = state.turnCursor; lastAlignedSeq = state.lastAlignedSeq
    heldBaseline = state.heldBaseline; paintedPrefix = state.paintedPrefix; turnRunning = state.turnRunning
    busy = state.busy; queuedBehindTurn = state.queuedBehindTurn; historyStatus = state.historyStatus
    historyExplanation = state.historyExplanation; emptyByDesign = state.emptyByDesign
    olderHistoryNote = state.olderHistoryNote; transcriptGap = state.transcriptGap; historyAnchor = state.historyAnchor
    pager = state.pager; historySessionID = state.historySessionID; threads = state.threads
    threadNotices = state.threadNotices; usage = state.usage; transcriptUsage = state.transcriptUsage
    userMessages = state.userMessages
  }
  private func resumePage(sessionID: String) async {
    threadLoader.cancelAll()
    let keptUsage = usage
    let keptLedger = userMessages
    resetComposer()
    usage = keptUsage; userMessages = keptLedger
    repaintOutboxRows()
    await pumpOutbox()
    await loadComposerControls()
    await askTitle(for: sessionID, after: "resume")
  }
  private func foldResident(seq: Int, payload: JSONValue) {
    guard let held = resident else { return }
    let page = capturePage()
    let pageBuffer = streamBuffer
    let pageTickPending = streamTickPending
    let pageCachedRowCount = lastCachedRowCount
    let pageCachedSeq = lastCachedSeq
    install(held.state)
    streamBuffer.removeAll()
    foldingResidentID = held.sessionID
    foldSessionDelta(seq: seq, payload: payload)
    foldingResidentID = nil
    landStreamBuffer(reason: "resident")
    var advanced = held
    advanced.state = capturePage()
    install(page)
    streamBuffer = pageBuffer
    if pageTickPending {
      streamTickPending = false
      armStreamTick()
    }
    lastCachedRowCount = pageCachedRowCount; lastCachedSeq = pageCachedSeq; resident = advanced
    log.write("EVENT", "resident folded \(String(advanced.sessionID.suffix(8))) seq=\(seq) "
      + "rows=\(advanced.state.transcript.count)")
  }
  public func open(sessionID: String) async {
    guard openInFlightSessionID != sessionID else {
      log.write("ACTION", "session.open \(sessionID) joined the open already in flight")
      return
    }
    openInFlightSessionID = sessionID
    defer { if openInFlightSessionID == sessionID { openInFlightSessionID = nil } }
    if let resumed = resumableResident(for: sessionID) {
      preparingOpen = false; latestSnapshot &+= 1
      let outgoing = selectedSessionID == sessionID ? nil : captureResident()
      cancelHistoryCheck()
      install(resumed.state)
      resident = outgoing; selectedSessionID = sessionID
      checkHistoryIfNeeded()
      restoreRosterThreads()
      turnActivity.closeTurn()
      dropTurnStall("the page was switched")
      lastCachedRowCount = -1; lastCachedSeq = -1; titleReaskedAtTurnEnd = nil
      log.write("SYNC", "resident restored \(String(sessionID.suffix(8))) "
        + "rows=\(transcript.count) seq=\(lastAlignedSeq)")
      syncTurnWatch()
      await resumePage(sessionID: sessionID)
      return
    }
    resident = nil
    if let leaving = selectedSessionID, leaving != sessionID { stashResident() }
    paintedPrefix = []; lastCachedRowCount = -1; lastCachedSeq = -1
    discardStreamBuffer()
    selectedSessionID = sessionID
    turnActivity.closeTurn()
    dropTurnStall("the page was switched")
    transcript = []; transcriptUsage = UsageTotals(); queuedBehindTurn = []
    rebaseTurnCursor()
    transcriptGap = nil
    resetThreads()
    restoreRosterThreads()
    pruneExpiredApprovals()
    resetComposer()
    resetHistory(sessionID: sessionID)
    titleReaskedAtTurnEnd = nil
    syncTurnWatch()
    preparingOpen = true
    await paintCachedTranscript(sessionID: sessionID)
    guard selectedSessionID == sessionID else { return }
    preparingOpen = false
    repaintOutboxRows()
    #if DEBUG
      if let readings = UsageFixture.armedReadings {
        for update in readings { usage.fold(update) }
      }
    #endif
    #if DEBUG
    if let baseline = forkChildBaselines[sessionID] {
      let rendered = await Self.renderOffMainActor(baseline)
      if sessionID == selectedSessionID {
        landStreamBuffer(reason: "fixture-baseline")
        transcript = rendered.items
        recomputeTranscriptUsage()
        rebaseTurnCursor()
        lastAlignedSeq = rendered.lastSeq; historyStatus = .ready; historyExplanation = nil; emptyByDesign = false
        log.write("AUTO", "fork child baseline: \(rendered.items.count) row(s) for \(sessionID)")
      }
      return
    }
    #endif
    await loadSnapshot(sessionID: sessionID, reason: "open")
    await pumpOutbox()
    await loadComposerControls()
    await askTitle(for: sessionID, after: "open")
  }
  private func paintCachedTranscript(sessionID: String) async {
    guard let cache else { return }
    let cached = await Self.offMainActor { try? cache.load(sessionID: sessionID) }
    guard let cached, !cached.items.isEmpty, sessionID == selectedSessionID else { return }
    paintedPrefix = cached.items
    landStreamBuffer(reason: "cached-row")
    transcript = cached.items
    recomputeTranscriptUsage()
    rebaseTurnCursor()
    lastAlignedSeq = cached.lastSeq
    heldBaseline = HeldBaseline(seq: cached.lastSeq, marker: cached.marker)
    log.write("CACHE", "painted \(cached.items.count) rows seq=\(cached.lastSeq)")
  }
  private static let cacheMaxSessions = 24
  private static let cacheMaxBytes = 256 * 1024 * 1024
  @ObservationIgnored private var transcriptWrite: Task<Void, Never>?
  private func persistCache(sessionID: String?, lastSeq: Int, marker: UUID?) {
    guard let cache, let sessionID, sessionID == rowsOwnerSessionID, !transcript.isEmpty else { return }
    guard transcript.count != lastCachedRowCount || lastSeq != lastCachedSeq else { return }
    lastCachedRowCount = transcript.count; lastCachedSeq = lastSeq
    let cached = CachedTranscript(
      sessionID: sessionID,
      lastSeq: lastSeq,
      marker: marker,
      hostUpdatedAt: sessions.first { $0.id == sessionID }?.updatedAt ?? 0,
      savedAt: Date().timeIntervalSince1970,
      items: transcript
    )
    let maxSessions = Self.cacheMaxSessions
    let maxBytes = Self.cacheMaxBytes
    let previous = transcriptWrite
    transcriptWrite = Task.detached(priority: .utility) {
      await previous?.value
      do {
        try cache.save(cached)
        try cache.prune(maxSessions: maxSessions, maxBytes: maxBytes)
      } catch {
      }
    }
  }
  public func closeSession(sessionID: String) {
    if resident?.sessionID == sessionID {
      resident = nil
      log.write("SYNC", "session view closed; the residency for " + "\(String(sessionID.suffix(8))) is dropped")
    }
    guard selectedSessionID == sessionID else {
      log.write("SYNC", "close asked for \(sessionID); "
        + "\(selectedSessionID ?? "no session") is open, so nothing is dropped")
      return
    }
    log.write("SYNC", "session view closed; the transcript is dropped")
    discardStreamBuffer()
    selectedSessionID = nil; transcript = []; transcriptUsage = UsageTotals(); queuedBehindTurn = []
    rebaseTurnCursor()
    jobs?.forget()
    resetThreads()
    resetComposer()
    resetHistory(sessionID: nil)
  }
  private func resetComposer() {
    permissions = nil; permissionSupport = .unknown; models = nil; modelSupport = .unknown; effortSaveSupport = .unknown
    usage.reset()
    usageContext = nil; usageBalance = nil; usageStats = nil; usageDetailSession = nil; pendingBalanceSession = nil
    pendingAttachments = []; pendingFiles = []; stagedFileReceipts = [:]; stagedFileMeta = [:]; stagingFiles = false
    composerError = nil; commands = nil; commandFailure = nil; remoteAttachments = [:]
    attachmentFailures = []; attachmentFetches = []
    queueRequestGeneration &+= 1
    sessionQueue = nil; queueError = nil; queueLoading = false
    fileReferenceCandidates = []; fileReferencesError = nil; fileReferenceQueryGen &+= 1
    toolImages.reset()
    userMessages.reset()
  }
  private func resetHistory(sessionID: String?) {
    cancelHistoryCheck()
    automaticLoadGeneration = nil; preparingOpen = false; latestSnapshot &+= 1
    historyStatus = .loading; historyExplanation = nil; emptyByDesign = false; olderHistoryNote = nil; historyAnchor = nil
    pager = HistoryPager(oldestCursor: nil, hasMore: false)
    historySessionID = sessionID
  }
  var openSessionRow: RemoteSession? {
    guard let selectedSessionID else { return nil }
    return sessions.first { $0.id == selectedSessionID }
  }
  public var openSessionProvenance: String? { openSessionRow?.provenanceLine(names: titles) }
  @discardableResult
  public func send(_ text: String) async -> Bool {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    let attachments = pendingAttachments
    let files = pendingFiles
    guard !trimmed.isEmpty || !attachments.isEmpty || !files.isEmpty, let sessionID = selectedSessionID else { return false }
    if !files.isEmpty {
      guard promptFilesAvailable else {
        composerError = FileAttachmentError.capabilityMissing.localizedDescription
        return false
      }
      guard sessions.first(where: { $0.id == sessionID })?.isSubagent != true else {
        composerError = FileAttachmentError.unsupportedOnSubagent.localizedDescription
        return false
      }
      if files.count > FileAttachmentLimits.maxCount {
        composerError = FileAttachmentError.tooManyFiles.localizedDescription
        return false
      }
      for file in files {
        if let failure = FileAttachmentLimits.validate(name: file.name, data: file.data) {
          composerError = failure.localizedDescription
          return false
        }
      }
    }
    guard link.isLive else {
      if !files.isEmpty {
        composerError = FileAttachmentError.offlineNeedsConnection.localizedDescription
        log.write("WARN", "offline send with file attachments refused; files kept in draft")
        return false
      }
      return enqueueOutbox(text: trimmed, attachments: attachments, sessionID: sessionID)
    }
    if files.isEmpty, commandsAvailable, SlashCommandLine.isCandidate(trimmed) {
      switch await runCommandLine(SlashCommandLine.wireLine(trimmed), sessionID: sessionID) {
      case .ran: return true
      case .notACommand: break
      case .refused(let report):
        composerError = report
        log.write("ERROR", "session.prompt not sent: command line refused")
        return false
      }
    }
    do { try AttachmentLimits.validate(attachments, text: trimmed) } catch {
      composerError = error.localizedDescription
      log.write("ERROR", "session.prompt image attachment validation failed")
      return false
    }
    var receiptIDs: [String] = []
    var fileEcho: [MessageAttachment] = []
    if !files.isEmpty {
      stagingFiles = true
      do {
        let staged = try await stageFilesForPrompt(files, sessionID: sessionID)
        stagingFiles = false
        receiptIDs = staged.receiptIDs
        fileEcho = staged.echo
      } catch {
        stagingFiles = false
        noteOpsRefusal(error, method: ProtocolV1.Method.sessionFileStage)
        composerError = queueFailureText(error)
        log.write("ERROR", "session.fileStage failed (\(opsErrorCode(error)))")
        return false
      }
    }
    guard selectedSessionID == sessionID else { return false }
    let behindTurn = turnRunning
    landStreamBuffer(reason: "prompt")
    let imagePlaceholders = attachments.map {
      MessageAttachment(attachmentID: "", mediaType: $0.mediaType, name: $0.name)
    }
    let combinedAttachments = imagePlaceholders + fileEcho
    let row = TranscriptItem(
      kind: .user,
      text: trimmed,
      attachments: combinedAttachments.isEmpty ? nil : combinedAttachments,
      fromPerson: true,
      turn: behindTurn ? nil : turnCursor.openedTurn()
    )
    let requestID = UUID().uuidString
    if behindTurn {
      queuedBehindTurn.append(row)
    } else { transcript.append(row) }
    rememberOptimisticPrompt(requestID: requestID, rowID: row.id, sessionID: sessionID, text: trimmed)
    userMessages.expectEcho(of: trimmed, requestID: requestID)
    busy = true
    if !behindTurn {
      turnRunning = true
      turnActivity.openTurn(at: now())
      syncTurnWatch()
      titleReaskedAtTurnEnd = nil
    }
    do {
      let started = Date()
      let reply = try await promptWire.sendPrompt(
        SessionPromptRequest.payload(
          sessionID: sessionID, text: trimmed, requestID: requestID,
          attachments: attachments, files: receiptIDs)
      )
      log.write("ACTION", String(format: "session.prompt accepted=%@ in %.0fms requestId=%@ attachments=%d files=%d",
        String(describing: reply["accepted"]?.boolValue ?? false),
        Date().timeIntervalSince(started) * 1000, requestID, attachments.count, receiptIDs.count))
      if behindTurn {
        log.write("ACTION", "queued behind the running turn: \(queuedBehindTurn.count) prompt(s) waiting")
      }
      pendingAttachments = []
      if !files.isEmpty { pendingFiles = []; clearStagedReceipts(for: files) }
      composerError = nil; errorMessage = nil
      return true
    } catch {
      if !behindTurn {
        turnRunning = false; busy = false
      }
      if behindTurn {
        queuedBehindTurn.removeAll { $0.id == row.id }
      } else if let index = transcript.firstIndex(where: { $0.id == row.id }) {
        transcript.remove(at: index)
      }
      forgetOptimisticPrompt(requestID: requestID, cancelLedgerEcho: true)
      if !behindTurn { rebaseTurnCursor() }
      if !attachments.isEmpty, (error as? BridgeRequestFailure)?.bridgeFailure?.code == ProtocolV1.Code.frameTooLarge {
        composerError = AttachmentRejection(attachment: nil, reason: .overFrameLimit).localizedDescription
        return false
      }
      composerError = "session.prompt: \((error as? BridgeRequestFailure)?.bridgeFailure.map { "\($0.code) — \($0.message)" } ?? error.localizedDescription)"
      report(error, action: "session.prompt")
      return false
    }
  }
  @discardableResult
  private func settleQueuedBehindTurn() -> Bool {
    guard !queuedBehindTurn.isEmpty else { return false }
    let settled = queuedBehindTurn.count
    transcript.append(contentsOf: queuedBehindTurn)
    queuedBehindTurn.removeAll()
    log.write("EVENT", "queued behind the turn: \(settled) prompt(s) joined the transcript")
    return true
  }

  // MARK: - The offline queue
  @ObservationIgnored private var outboxPump: Task<Void, Never>?
  @ObservationIgnored private var outboxPumping = false
  private func enqueueOutbox(
    text: String,
    attachments: [DraftAttachment],
    sessionID: String
  ) -> Bool {
    guard !SlashCommandLine.isCandidate(text) else {
      composerError = "Slash commands need a connection. Run it again once the phone reconnects."
      log.write("ERROR", "offline queue refused a slash line")
      return false
    }
    do { try AttachmentLimits.validate(attachments, text: text) } catch {
      composerError = error.localizedDescription
      log.write("ERROR", "offline queue refused the draft: \(error.localizedDescription)")
      return false
    }
    let entry = OutboxEntry(
      sessionID: sessionID,
      text: text,
      attachments: attachments.map {
        OutboxAttachment(mediaType: $0.mediaType, data: $0.data, name: $0.name)
      },
      requestID: UUID().uuidString,
      queuedAt: now().timeIntervalSince1970
    )
    outbox.append(entry)
    writeOutboxEntry(entry)
    landStreamBuffer(reason: "queued-prompt")
    var queuedRow = TranscriptItem(
      kind: .user, text: text, attachments: entry.rowAttachments, fromPerson: true, delivery: .queued
    )
    queuedRow._outboxEntryID = entry.id
    transcript.append(queuedRow)
    pendingAttachments = []; composerError = nil
    log.write("ACTION", "queued offline: \(entry.id.prefix(8)) \(attachments.count) attachment(s), "
      + "\(outbox.count) waiting")
    return true
  }
  private func pumpOutbox() async {
    guard case .live(true) = link, !outboxPumping else { return }
    outboxPumping = true
    defer { outboxPumping = false }
    while case .live(true) = link, let head = outbox.first, head.failure == nil {
      guard head.sessionID == selectedSessionID else {
        log.write("OUTBOX", "queue head is for \(head.sessionID.suffix(8)); " + "it waits for that session")
        return
      }
      guard await deliverQueued(head) else { return }
    }
  }
  private func kickOutboxPump() {
    let previous = outboxPump
    outboxPump = Task { [weak self] in
      await previous?.value
      await self?.pumpOutbox()
    }
  }
  func flushOutboxPump() async { await outboxPump?.value }
  private static func isUnsentOutboxFailure(_ error: any Error) -> Bool {
    guard let failure = error as? BridgeRequestFailure else { return false }
    if case .notConnected = failure { return true }
    return false
  }
  private func deliverQueued(_ entry: OutboxEntry) async -> Bool {
    guard case .live(true) = link else { return false }
    let behindTurn = turnRunning
    let trackedRowID: UUID
    if behindTurn {
      transcript.removeAll { isQueuedRow($0, entry: entry) }
      var waitingRow = TranscriptItem(
        kind: .user, text: entry.text, attachments: entry.rowAttachments, fromPerson: true
      )
      trackedRowID = waitingRow.id
      waitingRow._outboxEntryID = entry.id
      queuedBehindTurn.append(waitingRow)
    } else if let index = transcript.firstIndex(where: { isQueuedRow($0, entry: entry) }) {
      trackedRowID = transcript[index].id
      transcript[index].turn = turnCursor.openedTurn()
    } else {
      var openedRow = TranscriptItem(
        kind: .user, text: entry.text, attachments: entry.rowAttachments, fromPerson: true,
        turn: turnCursor.openedTurn()
      )
      trackedRowID = openedRow.id
      openedRow._outboxEntryID = entry.id
      transcript.append(openedRow)
    }
    rememberOptimisticPrompt(requestID: entry.requestID, rowID: trackedRowID, sessionID: entry.sessionID, text: entry.text)
    userMessages.expectEcho(of: entry.text, requestID: entry.requestID)
    busy = true; turnRunning = true
    turnActivity.openTurn(at: now())
    syncTurnWatch()
    titleReaskedAtTurnEnd = nil
    do {
      let started = Date()
      let reply = try await promptWire.sendPrompt(entry.payload)
      log.write("ACTION", String(
        format: "queued session.prompt accepted=%@ in %.0fms requestId=%@ attachments=%d",
        String(describing: reply["accepted"]?.boolValue ?? false),
        Date().timeIntervalSince(started) * 1000,
        entry.requestID,
        entry.attachments.count))
      let sameSession = (entry.sessionID == selectedSessionID)
      if sameSession {
        acceptOutboxEntry(entry)
        if behindTurn {
          log.write("ACTION", "queued behind the running turn: \(queuedBehindTurn.count) prompt(s) waiting")
        }
        composerError = nil; errorMessage = nil
      } else {
        dropOutboxEntry(id: entry.id)
      }
      return true
    } catch {
      let sameSession = (entry.sessionID == selectedSessionID)
      if Self.isUnsentOutboxFailure(error) {
        if sameSession {
          forgetOptimisticPrompt(requestID: entry.requestID, cancelLedgerEcho: true)
          if !behindTurn {
            busy = false; turnRunning = false
            if let index = transcript.firstIndex(where: { isQueuedRow($0, entry: entry) }) {
              transcript[index].turn = nil
              transcript[index].delivery = .queued
              transcript[index].deliveryFailure = nil
              transcript[index].isError = false
            }
            rebaseTurnCursor()
          } else if let waiting = queuedBehindTurn.firstIndex(where: { $0._outboxEntryID == entry.id || ($0._outboxEntryID == nil && $0.text == entry.text) }) {
            var row = queuedBehindTurn.remove(at: waiting)
            row.turn = nil; row.delivery = .queued; row.deliveryFailure = nil; row.isError = false; row._outboxEntryID = entry.id
            transcript.append(row)
          }
        }
        log.write("OUTBOX", "send never reached socket for \(entry.id.prefix(8)): \(error.localizedDescription); keeping queued")
        return false
      }
      let unknownOutcome: Bool
      switch error as? BridgeRequestFailure {
      case .timeout, .disconnected: unknownOutcome = true
      default: unknownOutcome = false
      }
      let detail = (error as? BridgeRequestFailure)?.bridgeFailure
        .map { "\($0.code) — \($0.message)" } ?? error.localizedDescription
      let reason = unknownOutcome ? "outcome unknown, not resent automatically: " + detail : detail
      failOutboxEntry(entry, reason: "session.prompt: " + reason, updateTranscript: sameSession)
      if sameSession {
        composerError = unknownOutcome
          ? "A queued message's outcome is unknown; check the session before retrying"
          : "A queued message didn't send"
        report(error, action: "session.prompt")
      }
      return false
    }
  }
  private func isQueuedRow(_ row: TranscriptItem, entry: OutboxEntry) -> Bool {
    guard row.kind == .user, row.delivery != nil else { return false }
    if let rowEntryID = row._outboxEntryID { return rowEntryID == entry.id }
    return row.text == entry.text
  }
  private func isQueuedRow(_ row: TranscriptItem, text: String) -> Bool {
    row.kind == .user && row.text == text && row.delivery != nil
  }
  // Moves an accepted prompt out of Outbox persistence and leaves the bubble waiting for user-message.
  private func acceptOutboxEntry(_ entry: OutboxEntry, createRowIfMissing: Bool = true) {
    let trackedRowID = optimisticPrompts[entry.requestID]?.rowID
    let taggedWaiting = queuedBehindTurn.firstIndex { $0._outboxEntryID == entry.id }
    let trackedWaiting = trackedRowID.flatMap { id in queuedBehindTurn.firstIndex { $0.id == id } }
    var resolvedRowID: UUID?
    if let index = taggedWaiting ?? trackedWaiting {
      queuedBehindTurn[index].delivery = nil; queuedBehindTurn[index].deliveryFailure = nil
      queuedBehindTurn[index].isError = false; queuedBehindTurn[index]._outboxEntryID = nil
      resolvedRowID = queuedBehindTurn[index].id
    } else {
      let taggedRow = transcript.firstIndex { $0._outboxEntryID == entry.id }
      let trackedRow = trackedRowID.flatMap { id in transcript.firstIndex { $0.id == id } }
      if let index = taggedRow ?? trackedRow {
        transcript[index].delivery = nil; transcript[index].deliveryFailure = nil
        transcript[index].isError = false; transcript[index]._outboxEntryID = nil
        resolvedRowID = transcript[index].id
      } else if createRowIfMissing {
        let row = TranscriptItem(
          kind: .user, text: entry.text, attachments: entry.rowAttachments, fromPerson: true)
        resolvedRowID = row.id
        if turnRunning { queuedBehindTurn.append(row) } else { transcript.append(row) }
      }
    }
    if optimisticPrompts[entry.requestID] == nil, let rowID = resolvedRowID {
      rememberOptimisticPrompt(requestID: entry.requestID, rowID: rowID, sessionID: entry.sessionID, text: entry.text)
      userMessages.expectEcho(of: entry.text, requestID: entry.requestID)
    }
    dropOutboxEntry(id: entry.id)
  }
  private func failOutboxEntry(_ entry: OutboxEntry, reason: String, updateTranscript: Bool = true) {
    guard let index = outbox.firstIndex(where: { $0.id == entry.id }) else { return }
    outbox[index].failure = reason
    writeOutboxEntry(outbox[index])
    guard updateTranscript else {
      log.write("ERROR", "offline queue stopped at \(entry.id.prefix(8)): \(reason)")
      return
    }
    if let waiting = queuedBehindTurn.firstIndex(where: { $0._outboxEntryID == entry.id || ($0._outboxEntryID == nil && $0.kind == .user && $0.text == entry.text) }) {
      var row = queuedBehindTurn.remove(at: waiting)
      row.delivery = .failed; row.deliveryFailure = reason; row.isError = true; row._outboxEntryID = entry.id
      transcript.append(row)
      log.write("ERROR", "offline queue stopped at \(entry.id.prefix(8)): \(reason)")
      return
    }
    if let row = transcript.firstIndex(where: { isQueuedRow($0, entry: entry) }) {
      transcript[row].delivery = .failed; transcript[row].deliveryFailure = reason; transcript[row].isError = true
    }
    log.write("ERROR", "offline queue stopped at \(entry.id.prefix(8)): \(reason)")
  }
  public func discardOutboxEntry(id: String) {
    guard let index = outbox.firstIndex(where: { $0.id == id }) else { return }
    let entry = outbox.remove(at: index)
    if let row = transcript.firstIndex(where: { isQueuedRow($0, entry: entry) }) { transcript.remove(at: row) }
    if let cache { enqueueCardWrite { try? cache.removePendingOutbox(id: entry.id) } }
    log.write("ACTION", "offline queue discarded \(entry.id.prefix(8)), \(outbox.count) left")
    kickOutboxPump()
  }
  private func dropOutboxEntry(id: String) {
    if let index = outbox.firstIndex(where: { $0.id == id }) { outbox.remove(at: index) }
    if let cache {
      enqueueCardWrite { try? cache.removePendingOutbox(id: id) }
    }
  }
  private func writeOutboxEntry(_ entry: OutboxEntry) {
    guard let cache else { return }
    enqueueCardWrite { try? cache.savePending(outbox: entry) }
  }
  func restoreOutbox() async {
    guard let cache else { return }
    let stored = await Self.offMainActor { try? cache.loadPendingOutbox() }
    guard let stored else { log.write("CACHE", "offline queue not restored: the database could not be read"); return }
    outbox = stored
    let stopped = stored.first { $0.failure != nil }
    log.write("CACHE", "offline queue restored: \(stored.count) waiting"
      + (stopped.map { ", stopped at \($0.id.prefix(8))" } ?? ""))
    repaintOutboxRows()
  }
  private func repaintOutboxRows() {
    guard let sessionID = selectedSessionID else { return }
    let entries = outbox.filter { $0.sessionID == sessionID }
    let entryIDs = Set(entries.map(\.id))
    transcript.removeAll { row in
      guard let tag = row._outboxEntryID else { return false }
      return !entryIDs.contains(tag)
    }
    for entry in entries {
      if let index = transcript.firstIndex(where: { $0._outboxEntryID == entry.id }) {
        applyOutboxFields(&transcript[index], entry: entry)
      } else if let untagged = transcript.firstIndex(where: { $0.delivery != nil && $0._outboxEntryID == nil && $0.kind == .user && $0.text == entry.text }) {
        transcript[untagged]._outboxEntryID = entry.id
        applyOutboxFields(&transcript[untagged], entry: entry)
      } else {
        var row = TranscriptItem(
          kind: .user, text: entry.text, isError: entry.failure != nil, attachments: entry.rowAttachments,
          fromPerson: true, delivery: entry.failure == nil ? .queued : .failed, deliveryFailure: entry.failure
        )
        row._outboxEntryID = entry.id
        transcript.append(row)
      }
    }
  }
  private func applyOutboxFields(_ row: inout TranscriptItem, entry: OutboxEntry) {
    row.delivery = entry.failure == nil ? .queued : .failed
    row.deliveryFailure = entry.failure
    row.isError = entry.failure != nil
    if row.attachments == nil || row.attachments?.isEmpty == true { row.attachments = entry.rowAttachments }
  }

  // MARK: - The slash catalog (commands.v1)
  private enum CommandRun {
    case ran, notACommand
    case refused(String)
  }
  private var commandTransport: any SessionCommandTransport {
    #if DEBUG
    if let commandWireFixture { return commandWireFixture }
    #endif
    return commandWire
  }
  private var questionListSource: any QuestionListTransport {
    #if DEBUG
    if let questionListFixture { return questionListFixture }
    #endif
    return questionListWire
  }
  private func runCommandLine(_ line: String, sessionID: String) async -> CommandRun {
    do {
      let started = Date()
      let reply = try await commandTransport.runSessionCommand(sessionID: sessionID, line: line)
      let matched = reply["matched"]?.boolValue == true
      log.write("ACTION", String(
        format: "session.command matched=%@ in %.0fms bytes=%d",
        String(describing: matched),
        Date().timeIntervalSince(started) * 1000,
        line.utf8.count))
      return matched ? .ran : .notACommand
    } catch {
      let report = (error as? BridgeRequestFailure)?.bridgeFailure
        .map { "\($0.code) — \($0.message)" } ?? error.localizedDescription
      if (error as? BridgeRequestFailure)?.bridgeFailure?.code == ProtocolV1.Code.commandsUnavailable {
        withdrawCommands()
        return .notACommand
      }
      log.write("WARN", "session.command failed: \(report)")
      return .refused("session.command: " + report)
    }
  }
  private func withdrawCommands() {
    guard hostCapabilities.contains(ProtocolV1.commandsCapability) else { return }
    hostCapabilities.remove(ProtocolV1.commandsCapability)
    commands = nil; commandFailure = nil
    log.write("WARN", "the host serves no \(ProtocolV1.commandsCapability) endpoint; "
      + "the slash entry is withdrawn for this connection")
  }
  public func loadCommands() async {
    guard commandsAvailable, link.isLive, let sessionID = selectedSessionID else { return }
    do {
      let payload = try await commandTransport.sessionCommands(sessionID: sessionID)
      guard sessionID == selectedSessionID else { return }
      guard let catalog = SlashCommandCatalog.parse(payload, expecting: sessionID) else {
        commands = nil; commandFailure = "This host answered the catalog without a list this build can read."
        log.write("WARN", "session.commands answered without a usable list")
        return
      }
      commands = catalog; commandFailure = nil
      log.write("ACTION", "session.commands -> \(catalog.items.count) row(s): "
        + "\(catalog.commands.count) command(s), \(catalog.skills.count) skill(s)")
    } catch {
      guard sessionID == selectedSessionID else { return }
      commands = nil
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        if failure.code == ProtocolV1.Code.commandsUnavailable {
          withdrawCommands()
          return
        }
        commandFailure = "This host did not answer the catalog (\(failure.code))."
        log.write("WARN", "session.commands refused with \(failure.code); the panel says so")
      } else {
        commandFailure = "The catalog could not be read: \(error.localizedDescription)"
        log.write("WARN", "session.commands failed: \(error.localizedDescription)")
      }
    }
  }

  // MARK: - The usage card (§31)
  public func loadUsageDetail(sessionID: String, provider: String? = nil) async {
    guard usageServiced || usageStatsServiced, link.isLive else {
      usageContext = nil; usageBalance = nil; usageStats = nil; usageDetailSession = nil
      if !usageServiced && !usageStatsServiced {
        log.write("ACTION", "usage: this host announces neither usage kind; no read is sent")
      }
      return
    }
    usageDetailSession = sessionID; usageDetailLoading = true
    defer { usageDetailLoading = false }
    if usageStatsServiced { await loadUsageStats(sessionID: sessionID) }
    guard usageServiced else { return }
    do {
      let body = try await usageWire.usageSession(sessionID: sessionID)
      guard usageDetailSession == sessionID else { return }
      let context = UsageContext.parse(body)
      usageContext = context
      let window = context.contextWindow.map { "\($0)" } ?? "-"
      log.write("ACTION", "usage.session -> window=\(window)"
        + " composition=\(context.composition == nil ? "-" : "estimated")")
    } catch {
      guard usageDetailSession == sessionID else { return }
      usageContext = nil
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        log.write("WARN", "usage.session refused with \(failure.code); the card shows no window")
      } else { log.write("WARN", "usage.session failed: \(error.localizedDescription)") }
    }
    #if DEBUG
      let overridden = provider ?? usageRouteOverride ?? models?.current.provider
    #else
      let overridden = provider ?? models?.current.provider
    #endif
    guard let route = overridden, !route.isEmpty else {
      usageBalance = nil
      if provider == nil, models == nil {
        pendingBalanceSession = sessionID
        log.write("ACTION", "usage.balance: the route catalog has not landed; the read is owed")
      } else { pendingBalanceSession = nil; log.write("ACTION", "usage.balance: this session names no route; not sent") }
      return
    }
    pendingBalanceSession = nil
    guard Self.officialBalanceProviders.contains(route) else {
      usageBalance = nil
      log.write("ACTION", "usage.balance: non-DeepSeek provider \(route); not requested")
      return
    }
    await loadBalance(sessionID: sessionID, provider: route)
  }
  private func loadUsageStats(sessionID: String) async {
    do {
      let body = try await usageWire.usageStats(days: 30)
      guard usageDetailSession == sessionID else { return }
      switch UsageStatsAnswer.parse(body) {
      case .stats(let stats)?:
        usageStats = stats
        log.write("ACTION", "usage.stats -> today=\(stats.today.total) "
          + "month=\(stats.month.total) days=\(stats.days.count)" + (stats.observedSpend == nil ? "" : " spend=observed"))
      case .unsupported(let refusal)?:
        usageStats = nil
        let reason = refusal.reason.map { " (\($0))" } ?? ""
        log.write(
          "ACTION", "usage.stats -> unsupported \(refusal.code)\(reason); no trend block")
      case nil:
        usageStats = nil
        log.write("WARN", "usage.stats: the answer fits neither shape; no trend block")
      }
    } catch {
      guard usageDetailSession == sessionID else { return }
      usageStats = nil
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        log.write("WARN", "usage.stats refused with \(failure.code); no trend block")
      } else { log.write("WARN", "usage.stats failed: \(error.localizedDescription)") }
    }
  }
  private func loadBalance(sessionID: String, provider: String) async {
    do {
      let body = try await usageWire.usageBalance(provider: provider)
      guard usageDetailSession == sessionID else { return }
      usageBalance = UsageBalance.parse(body)
      if case .amounts(let amounts)? = usageBalance {
        log.write("ACTION", "usage.balance \(provider) -> \(amounts.currency) \(amounts.total)")
      } else if case .unsupported(let refusal)? = usageBalance {
        log.write("ACTION", "usage.balance \(provider) -> unsupported \(refusal.code)")
      } else { log.write("WARN", "usage.balance \(provider): the answer is neither amounts nor a refusal") }
    } catch {
      guard usageDetailSession == sessionID else { return }
      usageBalance = nil
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        log.write("WARN", "usage.balance refused with \(failure.code); no balance block")
      } else { log.write("WARN", "usage.balance failed: \(error.localizedDescription)") }
    }
  }

  // MARK: - Composer actions (§10)
  public func clearComposerError() { composerError = nil }
  func loadComposerControls() async {
    guard link.isLive, let sessionID = selectedSessionID else { return }
    await loadPermissions(sessionID: sessionID)
    await loadModels(sessionID: sessionID)
  }
  private func loadPermissions(sessionID: String) async {
    do {
      let payload = try await client.sessionPermissions(sessionID)
      guard sessionID == selectedSessionID else { return }
      guard let parsed = SessionPermissions.parse(payload) else {
        permissionSupport = .unsupported("malformed")
        log.write("WARN", "session.permissions answered without a current block")
        return
      }
      permissions = parsed; permissionSupport = .supported
      log.write("ACTION", "session.permissions -> \(parsed.current.id) (\(parsed.options.count) option(s))")
    } catch {
      guard sessionID == selectedSessionID else { return }
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        permissionSupport = .unsupported(failure.code)
        log.write("WARN", "session.permissions refused with \(failure.code); the mode chip is hidden")
      } else {
        permissionSupport = .unsupported("unreachable")
        log.write("WARN", "session.permissions failed: \(error.localizedDescription)")
      }
    }
  }
  @discardableResult
  private func loadModels(sessionID: String, judgingSupport: Bool = true) async -> Bool {
    do {
      let payload = try await composerWire.sessionModels(sessionID)
      guard sessionID == selectedSessionID else { return false }
      guard let parsed = ModelCatalog.parse(payload) else {
        if judgingSupport { modelSupport = .unsupported("malformed") }
        log.write("WARN", "session.models answered without a current block")
        return false
      }
      await adoptModelCatalog(parsed, sessionID: sessionID)
      return true
    } catch {
      guard sessionID == selectedSessionID else { return false }
      if !judgingSupport {
        log.write("WARN", "session.models failed on a write's re-read: " + error.localizedDescription)
      } else if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
        modelSupport = .unsupported(failure.code)
        log.write("WARN", "session.models refused with \(failure.code); the model chip is hidden")
      } else {
        modelSupport = .unsupported("unreachable")
        log.write("WARN", "session.models failed: \(error.localizedDescription)")
      }
      return false
    }
  }
  func adoptModelCatalog(_ catalog: ModelCatalog, sessionID: String) async {
    models = catalog; modelSupport = .supported
    log.write("ACTION", "session.models -> \(catalog.current.provider)/\(catalog.current.model)"
      + " effort=\(catalog.current.reasoningEffort ?? "-") groups=\(catalog.groups.count)")
    let provider = catalog.current.provider
    guard Self.officialBalanceProviders.contains(provider) else {
      usageBalance = nil
      if pendingBalanceSession == sessionID {
        pendingBalanceSession = nil
        if provider.isEmpty {
          log.write("ACTION", "usage.balance: the catalog names no route; the owed read is dropped")
        } else {
          log.write("ACTION", "usage.balance: non-DeepSeek provider \(provider); not requested")
        }
      } else if !provider.isEmpty {
        log.write("ACTION", "usage.balance: non-DeepSeek provider \(provider); not requested")
      }
      return
    }
    guard pendingBalanceSession == sessionID else { return }
    pendingBalanceSession = nil
    log.write("ACTION", "usage.balance: the catalog landed; paying the owed read")
    await loadBalance(sessionID: sessionID, provider: provider)
  }
  public func setPermission(id: String) async {
    guard let sessionID = selectedSessionID, let existing = permissions else { return }
    guard link.isLive else {
      composerError = "Permission didn't change while disconnected. Try again once the phone reconnects."
      return
    }
    let choice = existing.options.first { $0.id == id }
    let optimistic = SessionPermissions(
      current: PermissionCurrent(id: id, name: choice?.name ?? id), options: existing.options, custom: false
    )
    permissions = optimistic
    do {
      let reply = try await client.setPermission(sessionID: sessionID, id: id)
      guard let adopted = SessionPermissions.parseCurrent(reply) else {
        permissions = existing; composerError = "The host didn't confirm the permission change. Try the control again."
        return
      }
      permissions = SessionPermissions(current: adopted, options: existing.options, custom: adopted.isCustom)
      composerError = nil
      log.write("ACTION", "session.setPermission \(id) -> \(adopted.id)")
    } catch {
      permissions = existing
      composerError = composerText(error, action: "session.setPermission")
      log.write("ERROR", "session.setPermission \(id) refused; the chip was rolled back")
    }
  }
  public func setModel(provider: String, model: String, effort: String?) async {
    guard let sessionID = selectedSessionID, let existing = models else { return }
    guard link.isLive else {
      composerError = "Model didn't change while disconnected. Try again once the phone reconnects."
      return
    }
    let named = effort.flatMap { $0.isEmpty ? nil : $0 }
      ?? existing.rememberedEffort(provider: provider, model: model)
    let optimistic = ModelSelection(provider: provider, model: model, reasoningEffort: named)
    models = ModelCatalog(
      current: optimistic, fallback: existing.fallback, groups: existing.groups, failures: existing.failures
    )
    do {
      let reply = try await composerWire.setModel(
        sessionID: sessionID, provider: provider, model: model, effort: named
      )
      guard let adopted = ModelSelection.parse(reply) else {
        models = existing; composerError = "The host didn't confirm the model change. Try the control again."
        return
      }
      models = ModelCatalog(
        current: adopted, fallback: existing.fallback, groups: existing.groups, failures: existing.failures
      )
      composerError = nil
      log.write("ACTION", "session.setModel \(provider)/\(adopted.model) effort=\(adopted.reasoningEffort ?? "-") (next turn)")
    } catch {
      models = existing
      composerError = composerText(error, action: "session.setModel")
      log.write("ERROR", "session.setModel refused; the chip was rolled back")
    }
  }
  public func setEffort(provider: String, model: String, effort: String) async {
    guard let sessionID = selectedSessionID, let existing = models else { return }
    guard !effortSaveSupport.isRefused else { return }
    guard link.isLive else {
      composerError = "The effort didn't change while disconnected. Try again once the phone reconnects."
      return
    }
    models = existing.replacingPreferredEffort(provider: provider, model: model, effort: effort)
    do {
      let reply = try await composerWire.setEffort(
        sessionID: sessionID, provider: provider, model: model, effort: effort
      )
      guard let applied = ModelCatalog.applyingEffortAnswer(reply, to: existing) else {
        composerError = "The host didn't confirm the effort change. Try the control again."
        await settleFailedEffortWrite(sessionID: sessionID, existing: existing)
        return
      }
      models = applied; composerError = nil
      let echoed = applied.current.reasoningEffort ?? "-"
      log.write("ACTION", "session.setEffort " + provider + "/" + model + " effort=" + effort
        + " -> current " + applied.current.provider + "/" + applied.current.model + " effort=" + echoed)
    } catch {
      if (error as? BridgeRequestFailure)?.bridgeFailure?.code == ProtocolV1.Code.unknownMethod {
        models = existing; effortSaveSupport = .unsupported(ProtocolV1.Code.unknownMethod)
        composerError = "This host keeps no per-model effort setting yet. Choosing a model still sets a gear for that choice."
        log.write("WARN", "session.setEffort -> unknown-method; this host keeps no effort table")
        return
      }
      composerError = composerText(error, action: "session.setEffort")
      log.write("ERROR", "session.setEffort refused; asking the host what its table holds now")
      await settleFailedEffortWrite(sessionID: sessionID, existing: existing)
    }
  }
  private func settleFailedEffortWrite(sessionID: String, existing: ModelCatalog) async {
    if await loadModels(sessionID: sessionID, judgingSupport: false) { return }
    guard sessionID == selectedSessionID else { return }
    models = existing; composerError = (composerError ?? "")
      + " The catalog could not be re-read either, so the row shows what it showed before."
  }
  public func loadAttachment(_ attachment: MessageAttachment) async {
    let id = attachment.attachmentID
    guard attachment.isFetchable, let sessionID = selectedSessionID else { return }
    guard remoteAttachments[id] == nil, !attachmentFailures.contains(id),
          !attachmentFetches.contains(id), link.isLive else { return }
    let generation = toolImages.generation
    let follow = followGeneration
    attachmentFetches.insert(id)
    defer { if generation == toolImages.generation { attachmentFetches.remove(id) } }
    do {
      let payload = try await client.sessionAttachment(sessionID: sessionID, attachmentID: id)
      guard !Task.isCancelled, link.isLive, sessionID == selectedSessionID,
            follow == followGeneration, generation == toolImages.generation else { return }
      guard let parsed = SessionAttachment.parse(payload), parsed.attachmentID == id,
            let bytes = parsed.data, !bytes.isEmpty else {
        attachmentFailures.insert(id)
        log.write("WARN", "session.attachment answered without a matching image")
        return
      }
      remoteAttachments[id] = bytes
    } catch is CancellationError {
      return
    } catch {
      guard !Task.isCancelled, link.isLive, sessionID == selectedSessionID,
            follow == followGeneration, generation == toolImages.generation else { return }
      attachmentFailures.insert(id)
      log.write("WARN", "session.attachment failed")
    }
  }
  public var servesToolImages: Bool {
    hostCapabilities.contains(ProtocolV1.attachmentPathCapability) && !toolImages.hostRefusedMethod
  }
  public func toolImagePresentation(path: String) -> ToolImagePresentation {
    toolImages.presentation(path: path, served: servesToolImages)
  }
  public func requestToolImage(sessionID: String, path: String) {
    guard servesToolImages, link.isLive else { return }
    launchToolImageFetches(sessionID: sessionID, paths: toolImages.enqueue(path))
  }
  public func retryToolImage(sessionID: String, path: String) {
    guard servesToolImages, link.isLive else { return }
    launchToolImageFetches(sessionID: sessionID, paths: toolImages.retry(path))
  }
  private func launchToolImageFetches(sessionID: String, paths: [String]) {
    let generation = toolImages.generation
    for path in paths {
      Task { [weak self] in
        guard let self, self.link.isLive, self.toolImages.generation == generation else { return }
        let outcome = await self.fetchToolImage(sessionID: sessionID, path: path)
        guard self.link.isLive, self.toolImages.generation == generation else { return }
        let next = self.toolImages.finish(path: path, outcome: outcome)
        self.launchToolImageFetches(sessionID: sessionID, paths: next)
      }
    }
  }
  private func fetchToolImage(sessionID: String, path: String) async -> ToolImageOutcome {
    do {
      let payload = try await toolImageWire.sessionAttachmentPath(sessionID: sessionID, path: path)
      guard let reply = ToolImageReply.parse(payload), reply.path == path, let bytes = reply.data, !bytes.isEmpty else {
        log.write("WARN", "session.attachment.path answered without usable bytes")
        return .failed(code: ToolImageFailureCode.emptyAnswer)
      }
      log.write("ACTION", "session.attachment.path -> \(bytes.count) bytes")
      return .image(bytes)
    } catch {
      let outcome = ToolImageOutcome.classify(error)
      log.write("WARN", "session.attachment.path failed")
      return outcome
    }
  }
  public func attachmentBytes(_ attachmentID: String) -> Data? { remoteAttachments[attachmentID] }

  // MARK: - Draft attachments
  public func addAttachment(_ attachment: DraftAttachment) {
    guard AttachmentLimits.isSupported(mediaType: attachment.mediaType) else {
      composerError = AttachmentRejection(attachment: attachment, reason: .unsupportedMediaType).localizedDescription
      return
    }
    pendingAttachments.append(attachment)
    composerError = nil
  }
  public func removeAttachment(id: UUID) {
    pendingAttachments.removeAll { $0.id == id }
  }
  private func composerText(_ error: any Error, action: String) -> String {
    if let failure = (error as? BridgeRequestFailure)?.bridgeFailure {
      return "\(action): \(failure.code) — \(failure.message)"
    }
    return "\(action): \(error.localizedDescription)"
  }
  public func interrupt() async {
    guard let sessionID = selectedSessionID else { return }
    do {
      let started = Date()
      _ = try await client.request(ProtocolV1.Method.sessionInterrupt, payload: .object([
        "sessionId": .string(sessionID),
      ]))
      log.write("ACTION", String(format: "session.interrupt ok in %.0fms", Date().timeIntervalSince(started) * 1000))
      guard selectedSessionID == sessionID else { return }
      landStreamBuffer(reason: "interrupt")
      settleTurnRows()
      turnRunning = settleQueuedBehindTurn(); busy = turnRunning; errorMessage = nil
      if turnRunning {
        turnActivity.openTurn(at: now())
      } else { turnActivity.closeTurn() }
      dropTurnStall("interrupted")
      syncTurnWatch()
    } catch { report(error, action: "session.interrupt") }
  }

  // MARK: - Agent channel (§17)
  public func createSession(
    workspaceID: String? = nil,
    cwd: String? = nil,
    presetID: String? = nil
  ) async -> SessionCreateOutcome {
    if let diagnostic = createUnavailableDiagnostic {
      log.write("ACTION", "session.create withheld: " + diagnostic)
      return .notCreated("This host can't create sessions")
    }
    do {
      let body = try await createWire.createSession(
        request: Self.createRequest(workspaceID: workspaceID, cwd: cwd, presetID: presetID))
      guard let sessionID = Self.createdSessionID(in: body) else {
        return .notCreated("session.create answered without a sessionId: \(Self.printableBody(body))")
      }
      log.write("ACTION", "session.create -> \(sessionID)")
      await refreshSessions()
      return .created(sessionID)
    } catch {
      let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
      log.write("ERROR", "session.create failed: \(text)")
      return .notCreated(text)
    }
  }
  nonisolated public static func createRequest(
    workspaceID: String?,
    cwd: String?,
    presetID: String?
  ) -> JSONValue {
    var payload: [String: JSONValue] = [:]
    let workspace = workspaceID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let path = cwd?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let preset = presetID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if !workspace.isEmpty {
      payload["workspaceId"] = .string(workspace)
    } else if !path.isEmpty { payload["cwd"] = .string(path) }
    if !preset.isEmpty { payload["agentPreset"] = .string(preset) }
    return .object(payload)
  }
  nonisolated public static func createdSessionID(in body: JSONValue) -> String? {
    let id = body["sessionId"]?.stringValue ?? ""
    return id.isEmpty ? nil : id
  }
  nonisolated static func printableBody(_ body: JSONValue) -> String {
    (try? Envelope.encode(body)) ?? "<a body this client cannot encode>"
  }
  private func singleFlightLoad(
    inFlight: ReferenceWritableKeyPath<SessionStore, Task<Void, Never>?>,
    alreadyLoaded: Bool, capability: String, method: String,
    failure: ReferenceWritableKeyPath<SessionStore, String?>,
    work: @escaping @MainActor () async -> Void
  ) async {
    if let running = self[keyPath: inFlight] { await running.value; return }
    guard !alreadyLoaded else { return }
    guard hostCapabilities.contains(capability) else {
      self[keyPath: failure] = "This host's hello announced no \(capability), so \(method) is not part of this connection and no frame was sent."
      return
    }
    let read = Task { await work() }
    self[keyPath: inFlight] = read
    await read.value
    self[keyPath: inFlight] = nil
  }
  public func loadAgentPresets() async {
    await singleFlightLoad(inFlight: \.agentPresetRead, alreadyLoaded: agentPresets != nil, capability: ProtocolV1.agentsCapability, method: "presets.list", failure: \.agentPresetFailure) {
      do {
        let body = try await self.presetWire.listPresets()
        guard let roster = AgentPresetRoster.parse(body) else {
          self.agentPresetFailure = "presets.list answered without the roster §17.1 publishes, so no preset is offered here."
          self.log.write("WARN", "presets.list body carried no presets array: \(Self.printableBody(body))"); return
        }
        guard self.link.isLive else { self.log.write("WARN", "presets.list answered after the link dropped; \(roster.presets.count) preset(s) discarded"); return }
        self.agentPresets = roster
        self.agentPresetFailure = roster.isEmpty ? "This host's preset registry holds no preset, so there is no role to pick here." : nil
        self.log.write("ACTION", "presets.list -> \(roster.presets.count) preset(s)")
      } catch {
        let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
        self.agentPresetFailure = text; self.log.write("ERROR", "presets.list failed: \(text)")
      }
    }
  }
  public func loadWorkspaces(force: Bool = false) async {
    await singleFlightLoad(inFlight: \.workspaceRead, alreadyLoaded: !force && workspaces != nil, capability: ProtocolV1.workspaceCapability, method: "workspace.list", failure: \.workspaceFailure) {
      do {
        let body = try await self.workspaceWire.listWorkspaces()
        guard let registry = WorkspaceList.parse(body) else {
          self.workspaceFailure = "workspace.list answered without the workspaces array §25.2 publishes, so this host's workspaces are unknown here."
          self.log.write("WARN", "workspace.list body carried no workspaces array: \(Self.printableBody(body))"); return
        }
        guard self.link.isLive else { self.log.write("WARN", "workspace.list answered after the link dropped; \(registry.workspaces.count) workspace(s) discarded"); return }
        self.workspaces = registry
        self.workspaceFailure = registry.isEmpty ? "This host's workspace registry is empty, so a session can only be created in a path." : nil
        self.log.write("ACTION", "workspace.list -> \(registry.workspaces.count) workspace(s), \(registry.pinnedSessionIDs.count) pinned, \(registry.archivedSessionIDs.count) archived")
      } catch {
        let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
        self.workspaceFailure = text; self.log.write("ERROR", "workspace.list failed: \(text)")
      }
    }
  }

  // MARK: - Session writes (§25.3, §25.4)
  private var adminUnavailableReason: String? {
    guard hostCapabilities.contains(ProtocolV1.sessionAdminCapability) else { return "This host can't change sessions" }
    guard link.isLive else {
      return "The session wasn't changed while disconnected. Try again once the phone reconnects."
    }
    return nil
  }
  public var sessionAdminUnavailableDiagnostic: String? {
    guard hostCapabilities.contains(ProtocolV1.sessionAdminCapability) else {
      return "hello announced no \(ProtocolV1.sessionAdminCapability); no frame was sent"
    }
    guard link.isLive else { return "link is \(link.label); no frame was sent" }
    return nil
  }
  public var createUnavailableDiagnostic: String? {
    guard hostCapabilities.contains(ProtocolV1.agentsCapability) else {
      return "hello announced no \(ProtocolV1.agentsCapability); session.create was not sent"
    }
    return nil
  }
  private func runAdmin(_ verb: String, _ work: () async throws -> Void) async -> SessionAdminOutcome {
    if let reason = adminUnavailableReason {
      log.write("ACTION", "session.\(verb) withheld: " + (sessionAdminUnavailableDiagnostic ?? reason))
      return .refused(reason)
    }
    do { try await work(); return .done }
    catch {
      let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
      log.write("ERROR", "session.\(verb) failed: " + text)
      return .refused(text)
    }
  }
  @discardableResult
  public func renameSession(_ sessionID: String, to title: String) async -> SessionAdminOutcome {
    let name = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { return .refused("A session needs a name") }
    return await runAdmin("rename") {
      let body = try await adminWire.renameSession(sessionID: sessionID, title: name)
      let applied = body.trimmed("title") ?? name
      titles[sessionID] = applied
      log.write("ACTION", "session.rename \(sessionID.suffix(8)) -> \(applied.count) char(s)")
    }
  }
  @discardableResult public func pinSession(_ sessionID: String) async -> SessionAdminOutcome { await setPinned(sessionID, to: true) }
  @discardableResult public func unpinSession(_ sessionID: String) async -> SessionAdminOutcome { await setPinned(sessionID, to: false) }
  private func setPinned(_ sessionID: String, to pinned: Bool) async -> SessionAdminOutcome {
    let verb = pinned ? "pin" : "unpin"
    return await runAdmin(verb) {
      _ = pinned ? try await adminWire.pinSession(sessionID: sessionID) : try await adminWire.unpinSession(sessionID: sessionID)
      log.write("ACTION", "session.\(verb) \(sessionID.suffix(8))")
      await refreshWorkspaces()
    }
  }
  @discardableResult
  public func archiveSession(_ sessionID: String, stopActivity: Bool = false, subagentIDs: Set<String> = []) async -> SessionAdminOutcome {
    let generation = followGeneration
    let children: [String] = rosterIsCached || subagentIDs.isEmpty ? []
      : Roster.subagentDescendants(sessions, of: sessionID).filter { subagentIDs.contains($0) }
    @MainActor func archiveOne(_ id: String) async -> SessionAdminOutcome {
      await runAdmin("archive") {
        _ = try await adminWire.archiveSession(sessionID: id, stopActivity: stopActivity)
        log.write("ACTION", "session.archive \(id.suffix(8)) stopActivity=\(stopActivity)")
      }
    }
    let parent = await archiveOne(sessionID)
    guard parent == .done else { return parent }
    var archived = [sessionID]
    for child in children {
      guard !Task.isCancelled, link.isLive, generation == followGeneration else { break }
      if await archiveOne(child) == .done { archived.append(child) }
    }
    let ids = Set(archived)
    sessions.removeAll { ids.contains($0.id) }
    if let reg = workspaces {
      let held = Set(reg.archivedSessionIDs)
      workspaces = WorkspaceList(
        workspaces: reg.workspaces,
        archivedSessionIDs: reg.archivedSessionIDs + archived.filter { !held.contains($0) },
        pinnedSessionIDs: reg.pinnedSessionIDs.filter { !ids.contains($0) })
    }
    await refreshSessions(); await refreshWorkspaces()
    let missed = subagentIDs.count - (archived.count - 1)
    return missed == 0 ? .done : .partiallyArchived(missed)
  }
  @discardableResult
  public func unarchiveSession(_ sessionID: String) async -> SessionAdminOutcome {
    await runAdmin("unarchive") {
      _ = try await adminWire.unarchiveSession(sessionID: sessionID)
      log.write("ACTION", "session.unarchive \(sessionID.suffix(8))")
      await refreshSessions(); await refreshWorkspaces()
    }
  }
  public func refreshWorkspaces() async {
    guard hostCapabilities.contains(ProtocolV1.workspaceCapability) else { return }
    await loadWorkspaces(force: true)
  }
  // MARK: - Topic threads (§21)
  public var forkUnavailableReason: String? { forkCapabilityReason }
  public var forkRefusal: SessionForkRefusal? {
    #if DEBUG
    if forkRequestFixture != nil { return nil }
    #endif
    if !hostCapabilities.contains(ProtocolV1.forkCapability) { return .hostDoesNotServeFork }
    if !link.isLive { return .linkNotLive(word: link.word) }
    return nil
  }
  public var forkCapabilityReason: String? { forkRefusal?.sentence }
  public func startTopicThread(
    atSeq: Int?,
    summary: String? = nil,
    entry: SessionForkEntry
  ) async -> SessionForkOutcome {
    guard let sessionID = selectedSessionID else { return .notForked(.noOpenSession) }
    if let refusal = forkRefusal {
      log.write("ACTION", "session.fork withheld entry=\(entry.rawValue): " + refusal.sentence)
      return .notForked(refusal)
    }
    return await fork(sessionID, atSeq: atSeq, summary: summary, entry: entry)
  }
  public func forkSession(
    _ sessionID: String,
    atSeq: Int? = nil,
    summary: String? = nil,
    entry: SessionForkEntry
  ) async -> SessionForkOutcome {
    if let refusal = forkRefusal {
      log.write("ACTION", "session.fork withheld entry=\(entry.rawValue): " + refusal.sentence)
      return .notForked(refusal)
    }
    return await fork(sessionID, atSeq: atSeq, summary: summary, entry: entry)
  }
  private func fork(
    _ sessionID: String,
    atSeq: Int?,
    summary: String?,
    entry: SessionForkEntry
  ) async -> SessionForkOutcome {
    log.write(
      "ACTION", "session.fork requested entry=\(entry.rawValue) atSeq=\(atSeq.map(String.init) ?? "host-chooses")"
    )
    do {
      let body = try await forkBody(sessionID: sessionID, atSeq: atSeq)
      guard let childID = SessionFork.childSessionID(in: body) else {
        let refusal = SessionForkRefusal.hostAnsweredWithoutChildID(body: Self.printableBody(body))
        log.write("ERROR", refusal.sentence)
        return .notForked(refusal)
      }
      let thread = TopicThread(
        id: childID, parentSessionId: sessionID, atSeq: atSeq, title: TopicThread.summary(from: summary),
        createdAt: now()
      )
      guard topicThreads.record(thread) else {
        let refusal = SessionForkRefusal.hostAnsweredUnrecordableChildID(id: childID)
        log.write("ERROR", refusal.sentence)
        return .notForked(refusal)
      }
      topicThreads.save(to: topicThreadDefaults)
      log.write("ACTION", "session.fork \(String(sessionID.suffix(8))) atSeq=\(atSeq.map(String.init) ?? "host-chooses")"
        + " -> \(childID); recorded on this phone")
      await pageTitles([childID], appearedAt: 0)
      return .forked(thread)
    } catch {
      let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
      log.write("ERROR", "session.fork failed: \(text)")
      return .notForked(.hostText(text))
    }
  }
  private func forkBody(sessionID: String, atSeq: Int?) async throws -> JSONValue {
    let payload = SessionFork.payload(sessionID: sessionID, atSeq: atSeq)
    #if DEBUG
    if let fixture = forkRequestFixture { return try await fixture(payload) }
    #endif
    return try await forkWire.forkSession(sessionID: sessionID, atSeq: atSeq)
  }
  public func startProseQuoteThread(
    _ quotes: [ProseQuote],
    question: String = "",
    summary: String? = nil,
    entry: SessionForkEntry
  ) async -> ProseQuoteThreadOutcome {
    guard let prompt = ProseQuoteComposition.prompt(quotes, question: question) else {
      log.write("ACTION", "prose.quote thread withheld entry=\(entry.rawValue): no passage and no question")
      return .nothingToSend
    }
    let atSeq = quotes.compactMap(\.seq).max()
    log.write(
      "ACTION", "prose.quote thread entry=\(entry.rawValue) atSeq=\(atSeq.map(String.init) ?? "host-chooses")"
      + " quotes=\(quotes.count) chars=\(prompt.count)"
    )
    switch await startTopicThread(atSeq: atSeq, summary: summary, entry: entry) {
    case .notForked(let refusal): return .notForked(refusal)
    case .forked(let thread):
      do {
        let reply = try await promptWire.sendPrompt(
          SessionPromptRequest.payload( sessionID: thread.id, text: prompt, requestID: UUID().uuidString
        )
        )
        log.write(
          "ACTION", "session.prompt -> new thread \(String(thread.id.suffix(8)))"
          + " accepted=\(String(describing: reply["accepted"]?.boolValue ?? false))" + " chars=\(prompt.count)"
        )
        return .started(thread)
      } catch {
        let text = (error as? BridgeRequestFailure)?.errorDescription ?? error.localizedDescription
        log.write(
          "ERROR", "session.prompt to the new thread \(thread.id) failed: \(text)"
          + "; the thread is recorded and its first prompt is not sent"
        )
        return .promptRefused(thread, report: text)
      }
    }
  }
  public func topicThreads(for sessionID: String) -> [TopicThread] { topicThreads.threads(parent: sessionID) }
  public var topicThreadPlacements: [TopicThreadPlacement] {
    guard let sessionID = selectedSessionID else { return [] }
    return TopicThreadAnchors.place(topicThreads.threads(parent: sessionID), in: transcript)
  }
  @discardableResult
  public func resolveApproval(_ decision: String) async -> Bool {
    await resolveApproval(decision, id: approval?.id)
  }
  @discardableResult
  public func resolveApproval(_ decision: String, id: String?) async -> Bool {
    guard let id, !id.isEmpty else { return false }
    guard let prompt = pendingApprovals.first(where: { $0.prompt.id == id })?.prompt else { return false }
    dropApproval(prompt.id)
    do {
      _ = try await answerWire.request(ProtocolV1.Method.approvalResolve, payload: .object([
        "id": .string(prompt.id), "decision": .string(decision),
      ]))
      deleteApprovalCard(id: prompt.id)
      errorMessage = nil
      log.write("ACTION", "approval.resolve id=\(prompt.id) decision=\(decision)")
      return true
    } catch {
      if Self.isRetiredApproval(error) {
        deleteApprovalCard(id: prompt.id)
        log.write("EVENT", "approval.resolve id=\(prompt.id) refused with "
          + "\(ProtocolV1.Code.approvalUnknown): the host is not waiting on it; card removed")
      } else if !pendingApprovals.contains(where: { $0.prompt.id == prompt.id }) {
        pendingApprovals.append(PendingApproval(prompt: prompt, arrivedAt: now()))
      }
      report(error, action: "approval.resolve")
      return false
    }
  }

  // Banner taps navigate only after re-reading approval.list; action taps carry an exact aid and never fall back to 'latest'.
  public func approvalStillOpen(sessionID: String, approvalID: String) async -> Bool {
    guard !sessionID.isEmpty, !approvalID.isEmpty else { return false }
    if link.isLive, approvalListAvailable { _ = await refreshPendingApprovals(reason: "approval target") }
    return pendingApprovalPrompts.contains { $0.id == approvalID && $0.sessionID == sessionID }
  }

  @discardableResult
  public func resolveNotificationApproval(sessionID: String, approvalID: String, decision: String) async -> Bool {
    guard !sessionID.isEmpty, !approvalID.isEmpty, NotificationDecision.isKnownApprovalDecision(decision) else { return false }
    if link.isLive, approvalListAvailable {
      _ = await refreshPendingApprovals(reason: "notification approval action")
      guard pendingApprovalPrompts.contains(where: { $0.id == approvalID && $0.sessionID == sessionID }) else { return false }
    }
    return await resolveApproval(decision, id: approvalID)
  }
  private static func isRetiredApproval(_ error: any Error) -> Bool {
    guard let failure = error as? BridgeRequestFailure,
          let bridge = failure.bridgeFailure
    else { return false }
    return bridge.code == ProtocolV1.Code.approvalUnknown
  }
  public func answerQuestion(_ request: QuestionRequest, answers: [QuestionAnswer]) async {
    do {
      _ = try await answerWire.request(
        ProtocolV1.Method.questionAnswer, payload: Questions.answerRequest( sessionID: request.sessionID,
        callID: request.callID, answers: answers
      )
      )
      retireQuestion(request.key)
      errorMessage = nil
      log.write("ACTION", "question.answer \(request.key) \(answers.count) answer(s)")
    } catch {
      if Questions.isNoLongerAnswerable(error) {
        retireQuestion(request.key)
        log.write("EVENT", "question.answer \(request.key) refused with "
          + "\(ProtocolV1.Code.questionUnknown): the host settled it elsewhere; card removed")
      }
      report(error, action: "question.answer")
    }
  }

#if DEBUG
  public func seedQuestionForAutomation(_ payload: JSONValue) { applyQuestionRequest(payload) }
  public func seedAskRowForAutomation(callID: String, arguments: String, result: String) {
    transcript.applyToolCallDelta(callID: callID, name: "ask_user_question", argumentsDelta: arguments)
    guard !result.isEmpty else { return }
    transcript.applyToolResultDelta(callID: callID, output: result, isError: false, meta: nil)
  }
  public func seedLiveThoughtForAutomation(_ text: String) {
    transcript.appendStreaming(kind: .reasoning, text: text, turn: turnCursor.current)
  }
  public func settleLiveThoughtForAutomation() { transcript.settleStreamingRows() }
  public func seedRunningToolRowForAutomation(callID: String, name: String, arguments: String) {
    transcript.applyToolCallDelta(callID: callID, name: name, argumentsDelta: arguments)
  }
#endif
  public func adoptLANAddress(_ url: URL?) async { await client.setLANAddress(url) }
  public func reconnect(reason: String = "user") {
    Task { await client.reconnectNow(reason: reason) }
  }
  public func foregrounded() {
    let away = backgroundedAt.map { Date().timeIntervalSince($0) } ?? 0
    backgroundedAt = nil
    let suspended = away >= Self.suspensionThreshold
    Task { await client.resumeForeground(afterSuspension: suspended) }
    turnActivity.restartClock(at: now())
    dropTurnStall("the app came back")
    syncTurnWatch()
    if link.isLive {
      Task { @MainActor in
        if self.approvalListAvailable { await self.refreshPendingApprovals(reason: "foreground") }
        if self.queueAvailable, let sessionID = self.selectedSessionID { _ = await self.refreshSessionQueue(sessionID: sessionID) }
      }
    }
    log.write("LIFE", String(format: "scene active after %.1fs away; checking the link", away))
  }
  public func backgrounded() {
    if backgroundedAt == nil { backgroundedAt = Date() }
    Task { await client.setDirectForeground(false) }
    log.write("LIFE", "scene went to the background; pausing new discovery")
    disarmTurnWatch()
    log.writeTrafficSummary()
  }

  // MARK: - Session queue, global search, file references, drafts and file staging
  private func noteOpsRefusal(_ error: any Error, method: String) {
    let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code ?? ""
    if code == ProtocolV1.Code.approvalListUnavailable { unsupportedOpsCapabilities.insert(ProtocolV1.approvalsQueryCapability); return }
    guard code == ProtocolV1.Code.unknownMethod else {
      switch code {
      case ProtocolV1.Code.queueUnavailable:
        unsupportedOpsCapabilities.insert(method == ProtocolV1.Method.sessionQueue ? ProtocolV1.queueCapability : ProtocolV1.queueEditCapability)
      case ProtocolV1.Code.searchUnavailable: unsupportedOpsCapabilities.insert(ProtocolV1.searchCapability)
      case ProtocolV1.Code.fileReferencesUnavailable: unsupportedOpsCapabilities.insert(ProtocolV1.fileReferencesCapability)
      case ProtocolV1.Code.fileStageUnavailable: unsupportedOpsCapabilities.insert(ProtocolV1.promptFileCapability)
      default: break
      }
      return
    }
    switch method {
    case ProtocolV1.Method.sessionQueue: unsupportedOpsCapabilities.insert(ProtocolV1.queueCapability)
    case ProtocolV1.Method.sessionQueueUpdate, ProtocolV1.Method.sessionQueueResume: unsupportedOpsCapabilities.insert(ProtocolV1.queueEditCapability)
    case ProtocolV1.Method.searchGlobal: unsupportedOpsCapabilities.insert(ProtocolV1.searchCapability)
    case ProtocolV1.Method.sessionFileReferences: unsupportedOpsCapabilities.insert(ProtocolV1.fileReferencesCapability)
    case ProtocolV1.Method.sessionFileStage: unsupportedOpsCapabilities.insert(ProtocolV1.promptFileCapability)
    case ProtocolV1.Method.approvalList: unsupportedOpsCapabilities.insert(ProtocolV1.approvalsQueryCapability)
    default: break
    }
  }

  @discardableResult
  public func refreshSessionQueue(sessionID: String? = nil) async -> SessionQueueSnapshot? {
    let target = sessionID ?? selectedSessionID
    guard let target, !target.isEmpty, queueAvailable, link.isLive else { return sessionQueue }
    queueRequestGeneration &+= 1
    let request = queueRequestGeneration, generation = followGeneration
    queueLoading = true
    defer { if request == queueRequestGeneration { queueLoading = false } }
    do {
      let reply = try await opsTransport.request(ProtocolV1.Method.sessionQueue, payload: SessionQueueSnapshot.request(sessionID: target))
      guard generation == followGeneration, request == queueRequestGeneration, link.isLive else { return nil }
      guard let parsed = SessionQueueSnapshot.parse(reply), parsed.sessionID == target else {
        queueError = String(localized: "The host returned an unreadable message queue.")
        return nil
      }
      if target == selectedSessionID {
        sessionQueue = parsed
        reconcileOutboxWithHostQueue(parsed, sessionID: target)
      }
      queueError = nil
      log.write("SYNC", "session.queue: \(parsed.items.count) item(s), running=\(parsed.running)")
      return parsed
    } catch {
      guard generation == followGeneration, request == queueRequestGeneration, link.isLive else { return nil }
      noteOpsRefusal(error, method: ProtocolV1.Method.sessionQueue)
      queueError = queueFailureText(error)
      log.write("WARN", "session.queue failed (\(opsErrorCode(error)))")
      return nil
    }
  }

  private func reconcileOutboxWithHostQueue(_ snapshot: SessionQueueSnapshot, sessionID: String) {
    guard sessionID == selectedSessionID else { return }
    let acceptedRequestIDs = Set(snapshot.items.compactMap(\.rpcId).filter { !$0.isEmpty })
    guard !acceptedRequestIDs.isEmpty else { return }
    let matched = outbox.filter { $0.sessionID == sessionID && acceptedRequestIDs.contains($0.requestID) }
    guard !matched.isEmpty else { return }
    for entry in matched {
      acceptOutboxEntry(entry)
      log.write("OUTBOX", "outbox \(entry.id.prefix(8)) matched host queue rpcId; awaiting user-message")
    }
    recomputeTranscriptUsage()
  }

  @discardableResult
  public func updateQueueItem(sessionID: String? = nil, itemID: String, action: QueueUpdateAction) async -> Bool {
    guard let target = sessionID ?? selectedSessionID, queueEditAvailable,
          let payload = action.payload(sessionID: target, itemID: itemID) else { return false }
    do {
      _ = try await opsTransport.request(ProtocolV1.Method.sessionQueueUpdate, payload: payload)
      queueError = nil
      log.write("ACTION", "session.queue.update action=\(action.wireAction) ok")
      _ = await refreshSessionQueue(sessionID: target)
      return true
    } catch {
      noteOpsRefusal(error, method: ProtocolV1.Method.sessionQueueUpdate)
      queueError = queueFailureText(error)
      log.write("WARN", "session.queue.update failed (\(opsErrorCode(error)))")
      _ = await refreshSessionQueue(sessionID: target)
      return false
    }
  }

  @discardableResult
  public func resumeSessionQueue(sessionID: String? = nil) async -> Bool {
    guard let target = sessionID ?? selectedSessionID, queueEditAvailable else { return false }
    do {
      _ = try await opsTransport.request(ProtocolV1.Method.sessionQueueResume, payload: .object(["sessionId": .string(target)]))
      queueError = nil
      log.write("ACTION", "session.queue.resume ok")
      _ = await refreshSessionQueue(sessionID: target)
      return true
    } catch {
      noteOpsRefusal(error, method: ProtocolV1.Method.sessionQueueResume)
      queueError = queueFailureText(error)
      log.write("WARN", "session.queue.resume failed (\(opsErrorCode(error)))")
      return false
    }
  }

  public func globalSearch(
    query: String, archived: GlobalSearchArchived? = nil, expanded: Bool? = nil,
    limit: Int = GlobalSearchRequest.defaultLimit, cursor: String? = nil
  ) async throws -> GlobalSearchPage {
    guard globalSearchAvailable, link.isLive else {
      throw BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: String(localized: "Global search is not available on this host right now."))
    }
    guard let payload = GlobalSearchRequest.payload(query: query, archived: archived, expanded: expanded, limit: limit, cursor: cursor) else {
      throw BridgeFailure(code: ProtocolV1.Code.invalidArgs, message: String(localized: "Enter a non-empty search query of at most 512 characters."))
    }
    do {
      let reply = try await opsTransport.request(ProtocolV1.Method.searchGlobal, payload: payload)
      guard let page = GlobalSearchPage.parse(reply) else {
        throw BridgeFailure(code: ProtocolV1.Code.internalError, message: String(localized: "The host returned an unreadable search page."))
      }
      log.write("ACTION", "search.global: \(page.items.count) result(s), hasMore=\(page.hasMore), available=\(page.available)")
      return page
    } catch {
      noteOpsRefusal(error, method: ProtocolV1.Method.searchGlobal)
      log.write("WARN", "search.global failed (\(opsErrorCode(error)))")
      throw error
    }
  }

  @discardableResult
  public func loadFileReferences(query: String, sessionID: String? = nil) async -> [FileReferenceCandidate] {
    let target = sessionID ?? selectedSessionID
    guard let target, !target.isEmpty, fileReferencesAvailable, link.isLive,
          query.count <= FileMentionGrammar.maxQueryCharacters else { return fileReferenceCandidates }
    fileReferenceQueryGen &+= 1
    let generation = fileReferenceQueryGen
    fileReferencesLoading = true
    do {
      let reply = try await opsTransport.request(ProtocolV1.Method.sessionFileReferences, payload: .object([
        "agentId": .string(target), "query": .string(query),
      ]))
      guard generation == fileReferenceQueryGen else { return fileReferenceCandidates }
      fileReferencesLoading = false
      let items = FileReferenceCandidate.parseList(reply)
      if target == selectedSessionID { fileReferenceCandidates = items }
      fileReferencesError = nil
      log.write("SYNC", "session.fileReferences: \(items.count) candidate(s)")
      return items
    } catch {
      guard generation == fileReferenceQueryGen else { return fileReferenceCandidates }
      fileReferencesLoading = false
      noteOpsRefusal(error, method: ProtocolV1.Method.sessionFileReferences)
      fileReferencesError = queueFailureText(error)
      fileReferenceCandidates = []
      log.write("WARN", "session.fileReferences failed (\(opsErrorCode(error)))")
      return []
    }
  }

  private func queueFailureText(_ error: any Error) -> String {
    (error as? BridgeRequestFailure)?.bridgeFailure.map { "\($0.code): \($0.message)" } ?? error.localizedDescription
  }
  private func opsErrorCode(_ error: any Error) -> String {
    (error as? BridgeRequestFailure)?.bridgeFailure?.code ?? "transport"
  }

  public func canAttachFiles(to sessionID: String) -> Bool {
    promptFilesAvailable && sessions.first(where: { $0.id == sessionID })?.isSubagent != true
  }

  @discardableResult
  public func addFile(data: Data, name: String, mediaType: String = "application/octet-stream") -> Bool {
    guard promptFilesAvailable else { composerError = FileAttachmentError.capabilityMissing.localizedDescription; return false }
    if let sessionID = selectedSessionID, sessions.first(where: { $0.id == sessionID })?.isSubagent == true {
      composerError = FileAttachmentError.unsupportedOnSubagent.localizedDescription
      return false
    }
    let clean = FileAttachmentLimits.cleanName(name)
    if pendingFiles.count >= FileAttachmentLimits.maxCount { composerError = FileAttachmentError.tooManyFiles.localizedDescription; return false }
    if let failure = FileAttachmentLimits.validate(name: clean, data: data) {
      composerError = failure.localizedDescription
      log.write("WARN", "file attachment refused (\(failure))")
      return false
    }
    pendingFiles.append(PendingFileAttachment(name: clean, mediaType: mediaType, data: data))
    composerError = nil
    return true
  }

  public func removeFile(id: UUID) {
    pendingFiles.removeAll { $0.id == id }
    stagedFileReceipts.removeValue(forKey: id)
    stagedFileMeta.removeValue(forKey: id)
  }

  private func stageFilesForPrompt(_ files: [PendingFileAttachment], sessionID: String) async throws -> (receiptIDs: [String], echo: [MessageAttachment]) {
    var ids: [String] = []
    var echo: [MessageAttachment] = []
    for file in files {
      let receipt: FileStageReceipt
      if let cached = stagedFileReceipts[file.id] {
        receipt = stagedFileMeta[file.id] ?? FileStageReceipt(receiptID: cached, name: file.name)
      } else {
        let reply = try await opsTransport.request(ProtocolV1.Method.sessionFileStage, payload: .object([
          "sessionId": .string(sessionID), "name": .string(file.name), "data": .string(file.base64Text),
        ]))
        guard let parsed = FileStageReceipt.parse(reply) else {
          throw BridgeFailure(code: ProtocolV1.Code.internalError, message: "session.fileStage returned no receiptId")
        }
        stagedFileReceipts[file.id] = parsed.receiptID
        stagedFileMeta[file.id] = parsed
        receipt = parsed
      }
      ids.append(receipt.receiptID)
      echo.append(MessageAttachment(
        attachmentID: receipt.attachmentID ?? "", mediaType: "application/octet-stream",
        name: receipt.name ?? file.name))
    }
    return (ids, echo)
  }

  private func clearStagedReceipts(for files: [PendingFileAttachment]) {
    for file in files {
      stagedFileReceipts.removeValue(forKey: file.id)
      stagedFileMeta.removeValue(forKey: file.id)
    }
  }

  public func draftScopeHostID() async -> String { await client.draftHostKey() }
  public func loadDraft(sessionID: String, hostID: String) -> String {
    draftStore.load(hostID: hostID, sessionID: sessionID)
  }
  public func saveDraft(sessionID: String, hostID: String, text: String) {
    draftStore.save(text, hostID: hostID, sessionID: sessionID)
  }
  public func clearDraft(sessionID: String, hostID: String) {
    draftStore.clear(hostID: hostID, sessionID: sessionID)
  }

  private func rememberOptimisticPrompt(requestID: String, rowID: UUID, sessionID: String, text: String) {
    optimisticPrompts[requestID] = OptimisticPromptRecord(sessionID: sessionID, rowID: rowID, text: text)
    optimisticRequestByRowID[rowID] = requestID
  }

  private func forgetOptimisticPrompt(requestID: String, cancelLedgerEcho: Bool) {
    if let record = optimisticPrompts.removeValue(forKey: requestID) {
      optimisticRequestByRowID.removeValue(forKey: record.rowID)
    }
    if cancelLedgerEcho { userMessages.cancelEcho(requestID: requestID) }
  }

  private func forgetOptimisticPrompt(forRowID rowID: UUID) {
    guard let requestID = optimisticRequestByRowID.removeValue(forKey: rowID) else { return }
    optimisticPrompts.removeValue(forKey: requestID)
  }

  private func rememberLiveUserRow(messageID: String?, rowID: UUID?) {
    guard let messageID, !messageID.isEmpty, let rowID else { return }
    liveUserRowIDByMessageID[messageID] = rowID
    if liveUserRowIDByMessageID.count > 500 {
      for key in Array(liveUserRowIDByMessageID.keys.prefix(100)) { liveUserRowIDByMessageID.removeValue(forKey: key) }
    }
  }

  private func preservedLocalUserRowIDs(sessionID: String, snapshotPayload: JSONValue, baseline: [TranscriptItem]) -> Set<UUID> {
    let snapshotRequests = SnapshotUserMessageReconcile.requestIDs(in: snapshotPayload)
    let snapshotMessages = SnapshotUserMessageReconcile.messageIDs(in: snapshotPayload)
    var preserved = Set<UUID>()
    // Accepted prompts already represented in the snapshot no longer need local preservation or text-echo bookkeeping.
    for (requestID, record) in Array(optimisticPrompts) where record.sessionID == sessionID {
      if snapshotRequests.contains(requestID) {
        forgetOptimisticPrompt(requestID: requestID, cancelLedgerEcho: true)
      } else {
        preserved.insert(record.rowID)
      }
    }
    for (messageID, rowID) in liveUserRowIDByMessageID where !snapshotMessages.contains(messageID) {
      preserved.insert(rowID)
    }
    liveUserRowIDByMessageID = liveUserRowIDByMessageID.filter { !snapshotMessages.contains($0.key) }
    return preserved
  }

  // MARK: - Push registration (§28)
  public var pushAvailable: Bool { link.isLive && hostCapabilities.contains(ProtocolV1.pushCapability) }
  @discardableResult
  public func registerPush(_ request: PushRegistration.Request) async -> PushRegistration.Sink {
    guard link.isLive else {
      pushRegistration = .notSent(.noLiveLink)
      log.write("PUSH", "no live link; push.register not sent")
      return .notSent(.noLiveLink)
    }
    guard hostCapabilities.contains(ProtocolV1.pushCapability) else {
      pushRegistration = .notSent(.hostSilent)
      log.write("PUSH", "this host did not announce \(ProtocolV1.pushCapability); " + "push.register not sent (§28.7)")
      return .notSent(.hostSilent)
    }
    do {
      _ = try await pushWire.registerForPush(payload: request.payload); pushRegistration = .registered
      log.write("PUSH", "push.register -> ok (\(request.environment.rawValue), "
        + "\(request.deviceToken.count) hex digit(s), bundle \(request.bundle))")
      return .registered
    } catch {
      let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code
      let retryable = PushRegistration.isRetryable(code: code)
      pushRegistration = .failed(code: code, retryable: retryable)
      log.write("PUSH", "push.register failed (\(code ?? "no code")); " + "retry=\(retryable ? "yes" : "no")")
      return .failed(code: code, retryable: retryable)
    }
  }
  public func deviceFingerprint() -> String? {
    do {
      let signer = try DeviceIdentity.loadOrCreate(store: secrets, log: log)
      return PushRelay.fingerprint(spki: try signer.publicKeySPKI())
    } catch {
      log.write("PUSH", "no device key for the centre registration (\(error.localizedDescription)); "
        + "push.register goes without a relay token")
      return nil
    }
  }

  // MARK: - Pairing
  public func pair(bootstrapToken raw: String) async -> Bool {
    guard let parsed = BootstrapToken.parse(raw) else {
      errorMessage = "This isn't a pairing code or link. Scan or paste the code again."
      return false
    }
    guard link.isLive else {
      errorMessage = "Pairing needs a connection to the host. Check the address in Connection & diagnostics."
      return false
    }
    do {
      await client.setPairingBootstrapToken(parsed.token)
      let signer = try DeviceIdentity.loadOrCreate(store: secrets, log: log)
      signerKind = signer.kind
      let outcome = try await PairingService.pair(
        client: client, bootstrapToken: parsed.token, signer: signer, log: log
      )
      do {
        try credentialVault.saveDeviceToken(outcome.deviceToken, deviceID: outcome.deviceID)
        log.write("PAIR", "device token stored in the Keychain")
      } catch {
        log.write("ERROR", "paired as \(outcome.deviceID), but the device token was NOT persisted: \(error.localizedDescription)")
      }
      deviceID = outcome.deviceID
      await client.setToken(outcome.deviceToken)
      await client.setPairingBootstrapToken(nil)
      await client.notePaired()
      paired = true; credential = .present; errorMessage = nil
      await client.reconnectNow(reason: "paired")
      log.write("PAIR", "paired with \(signer.kind.rawValue)")
      return true
    } catch {
      await client.setPairingBootstrapToken(nil)
      report(error, action: ProtocolV1.Method.pairFinish)
      return false
    }
  }
  private enum CredentialRead: Sendable {
    case loaded(token: String?, deviceID: String?)
    case failed(String)
  }
  public func adoptStoredToken() async {
    let vault = credentialVault
    let read = await Self.offMainActor { () -> CredentialRead in
      do {
        return .loaded(token: try vault.loadDeviceToken(), deviceID: try vault.loadDeviceID())
      } catch { return .failed(error.localizedDescription) }
    }
    switch read {
    case .loaded(let token, let id):
      let stored = token?.isEmpty == false ? token : nil
      let restored = credential != .present && stored != nil
      credential = stored == nil ? .absent : .present; deviceID = id
      await client.setToken(stored)
      if restored, signalTask != nil { await client.start() }
      log.write("PAIR", stored == nil ? "no stored device token" : "stored device token loaded")
    case .failed(let text): report(text, action: "keychain read")
    }
  }
  public func unpair() async {
    try? credentialVault.forgetDeviceCredentials()
    await client.stop()
    await client.setToken(nil)
    paired = false; credential = .absent; deviceID = nil; pendingApprovals = []; questions = []; hiddenQuestionKeys = []
    approvalArrivalGen = [:]; pendingFiles = []; stagedFileReceipts = [:]; stagedFileMeta = [:]; sessionQueue = nil
    outbox = []
    forgetAllCards()
    await flushCardWrites()
    log.write("PAIR", "device token removed from the Keychain")
  }

  // MARK: - Subagent threads
  public func thread(forCall callID: String) -> SubagentThread? { threads.thread(forCall: callID) }
  public func isThreadExpanded(_ childID: String) -> Bool { threads.isExpanded(childID) }
  public var unanchoredThreads: [SubagentThread] {
    threadAnchors.unanchored(threads.threads, in: transcript, revision: transcriptWrites)
  }
  /// Increases on every write to `transcript`; a cache key for values derived from the rows.
  public var transcriptRevision: UInt64 { transcriptWrites }
  @ObservationIgnored private var transcriptWrites: UInt64 = 0
  @ObservationIgnored private var threadAnchors = ThreadAnchors()
  public func threadNotice(for childID: String) -> String? { threadNotices[childID] }
  public func toggleThread(childID: String) {
    if threads.isExpanded(childID) {
      collapseThread(childID: childID)
    } else { expandThread(childID: childID) }
  }
  func expandThread(childID: String) {
    guard threads.thread(childID: childID) != nil, !threads.isExpanded(childID) else { return }
    for closed in threads.expand(childID) {
      threadLoader.collapse(closed)
      threadNotices[closed] = nil
      log.write("SYNC", "thread \(String(closed.suffix(8))) closed to stay within "
        + "\(SubagentThreads.concurrentLimit) open")
    }
    threadLoader.expand(childID) { [weak self] payload in
      guard let self else { throw CancellationError() }
      #if DEBUG
        if let fixture = self.threadRequestFixture { return try await fixture(payload) }
      #endif
      return try await self.client.request(ProtocolV1.Method.sessionSnapshot, payload: payload)
    }
    log.write("SYNC", "thread \(String(childID.suffix(8))) open; \(threadLoader.active.count) live")
  }
  func collapseThread(childID: String) {
    guard threads.isExpanded(childID) else { return }
    threads.collapse(childID)
    threadLoader.collapse(childID)
    log.write("SYNC", "thread \(String(childID.suffix(8))) closed")
  }
  private func threadLanded(_ childID: String, _ result: Result<SnapshotRenderer.Result, any Error>) {
    switch result {
    case .success(let rendered):
      guard threads.attach(process: rendered.items, to: childID) else { return }
      threadNotices[childID] = nil
      log.write("SYNC", "thread \(String(childID.suffix(8))) loaded: " + "\(rendered.items.count) child row(s)")
    case .failure(let error):
      threads.collapse(childID)
      let row = sessions.first { $0.id == childID }
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure,
         ProtocolV1.Code.isUnreadableHistory(failure.code) {
        threadNotices[childID] = HistoryExplanation.text(for: row, names: titles)
        log.write("SYNC", "thread \(String(childID.suffix(8))): \(failure.code); "
          + "its history is not readable from here")
      } else {
        let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code ?? error.localizedDescription
        threadNotices[childID] = "Could not open this thread (\(code)). Tap to try again."
        log.write("WARN", "thread \(String(childID.suffix(8))) failed: \(error.localizedDescription)")
      }
    }
  }
  private func resetThreads() {
    threadLoader.cancelAll()
    threads.clear()
    threadNotices = [:]
  }
  private func restoreRosterThreads() {
    guard let selectedSessionID else { return }
    threads.restoreRosterChildren(sessions, parentID: selectedSessionID)
  }
  #if DEBUG
    public func armCommandsFixtureForAutomation(
      _ transport: any SessionCommandTransport,
      sessionID: String = CommandsFixture.sessionID,
      title: String? = nil
    ) {
      commandWireFixture = transport
      armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.commandsCapability])
      selectedSessionID = sessionID
      if let title, !title.isEmpty { titles[sessionID] = title }
      heldBaseline = nil; historyStatus = .ready; historyExplanation = nil; emptyByDesign = true
      pager = HistoryPager(oldestCursor: nil, hasMore: false)
      historySessionID = sessionID; errorMessage = nil; composerError = nil
      log.write("AUTO", "commands fixture armed: session \(sessionID)")
    }
    public func armQuestionListFixtureForAutomation(_ transport: any QuestionListTransport) {
      questionListFixture = transport
      hostCapabilitiesFixture = (hostCapabilitiesFixture ?? []).union([ProtocolV1.questionListCapability])
      log.write("AUTO", "question.list fixture armed")
    }
    public func reconcileNowForAutomation() async {
      askedQuestionList = true
      await refreshPendingQuestions(reason: "automation")
    }
    public func armThreadFixtureForAutomation(
      sessionID: String,
      title: String? = nil,
      parent: JSONValue,
      child: JSONValue
    ) async {
      selectedSessionID = sessionID
      if let title, !title.isEmpty { titles[sessionID] = title }
      let rendered = await Self.renderOffMainActor(parent)
      transcript = rendered.items
      recomputeTranscriptUsage()
      rebaseTurnCursor()
      threads = rendered.threads; lastAlignedSeq = rendered.lastSeq; heldBaseline = nil; historyStatus = .ready
      historyExplanation = nil; emptyByDesign = false
      pager = HistoryPager(oldestCursor: nil, hasMore: false)
      historySessionID = sessionID
      log.write("AUTO", "thread fixture: \(rendered.items.count) row(s), "
        + "\(rendered.threads.threads.count) thread(s)")
      threadRequestFixture = { (_: JSONValue) async throws -> JSONValue in child }
      if let first = rendered.threads.threads.first(where: { $0.callID != nil })
        ?? rendered.threads.threads.first { expandThread(childID: first.childID) }
    }
    public func armForkFixtureForAutomation(
      sessionID: String,
      title: String? = nil,
      parent: JSONValue,
      childSessionID: String,
      childTitle: String? = nil,
      childBaseline: JSONValue? = nil
    ) async {
      selectedSessionID = sessionID
      if let title, !title.isEmpty { titles[sessionID] = title }
      let rendered = await Self.renderOffMainActor(parent)
      transcript = rendered.items
      recomputeTranscriptUsage()
      rebaseTurnCursor()
      lastAlignedSeq = rendered.lastSeq; historyStatus = .ready; historyExplanation = nil; emptyByDesign = false
      pager = HistoryPager(oldestCursor: nil, hasMore: false)
      historySessionID = sessionID
      hostCapabilities.insert(ProtocolV1.forkCapability)
      if let childTitle, !childTitle.isEmpty { titles[childSessionID] = childTitle }
      forkRequestFixture = { _ in .object(["sessionId": .string(childSessionID)]) }
      if let childBaseline { forkChildBaselines[childSessionID] = childBaseline }
      log.write("AUTO", "fork fixture armed: \(rendered.items.count) row(s), " + "child \(childSessionID)")
    }
    public func armLinkForAutomation(_ state: LinkState, capabilities: Set<String>) {
      link = state; hostCapabilities = capabilities
      log.write("AUTO", "link armed: \(state.label), " + "\(capabilities.count) capability(ies)")
    }
    public func armPairedFixtureForAutomation(deviceID: String) {
      guard !deviceID.isEmpty else { return }
      paired = true; self.deviceID = deviceID
      log.write("AUTO", "paired fixture armed: device \(deviceID)")
    }
    public func armThreadFixtureForAutomation(title: String? = nil) async {
      await armThreadFixtureForAutomation(
        sessionID: ThreadFixture.sessionID, title: title, parent: ThreadFixture.parentSnapshot(),
        child: ThreadFixture.childSnapshot()
      )
    }
  #endif

  // MARK: - Alignment
  private func realign(reason: String) async {
    guard let sessionID = selectedSessionID else { return }
    await loadSnapshot(sessionID: sessionID, reason: reason)
  }
  public func refreshTranscript() async { await realign(reason: "retry") }
  private func settleGap() {
    if transcriptGap == .answerDidNotArrive { transcriptGap = nil }
  }
  var baselineRetryDelays: [Duration] = [.milliseconds(400), .milliseconds(1200)]
  private func baselineAnswer(
    _ payload: JSONValue,
    reason: String,
    sessionID: String,
    retryTimeout: Bool
  ) async throws -> JSONValue {
    var attempt = 0
    let generation = followGeneration, snapshot = latestSnapshot
    while true {
      do { return try await readWire.request(ProtocolV1.Method.sessionSnapshot, payload: payload) } catch {
        let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code
        var retryable = SessionHistory.isTransientBaselineRefusal(error)
        if retryTimeout, attempt == 0, let failure = error as? BridgeRequestFailure, case .timeout = failure {
          retryable = true
        }
        guard attempt < baselineRetryDelays.count, retryable, generation == followGeneration, snapshot == latestSnapshot,
              sessionID == selectedSessionID, link.isLive else { throw error }
        let delay = baselineRetryDelays[attempt]
        attempt += 1
        log.write("SYNC", "snapshot(\(reason)) refused with \(code ?? "no code"); "
          + "retry \(attempt)/\(baselineRetryDelays.count) in \(Int(delay / .milliseconds(1)))ms")
        try await Task.sleep(for: delay)
        guard generation == followGeneration, snapshot == latestSnapshot,
              sessionID == selectedSessionID, link.isLive else { throw error }
      }
    }
  }
  private func loadSnapshot(sessionID: String, reason: String) async {
    guard sessionID == selectedSessionID, link.isLive, !preparingOpen else { return }
    // open() and adoptLink() await the pump themselves, after any host queue reconciliation.
    // Starting another Task here can send before that check or return before delivery settles.
    let callerPumpsOutbox = reason == "open" || reason == "reconnect"
    if callerPumpsOutbox {
      guard automaticLoadGeneration != followGeneration else { return }
      automaticLoadGeneration = followGeneration
    }
    latestSnapshot &+= 1
    let snapshot = latestSnapshot
    let startFollowGeneration = followGeneration
    // CE-03 (RK-08): reference-counted inFlightLoadCount prevents overlapping loads
    let wasAligning = inFlightLoadCount > 0
    inFlightLoadCount += 1
    aligning = true
    var landed = false
    let alignStartedAt = wasAligning ? nil : MonotonicClock.now()
    if alignStartedAt != nil { log.write("SYNC", "aligning start (\(reason))") }
    defer {
      if !landed, snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive,
         !Task.isCancelled, !transcript.isEmpty, transcriptGap == nil, historyStatus != .unavailable, credential != .absent {
        transcriptGap = .answerDidNotArrive
        log.write("SYNC", "snapshot(\(reason)) left the rows where they were: "
          + "\(transcript.count) row(s) kept, older=\(canLoadOlderHistory ? "offered" : "closed")")
      }
      if let startedAt = alignStartedAt {
        let milliseconds = MonotonicClock.milliseconds(since: startedAt)
        log.write("SYNC", "aligned (\(reason)) in \(milliseconds)ms")
      }
      inFlightLoadCount = max(0, inFlightLoadCount - 1)
      aligning = inFlightLoadCount > 0
      if landed, sessionID == selectedSessionID, startFollowGeneration == followGeneration { checkHistoryIfNeeded() }
    }
    do {
      let fetchStartedAt = MonotonicClock.now()
      let viaRelay = await readWire.viaRelay
      guard snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive else { return }
      let pageBytes = viaRelay && hostCapabilities.contains(ProtocolV1.snapshotPageCapability)
        ? SessionHistory.relayPageBytes : SessionHistory.baselinePageBytes
      // Never extend a cold direct open with a second timeout before showing its retry action.
      let retryTimeout = viaRelay || !transcript.isEmpty
      let held = continuableBaseline
      let cursor = SnapshotCursor.decide(
        overlappingLoad: wasAligning,
        hostAnnouncesIncrement: hostCapabilities.contains(ProtocolV1.snapshotSinceCapability),
        heldSeq: held?.seq)
      var sinceSeq: Int?
      switch cursor {
      case .since(let seq): sinceSeq = seq
      case .whole(let withheld):
        sinceSeq = nil
        if withheld != .noBaselineHeld {
          log.write("SYNC", "snapshot(\(reason)) asks for the whole window: \(withheld.rawValue)")
        } else if heldBaseline != nil {
          log.write("SYNC", "snapshot(\(reason)) asks for the whole window: "
            + "the row its cursor ends at is not on screen")
        }
      }
      var payload = try await baselineAnswer(
        SessionHistory.snapshotRequest(sessionID: sessionID, maxBytes: pageBytes, sinceSeq: sinceSeq),
        reason: reason,
        sessionID: sessionID, retryTimeout: retryTimeout)
      guard snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive else { return }
      if let asked = sinceSeq, SessionHistory.incrementCannotContinue(sinceSeq: asked, inSnapshot: payload) {
        log.write("SYNC", "snapshot(\(reason)) since \(asked) answered lastSeq="
          + "\(SessionHistory.lastSeq(inSnapshot: payload).map(String.init) ?? "none"): " + "read as a reset")
        sinceSeq = nil; paintedPrefix = []; heldBaseline = nil; payload = try await baselineAnswer(
          SessionHistory.snapshotRequest(sessionID: sessionID, maxBytes: pageBytes),
          reason: reason,
          sessionID: sessionID, retryTimeout: retryTimeout)
      }
      let fetchMilliseconds = MonotonicClock.milliseconds(since: fetchStartedAt)
      let increment = sinceSeq != nil && SessionHistory.mode(inSnapshot: payload) == .since
      var durablePrefix: [TranscriptItem]?
      var markerLost = false
      if increment {
        if let marker = held?.marker {
          if let index = transcript.firstIndex(where: { $0.id == marker }) {
            durablePrefix = Array(transcript[...index])
          } else { markerLost = true }
        } else { durablePrefix = [] }
      }
      let renderStarted = Date()
      var rendered = await Self.renderOffMainActor(
        payload, carriedCalls: durablePrefix.map(SnapshotMerge.carriedCalls) ?? []
      )
      let renderMilliseconds = Date().timeIntervalSince(renderStarted) * 1000
      guard snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive else {
        log.write("SYNC", String(format: "snapshot(%@) finished for a stale session/generation; dropped", reason))
        return
      }
      rendered.items = SnapshotUserMessageReconcile.augmentWithFiles(rendered.items, snapshot: payload)
      let turnCount = payload["turns"]?.arrayValue?.count ?? 0
      if increment {
        guard !markerLost, let prefix = durablePrefix, let sinceSeq else {
          heldBaseline = nil
          log.write("SYNC", String(format: "snapshot(%@) since answer could not be placed on the rows on screen; dropped", reason))
          return
        }
        guard heldBaseline?.seq == sinceSeq else {
          landed = (heldBaseline?.seq ?? -1) > sinceSeq
          log.write("SYNC", String(format: "snapshot(%@) since %d answered after the rows moved past it; dropped", reason, sinceSeq))
          return
        }
        let mergedRaw = SnapshotMerge.merged(prefix: prefix, appending: rendered)
        if rendered.items.isEmpty && rendered.foldedResults.isEmpty {
          threadLoader.cancelAll()
          threads.merge(rendered.threads.threads)
          heldBaseline = HeldBaseline(seq: rendered.lastSeq, marker: heldBaseline?.marker)
          landed = true
          settleGap()
          lastAlignedSeq = max(lastAlignedSeq, rendered.lastSeq)
          turnRunning = false; busy = false; errorMessage = nil; historyStatus = .ready; historyExplanation = nil
          log.write("SYNC", "snapshot(\(reason)) since seq=\(sinceSeq): nothing newer; \(transcript.count) row(s) kept")
          log.write("SYNC", String(format:
            "snapshot(%@) -> %d rows, lastSeq=%d, %d turns in %.0fms fetch=%dms",
            reason, transcript.count, rendered.lastSeq, turnCount,
            renderMilliseconds, fetchMilliseconds))
          return
        }
        landStreamBuffer(reason: "snapshot-merge")
        let preserved = preservedLocalUserRowIDs(sessionID: sessionID, snapshotPayload: payload, baseline: mergedRaw)
        let merged = SnapshotUserMessageReconcile.mergingBaseline(
          baseline: mergedRaw, localRows: transcript, preservedLocalIDs: preserved)
        transcript = merged
        recomputeTranscriptUsage()
        rebaseTurnCursor()
        repaintOutboxRows()
        threadLoader.cancelAll()
        threads.merge(rendered.threads.threads)
        heldBaseline = HeldBaseline(seq: rendered.lastSeq, marker: merged.last?.id)
        landed = true
        settleGap()
        lastAlignedSeq = rendered.lastSeq
        persistCache(sessionID: sessionID, lastSeq: rendered.lastSeq, marker: merged.last?.id)
        lastSnapshotAt = Date(); turnRunning = false; busy = false; errorMessage = nil
        if !callerPumpsOutbox { kickOutboxPump() }
        historyStatus = .ready; historyExplanation = nil; olderHistoryNote = nil
        if !rendered.unknownTypes.isEmpty {
          log.write("SYNC", "snapshot carried event types this client does not render: \(rendered.unknownTypes.joined(separator: ","))")
        }
        log.write("SYNC", "snapshot(\(reason)) since seq=\(sinceSeq): +\(merged.count - prefix.count) row(s)")
        log.write("SYNC", String(format:
          "snapshot(%@) -> %d rows, lastSeq=%d, %d turns in %.0fms fetch=%dms",
          reason, merged.count, rendered.lastSeq, turnCount,
          renderMilliseconds, fetchMilliseconds))
        return
      }
      landStreamBuffer(reason: "snapshot")
      landed = true
      let localSeq = lastAlignedSeq
      let landing = CachedPrefix.landing(
        baseline: rendered.items,
        baselineSeq: rendered.lastSeq,
        cached: paintedPrefix,
        localSeq: localSeq)
      if landing.keptOverEmptyBaseline {
        log.write("CACHE", "kept \(landing.rows.count) rows over empty baseline seq=\(rendered.lastSeq): local seq=\(localSeq)")
      }
      let preserved = preservedLocalUserRowIDs(sessionID: sessionID, snapshotPayload: payload, baseline: landing.rows)
      let finalRows = SnapshotUserMessageReconcile.mergingBaseline(
        baseline: landing.rows, localRows: transcript, preservedLocalIDs: preserved)
      paintedPrefix = []; transcript = finalRows
      recomputeTranscriptUsage()
      rebaseTurnCursor()
      repaintOutboxRows()
      heldBaseline = HeldBaseline(seq: landing.seq, marker: landing.rows.last?.id)
      if let sinceSeq,
         SessionHistory.wholeAnswerBeginsAfter(
           sinceSeq: sinceSeq, oldestRowSeq: rendered.items.first?.seq) {
        transcriptGap = .hostWindowMovedPastRows
        log.write("SYNC", "snapshot(\(reason)) since seq=\(sinceSeq) answered from seq="
          + "\(rendered.items.first?.seq ?? 0): the entries between them never arrived")
      } else { settleGap() }
      threadLoader.cancelAll()
      threads.merge(rendered.threads.threads)
      lastAlignedSeq = landing.seq
      persistCache(sessionID: sessionID, lastSeq: landing.seq, marker: landing.rows.last?.id)
      lastSnapshotAt = Date(); turnRunning = false; busy = false; errorMessage = nil
      if !callerPumpsOutbox { kickOutboxPump() }
      historyStatus = .ready; emptyByDesign = rendered.emptyByDesign == true; historyExplanation = nil
      olderHistoryNote = nil
      let answeredPayload = payload
      let answerBytes = await Self.offMainActor { (try? answeredPayload.encodeUTF8())?.count ?? 0 }
      // CE-16: re-check selectedSessionID after offMainActor suspension before mutating pager.
      guard snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive else {
        log.write("SYNC", String(format: "snapshot(%@) finished off-main for a session no longer open; pager left untouched", reason))
        return
      }
      let hostHasMore = SessionHistory.hasMore(inSnapshot: payload)
      let budgetLimited = SessionHistory.pageWasBudgetLimited(
        responseBytes: answerBytes,
        maxBytes: pageBytes,
        hostHasMore: hostHasMore != false)
      let servesDeep = hostCapabilities.contains(ProtocolV1.deepHistoryCapability)
        && !legacyHistorySessions.contains(sessionID)
      let start = HistoryPagerStart.initial(
        hostServesDeep: servesDeep,
        hostHasMore: hostHasMore,
        budgetLimited: budgetLimited)
      // RK-08: do not clobber an in-flight loadOlderHistory pager for this same session.
      if !(loadingOlderHistory && historySessionID == sessionID) {
        cancelHistoryCheck()
        pager = HistoryPager(
          oldestCursor: landing.prefix.first?.seq.map { .int($0) }
            ?? SessionHistory.oldestCursor(inSnapshot: payload),
          hasMore: start.hasMore,
          method: legacyHistorySessions.contains(sessionID) ? .legacy : .deep,
          checkDeep: start.basis == .deepCheck
        )
        historySessionID = sessionID
      }
      let percent = Int(Double(answerBytes) / Double(pageBytes) * 100)
      let more = hostHasMore.map { $0 ? "yes" : "no" } ?? "unknown"
      log.write("SYNC", "pager(\(reason)): basis=\(start.basis.rawValue) hostHasMore=\(more) "
        + "answer=\(answerBytes)/\(pageBytes)B (\(percent)%) "
        + "budgetLimited=\(budgetLimited ? "yes" : "no") " + "canLoadOlder=\(canLoadOlderHistory ? "yes" : "no") "
        + "method=\(pager.method == .deep ? "deep" : "legacy") " + "unsupported=\(pager.unsupported ? "yes" : "no")")
      if !rendered.unknownTypes.isEmpty {
        log.write("SYNC", "snapshot carried event types this client does not render: \(rendered.unknownTypes.joined(separator: ","))")
      }
      log.write("SYNC", String(format:
        "snapshot(%@) -> %d rows, lastSeq=%d, %d turns in %.0fms fetch=%dms",
        reason, rendered.items.count, rendered.lastSeq, turnCount,
        renderMilliseconds, fetchMilliseconds))
    } catch {
      guard snapshot == latestSnapshot, sessionID == selectedSessionID, startFollowGeneration == followGeneration, link.isLive,
            !Task.isCancelled, !(error is CancellationError) else {
        log.write("SYNC", String(format: "snapshot(%@) failed for a session that is no longer open; dropped", reason))
        return
      }
      emptyByDesign = false
      let row = sessions.first { $0.id == sessionID }
      if let failure = (error as? BridgeRequestFailure)?.bridgeFailure,
         ProtocolV1.Code.isUnreadableHistory(failure.code) {
        historyStatus = .unavailable
        historyExplanation = HistoryExplanation.text(for: row, names: titles)
        log.write("SYNC", "\(reason): \(failure.code); this session's history is not readable from here")
      } else {
        let refusal = (error as? BridgeRequestFailure)?.bridgeFailure
        let explanation = refusal != nil && row?.isSubagent == true
          ? HistoryExplanation.text(for: row, names: titles)
          : nil
        historyExplanation = explanation; historyStatus = explanation == nil ? .failed : .unavailable
        // The transcript already has a repair action; do not also show a transport alert.
        if let refusal, refusal.requiresRepairing || transcript.isEmpty { report(error, action: "session.snapshot") }
      }
    }
  }

  // MARK: - Older pages
  private func cancelHistoryCheck() {
    historyCheck?.cancel()
    historyCheck = nil
  }
  private nonisolated static func hasEarlierMessages(
    wire: any SessionReadTransport, sessionID: String, before: JSONValue
  ) async throws -> Bool {
    var cursor = before
    var seen: Set<JSONValue> = [before]
    for _ in 0..<EarlierHistory.maximumAutomaticPages {
      try Task.checkCancellation()
      let payload = try await wire.request(ProtocolV1.Method.sessionHistoryDeep,
        payload: SessionHistory.request(sessionID: sessionID, before: cursor, maxBytes: SessionHistory.checkBytes))
      let page = SessionHistory.page(from: payload)
      if !page.items.isEmpty { return true }
      guard let next = page.nextBefore, next != .null, next != .int(0), seen.insert(next).inserted else { return false }
      cursor = next
    }
    return true
  }
  // A complete follow window may still have older durable messages. Check it without moving the pager.
  private func checkHistoryIfNeeded() {
    guard historyCheck == nil, link.isLive, let sessionID = selectedSessionID,
          sessionID == historySessionID, pager.needsCheck, let cursor = pager.oldestCursor else { return }
    let generation = followGeneration
    let wire = readWire
    historyCheck = Task { [weak self] in
      let available: Bool?
      do {
        available = try await SessionStore.hasEarlierMessages(wire: wire, sessionID: sessionID, before: cursor)
      } catch {
        available = SessionHistory.isUnsupported(error) ? false : nil
      }
      guard !Task.isCancelled, let self, self.followGeneration == generation, self.link.isLive,
            self.selectedSessionID == sessionID, self.historySessionID == sessionID,
            self.pager.needsCheck, self.pager.oldestCursor == cursor else { return }
      self.historyCheck = nil
      self.pager = HistoryPager(oldestCursor: cursor, hasMore: available != false, method: .deep)
      if available == nil { self.olderHistoryNote = SessionStore.olderHistoryFailedNote }
    }
  }
  public var canLoadOlderHistory: Bool { pager.hasMore && !pager.unsupported }
  public private(set) var loadingOlderHistory = false
  public private(set) var loadingEntireHistory = false
  public func loadEntireHistory(maxPages: Int = 400) async {
    guard let sessionID = selectedSessionID else { return }
    await historyCheck?.value
    guard link.isLive, sessionID == selectedSessionID, canLoadOlderHistory, !loadingEntireHistory else { return }
    loadingEntireHistory = true
    defer { loadingEntireHistory = false }
    var pages = 0
    // CE-16: do not exit early when an intermediate page had 0 rendered rows but advanced oldestCursor.
    while pages < maxPages, canLoadOlderHistory, selectedSessionID == sessionID {
      let beforeCount = transcript.count
      let beforeCursor = pager.oldestCursor
      await loadOlderHistory()
      pages += 1
      if transcript.count == beforeCount && pager.oldestCursor == beforeCursor { break }
    }
    let more = canLoadOlderHistory ? "yes" : "no"
    log.write("SYNC", "history walk: \(pages) page(s), \(transcript.count) row(s), more=\(more)")
  }
  public func loadOlderHistory() async {
    guard link.isLive, let sessionID = selectedSessionID else { return }
    guard !loadingOlderHistory else { return }
    let generation = followGeneration
    loadingOlderHistory = true
    defer { if generation == followGeneration { loadingOlderHistory = false } }
    let viaRelay = await readWire.viaRelay
    let pageBytes = viaRelay ? SessionHistory.relayPageBytes : SessionHistory.historyPageBytes
    guard sessionID == selectedSessionID, generation == followGeneration, link.isLive else { return }
    guard var cursor = pager.beginNextPage() else { return }
    historySessionID = sessionID
    let started = Date()
    while true {
      let method = pager.method
      do {
        let payload = try await readWire.request(
          method.method, payload: SessionHistory.request(sessionID: sessionID, before: cursor, maxBytes: pageBytes)
        )
        let renderStarted = Date()
        let page = await Self.historyPageOffMainActor(payload)
        let renderMilliseconds = Date().timeIntervalSince(renderStarted) * 1000
        guard generation == followGeneration, sessionID == selectedSessionID, historySessionID == sessionID else {
          log.write("SYNC", "history page finished for a session that is no longer open; dropped")
          return
        }
        let older = pager.accept(page)
        threads.merge(page.threads)
        restoreRosterThreads()
        if !older.isEmpty {
          landStreamBuffer(reason: "history")
          let anchor = transcript.first?.id
          #if DEBUG
          let prependSignpost = SessionSignpost.begin(
            "history-prepend", "rows=\(older.count) before=\(transcript.count)")
          #endif
          transcript.insert(contentsOf: older, at: 0)
          #if DEBUG
          SessionSignpost.end("history-prepend", prependSignpost, "rows=\(older.count)")
          #endif
          recomputeTranscriptUsage()
          rebaseTurnCursor()
          historyAnchor = anchor
          historyPrepend += 1
          persistCache(
            sessionID: sessionID, lastSeq: lastAlignedSeq, marker: heldBaseline?.marker)
        }
        olderHistoryNote = nil
        if !page.unknownTypes.isEmpty {
          log.write("SYNC", "history carried event types this client does not render: \(page.unknownTypes.joined(separator: ","))")
        }
        log.write("SYNC", String(format: "history(%@) -> %d older row(s), %d total, hasMore=%@ in %.0fms (render %.0fms)",
          method.method, older.count, transcript.count, page.hasMore ? "yes" : "no",
          Date().timeIntervalSince(started) * 1000, renderMilliseconds))
        return
      } catch {
        guard generation == followGeneration, sessionID == selectedSessionID, historySessionID == sessionID else { return }
        let code = (error as? BridgeRequestFailure)?.bridgeFailure?.code
        let unsupported = SessionHistory.isUnsupported(error)
        pager.fail(unsupported: unsupported)
        if unsupported, method == .deep {
          legacyHistorySessions.insert(sessionID)
          let detail = code == ProtocolV1.Code.unknownMethod ? "unknown-method" : "unavailable (\(code ?? "unknown"))"
          log.write("WARN", "session.history.deep -> \(detail); this host serves older history through session.history")
          guard let again = pager.beginNextPage() else { return }
          cursor = again
          continue
        }
        if unsupported {
          olderHistoryNote = Self.olderHistoryUnavailableNote
          let detail = code == ProtocolV1.Code.unknownMethod ? "unknown-method" : "unavailable (\(code ?? "unknown"))"
          log.write("WARN", "session.history -> \(detail); older pages are off for this host")
        } else {
          olderHistoryNote = Self.olderHistoryFailedNote
          log.write("WARN", "\(method.method) failed: \(error.localizedDescription)")
        }
        return
      }
    }
  }
  nonisolated static func historyPageOffMainActor(_ payload: JSONValue) async -> SessionHistory.Page {
    await offMainActor { SessionHistory.page(from: payload) }
  }
  nonisolated static func renderOffMainActor(
    _ payload: JSONValue,
    carriedCalls: Set<String> = []
  ) async -> SnapshotRenderer.Result {
    await offMainActor { SnapshotRenderer.render(payload, carriedCalls: carriedCalls) }
  }
  nonisolated static func offMainActor<T: Sendable>(_ work: @escaping @Sendable () -> T) async -> T {
    await Task.detached(priority: .userInitiated, operation: work).value
  }

  // MARK: - Turn progress watchdog
  private var turnIsOpen: Bool {
    guard let sessionID = selectedSessionID else { return false }
    if turnRunning { return true }
    return sessions.first { $0.id == sessionID }?.agentRunning == true
  }
  private var turnWaitsOnOperator: Bool {
    guard let sessionID = selectedSessionID else { return false }
    if questions.contains(where: { $0.sessionID == sessionID }) { return true }
    return pendingApprovals.contains { $0.prompt.sessionID == sessionID }
  }
  private func syncTurnWatch() {
    let open = turnIsOpen
    if open {
      if turnActivity.openedAt == nil { turnActivity.openTurn(at: now()) }
    } else if turnActivity.openedAt != nil {
      turnActivity.closeTurn()
      dropTurnStall("no turn is running")
    }
    guard open, link.isLive else { disarmTurnWatch(); return }
    guard !turnWatchArmed else { return }
    turnWatchArmed = true
    scheduleTurnWatchTick()
  }
  private func disarmTurnWatch() {
    guard turnWatchArmed else { return }
    turnWatchArmed = false
    turnWatchTicker.cancel()
  }
  private func scheduleTurnWatchTick() {
    turnWatchTicker.schedule(after: TurnWatch.seconds(TurnWatch.tickInterval)) { [weak self] in
      self?.turnWatchTick()
    }
  }
  private func turnWatchTick() {
    turnWatchArmed = false
    syncTurnWatch()
    evaluateTurnWatch()
  }
  private func evaluateTurnWatch() {
    guard let sessionID = selectedSessionID else { return }
    let facts = TurnWatch.Facts(
      linkLive: link.isLive,
      turnOpen: turnIsOpen,
      realigning: aligning,
      phase: turnWaitsOnOperator ? .waitingOnOperator : turnActivity.phase(),
      silence: turnActivity.silence(at: now()),
      acknowledged: turnActivity.acknowledged,
      interval: turnWatchInterval)
    switch TurnWatch.verdict(facts) {
    case .stalled(let stall):
      if let shown = turnStall, TurnWatchText.clock(shown.silence) == TurnWatchText.clock(stall.silence) { return }
      let raised = turnStall == nil
      turnStall = stall
      if raised {
        log.write("WATCH", "turn silence on " + String(sessionID.suffix(8)) + ": " + TurnWatch.diagnostic(stall)
          + "; the page offers interrupt or reconnect, nothing is cancelled here")
      }
    case .quiet: dropTurnStall("inside the window")
    case .notApplicable(let reason): dropTurnStall(reason.rawValue)
    }
  }
  private func dropTurnStall(_ reason: String) {
    guard let stall = turnStall else { return }
    turnStall = nil
    log.write("WATCH", "turn silence ended after " + String(format: "%.1fs", TurnWatch.seconds(stall.silence))
      + " (" + reason + ")")
  }
  private func noteTurnWatchActivity(_ delta: SessionDelta) {
    guard foldingResidentID == nil else { return }
    if !turnWatchArmed { syncTurnWatch() }
    let moment = now()
    switch delta {
    case .turnEnd: return
    case .toolCall(let callID, let name, _):
      turnActivity.noteDelta(at: moment)
      turnActivity.noteToolCall(id: callID, name: name)
    case .toolResult(let callID, _, _, _):
      turnActivity.noteDelta(at: moment)
      turnActivity.noteToolResult(id: callID)
    default: turnActivity.noteDelta(at: moment)
    }
    dropTurnStall("activity")
  }
  private func noteTurnEnd(nextTurnQueued: Bool) {
    guard foldingResidentID == nil else { return }
    if nextTurnQueued {
      turnActivity.openTurn(at: now())
    } else { turnActivity.closeTurn(); dropTurnStall("the turn ended") }
    syncTurnWatch()
  }
  public func acknowledgeTurnSilence() {
    turnActivity.acknowledge()
    dropTurnStall("acknowledged")
    log.write("WATCH", "turn silence acknowledged; no card until this session says something")
  }
  #if DEBUG
  public func seedTurnWatchIntervalForAutomation(seconds: Double) {
    guard seconds > 0 else { return }
    turnWatchInterval = .seconds(seconds)
    log.write("AUTO", "turn watchdog window at " + String(format: "%.1fs", seconds) + " for this run")
  }
  #endif

  // MARK: - Errors
  private func report(_ error: any Error, action: String) {
    if let failure = error as? BridgeRequestFailure, let bridge = failure.bridgeFailure {
      if bridge.requiresRepairing {
        paired = false; credential = .absent
        log.write("AUTH", "\(action) refused with \(bridge.code); this device must pair again")
      }
      report("\(bridge.code) — \(bridge.message)", action: action)
    } else { report(error.localizedDescription, action: action) }
  }
  private func report(_ text: String, action: String) {
    errorMessage = "\(action): \(text)"
    log.write("ERROR", "\(action) failed (\(text.utf8.count) bytes)")
  }
  public var trafficSummary: String { log.trafficSummary }
}

// MARK: - What the transcript area draws when it holds no rows
public enum TranscriptRender {
  public enum Empty: Sendable, Equatable {
    case loading, nothingYet, emptyByDesign
    case unreadable(String)
    case didNotArrive
  }
  public enum Body: Sendable, Equatable {
    case rows
    case empty(Empty)
  }
  public static func body(
    rowCount: Int,
    status: SessionStore.HistoryStatus,
    explanation: String?,
    emptyByDesign: Bool
  ) -> Body {
    rowCount > 0
      ? .rows
      : .empty(empty(status: status, explanation: explanation, emptyByDesign: emptyByDesign))
  }
  public static func empty(
    status: SessionStore.HistoryStatus,
    explanation: String?,
    emptyByDesign: Bool
  ) -> Empty {
    switch status {
    case .loading: return .loading
    case .ready: return emptyByDesign ? .emptyByDesign : .nothingYet
    case .unavailable: return explanation.map { .unreadable($0) } ?? .didNotArrive
    case .failed: return .didNotArrive
    }
  }
  public struct GapText: Sendable, Equatable {
    public let title: String
    public let detail: String
    public let action: String?
  }
  public static func gap(_ gap: SessionStore.TranscriptGap) -> GapText {
    switch gap {
    case .answerDidNotArrive:
      return GapText(
        title: "The rest of this session did not arrive",
        detail: "The rows stop where the last answer landed. Ask again to see what came after them.",
        action: "Try again")
    case .hostWindowMovedPastRows:
      return GapText(
        title: "Part of this session is missing",
        detail: "What happened in that stretch never reached this phone, and the host does not send it again.",
        action: nil)
    }
  }
}

public enum CredentialState: Sendable, Equatable {
  case unknown, present, absent
}

public protocol DeviceCredentialVault: Sendable {
  func loadDeviceToken() throws -> String?
  func loadDeviceID() throws -> String?
  func saveDeviceToken(_ token: String, deviceID: String) throws
  func forgetDeviceCredentials() throws
}

extension SecretStore: DeviceCredentialVault {
  public func loadDeviceToken() throws -> String? { try loadString(account: SecretStore.deviceTokenAccount) }
  public func loadDeviceID() throws -> String? { try loadString(account: SecretStore.deviceIDAccount) }
  public func saveDeviceToken(_ token: String, deviceID: String) throws {
    try save(token, account: SecretStore.deviceTokenAccount)
    try save(deviceID, account: SecretStore.deviceIDAccount)
  }
  public func forgetDeviceCredentials() throws {
    func attempt(_ work: () throws -> Void) -> (any Error)? {
      do {
        try work()
        return nil
      } catch { return error }
    }
    let token = attempt { try delete(account: SecretStore.deviceTokenAccount) }
    let id = attempt { try delete(account: SecretStore.deviceIDAccount) }
    if let failure = token ?? id { throw failure }
  }
}

private extension SessionDelta {
  var isBufferedText: Bool {
    switch self {
    case .text, .reasoning: return true
    default: return false
    }
  }
}

private extension Array {
  func chunked(into size: Int) -> [[Element]] {
    guard size > 0, count > size else { return isEmpty ? [] : [self] }
    return stride(from: 0, to: count, by: size).map { Array(self[$0..<Swift.min($0 + size, count)]) }
  }
}
