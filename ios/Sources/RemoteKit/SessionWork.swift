import Foundation

public struct PlanStep: Equatable, Sendable {
  public let title: String
  public let status: String
}

public struct SessionFile: Identifiable, Sendable, Equatable {
  public let id: String
  public let path: String
  public let image: Bool
  public let attachment: MessageAttachment?
  public var name: String { String(path.split(separator: "/").last ?? "") }
  public var fileType: String { (name as NSString).pathExtension.uppercased() }
  public func matches(_ query: String) -> Bool {
    let filter = query.trimmingCharacters(in: .whitespacesAndNewlines)
    return filter.isEmpty || path.localizedCaseInsensitiveContains(filter) || fileType.localizedCaseInsensitiveContains(filter)
  }
}

public struct SessionWork: Sendable {
  public let files: [SessionFile]
  public let changes: [String: [DiffHunk]]
  public let steps: [PlanStep]

  public init(rows: [TranscriptItem], root: String?) {
    steps = Self.currentPlan(rows)
    var files: [SessionFile] = []
    var indices: [String: Int] = [:]
    var changes: [String: [DiffHunk]] = [:]
    func store(_ file: SessionFile) {
      if let index = indices[file.id] {
        if file.image { files[index] = file }
      } else {
        indices[file.id] = files.count
        files.append(file)
      }
    }
    @discardableResult func filePath(_ raw: String, image: Bool = false) -> String {
      var path = raw
      if !WorkspacePath.isAbsolute(path), let root, WorkspacePath.isAbsolute(root) {
        let name = path.hasPrefix("./") ? String(path.dropFirst(2)) : path
        path = root + (root.hasSuffix("/") || root.hasSuffix("\\") ? "" : "/") + name
      }
      if path.dropFirst().first == ":" || path.hasPrefix("\\\\") { path = WorkspacePath.normalized(path) }
      store(SessionFile(id: "path/" + path, path: path, image: image, attachment: nil))
      return path
    }
    for row in rows {
      for attachment in row.attachmentList {
        let name = attachment.name ?? ""
        let id = attachment.id.isEmpty ? row.id.uuidString + "/" + name : attachment.id
        store(SessionFile(id: "attachment/" + id, path: name, image: attachment.mediaType.hasPrefix("image/"), attachment: attachment))
      }
      guard let card = row.card, !row.isError, card.status == .ok else { continue }
      if let path = card.filePath, !path.isEmpty { filePath(path) }
      for block in card.blocks {
        switch block {
        case .diff(let hunks):
          for hunk in hunks where !hunk.path.isEmpty && hunk.oldText != hunk.newText {
            changes[filePath(hunk.path), default: []].append(hunk)
          }
        case .image(let image) where !image.path.isEmpty: filePath(image.path, image: true)
        default: break
        }
      }
    }
    self.files = files
    self.changes = changes
  }

  // A write replaces, rather than amends, the current turn’s checklist.
  private static func currentPlan(_ rows: [TranscriptItem]) -> [PlanStep] {
    var turn: Int?
    for row in rows.reversed() where row.delivery == nil {
      if turn == nil { turn = row.turn }
      if row.turn != nil && row.turn != turn { break }
      if row.kind == .user && row.author == .person { break }
      guard let card = row.card, card.kind == .todos, card.status == .ok, !row.isError,
            let todos = ToolCallInput(name: card.name, arguments: row.text).args?["todos"]?.arrayValue else { continue }
      return todos.compactMap { todo in
        guard let text = todo["content"]?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return nil }
        return PlanStep(title: text, status: todo["status"]?.stringValue ?? "pending")
      }
    }
    return []
  }
}

public struct TranscriptActivityRun: Sendable, Identifiable {
  public let id: String
  public let members: [TranscriptItem]
  public let liveIDs: Set<UUID>
  /// The run sits in the unfinished tail of a running turn. It stays open between deltas even
  /// when no member is momentarily streaming or waiting on a tool, so the group does not
  /// collapse and re-expand while a turn is still going.
  public let tailActive: Bool
  public var isRunning: Bool { tailActive || members.contains { liveIDs.contains($0.id) } }

  // A thought can gain a call ID, and a later snapshot can replace its local row ID.
  public func isExpanded(in choices: [String: Bool]) -> Bool {
    choices[id] ?? members.first.flatMap { choices[$0.id.uuidString] } ?? isRunning
  }

  public func setExpanded(_ expanded: Bool, in choices: inout [String: Bool]) {
    if let head = members.first { choices[head.id.uuidString] = expanded }
    choices[id] = expanded
  }
}

/// Keep row identities for turn jumps, history restoration and tail following, even when the target is folded.
public struct ActivityLayout: Sendable {
  public let visible: [TranscriptItem]
  public let runs: [UUID: TranscriptActivityRun]
  public let anchors: [UUID: UUID]
  public let liveIDs: Set<UUID>

