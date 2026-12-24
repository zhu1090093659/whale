import Compression
import Foundation
import Testing
@testable import RemoteKit
private func rawDeflate(_ data: Data) -> Data {
  var out = Data(count: max(128, data.count + 128))
  let count: Int = out.withUnsafeMutableBytes { dst in
    data.withUnsafeBytes { src in
      guard let d = dst.bindMemory(to: UInt8.self).baseAddress, let s = src.bindMemory(to: UInt8.self).baseAddress else { return 0 }
      return compression_encode_buffer(d, dst.count, s, src.count, nil, COMPRESSION_ZLIB)
    }
  }
  return out.prefix(count)
}
// MARK: - PF-08: Envelope, JSONValue & EventLog Tail
@Suite("PF-08 Envelope, JSONValue & EventLog Tail")
struct PropertyTestsPF08 {
  @Test("PF-08 Envelope deflate bomb bounded <= 10 MiB & malformed shapeNote non-empty") func envelopeBombAndShapeNote() {
    let bomb = rawDeflate(Data(repeating: 0x41, count: ProtocolV1.maxFrameBytes + 65_536))
    do {
      _ = try Envelope.inflateData(bomb)
      Issue.record("10 MiB+ deflate bomb was not rejected")
    } catch let err as EnvelopeError {
      if case .tooLarge = err {} else { Issue.record("expected .tooLarge, got \(err)") }
    } catch { Issue.record("unexpected error: \(error)") }
    checkProperty("PF-08.shapeNoteAndDeflate", seed: 0x0801, iterations: 80, generate: { rng in
      let n = rng.nextInt(in: 0...128)
      let bytes = (0..<n).map { _ in UInt8(rng.nextInt(in: 0...255)) }
      return Data(bytes)
    }) { data in
      if Envelope.shapeNote(of: data).isEmpty { return "empty shapeNote for \(data.count) bytes" }
      let compressed = rawDeflate(data)
      do {
        let inflated = try Envelope.inflateData(compressed)
        guard inflated == data else { return "inflate roundtrip mismatch" }
        return nil
      } catch { return "valid deflate failed: \(error)" }
    }
  }
  @Test("PF-08 JSONValue roundtrip preserves >2^53 Int64, strings & nested structure") func jsonValueRoundtrip() { func genValue(_ rng: inout SplitMix64, depth: Int) -> JSONValue {
      let choice = depth <= 0 ? rng.nextInt(in: 0...4) : rng.nextInt(in: 0...6)
      switch choice {
      case 0: return .null
      case 1: return .bool(rng.nextBool())
      case 2: return .int(rng.nextBool() ? Int(rng.nextInt(in: -10_000...10_000)) : ((1 << 54) + rng.nextInt(in: 1...999)))
      case 3: return .double(Double(rng.nextInt(in: -500...500)) + 0.25)
      case 4: return .string(rng.nextUnicode(length: 0...16))
      case 5: return .array((0..<rng.nextInt(in: 0...4)).map { _ in genValue(&rng, depth: depth - 1) })
      default:
        var obj: [String: JSONValue] = [:]
        for i in 0..<rng.nextInt(in: 0...4) { obj["k\(i)"] = genValue(&rng, depth: depth - 1) }
        return .object(obj)
      }
    }
    checkProperty("PF-08.jsonRoundtrip", seed: 0x0802, iterations: 100, generate: { rng in
      genValue(&rng, depth: 3)
    }) { val in
      do {
        let encoded = try Envelope.encode(val)
        guard let decoded = JSONValue.parse(encoded) else { return "failed to parse encoded JSON" }
        return decoded == val ? nil : "JSONValue roundtrip mismatch: \(val) vs \(decoded)"
      } catch { return "encode error: \(error)" }
    }
  }
  @Test("PF-08 EventLog.lastLines(count:) byte-for-byte oracle equivalence across random logs") func eventLogTailOracle() throws {
    let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("pf08-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: tmpDir) }
    checkProperty("PF-08.eventLogTail", seed: 0x0803, iterations: 35, generate: { rng in
      let lineCount = rng.nextInt(in: 0...45)
      let lines = (0..<lineCount).map { i -> String in
        let long = rng.nextInt(in: 0...7) == 0
        let body = long ? String(repeating: "x\u{4e2d}", count: 350) : rng.nextASCII(length: 0...40)
        return "L\(i):\(body)"
      }
      let limit = rng.nextInt(in: 0...55)
      return (lines, limit)
    }) { lines, limit in
      let stem = "log-\(UUID().uuidString)"
      let log = EventLog(fileStem: stem, documents: tmpDir)
      let content = lines.isEmpty ? "" : lines.joined(separator: "\n") + "\n"
      do {
        try Data(content.utf8).write(to: log.fileURL)
        let actual = log.lastLines(count: limit)
        let oracle: String
        if limit <= 0 || content.isEmpty {
          oracle = ""
        } else {
          let rawBytes = Array(content.utf8)
          var seen = 0
          var start = 0
          var idx = rawBytes.count - 1
          while idx >= 0 {
            if rawBytes[idx] == 0x0A {
              seen += 1
              if seen == limit { start = idx + 1; break }
            }
            idx -= 1
          }
          oracle = String(decoding: rawBytes[start...], as: UTF8.self)
        }
        return actual == oracle ? nil : "tail mismatch for limit=\(limit) lines=\(lines.count)"
      } catch { return "io error: \(error)" }
    }
  }
}
// MARK: - PF-09: ProseBlocks, ToolPresenters, AttachmentLimits & ToolImage
@Suite("PF-09 ProseBlocks, ToolPresenters, Attachments & ToolImage")
struct PropertyTestsPF09 {
  @Test("PF-09 ProseBlocks.split lossless text, CRLF equivalence & col-0 fence/table rule") func proseBlocksLosslessAndCol0() {
    let fence = String(repeating: Character(UnicodeScalar(96)), count: 3)
    let pieces = ["Plain line of text", "# Heading", "- list item", "  \(fence)swift\n  let x = 1\n  \(fence)", "\(fence)swift\nlet a = 1\n\(fence)", "~~~\ntilde fence\n~~~", "| A | B |\n| --- | --- |\n| 1 | 2 |", "  | ind | tab |\n  | --- | --- |\n  | 1 | 2 |", "> quoted line", "\u{4e2d}\u{6587} \u{1F40B} e\u{0301}"]
    checkProperty("PF-09.proseBlocks", seed: 0x0901, iterations: 100, generate: { rng in
      (0..<rng.nextInt(in: 1...8)).map { _ in rng.pick(pieces) }.joined(separator: "\n")
    }) { lfDoc in
      let crlfDoc = lfDoc.replacingOccurrences(of: "\n", with: "\r\n")
      let lfBlocks = ProseBlocks.split(lfDoc)
      let crlfBlocks = ProseBlocks.split(crlfDoc)
      guard lfBlocks == crlfBlocks else { return "CRLF and LF produced different blocks" }
      let rejoined = lfBlocks.map(\.source).joined(separator: "\n")
      guard rejoined == lfDoc else { return "split was not lossless" }
      for b in lfBlocks where b.kind == .codeBlock || b.kind == .table {
        if b.source.hasPrefix(" ") || b.source.hasPrefix("\t") { return "indented \(b.kind) escaped proseRun" }
      }
      return nil
    }
  }
  @Test("PF-09 ToolPresenters byte vs grapheme oracle equivalence (CRLF, ZWJ, combining marks)") func toolPresentersByteVsGrapheme() {
    checkProperty("PF-09.toolPresenters", seed: 0x0902, iterations: 90, generate: { rng in
      let prefix = rng.nextUnicode(length: 0...15)
      let body = rng.nextUnicode(length: 0...25)
      let suffix = rng.nextUnicode(length: 0...10)
      return (prefix, body, suffix)
    }) { prefix, body, suffix in
      let wrapped = "\(prefix)<path>/tmp/a.swift</path><type>file</type><content>\(body)</content>\(suffix)"
      let card = ToolPresenters.card(for: ToolCallInput(name: "read", arguments: "{\"file_path\":\"/tmp/a.swift\"}", result: wrapped, isError: false, hasResult: true))
      guard card.status == .ok else { return "unexpected status" }
      let env = ToolPresenters.envelope(wrapped)
      var expectedContent = body[...]
      if expectedContent.first == "\n" { expectedContent = expectedContent.dropFirst() }
      while expectedContent.last == "\n" { expectedContent = expectedContent.dropLast() }
      guard env?.path == "/tmp/a.swift" && env?.content == String(expectedContent) else { return "envelope byte-scan diverged from grapheme oracle: got '\(env?.content ?? "nil")' vs '\(expectedContent)'" }
      let crlfResult = ToolPresenters.card(for: ToolCallInput(name: "bash", arguments: "{\"command\":\"echo hi\"}", result: "\(prefix)\r\n\(body)\n\(suffix)", isError: false, hasResult: true))
      guard crlfResult.status == .ok else { return "CRLF bash presenter failed" }
      let calls = ToolPresenters.innerCalls(in: "await tools.read({ file_path: \"/tmp/a\" }); await tools.grep({ pattern: \"x\" })")
      guard calls.count == 2 else { return "innerCalls parsed \(calls.count) != 2" }
      return nil
    }
  }
  @Test("PF-09 AttachmentLimits exact 6 MiB boundary across all 4 media types & ToolImage gate") func attachmentLimitsAndToolImage() {
    let exactRaw = 3 * (AttachmentLimits.maxBase64Bytes / 4)
    let atLimit = Data(count: exactRaw)
    let overLimit = Data(count: exactRaw + 1)
    for media in AttachmentLimits.mediaTypes {
      let okDraft = DraftAttachment(mediaType: media, data: atLimit, name: "ok")
      #expect(okDraft.base64Bytes == AttachmentLimits.maxBase64Bytes)
      #expect(AttachmentLimits.perAttachmentRefusal(okDraft) == nil)
      let bigDraft = DraftAttachment(mediaType: media, data: overLimit, name: "big")
      #expect(AttachmentLimits.perAttachmentRefusal(bigDraft)?.reason == .overPerAttachmentLimit)
    }
    checkProperty("PF-09.toolImageGate", seed: 0x0903, iterations: 100, generate: { rng in
      let kind = rng.nextInt(in: 0...3)
      let tail = rng.nextASCII(length: 1...20)
      switch kind {
      case 0: return ("/\(tail).png", true)
      case 1: return ("plugin:screenshots/\(tail).png", false)
      case 2: return ("relative/\(tail).png", false)
      default: return ("", false)
      }
    }) { path, expected in
      ToolImageBook.isRequestable(path) == expected ? nil : "ToolImage.isRequestable('\(path)') != \(expected)"
    }
  }
}
// MARK: - PF-13: AdaptiveLayout & RelativeTime
@Suite("PF-13 AdaptiveLayout & RelativeTime")
struct PropertyTestsPF13 {
  @Test("PF-13 AdaptiveLayout finite bounded lane count & width for all widths incl. edges") func adaptiveLayoutFiniteBounded() {
    #expect(WidthClass.classify(width: .infinity) == .wide)
    #expect(WidthClass.classify(width: -.infinity) == .compact)
    #expect(WidthClass.classify(width: .nan) == .wide)
    let edgeWidths: [CGFloat] = [-100, 0, 1, 320, 375, 402, 700, 1024, 2000, .infinity, -.infinity, .nan, .greatestFiniteMagnitude]
    for w in edgeWidths {
      let wc = WidthClass.classify(width: w)
      let lanes = AdaptiveLayout.boardLaneCount(available: w, for: wc, gap: 12)
      #expect(lanes >= 1)
      let lw = AdaptiveLayout.boardLaneWidth(available: w, for: wc, gap: 12)
      if w.isFinite && w > 0 { #expect(lw.isFinite && lw > 0) }
    }
    #expect(AdaptiveLayout.boardLaneCount(available: .infinity, for: .wide, gap: 12) == 1)
    #expect(AdaptiveLayout.boardLaneCount(available: 789, for: .regular, gap: .infinity) == 1)
    #expect(AdaptiveLayout.boardLaneCount(available: 789, for: .regular, gap: .nan) == 1)
    #expect(AdaptiveLayout.boardLaneCount(available: 789, for: .regular, gap: -12) == 1)
    #expect(AdaptiveLayout.boardLaneWidth(available: 789, for: .regular, gap: .nan) == 789)
    checkProperty("PF-13.layout", seed: 0x1301, iterations: 120, generate: { rng in
      CGFloat(rng.nextDouble(in: 1...4000))
    }) { w in
      let wc = WidthClass.classify(width: w)
      let count = AdaptiveLayout.boardLaneCount(available: w, for: wc, gap: 12)
      let lw = AdaptiveLayout.boardLaneWidth(available: w, for: wc, gap: 12)
      guard count >= 1 && lw.isFinite && lw > 0 && lw <= w + 0.01 else { return "invalid layout for w=\(w): count=\(count) lw=\(lw)" }
      return nil
    }
  }
  @Test("PF-13 RelativeTime explicit-clock locale-deterministic English formatting") func relativeTimeDeterministic() {
    let ref = Date(timeIntervalSince1970: 1_750_000_000)
    checkProperty("PF-13.relativeTime", seed: 0x1302, iterations: 80, generate: { rng in
      TimeInterval(rng.nextInt(in: 0...(30 * 86_400)))
    }) { offset in
      let target = ref.addingTimeInterval(-offset)
      let a = WidgetCopy.formatFullRelativeDate(target, relativeTo: ref, locale: WidgetCopy.locale)
      let b = WidgetCopy.formatFullRelativeDate(target, relativeTo: ref, locale: WidgetCopy.locale)
      guard a == b && !a.isEmpty else { return "non-deterministic or empty relative time" }
      guard a.unicodeScalars.allSatisfy({ $0.isASCII }) else { return "non-ASCII in en_US output: '\(a)'" }
      let live = RelativeTime.english(Date().addingTimeInterval(-offset))
      guard live.unicodeScalars.allSatisfy({ $0.isASCII }) else { return "RelativeTime.english non-ASCII: '\(live)'" }
      return nil
    }
  }
}
