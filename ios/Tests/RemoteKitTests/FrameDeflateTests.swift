import Foundation
import Testing
@testable import RemoteKit
@Suite("Frame deflate") struct FrameDeflateTests {
  static let hostFixtureHex = "ab562a51b2522a4a2d56d251ca4c51b23231d251cacf56b22a292a4dd5512a52b2aa562a4e2d2ececccff304ca2a151b02d5959416e5152b5945572be529591902f9a9152043d28a127353f55252d372124b52f5ca0c159eec5df074e95ea55a1db04223b84203432363135333730bcbc4a464a07aa5dad8da5a00"
  static let hostJSON = #"{"t":"res","id":42,"ok":true,"r":{"sessionId":"s1","turns":[{"n":1,"text":"frame.deflate.v1 你好"},{"n":2,"text":"0123456789abcdef"}]}}"#
  static func bytes(_ hex: String) -> Data {
    var out = Data(capacity: hex.count / 2)
    var index = hex.startIndex
    while index < hex.endIndex {
      let next = hex.index(index, offsetBy: 2)
      out.append(UInt8(hex[index..<next], radix: 16) ?? 0)
      index = next
    }
    return out
  }
  @Test("hello announces frame.deflate.v1 after every name that predates it") func helloDeclaresTheCompressedFrame() throws {
    #expect(ProtocolV1.frameDeflateCapability == "frame.deflate.v1")
    #expect(ProtocolV1.clientCapabilities.dropLast(27).last == ProtocolV1.frameDeflateCapability)
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(##""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"##))
  }
  @Test("a binary frame the host's deflateRaw produced is inflated and parsed like a text frame") func inflatesTheHostsDeflateRaw() throws {
    let wire = Self.bytes(Self.hostFixtureHex)
    let text = try BridgeClient.jsonText(from: .data(wire))
    #expect(text == Self.hostJSON)
    #expect(text.utf8.count == 137)
    #expect(wire.count == 123)
    let frame = try Envelope.decode(Envelope.inflate(wire))
    #expect(frame == (try Envelope.decode(Self.hostJSON)))
    guard case .response(let id, let ok, let result, let failure) = frame else {
      Issue.record("expected a response frame, got \(frame)")
      return
    }
    #expect(id == 42)
    #expect(ok)
    #expect(failure == nil)
    #expect(result?["sessionId"]?.stringValue == "s1")
    #expect(result?["turns"]?.arrayValue?.count == 2)
    #expect(result?["turns"]?.arrayValue?.first?["text"]?.stringValue == "frame.deflate.v1 你好")
  }
  @Test("text frames are untouched by the single decode step") func textFrameIsUnchanged() throws {
    let text = #"{"t":"ev","seq":4,"m":"session.delta","p":{"kind":"text","text":"hi"}}"#
    #expect(try BridgeClient.jsonText(from: .string(text)) == text)
    #expect(try Envelope.decode(text) == .event(seq: 4, topic: "session.delta", payload: .object(["kind": .string("text"), "text": .string("hi")])))
  }
  @Test("a binary frame that fails to inflate surfaces as a malformed frame") func corruptBinaryFrameIsMalformed() throws {
    #expect(throws: EnvelopeError.malformed("binary frame is not raw DEFLATE (wire 7 bytes, head 000102ff, looks like a DEFLATE stream that ended early or was damaged)")) { try BridgeClient.jsonText(from: .data(Data([0x00, 0x01, 0x02, 0xff, 0xff, 0xff, 0xff]))) }
    #expect(throws: EnvelopeError.malformed("binary frame is not raw DEFLATE (wire 40 bytes, head ab562a51, looks like a DEFLATE stream that ended early or was damaged)")) { try BridgeClient.jsonText(from: .data(Data(Self.bytes(Self.hostFixtureHex).prefix(40)))) }
    #expect(throws: EnvelopeError.malformed("binary frame is not raw DEFLATE (wire 0 bytes, empty payload)")) { try Envelope.inflate(Data()) }
    #expect(throws: EnvelopeError.malformed("binary frame is not raw DEFLATE (wire 137 bytes, head 7b227422, looks like uncompressed JSON)")) { try Envelope.inflate(Data(Self.hostJSON.utf8)) }
  }
  @Test("the 10 MiB ceiling is measured on the inflated text, not on the wire bytes") func ceilingAppliesToInflatedText() throws {
    let head = #"{"t":"ev","seq":1,"m":"session.delta","p":{"text":""#
    let tail = #""}}"#
    let filler = String(repeating: "a", count: ProtocolV1.maxFrameBytes - head.utf8.count - tail.utf8.count + 1)
    let text = head + filler + tail
    #expect(text.utf8.count == ProtocolV1.maxFrameBytes + 1)
    let wire = try (Data(text.utf8) as NSData).compressed(using: .zlib) as Data
    #expect(wire.count < 64 * 1024)
    #expect(throws: EnvelopeError.tooLarge(bytes: ProtocolV1.maxFrameBytes + 1)) { try Envelope.decode(Envelope.inflate(wire)) }
  }
  @Test("a compressed frame at the exact 10 MiB ceiling succeeds, and a large bomb stops at the ceiling") func compressedCeilingAndBomb() throws {
    let head = #"{"t":"ev","seq":1,"m":"session.delta","p":{"text":""#
    let tail = #""}}"#
    let filler = String(repeating: "a", count: ProtocolV1.maxFrameBytes - head.utf8.count - tail.utf8.count)
    let exactText = head + filler + tail
    #expect(exactText.utf8.count == ProtocolV1.maxFrameBytes)
    let exactWire = try (Data(exactText.utf8) as NSData).compressed(using: .zlib) as Data
    let inflated = try Envelope.inflate(exactWire)
    #expect(inflated.utf8.count == ProtocolV1.maxFrameBytes)
    let frame = try Envelope.decode(inflated)
    guard case .event(let seq, let topic, let payload) = frame else {
      Issue.record("expected an event frame at exact compressed ceiling")
      return
    }
    #expect(seq == 1)
    #expect(topic == "session.delta")
    #expect(payload["text"]?.stringValue == filler)
    let bomb = Data(repeating: 0x41, count: 20 * 1024 * 1024)
    let bombWire = try (bomb as NSData).compressed(using: .zlib) as Data
    #expect(bombWire.count < 128 * 1024)
    #expect(throws: EnvelopeError.tooLarge(bytes: ProtocolV1.maxFrameBytes + 1)) { try Envelope.inflate(bombWire) }
  }
}
