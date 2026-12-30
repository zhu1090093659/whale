import Foundation

enum TranscriptBinaryCodec {
  static let magic: (UInt8, UInt8, UInt8, UInt8) = (0x57, 0x54, 0x42, 0x37) // "WTB7"
  static func encode(_ items: [TranscriptItem]) -> [UInt8] {
    var w = Writer(capacity: max(64, items.count * 128))
    w.writeByte(magic.0); w.writeByte(magic.1); w.writeByte(magic.2); w.writeByte(magic.3)
    w.writeVarint(UInt64(items.count))
    for item in items {
      writeItem(item, into: &w)
    }
    return w.bytes
  }
  static func decode(_ data: Data) -> [TranscriptItem]? {
    data.withUnsafeBytes { raw in
      let buf = raw.bindMemory(to: UInt8.self)
      return decode(buf)
    }
  }
  static func decode(bytes: UnsafeRawPointer, count: Int) -> [TranscriptItem]? {
    guard count >= 4 else { return nil }
    let typed = bytes.assumingMemoryBound(to: UInt8.self)
    return decode(UnsafeBufferPointer(start: typed, count: count))
  }
  static func decode(_ buffer: UnsafeBufferPointer<UInt8>) -> [TranscriptItem]? {
    guard let base = buffer.baseAddress, buffer.count >= 4 else { return nil }
    guard base[0] == magic.0, base[1] == magic.1, base[2] == magic.2, base[3] == magic.3 else {
      return nil
    }
    var r = Reader(base: base.advanced(by: 4), count: buffer.count - 4)
    guard let itemCount64 = r.readVarint(), itemCount64 <= 2_000_000 else { return nil }
    let itemCount = Int(itemCount64)
    guard itemCount <= r.remaining / 19 else { return nil }
    var items: [TranscriptItem] = []
    items.reserveCapacity(itemCount)
    for _ in 0..<itemCount {
      guard let item = readItem(from: &r) else { return nil }
      items.append(item)
    }
    guard r.remaining == 0 else { return nil }
    return items
  }