  public init(
    rows: [TranscriptItem], boundaries: Set<UUID>, context: HostContextDisplay,
    turnActive: Bool = false, questionCalls: Set<String> = []
  ) {
    // Assistant prose is always chat content. Only live process rows in the current unfinished phase animate.
    var live = Set<UUID>()
    var tailPhaseIDs = Set<UUID>()
    var tail = turnActive
    var lastTurn: Int?
    for row in rows.reversed() where row.delivery == nil {
      if (lastTurn != nil && row.turn != nil && lastTurn != row.turn) || (row.kind == .user && row.author == .person) {
        tail = false
      }
      lastTurn = row.turn ?? lastTurn
      if tail {
        tailPhaseIDs.insert(row.id)
        if row.streaming || row.card?.status == .running { live.insert(row.id) }
      }
      if row.kind == .assistant { tail = false }
    }
    var visible: [TranscriptItem] = []
    var runs: [UUID: TranscriptActivityRun] = [:]
    var anchors: [UUID: UUID] = [:]
    var current: [TranscriptItem] = []
    var groupTurn: Int?
    func flush() {
      guard let head = current.first else { return }
      visible.append(head)
      let call = current.first { !$0.callID.isEmpty }?.callID
      runs[head.id] = TranscriptActivityRun(
        id: call.map { "call/" + $0 } ?? head.id.uuidString,
        members: current, liveIDs: live,
        tailActive: current.contains { tailPhaseIDs.contains($0.id) })
      for member in current.dropFirst() { anchors[member.id] = head.id }
      current.removeAll(keepingCapacity: true)
      groupTurn = nil
    }
    for var row in rows {
      if row.streaming && !live.contains(row.id) { row.streaming = false }
      let injected = row.card == nil && row.task == nil && row.jobNotice == nil && InjectedContext.isInjected(row.text, sourceKind: row.sourceKind)
      if injected && !context.drawsSurface && !boundaries.contains(row.id) { continue }
      let machine = row.kind == .user && (row.author == .host || row.author == .tool)
      let process = row.card != nil || row.kind == .reasoning || row.kind == .toolCall || row.kind == .toolResult
        || machine || injected
      let pendingQuestion = row.card?.kind == .question && (questionCalls.contains(row.callID)
        || (row.card?.status == .running && !questionCalls.isEmpty))
      if !process || boundaries.contains(row.id) || row.task != nil || row.jobNotice != nil || row.delivery != nil
          || !row.attachmentList.isEmpty || OffloadedImages.mentionsImage(row.text)
          || row.card?.name == "ui.present" || pendingQuestion {
        flush()
        visible.append(row)
        continue
      }
      if let previous = groupTurn, let turn = row.turn, turn != previous { flush() }
      groupTurn = row.turn ?? groupTurn
      current.append(row)
    }
    flush()
    self.visible = visible
    self.runs = runs
    self.anchors = anchors
    self.liveIDs = live
  }

  public func activity(matching key: String) -> TranscriptActivityRun? {
    if let id = UUID(uuidString: key) { return runs[anchors[id] ?? id] }
    return runs.values.first { $0.id == key }
  }
}

public struct ReviewLine: Sendable, Equatable {
  public enum Kind: Sendable { case context, added, removed }
  public let kind: Kind
  public let number: Int
  public let text: String
}

public struct ReviewDiff: Sendable, Identifiable {
  public let id: String
  public let parts: [[ReviewLine]]
  public let added: Int
  public let removed: Int
  public init(path: String, hunks: [DiffHunk]) {
    id = path
    parts = hunks.map(Self.lines)
    added = parts.reduce(0) { $0 + $1.count { $0.kind == .added } }
    removed = parts.reduce(0) { $0 + $1.count { $0.kind == .removed } }
  }

  private static func lines(_ hunk: DiffHunk) -> [ReviewLine] {
    func split(_ text: String?) -> [String] {
      guard var text, !text.isEmpty else { return [] }
      text = text.replacingOccurrences(of: "\r\n", with: "\n")
      if text.hasSuffix("\n") { text.removeLast() }
      return text.isEmpty ? [] : text.components(separatedBy: "\n")
    }
    let old = split(hunk.oldText), new = split(hunk.newText)
    var prefix = 0, suffix = 0
    while prefix < min(old.count, new.count), old[prefix] == new[prefix] { prefix += 1 }
    while suffix < min(old.count, new.count) - prefix, old[old.count - 1 - suffix] == new[new.count - 1 - suffix] { suffix += 1 }
    let a = old.count - prefix - suffix, b = new.count - prefix - suffix
    var result: [ReviewLine] = []
    for i in 0..<prefix { result.append(ReviewLine(kind: .context, number: i + 1, text: old[i])) }
    // Same bounded LCS and deletion-first tie break as the Android code viewer.
    let bounded = a > 0 && b > 0 && a <= 1_500_000 / b
    var lengths = [Int](repeating: 0, count: bounded ? (a + 1) * (b + 1) : 0)
    if bounded {
      for i in (0..<a).reversed() {
        for j in (0..<b).reversed() {
          let cell = i * (b + 1) + j
          lengths[cell] = old[prefix + i] == new[prefix + j] ? 1 + lengths[cell + b + 2]
            : max(lengths[cell + b + 1], lengths[cell + 1])
        }
      }
    }
    var i = 0, j = 0
    while i < a || j < b {
      let cell = i * (b + 1) + j
      if bounded && i < a && j < b && old[prefix + i] == new[prefix + j] {
        result.append(ReviewLine(kind: .context, number: prefix + j + 1, text: new[prefix + j]))
        i += 1; j += 1
      } else if j == b || (i < a && (!bounded || lengths[cell + b + 1] >= lengths[cell + 1])) {
        result.append(ReviewLine(kind: .removed, number: prefix + i + 1, text: old[prefix + i]))
        i += 1
      } else {
        result.append(ReviewLine(kind: .added, number: prefix + j + 1, text: new[prefix + j]))
        j += 1
      }
    }
    for index in (new.count - suffix)..<new.count {
      result.append(ReviewLine(kind: .context, number: index + 1, text: new[index]))
    }
    return result
  }
}
