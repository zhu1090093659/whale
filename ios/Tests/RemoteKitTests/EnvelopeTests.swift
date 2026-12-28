import Foundation
import Testing
@testable import RemoteKit
@Suite("Envelope") struct EnvelopeTests {
  @Test("decodes a successful response") func decodesSuccessResponse() throws {
    let frame = try Envelope.decode(#"{"t":"res","id":7,"ok":true,"r":{"accepted":true}}"#)
    guard case .response(let id, let ok, let result, let failure) = frame else {
      Issue.record("expected a response frame, got \(frame)")
      return
    }
    #expect(id == 7)
    #expect(ok)
    #expect(result?["accepted"]?.boolValue == true)
    #expect(failure == nil)
  }
  @Test("decodes a refusal with its code and message") func decodesRefusal() throws {
    let frame = try Envelope.decode(#"{"t":"res","id":3,"ok":false,"e":{"code":"unpaired","msg":"pair first"}}"#)
    guard case .response(let id, let ok, _, let failure) = frame else {
      Issue.record("expected a response frame")
      return
    }
    #expect(id == 3)
    #expect(ok == false)
    #expect(failure?.code == "unpaired")
    #expect(failure?.message == "pair first")
    #expect(failure?.requiresRepairing == true)
  }
  @Test("decodes an event with its per-connection seq") func decodesEvent() throws {
    let text = #"{"t":"ev","seq":4,"m":"session.delta","p":{"sessionId":"s1","kind":"text","text":"hi","blockIndex":0}}"#
    let frame = try Envelope.decode(text)
    guard case .event(let seq, let topic, let payload) = frame else {
      Issue.record("expected an event frame")
      return
    }
    #expect(seq == 4)
    #expect(topic == "session.delta")
    #expect(payload["kind"]?.stringValue == "text")
    #expect(payload["text"]?.stringValue == "hi")
  }
  @Test("decodes the heartbeat both ways") func decodesHeartbeat() throws {
    #expect(try Envelope.decode(#"{"t":"ping","ts":1760000000000}"#) == .ping(ts: 1_760_000_000_000))
    #expect(try Envelope.decode(#"{"t":"pong","ts":1760000000001}"#) == .pong(ts: 1_760_000_000_001))
  }
  @Test("refuses a frame larger than the ceiling before parsing it") func refusesOversizedFrame() {
    let filler = String(repeating: "a", count: ProtocolV1.maxFrameBytes + 1)
    #expect(throws: EnvelopeError.tooLarge(bytes: ProtocolV1.maxFrameBytes + 1)) { try Envelope.decode(filler) }
  }
  @Test("accepts a frame of exactly the ceiling and refuses one byte more") func enforcesTheCeilingAtItsExactEdge() throws {
    let head = #"{"t":"ev","seq":1,"m":"session.delta","p":{"text":""#
    let tail = #""}}"#
    let filler = String(repeating: "a", count: ProtocolV1.maxFrameBytes - head.utf8.count - tail.utf8.count)
    let exact = head + filler + tail
    #expect(exact.utf8.count == ProtocolV1.maxFrameBytes)
    let frame = try Envelope.decode(exact)
    guard case .event(let seq, let topic, let payload) = frame else {
      Issue.record("expected an event frame at the exact ceiling, got \(frame)")
      return
    }
    #expect(seq == 1)
    #expect(topic == "session.delta")
    #expect(payload["text"]?.stringValue == filler)
    let over = head + filler + "a" + tail
    #expect(over.utf8.count == ProtocolV1.maxFrameBytes + 1)
    #expect(throws: EnvelopeError.tooLarge(bytes: ProtocolV1.maxFrameBytes + 1)) { try Envelope.decode(over) }
  }
  @Test("refuses a frame only a client may send") func refusesDirectionViolation() {
    #expect(throws: EnvelopeError.directionViolation("a server must not send a req frame")) {
      try Envelope.decode(#"{"t":"req","id":1,"m":"hello","p":{}}"#)
    }
  }
  @Test("refuses frames that are not one JSON object") func refusesMalformed() {
    #expect(throws: EnvelopeError.malformed("frame is not JSON")) { try Envelope.decode("not json") }
    #expect(throws: EnvelopeError.malformed("frame is not a JSON object")) { try Envelope.decode("[1,2,3]") }
    #expect(throws: EnvelopeError.malformed("frame has no known t discriminator")) { try Envelope.decode(#"{"x":1}"#) }
  }
  @Test("the transport is told the same limit the codec enforces") func transportLimitMatchesTheCeiling() {
    #expect(BridgeClient.transportMessageBytes == ProtocolV1.maxFrameBytes)
    #expect(BridgeClient.transportMessageBytes == 10 * 1024 * 1024)
  }
  @Test("encodes the frozen request shape with stable key order") func encodesRequest() throws {
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text == #"{"id":1,"m":"hello","p":{"cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"],"client":"ios/0.1","minor":1,"proto":1},"t":"req"}"#)
  }
  @Test("hello asks the host for a trimmed, paged baseline") func helloDeclaresTheSnapshotCapabilities() throws {
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(ProtocolV1.clientCapabilities.contains("session.snapshot.trim.v1"))
    #expect(ProtocolV1.clientCapabilities.contains("session.snapshot.page.v1"))
    #expect(ProtocolV1.clientCapabilities.contains("questions.v1"))
    #expect(ProtocolV1.clientCapabilities.contains("board.v1"))
    #expect(ProtocolV1.clientCapabilities.contains("jobs.v1"))
    #expect(text.contains(#""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
  }
  @Test("encodes pong preserving millisecond integers") func encodesPong() throws {
    let text = try Envelope.pong(ts: 1_760_000_000_000)
    #expect(text == #"{"t":"pong","ts":1760000000000}"#)
    #expect(try Envelope.decode(text) == .pong(ts: 1_760_000_000_000))
  }
  private static func bothReaders(_ text: String) -> (codable: JSONValue?, serialized: JSONValue?) {
    let data = Data(text.utf8)
    let codable = try? JSONDecoder().decode(JSONValue.self, from: data)
    let serialized = JSONValue.parse(text)
    return (codable, serialized)
  }
  private static let agreementFixtures = [
    #"0"#, #"-0"#, #"1"#, #"-1"#, #"true"#, #"false"#, #"null"#, #"[]"#, #"{}"#,
    #"9007199254740992"#, #"9007199254740993"#, #"9223372036854775807"#, #"-9223372036854775808"#,
    #"9223372036854775808"#, #"-9223372036854775809"#, #"123456789012345678901234567890"#,
    #"1.0"#, #"-0.0"#, #"1e5"#, #"1E5"#, #"1e-5"#, #"1.5"#, #"0.1"#, #"1e18"#, #"1e19"#, #"1e20"#,
    #"1e-400"#, #"-1e-400"#, #"5e-324"#, #"1.7976931348623157e308"#, #"1e309"#, #"-1e309"#,
    #"1e400"#, #"-1e400"#,
    #"{"a":1}"#, #"{"a":1.0}"#, #"{"a":-0.0}"#, #"{"a":1e5}"#, #"{"a":1.5}"#, #"{"a":true,"b":false}"#,
    #"{"a":null}"#, #"{"a":[]}"#, #"{"a":{}}"#, #"{"a":[1,{"b":null}]}"#, #"{"a":"x"}"#,
    #"{"a":"\u0041"}"#, #"{"a":"\ud83d\ude00"}"#, #"{"a":"\u0000"}"#, #"{"a":"\/"}"#, #"{"é":1}"#,
    #"{"a":1,"a":2}"#, #"{"a":1,"b":2,"a":3}"#, #"{"a":{"x":1},"a":{"x":2}}"#,
    " {\"a\" : 1 } ", "\u{FEFF}{\"a\":1}", #"{"a":1} "#,
    "not json", "", "   ", "[1,2,3]", #""x""#, #"'abc'"#, "{a:1}", #"{"a":01}"#, #"{"a":+1}"#,
    #"{"a":.5}"#, #"{"a":1.}"#, #"{"a":NaN}"#, #"{"a":Infinity}"#, #"{"a":0x10}"#, #"{"a":1e}"#,
    #"{"a":"\q"}"#, #"{"a":"\ud800"}"#, #"{"a":"\udc00"}"#, #"{"a":"x"} garbage"#, #"{"a":1}{"b":2}"#,
  ]
  private static let divergenceFixtures = [#"{"a":1.0000000000000000000000001}"#, #"{"a":-1033363627564537813.8}"#, #"{"a":1,"a":"\ud800"}"#]
  @Test("every document reads the same through both readers, or fails in both") func readersAgree() {
    for text in Self.agreementFixtures {
      let (codable, serialized) = Self.bothReaders(text)
      #expect(codable == serialized, "\(text.prefix(100))")
    }
  }
  @Test("the agreement corpus and the divergence list do not overlap") func theTwoListsAreDisjoint() {
    for text in Self.divergenceFixtures {
      let (codable, serialized) = Self.bothReaders(text)
      #expect(codable != serialized, "\(text.prefix(100)) is listed as a divergence but both readers agree")
    }
  }
  @Test("both readers agree on generated documents") func readersAgreeOnGeneratedDocuments() {
    var generator = DocumentGenerator(seed: 0x0D15_EA5E_1234_5678)
    for _ in 0..<400 {
      let text = generator.document(depth: 3)
      let (codable, serialized) = Self.bothReaders(text)
      #expect(codable == serialized, "\(text.prefix(140))")
    }
  }
  @Test("the two readers disagree only where a frame cannot go") func documentsTheThreeDivergences() { func read(_ text: String) -> (codable: JSONValue?, serialized: JSONValue?) { Self.bothReaders(text) }
    let pastDouble = #"{"a":9007199254740993.0}"#
    #expect(read(pastDouble).codable == .object(["a": .int(9_007_199_254_740_993)]))
    #expect(read(pastDouble).serialized == .object(["a": .int(9_007_199_254_740_993)]))
    let atIntMax = #"{"a":9223372036854775807.0}"#
    #expect(read(atIntMax).codable == .object(["a": .double(9_223_372_036_854_775_808.0)]))
    #expect(read(atIntMax).serialized == .object(["a": .double(9_223_372_036_854_775_808.0)]))
    let marked = #"{"a":"\uFEFFabc"}"#
    #expect(read(marked).codable == .object(["a": .string("\u{FEFF}abc")]))
    #expect(read(marked).serialized == .object(["a": .string("\u{FEFF}abc")]))
    let longFraction = #"{"a":-1033363627564537813.8}"#
    #expect(read(longFraction).codable == .object(["a": .int(-1_033_363_627_564_537_813)]))
    #expect(read(longFraction).serialized == .object(["a": .double(-1.0333636275645379e18)]))
    let shadowedEscapes = #"{"a":1,"a":"\ud800"}"#
    #expect(read(shadowedEscapes).codable == .object(["a": .int(1)]))
    #expect(read(shadowedEscapes).serialized == nil)
  }
  @Test("what the protocol does spell survives both readers alike") func theShapesAFrameCarriesAgree() {
    let carried = #"{"seq":9007199254740993,"at":1700000000000,"ok":true,"none":null,"scale":1e3,"part":0.5}"#
    #expect(Self.bothReaders(carried).codable == Self.bothReaders(carried).serialized)
    #expect(Self.bothReaders(carried).codable == .object(["seq": .int(9_007_199_254_740_993), "at": .int(1_700_000_000_000), "ok": .bool(true), "none": .null, "scale": .int(1_000), "part": .double(0.5)]))
    let top = "9223372036854775807"
    #expect(Self.bothReaders(top).codable == .int(.max))
    #expect(Self.bothReaders(top).serialized == .int(.max))
  }
  @Test("a frame keeps integers, doubles and booleans apart") func frameKeepsNumberShapes() throws {
    let text = #"{"t":"res","id":7,"ok":true,"r":{"whole":1.0,"scale":1e5,"fraction":1.5,"huge":1e19,"past":9223372036854775808,"flag":false,"none":null}}"#
    let frame = try Envelope.decode(text)
    guard case .response(_, _, let result, _) = frame else {
      Issue.record("expected a response frame, got \(frame)")
      return
    }
    #expect(result?["whole"] == .int(1))
    #expect(result?["scale"] == .int(100_000))
    #expect(result?["fraction"] == .double(1.5))
    #expect(result?["huge"] == .double(1e19))
    #expect(result?["past"] == .double(9_223_372_036_854_775_808))
    #expect(result?["flag"] == .bool(false))
    #expect(result?["none"] == .null)
  }
  @Test("2^53 and the integer above it survive a frame exactly") func frameKeepsFiftyThreeBits() throws {
    let text = #"{"t":"ev","seq":9007199254740993,"m":"session.delta","p":{"below":9007199254740992,"atAndAbove":9007199254740993}}"#
    let frame = try Envelope.decode(text)
    guard case .event(let seq, _, let payload) = frame else {
      Issue.record("expected an event frame, got \(frame)")
      return
    }
    #expect(seq == 9_007_199_254_740_993)
    #expect(payload["below"] == .int(9_007_199_254_740_992))
    #expect(payload["atAndAbove"] == .int(9_007_199_254_740_993))
  }
  @Test("a frame the parser refuses keeps the words it already reported") func refusedFramesKeepTheirWords() {
    #expect(throws: EnvelopeError.malformed("frame is not JSON")) { try Envelope.decode(#"{"a":1e400}"#) }
    #expect(throws: EnvelopeError.malformed("frame is not JSON")) { try Envelope.decode(#"{"a":"\ud800"}"#) }
    #expect(throws: EnvelopeError.malformed("frame is not JSON")) { try Envelope.decode("not json") }
    #expect(throws: EnvelopeError.malformed("frame is not a JSON object")) { try Envelope.decode("123") }
    #expect(throws: EnvelopeError.malformed("frame is not a JSON object")) { try Envelope.decode(#""x""#) }
  }
  private struct DocumentGenerator {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    private mutating func next() -> UInt64 {
      state = state &+ 0x9E37_79B9_7F4A_7C15
      var z = state
      z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
      z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
      return z ^ (z >> 31)
    }
    private mutating func below(_ bound: Int) -> Int { Int(next() % UInt64(bound)) }
    private static let numbers = [
      "0", "-0", "1", "-1", "42", "9007199254740991", "9007199254740992", "9007199254740993",
      "9223372036854775807", "-9223372036854775808", "9223372036854775808",
      "-9223372036854775809", "123456789012345678901234567890", "1.0", "-0.0", "0.0", "1e5",
      "1E5", "1e-5", "1.5", "-1.5", "0.1", "1e18", "1e19", "1e20", "1e-400", "5e-324",
      "1.7976931348623157e308", "1e309", "-1e309", "1e400", "-1e400", "0.0000001",
    ]
    private static let strings = ["", "x", "hello world", "\\u0041", "\\ud83d\\ude00", "\\u0000", "\\t\\t", "a\\\"b", "a\\\\b", "\\/", "é", "中文", "line\\nbreak", "  spaced  "]
    private static let keys = ["a", "b", "x", "path", "é", "中文", "longerKeyName", "t", "seq"]
    mutating func document(depth: Int) -> String {
      switch below(depth <= 0 ? 5 : 7) {
      case 0: return below(2) == 0 ? "true" : "false"
      case 1: return "null"
      case 2: return Self.numbers[below(Self.numbers.count)]
      case 3, 4: return "\"\(Self.strings[below(Self.strings.count)])\""
      case 5:
        let count = below(4)
        return "[" + (0..<count).map { _ in document(depth: depth - 1) }.joined(separator: ",") + "]"
      default:
        let count = below(4)
        let members = (0..<count).map { _ in
          "\"\(Self.keys[below(Self.keys.count)])\":" + document(depth: depth - 1)
        }
        return "{" + members.joined(separator: ",") + "}"
      }
    }
  }
  @Test("JSON numbers survive a round trip without decaying to floating point") func numbersKeepTheirShape() throws {
    let value = JSONValue.object(["seq": .int(9_007_199_254_740_993), "ts": .double(1.5)])
    let encoded = try Envelope.encode(value)
    let decoded = try JSONDecoder().decode(JSONValue.self, from: Data(encoded.utf8))
    #expect(decoded["seq"]?.intValue == 9_007_199_254_740_993)
    #expect(decoded["ts"]?.doubleValue == 1.5)
  }
}