  // MARK: - Item
  private static func writeItem(_ item: TranscriptItem, into w: inout Writer) {
    w.writeUUID(item.id)
    w.writeByte(kindCode(item.kind))
    var flags: UInt32 = 0
    if !item.callID.isEmpty { flags |= 1 << 0 }
    if !item.toolName.isEmpty { flags |= 1 << 1 }
    if item.card != nil { flags |= 1 << 2 }
    if item.isError { flags |= 1 << 3 }
    if item.streaming { flags |= 1 << 4 }
    if item.attachments != nil { flags |= 1 << 5 }
    if item.time != nil { flags |= 1 << 6 }
    if item.totalTokens != nil { flags |= 1 << 7 }
    if item.usage != nil { flags |= 1 << 8 }
    if item.step != nil { flags |= 1 << 9 }
    if item.timing != nil { flags |= 1 << 10 }
    if let fp = item.fromPerson {
      flags |= 1 << 11
      if fp { flags |= 1 << 12 }
    }
    if item.sourceKind != nil { flags |= 1 << 13 }
    if item.seq != nil { flags |= 1 << 14 }
    if item.turn != nil { flags |= 1 << 15 }
    if item.task != nil { flags |= 1 << 16 }
    if item.jobNotice != nil { flags |= 1 << 17 }
    if let del = item.delivery {
      flags |= 1 << 18
      if del == .failed { flags |= 1 << 19 }
    }
    if item.deliveryFailure != nil { flags |= 1 << 20 }
    if item.card?.filePath != nil { flags |= 1 << 21 }
    w.writeVarint(UInt64(flags))
    w.writeString(item.text)
    if !item.callID.isEmpty { w.writeString(item.callID) }
    if !item.toolName.isEmpty { w.writeString(item.toolName) }
    if let card = item.card { writeCard(card, into: &w) }
    if let path = item.card?.filePath { w.writeString(path) }
    if let attachments = item.attachments {
      w.writeVarint(UInt64(attachments.count))
      for att in attachments {
        w.writeString(att.attachmentID)
        w.writeString(att.mediaType)
        w.writeOptionalString(att.name)
      }
    }
    if let time = item.time { w.writeDouble(time) }
    if let tt = item.totalTokens { w.writeZigZag(Int64(tt)) }
    if let u = item.usage { writeUsage(u, into: &w) }
    if let step = item.step { w.writeZigZag(Int64(step)) }
    if let timing = item.timing {
      w.writeDouble(timing.startedAt)
      w.writeDouble(timing.firstTokenAt)
      w.writeDouble(timing.completedAt)
    }
    if let sk = item.sourceKind { w.writeString(sk) }
    if let seq = item.seq { w.writeZigZag(Int64(seq)) }
    if let turn = item.turn { w.writeZigZag(Int64(turn)) }
    if let task = item.task { writeTask(task, into: &w) }
    if let job = item.jobNotice { writeJobNotice(job, into: &w) }
    if let df = item.deliveryFailure { w.writeString(df) }
  }
  private static func readItem(from r: inout Reader) -> TranscriptItem? {
    guard let id = r.readUUID(),
          let kindByte = r.readByte(),
          let kind = decodeKind(kindByte),
          let flags64 = r.readVarint(),
          flags64 <= UInt64(UInt32.max),
          let text = r.readString()
    else { return nil }
    let flags = UInt32(flags64)
    var callID = ""
    if (flags & (1 << 0)) != 0 { guard let s = r.readString() else { return nil }; callID = s }
    var toolName = ""
    if (flags & (1 << 1)) != 0 { guard let s = r.readString() else { return nil }; toolName = s }
    var card: ToolCard? = nil
    if (flags & (1 << 2)) != 0 { guard let c = readCard(from: &r) else { return nil }; card = c }
    if (flags & (1 << 21)) != 0 {
      guard card != nil, let path = r.readString() else { return nil }
      card?.filePath = path
    }
    let isError = (flags & (1 << 3)) != 0
    let streaming = (flags & (1 << 4)) != 0
    var attachments: [MessageAttachment]? = nil
    if (flags & (1 << 5)) != 0 {
      guard let count = r.readCount(minElementBytes: 3) else { return nil }
      var list: [MessageAttachment] = []
      list.reserveCapacity(count)
      for _ in 0..<count {
        guard let aid = r.readString(), let mt = r.readString(), let name = r.readOptionalString() else { return nil }
        list.append(MessageAttachment(attachmentID: aid, mediaType: mt, name: name))
      }
      attachments = list
    }
    var time: Double? = nil
    if (flags & (1 << 6)) != 0 { guard let v = r.readDouble() else { return nil }; time = v }
    var totalTokens: Int? = nil
    if (flags & (1 << 7)) != 0 { guard let v = r.readZigZag() else { return nil }; totalTokens = Int(v) }
    var usage: TokenUsage? = nil
    if (flags & (1 << 8)) != 0 { guard let u = readUsage(from: &r) else { return nil }; usage = u }
    var step: Int? = nil
    if (flags & (1 << 9)) != 0 { guard let v = r.readZigZag() else { return nil }; step = Int(v) }
    var timing: StepTiming? = nil
    if (flags & (1 << 10)) != 0 {
      guard let s = r.readDouble(), let f = r.readDouble(), let c = r.readDouble() else { return nil }
      timing = StepTiming(startedAt: s, firstTokenAt: f, completedAt: c)
    }
    let fromPerson: Bool? = (flags & (1 << 11)) != 0 ? ((flags & (1 << 12)) != 0) : nil
    var sourceKind: String? = nil
    if (flags & (1 << 13)) != 0 { guard let s = r.readString() else { return nil }; sourceKind = s }
    var seq: Int? = nil
    if (flags & (1 << 14)) != 0 { guard let v = r.readZigZag() else { return nil }; seq = Int(v) }
    var turn: Int? = nil
    if (flags & (1 << 15)) != 0 { guard let v = r.readZigZag() else { return nil }; turn = Int(v) }
    var task: TaskMessage? = nil
    if (flags & (1 << 16)) != 0 { guard let t = readTask(from: &r) else { return nil }; task = t }
    var jobNotice: JobNotice? = nil
    if (flags & (1 << 17)) != 0 { guard let j = readJobNotice(from: &r) else { return nil }; jobNotice = j }
    let delivery: TranscriptItem.Delivery? = (flags & (1 << 18)) != 0
      ? ((flags & (1 << 19)) != 0 ? .failed : .queued)
      : nil
    var deliveryFailure: String? = nil
    if (flags & (1 << 20)) != 0 { guard let s = r.readString() else { return nil }; deliveryFailure = s }
    return TranscriptItem(
      id: id,
      kind: kind,
      text: text,
      callID: callID,
      toolName: toolName,
      card: card,
      isError: isError,
      streaming: streaming,
      attachments: attachments,
      time: time,
      totalTokens: totalTokens,
      usage: usage,
      step: step,
      timing: timing,
      fromPerson: fromPerson,
      turn: turn,
      sourceKind: sourceKind,
      seq: seq,
      task: task,
      jobNotice: jobNotice,
      delivery: delivery,
      deliveryFailure: deliveryFailure
    )
  }

