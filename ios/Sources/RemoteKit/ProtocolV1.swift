import Foundation

public enum ProtocolV1 {
  public static let proto = 1
  public static let minor = 1
  public static let clientName = "ios/0.1"
  public static let clientCapability = "session.stream.v1"
  public static let snapshotTrimCapability = "session.snapshot.trim.v1"
  public static let snapshotPageCapability = "session.snapshot.page.v1"
  public static let questionCapability = "questions.v1"
  public static let questionListCapability = "questions.list.v1"
  public static let boardCapability = "board.v1"
  public static let subagentThreadCapability = "subagent.thread.v1"
  public static let jobsCapability = "jobs.v1"
  public static let deltaCapability = "delta.v1"
  public static let deepHistoryCapability = "session.deep-history.v1"
  public static let attachmentPathCapability = "session.attachment.path.v1"
  public static let agentsCapability = "agents.v1"
  public static let approvalsCapability = "approvals.v1"
  public static let frameDeflateCapability = "frame.deflate.v1"
  public static let framePacketCapability = "frame.packet.v1"
  public static let relayScheduleCapability = "relay.schedule.v1"
  public static let snapshotSinceCapability = "session.snapshot.since.v1"
  public static let forkCapability = "session.fork.v1"
  public static let commandsCapability = "commands.v1"
  public static let workspaceCapability = "workspace.v1"
  public static let sessionAdminCapability = "session.admin.v1"
  public static let squadsCapability = "squads.v1"
  public static let pushCapability = "push.v1"
  public static let usageCapability = "usage.v1"
  public static let usageStatsCapability = "usage.stats.v1"
  public static let uiCapability = "ui.v1"
  public static let uiListCapability = "ui.list.v1"
  public static let approvalsQueryCapability = "approvals.query.v1"
  public static let pushPrefsCapability = "push.prefs.v1"
  public static let pushFCMCapability = "push.fcm.v1"
  public static let hostOpsCapability = "host.ops.v1"
  public static let jobsOutputCapability = "jobs.output.v1"
  public static let jobsKillCapability = "jobs.kill.v1"
  public static let scheduleCapability = "schedule.v1"
  public static let queueCapability = "queue.v1"
  public static let queueEditCapability = "queue.edit.v1"
  public static let searchCapability = "search.v1"
  public static let fileReferencesCapability = "session.file-references.v1"
  public static let promptFileCapability = "prompt.file.v1"
  public static let filesReadCapability = "files.read.v1"
  public static let diagnosticsCapability = "diagnostics.v1"
  public static let terminalCapability = "terminal.v1"
  public static let secureSessionCapability = "secure.session.v1"
  public static let transportRendezvousCapability = "transport.rendezvous.v1"
  public static let transportRoutesCapability = "transport.routes.v1"
  public static let directQUICCapability = "transport.direct-quic.v1"
  public static let autoDirectCapability = "transport.auto-direct.v1"
  public static let webRtcCapability = "transport.webrtc.v1"
  public static let clientCapabilities = [
    clientCapability, snapshotTrimCapability, snapshotPageCapability, questionCapability,
    boardCapability, subagentThreadCapability, jobsCapability, deltaCapability,
    deepHistoryCapability, agentsCapability, approvalsCapability, frameDeflateCapability,
    snapshotSinceCapability, forkCapability, commandsCapability, questionListCapability,
    workspaceCapability, sessionAdminCapability, squadsCapability, pushCapability,
    usageCapability, usageStatsCapability, uiCapability, uiListCapability,
    approvalsQueryCapability, pushPrefsCapability, pushFCMCapability, hostOpsCapability,
    jobsOutputCapability, jobsKillCapability, scheduleCapability, queueCapability,
    queueEditCapability, searchCapability, fileReferencesCapability, promptFileCapability,
    filesReadCapability, diagnosticsCapability, terminalCapability,
  ]
  public static var helloPayload: JSONValue {
    helloPayload(capabilities: clientCapabilities)
  }
  public static func helloPayload(capabilities: [String]) -> JSONValue {
    .object([
      "proto": .int(proto),
      "minor": .int(minor),
      "client": .string(clientName),
      "cap": .array(capabilities.map { .string($0) }),
    ])
  }
  public static let wsPath = "/ios/v1"
  public static let pairTokenPath = "/remote-bridge/pair/token"
  public static let maxFrameBytes = 10 * 1024 * 1024
  public enum Method {
    public static let hello = "hello"
    public static let transportRendezvous = "transport.rendezvous.v1"
    public static let transportRoutes = "transport.routes.v1"
    public static let transportBond = "transport.bond.v1"
    public static let transportWebRtc = "transport.webrtc.v1"
    public static let sessionList = "session.list"
    public static let sessionTitles = "session.titles"
    public static let sessionSnapshot = "session.snapshot"
    public static let sessionHistory = "session.history"
    public static let sessionHistoryDeep = "session.history.deep"
    public static let sessionPrompt = "session.prompt"
    public static let sessionInterrupt = "session.interrupt"
    public static let sessionPermissions = "session.permissions"
    public static let sessionSetPermission = "session.setPermission"
    public static let sessionModels = "session.models"
    public static let sessionSetModel = "session.setModel"
    public static let sessionAttachment = "session.attachment"
    public static let sessionAttachmentPath = "session.attachment.path"
    public static let sessionRename = "session.rename"
    public static let sessionPin = "session.pin"
    public static let sessionUnpin = "session.unpin"
    public static let sessionArchive = "session.archive"
    public static let sessionUnarchive = "session.unarchive"
    public static let workspaceList = "workspace.list"
    public static let presetsList = "presets.list"
    public static let sessionCreate = "session.create"
    public static let sessionFork = "session.fork"
    public static let pairBegin = "pair.begin"
    public static let pairFinish = "pair.finish"
    public static let approvalResolve = "approval.resolve"
    public static let questionAnswer = "question.answer"
    public static let questionList = "question.list"
    public static let boardSnapshot = "board.snapshot"
    public static let boardOptions = "board.options"
    public static let boardApply = "board.apply"
    public static let jobsList = "jobs.list"
    public static let sessionCommands = "session.commands"
    public static let sessionCommand = "session.command"
    public static let squadsState = "squads.state"
    public static let squadsList = "squads.list"
    public static let squadsRuns = "squads.runs"
    public static let squadsRunMember = "squads.runMember"
    public static let squadsRunSquad = "squads.runSquad"
    public static let pushRegister = "push.register"
    public static let usageSession = "usage.session"
    public static let usageBalance = "usage.balance"
    public static let usageStats = "usage.stats"
    public static let uiEvent = "ui.event"
    public static let uiList = "ui.list"
    public static let approvalList = "approval.list"
    public static let pushPrefs = "push.prefs"
    public static let hostReadiness = "host.readiness"
    public static let devicesList = "devices.list"
    public static let devicesRevoke = "devices.revoke"
    public static let jobsOutput = "jobs.output"
    public static let jobsKill = "jobs.kill"
    public static let scheduleDeliveryLimits = "schedule.deliveryLimits"
    public static let scheduleCatalog = "schedule.catalog"
    public static let scheduleCreate = "schedule.create"
    public static let scheduleList = "schedule.list"
    public static let scheduleView = "schedule.view"
    public static let scheduleHistory = "schedule.history"
    public static let scheduleRun = "schedule.run"
    public static let scheduleDeleteInactive = "schedule.deleteInactive"
    public static let scheduleEdit = "schedule.edit"
    public static let sessionQueue = "session.queue"
    public static let sessionQueueUpdate = "session.queue.update"
    public static let sessionQueueResume = "session.queue.resume"
    public static let searchGlobal = "search.global"
    public static let sessionFileReferences = "session.fileReferences"
    public static let sessionFileStage = "session.fileStage"
    public static let filesList = "files.list"
    public static let filesRead = "files.read"
    public static let filesStat = "files.stat"
    public static let filesReadBytes = "files.readBytes"
    public static let filesSearch = "files.search"
    public static let diagnosticsLink = "diagnostics.link"
    public static let pluginsList = "plugins.list"
    public static let terminalList = "terminal.list"
    public static let terminalShells = "terminal.shells"
    public static let terminalCreate = "terminal.create"
    public static let terminalAttach = "terminal.attach"
    public static let terminalInput = "terminal.input"
    public static let terminalDetach = "terminal.detach"
    public static let terminalClose = "terminal.close"
    public static let terminalRename = "terminal.rename"
    public static let terminalHandBack = "terminal.handBack"
  }
  public enum Topic {
    public static let sessionDelta = "session.delta"
    public static let approvalRequest = "approval.request"
    public static let questionRequest = "question.request"
    public static let boardChanged = "board.changed"
    public static let jobsChanged = "jobs.changed"
    public static let uiRequest = "ui.request"
    public static let scheduleChanged = "schedule.changed"
    public static let terminalFrame = "terminal.frame"
  }
  public enum DeltaKind {
    public static let text = "text"
    public static let reasoning = "reasoning"
    public static let toolCall = "tool-call"
    public static let toolResult = "tool-result"
    public static let turnEnd = "turn-end"
    public static let userMessage = "user-message"
    public static let usage = "usage"
    public static let subagent = "subagent"
  }
  public enum Code {
    public static let unpaired = "unpaired"
    public static let unknownMethod = "unknown-method"
    public static let invalidArgs = "invalid-args"
    public static let tokenInvalid = "token-invalid"
    public static let nonceInvalid = "nonce-invalid"
    public static let signatureInvalid = "signature-invalid"
    public static let approvalUnknown = "approval-unknown"
    public static let questionUnknown = "question-unknown"
    public static let questionListUnavailable = "question-list-unavailable"
    public static let snapshotUnavailable = "snapshot-unavailable"
    public static let snapshotTooLarge = "snapshot-too-large"
    public static let sessionNotFollowable = "session-not-followable"
    public static func isUnreadableHistory(_ code: String) -> Bool { code == sessionNotFollowable }
    public static let boardUnavailable = "board-unavailable"
    public static let jobsUnavailable = "jobs-unavailable"
    public static let commandsUnavailable = "commands-unavailable"
    public static let squadsUnavailable = "squads-unavailable"
    public static let squadsRunUnavailable = "squads-run-unavailable"
    public static let boardRefused = "board-refused"
    public static let uiUnknown = "ui-unknown"
    public static let uiSettled = "ui-settled"
    public static let uiListUnavailable = "ui-list-unavailable"
    public static let approvalListUnavailable = "approval-list-unavailable"
    public static let hostOpsUnavailable = "host-ops-unavailable"
    public static let scheduleUnavailable = "schedule-unavailable"
    public static let queueUnavailable = "queue-unavailable"
    public static let searchUnavailable = "search-unavailable"
    public static let fileReferencesUnavailable = "file-references-unavailable"
    public static let fileStageUnavailable = "file-stage-unavailable"
    public static let filesUnavailable = "files-unavailable"
    public static let pluginsUnavailable = "plugins-unavailable"
    public static let terminalUnavailable = "terminal-unavailable"
    public static let terminalNotAttached = "terminal-not-attached"
    public static let terminalInputOverflow = "terminal-input-overflow"
    public static let terminalAttachmentLimit = "terminal-attachment-limit"
    public static let rateLimited = "rate-limited"
    public static let internalError = "internal"
    public static let frameTooLarge = "frame-too-large"
    public static let malformed = "malformed"
    public static let directionViolation = "direction-violation"
  }
  public enum ApprovalDecision {
    public static let allowedOnce = "allowed-once"
    public static let rejected = "rejected"
  }
}

public struct BridgeFailure: Error, Sendable, Hashable, LocalizedError {
  public let code: String
  public let message: String
  public init(code: String, message: String) { self.code = code; self.message = message }
  public var errorDescription: String? { "\(code): \(message)" }
  public var requiresRepairing: Bool {
    switch code {
    case ProtocolV1.Code.unpaired, ProtocolV1.Code.tokenInvalid,
         ProtocolV1.Code.nonceInvalid, ProtocolV1.Code.signatureInvalid:
      return true
    default: return false
    }
  }
}
