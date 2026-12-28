import Foundation

// Snapshot-side reconciliation for user rows: file parts and persistent message ids.
public enum SnapshotUserMessageReconcile {
  public static func entries(in payload: JSONValue) -> [JSONValue] {
    payload.array("turns").flatMap { $0.array("entries") }
  }

  public static func messageIDs(in payload: JSONValue) -> Set<String> {
    var ids = Set<String>()
    for entry in entries(in: payload) where entry.string("type") == "user/message" {
      if let id = (entry["data"] ?? .null).nonEmpty("id") { ids.insert(id) }
    }
    return ids
  }

  public static func requestIDs(in payload: JSONValue) -> Set<String> {
    var ids = Set<String>()
    for entry in entries(in: payload) where entry.string("type") == "user/message" {
      let data = entry["data"] ?? .null
      if let rpcId = data["source"]?.nonEmpty("rpcId") { ids.insert(rpcId) }
    }
    return ids
  }
  private static func textBlocks(_ content: [JSONValue]) -> String {
    content.filter { $0.string("type") == "text" }.compactMap { $0.string("text") }.joined(separator: "\n")
  }

  private static func fileBlocks(_ content: [JSONValue]) -> [MessageAttachment] {
    content.compactMap { block in
      guard block.string("type") == "file",
            let attachment = block["attachment"],
            let id = attachment.nonEmpty("attachmentId") else { return nil }
      return MessageAttachment(
        attachmentID: id, mediaType: "application/octet-stream", name: attachment.string("name"))
    }
  }

  private static func mergedAttachments(
    _ existing: [MessageAttachment]?, adding files: [MessageAttachment]
  ) -> [MessageAttachment] {
    var result = existing ?? []
    for file in files {
      let duplicate = !file.attachmentID.isEmpty && result.contains { $0.attachmentID == file.attachmentID }
      if !duplicate { result.append(file) }
    }
    return result
  }

  // SnapshotRenderer drops text-less file-only user entries and omits file parts; restore them here.
  public static func augmentWithFiles(
    _ rows: [TranscriptItem], snapshot: JSONValue
  ) -> [TranscriptItem] {
    var filesBySeq: [Int: [MessageAttachment]] = [:]
    var infoBySeq: [Int: (text: String, time: Double?, fromPerson: Bool?, sourceKind: String?, turn: Int?)] = [:]
    for entry in entries(in: snapshot) where entry.string("type") == "user/message" {
      guard let seq = entry.int("seq") else { continue }
      let data = entry["data"] ?? .null
      let content = data.array("content")
      let files = fileBlocks(content)
      guard !files.isEmpty else { continue }
      filesBySeq[seq, default: []].append(contentsOf: files)
      if infoBySeq[seq] == nil {
        let actor = MessageActor.from(entry: entry, data: data)
        let sourceKind = actor?.sourceKind ?? data["source"]?.string("kind")
        infoBySeq[seq] = (
          text: textBlocks(content), time: entry.double("time"),
          fromPerson: actor.map { $0.kind == .human } ?? (sourceKind == "user"),
          sourceKind: sourceKind, turn: data.int("turn"))
      }
    }
    guard !filesBySeq.isEmpty else { return rows }
    var result = rows
    var presentSeqs = Set<Int>()
    for index in result.indices {
      guard result[index].kind == .user, let seq = result[index].seq,
            let files = filesBySeq[seq] else { continue }
      presentSeqs.insert(seq)
      result[index].attachments = mergedAttachments(result[index].attachments, adding: files)
    }
    let missing = filesBySeq.keys.filter { !presentSeqs.contains($0) }.sorted()
    for seq in missing {
      guard let info = infoBySeq[seq] else { continue }
      let item = TranscriptItem(
        kind: .user, text: info.text, attachments: filesBySeq[seq], time: info.time,
        fromPerson: info.fromPerson, turn: info.turn, sourceKind: info.sourceKind, seq: seq)
      if let insertAt = result.firstIndex(where: { ($0.seq ?? Int.max) > seq }) {
        result.insert(item, at: insertAt)
      } else {
        result.append(item)
      }
    }
    return result
  }

  // One user/message entry produces at most one user row; multi-row assistant entries are left intact.
  public static func dedupeUserRows(_ rows: [TranscriptItem]) -> [TranscriptItem] {
    var seenSeqs = Set<Int>()
    var seenIDs = Set<UUID>()
    var result: [TranscriptItem] = []
    for row in rows {
      guard seenIDs.insert(row.id).inserted else { continue }
      if row.kind == .user, let seq = row.seq, !seenSeqs.insert(seq).inserted { continue }
      result.append(row)
    }
    return result
  }

  // Keeps local rows that were accepted/echoed after the baseline watermark or still await a user/message echo.
  public static func mergingBaseline(
    baseline: [TranscriptItem], localRows: [TranscriptItem], preservedLocalIDs: Set<UUID>
  ) -> [TranscriptItem] {
    var rows = dedupeUserRows(baseline)
    let existingIDs = Set(rows.map(\.id))
    let existingUserSeqs = Set(rows.filter { $0.kind == .user }.compactMap(\.seq))
    for local in localRows where preservedLocalIDs.contains(local.id) {
      if existingIDs.contains(local.id) { continue }
      if local.kind == .user, let seq = local.seq, existingUserSeqs.contains(seq) { continue }
      rows.append(local)
    }
    return rows
  }
}