  // MARK: - ToolCard & ToolBlock
  private static func writeCard(_ card: ToolCard, into w: inout Writer) {
    w.writeString(card.name)
    w.writeString(card.summary)
    w.writeByte(statusCode(card.status))
    w.writeVarint(UInt64(card.notes.count))
    for n in card.notes { w.writeString(n) }
    w.writeVarint(UInt64(card.blocks.count))
    for b in card.blocks { writeBlock(b, into: &w) }
  }
  private static func readCard(from r: inout Reader) -> ToolCard? {
    guard let name = r.readString(),
          let summary = r.readString(),
          let sb = r.readByte(),
          let status = decodeStatus(sb),
          let notesCount = r.readCount(minElementBytes: 1)
    else { return nil }
    var notes: [String] = []
    notes.reserveCapacity(notesCount)
    for _ in 0..<notesCount {
      guard let s = r.readString() else { return nil }
      notes.append(s)
    }
    guard let blockCount = r.readCount(minElementBytes: 1) else { return nil }
    var blocks: [ToolBlock] = []
    blocks.reserveCapacity(blockCount)
    for _ in 0..<blockCount {
      guard let b = readBlock(from: &r) else { return nil }
      blocks.append(b)
    }
    return ToolCard(name: name, summary: summary, notes: notes, blocks: blocks, status: status)
  }
  private static func writeBlock(_ block: ToolBlock, into w: inout Writer) {
    switch block {
    case .text(let s):
      w.writeByte(0); w.writeString(s)
    case .code(let c):
      w.writeByte(1)
      w.writeOptionalString(c.language)
      w.writeString(c.text)
      if let lines = c.lines {
        w.writeByte(1)
        w.writeVarint(UInt64(lines.count))
        for l in lines { w.writeZigZag(Int64(l.number)); w.writeString(l.text) }
      } else {
        w.writeByte(0)
      }
    case .diff(let hunks):
      w.writeByte(2)
      w.writeVarint(UInt64(hunks.count))
      for h in hunks {
        w.writeString(h.path)
        w.writeOptionalString(h.oldText)
        w.writeOptionalString(h.newText)
      }
    case .list(let title, let items):
      w.writeByte(3)
      w.writeOptionalString(title)
      w.writeVarint(UInt64(items.count))
      for s in items { w.writeString(s) }
    case .links(let links):
      w.writeByte(4)
      w.writeVarint(UInt64(links.count))
      for l in links {
        w.writeString(l.url)
        w.writeString(l.title)
        w.writeOptionalString(l.snippet)
      }
    case .matches(let groups):
      w.writeByte(5)
      w.writeVarint(UInt64(groups.count))
      for g in groups {
        w.writeString(g.path)
        w.writeVarint(UInt64(g.matches.count))
        for m in g.matches {
          w.writeOptionalInt(m.lineNumber)
          w.writeString(m.text)
        }
      }
    case .keyValues(let kvs):
      w.writeByte(6)
      w.writeVarint(UInt64(kvs.count))
      for kv in kvs { w.writeString(kv.key); w.writeString(kv.value) }
    case .image(let img):
      w.writeByte(7)
      w.writeString(img.path)
      w.writeOptionalString(img.mediaType)
      w.writeOptionalInt(img.bytes)
      w.writeOptionalInt(img.width)
      w.writeOptionalInt(img.height)
    case .calls(let calls):
      w.writeByte(8)
      w.writeVarint(UInt64(calls.count))
      for c in calls {
        w.writeString(c.kind.rawValue)
        w.writeString(c.detail)
      }
    }
  }
  private static func readBlock(from r: inout Reader) -> ToolBlock? {
    guard let tag = r.readByte() else { return nil }
    switch tag {
    case 0:
      guard let s = r.readString() else { return nil }
      return .text(s)
    case 1:
      guard let lang = r.readOptionalString(),
            let text = r.readString(),
            let hasLines = r.readByte() else { return nil }
      var lines: [NumberedLine]? = nil
      if hasLines == 1 {
        guard let c = r.readCount(minElementBytes: 2) else { return nil }
        var arr: [NumberedLine] = []
        arr.reserveCapacity(c)
        for _ in 0..<c {
          guard let num = r.readZigZag(), let t = r.readString() else { return nil }
          arr.append(NumberedLine(number: Int(num), text: t))
        }
        lines = arr
      } else if hasLines != 0 { return nil }
      return .code(CodeBlock(language: lang, text: text, lines: lines))
    case 2:
      guard let c = r.readCount(minElementBytes: 3) else { return nil }
      var arr: [DiffHunk] = []
      arr.reserveCapacity(c)
      for _ in 0..<c {
        guard let p = r.readString(), let o = r.readOptionalString(), let n = r.readOptionalString() else { return nil }
        arr.append(DiffHunk(path: p, oldText: o, newText: n))
      }
      return .diff(arr)
    case 3:
      guard let title = r.readOptionalString(), let c = r.readCount(minElementBytes: 1) else { return nil }
      var arr: [String] = []
      arr.reserveCapacity(c)
      for _ in 0..<c {
        guard let s = r.readString() else { return nil }
        arr.append(s)
      }
      return .list(title: title, items: arr)
    case 4:
      guard let c = r.readCount(minElementBytes: 3) else { return nil }
      var arr: [LinkItem] = []
      arr.reserveCapacity(c)
      for _ in 0..<c {
        guard let u = r.readString(), let t = r.readString(), let s = r.readOptionalString() else { return nil }
        arr.append(LinkItem(url: u, title: t, snippet: s))
      }
      return .links(arr)
    case 5:
      guard let c = r.readCount(minElementBytes: 2) else { return nil }
      var groups: [MatchGroup] = []
      groups.reserveCapacity(c)
      for _ in 0..<c {
        guard let p = r.readString(), let mc = r.readCount(minElementBytes: 2) else { return nil }
        var ms: [MatchLine] = []
        ms.reserveCapacity(mc)
        for _ in 0..<mc {
          guard let ln = r.readOptionalInt(), let t = r.readString() else { return nil }
          ms.append(MatchLine(lineNumber: ln, text: t))
        }
        groups.append(MatchGroup(path: p, matches: ms))
      }
      return .matches(groups)
    case 6:
      guard let c = r.readCount(minElementBytes: 2) else { return nil }
      var kvs: [KeyValue] = []
      kvs.reserveCapacity(c)
      for _ in 0..<c {
        guard let k = r.readString(), let v = r.readString() else { return nil }
        kvs.append(KeyValue(key: k, value: v))
      }
      return .keyValues(kvs)
    case 7:
      guard let p = r.readString(),
            let mt = r.readOptionalString(),
            let b = r.readOptionalInt(),
            let width = r.readOptionalInt(),
            let height = r.readOptionalInt() else { return nil }
      return .image(ImageRef(path: p, mediaType: mt, bytes: b, width: width, height: height))
    case 8:
      guard let c = r.readCount(minElementBytes: 2) else { return nil }
      var calls: [ToolCallLine] = []
      calls.reserveCapacity(c)
      for _ in 0..<c {
        guard let rawKind = r.readString(), let detail = r.readString() else { return nil }
        calls.append(ToolCallLine(kind: ToolKind(rawValue: rawKind) ?? .other, detail: detail))
      }
      return .calls(calls)
    default:
      return nil
    }
  }

  // MARK: - Usage, TaskMessage, JobNotice
  private static func writeUsage(_ u: TokenUsage, into w: inout Writer) {
    var mask: UInt8 = 0
    if u.inputTokens != nil { mask |= 1 << 0 }
    if u.outputTokens != nil { mask |= 1 << 1 }
    if u.totalTokens != nil { mask |= 1 << 2 }
    if u.cacheReadTokens != nil { mask |= 1 << 3 }
    if u.cacheWriteTokens != nil { mask |= 1 << 4 }
    if u.reasoningTokens != nil { mask |= 1 << 5 }
    w.writeByte(mask)
    if let v = u.inputTokens { w.writeZigZag(Int64(v)) }
    if let v = u.outputTokens { w.writeZigZag(Int64(v)) }
    if let v = u.totalTokens { w.writeZigZag(Int64(v)) }
    if let v = u.cacheReadTokens { w.writeZigZag(Int64(v)) }
    if let v = u.cacheWriteTokens { w.writeZigZag(Int64(v)) }
    if let v = u.reasoningTokens { w.writeZigZag(Int64(v)) }
  }
  private static func readUsage(from r: inout Reader) -> TokenUsage? {
    guard let mask = r.readByte() else { return nil }
    var i: Int? = nil, o: Int? = nil, t: Int? = nil, cr: Int? = nil, cw: Int? = nil, re: Int? = nil
    if (mask & (1 << 0)) != 0 { guard let v = r.readZigZag() else { return nil }; i = Int(v) }
    if (mask & (1 << 1)) != 0 { guard let v = r.readZigZag() else { return nil }; o = Int(v) }
    if (mask & (1 << 2)) != 0 { guard let v = r.readZigZag() else { return nil }; t = Int(v) }
    if (mask & (1 << 3)) != 0 { guard let v = r.readZigZag() else { return nil }; cr = Int(v) }
    if (mask & (1 << 4)) != 0 { guard let v = r.readZigZag() else { return nil }; cw = Int(v) }
    if (mask & (1 << 5)) != 0 { guard let v = r.readZigZag() else { return nil }; re = Int(v) }
    return TokenUsage(inputTokens: i, outputTokens: o, totalTokens: t, cacheReadTokens: cr, cacheWriteTokens: cw, reasoningTokens: re)
  }
  private static func writeTask(_ task: TaskMessage, into w: inout Writer) {
    let k: UInt8 = switch task.kind { case .relay: 0; case .notice: 1; case .sent: 2 }
    w.writeByte(k)
    w.writeOptionalString(task.peerSessionID)
    w.writeOptionalString(task.form)
    w.writeOptionalString(task.sourceKind)
    w.writeOptionalString(task.toolName)
    w.writeOptionalString(task.callID)
    w.writeZigZag(Int64(task.count))
    w.writeVarint(UInt64(task.seqs.count))
    for s in task.seqs { w.writeZigZag(Int64(s)) }
  }
  private static func readTask(from r: inout Reader) -> TaskMessage? {
    guard let kb = r.readByte() else { return nil }
    let kind: TaskMessage.Kind
    switch kb { case 0: kind = .relay; case 1: kind = .notice; case 2: kind = .sent; default: return nil }
    guard let peer = r.readOptionalString(),
          let form = r.readOptionalString(),
          let sk = r.readOptionalString(),
          let tn = r.readOptionalString(),
          let cid = r.readOptionalString(),
          let count = r.readZigZag(),
          let seqCount = r.readCount(minElementBytes: 1) else { return nil }
    var seqs: [Int] = []
    seqs.reserveCapacity(seqCount)
    for _ in 0..<seqCount {
      guard let s = r.readZigZag() else { return nil }
      seqs.append(Int(s))
    }
    return TaskMessage(kind: kind, peerSessionID: peer, form: form, sourceKind: sk, toolName: tn, callID: cid, count: Int(count), seqs: seqs)
  }
  private static func writeJobNotice(_ job: JobNotice, into w: inout Writer) {
    w.writeString(job.id)
    w.writeString(job.kind)
    w.writeString(job.label)
    if let st = job.status {
      switch st {
      case .running: w.writeByte(1)
      case .stopping: w.writeByte(2)
      case .completed: w.writeByte(3)
      case .killed: w.writeByte(4)
      case .failed: w.writeByte(5)
      case .other(let s): w.writeByte(6); w.writeString(s)
      }
    } else {
      w.writeByte(0)
    }
    w.writeOptionalString(job.detail)
  }
  private static func readJobNotice(from r: inout Reader) -> JobNotice? {
    guard let id = r.readString(),
          let kind = r.readString(),
          let label = r.readString(),
          let sb = r.readByte() else { return nil }
    let status: JobStatus?
    switch sb {
    case 0: status = nil
    case 1: status = .running
    case 2: status = .stopping
    case 3: status = .completed
    case 4: status = .killed
    case 5: status = .failed
    case 6:
      guard let s = r.readString() else { return nil }
      status = .other(s)
    default: return nil
    }
    guard let detail = r.readOptionalString() else { return nil }
    return JobNotice(id: id, kind: kind, label: label, status: status, detail: detail)
  }

  // MARK: - Tag Helpers
  @inline(__always)
  private static func kindCode(_ k: TranscriptItem.Kind) -> UInt8 {
    switch k {
    case .user: return 0
    case .assistant: return 1
    case .reasoning: return 2
    case .toolCall: return 3
    case .toolResult: return 4
    case .notice: return 5
    }
  }
  @inline(__always)
  private static func decodeKind(_ b: UInt8) -> TranscriptItem.Kind? {
    switch b {
    case 0: return .user
    case 1: return .assistant
    case 2: return .reasoning
    case 3: return .toolCall
    case 4: return .toolResult
    case 5: return .notice
    default: return nil
    }
  }
  @inline(__always)
  private static func statusCode(_ s: ToolCard.Status) -> UInt8 {
    switch s { case .running: return 0; case .ok: return 1; case .failed: return 2 }
  }
  @inline(__always)
  private static func decodeStatus(_ b: UInt8) -> ToolCard.Status? {
    switch b { case 0: return .running; case 1: return .ok; case 2: return .failed; default: return nil }
  }

  // MARK: - Low-level Writer / Reader
  private struct Writer {
    var bytes: [UInt8] = []
    init(capacity: Int) { bytes.reserveCapacity(capacity) }
    @inline(__always) mutating func writeByte(_ b: UInt8) { bytes.append(b) }
    @inline(__always) mutating func writeVarint(_ value: UInt64) {
      var v = value
      while v >= 0x80 {
        bytes.append(UInt8((v & 0x7F) | 0x80))
        v >>= 7
      }
      bytes.append(UInt8(v))
    }
    @inline(__always) mutating func writeZigZag(_ value: Int64) {
      let encoded = UInt64(bitPattern: (value << 1) ^ (value >> 63))
      writeVarint(encoded)
    }
    @inline(__always) mutating func writeDouble(_ value: Double) {
      var bits = value.bitPattern.littleEndian
      withUnsafeBytes(of: &bits) { raw in
        bytes.append(contentsOf: raw)
      }
    }
    @inline(__always) mutating func writeUUID(_ uuid: UUID) {
      var raw = uuid.uuid
      withUnsafeBytes(of: &raw) { buf in
        bytes.append(contentsOf: buf)
      }
    }
    @inline(__always) mutating func writeString(_ s: String) {
      let utf8 = s.utf8
      writeVarint(UInt64(utf8.count))
      let fast = utf8.withContiguousStorageIfAvailable { buf -> Bool in
        bytes.append(contentsOf: buf)
        return true
      }
      if fast == nil { bytes.append(contentsOf: utf8) }
    }
    @inline(__always) mutating func writeOptionalString(_ s: String?) {
      if let s { writeByte(1); writeString(s) } else { writeByte(0) }
    }
    @inline(__always) mutating func writeOptionalInt(_ v: Int?) {
      if let v { writeByte(1); writeZigZag(Int64(v)) } else { writeByte(0) }
    }
  }
  private struct Reader {
    var ptr: UnsafePointer<UInt8>
    let end: UnsafePointer<UInt8>
    init(base: UnsafePointer<UInt8>, count: Int) {
      self.ptr = base
      self.end = base.advanced(by: count)
    }
    @inline(__always) var remaining: Int { ptr.distance(to: end) }
    @inline(__always) mutating func readByte() -> UInt8? {
      guard ptr < end else { return nil }
      let b = ptr.pointee
      ptr = ptr.advanced(by: 1)
      return b
    }
    @inline(__always) mutating func readVarint() -> UInt64? {
      var result: UInt64 = 0
      var shift: UInt64 = 0
      while ptr < end {
        let b = ptr.pointee
        ptr = ptr.advanced(by: 1)
        if shift == 63 && b > 1 { return nil }
        result |= UInt64(b & 0x7F) << shift
        if (b & 0x80) == 0 { return result }
        shift += 7
        if shift > 63 { return nil }
      }
      return nil
    }
    @inline(__always) mutating func readZigZag() -> Int64? {
      guard let encoded = readVarint() else { return nil }
      return Int64(bitPattern: (encoded >> 1) ^ (0 &- (encoded & 1)))
    }
    @inline(__always) mutating func readCount(minElementBytes: Int) -> Int? {
      guard let raw = readVarint(), raw <= UInt64(Int.max) else { return nil }
      let count = Int(raw)
      guard count <= remaining / max(1, minElementBytes) else { return nil }
      return count
    }
    @inline(__always) mutating func readDouble() -> Double? {
      guard remaining >= 8 else { return nil }
      var bits: UInt64 = 0
      withUnsafeMutableBytes(of: &bits) { dst in
        dst.copyMemory(from: UnsafeRawBufferPointer(start: ptr, count: 8))
      }
      ptr = ptr.advanced(by: 8)
      return Double(bitPattern: UInt64(littleEndian: bits))
    }
    @inline(__always) mutating func readUUID() -> UUID? {
      guard remaining >= 16 else { return nil }
      let p = ptr
      ptr = ptr.advanced(by: 16)
      return UUID(uuid: (p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8], p[9], p[10], p[11], p[12], p[13], p[14], p[15]))
    }
    @inline(__always) mutating func readString() -> String? {
      guard let len64 = readVarint(), len64 <= UInt64(remaining) else { return nil }
      let len = Int(len64)
      if len == 0 { return "" }
      let s = String(decoding: UnsafeBufferPointer(start: ptr, count: len), as: UTF8.self)
      ptr = ptr.advanced(by: len)
      return s
    }
    @inline(__always) mutating func readOptionalString() -> String?? {
      guard let flag = readByte() else { return nil }
      if flag == 0 { return .some(nil) }
      if flag == 1 {
        guard let s = readString() else { return nil }
        return .some(s)
      }
      return nil
    }
    @inline(__always) mutating func readOptionalInt() -> Int?? {
      guard let flag = readByte() else { return nil }
      if flag == 0 { return .some(nil) }
      if flag == 1 {
        guard let v = readZigZag() else { return nil }
        return .some(Int(v))
      }
      return nil
    }
  }
}
