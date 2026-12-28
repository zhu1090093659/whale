import Foundation
import Testing
@testable import RemoteKit
private final class StubUIList: UISurfaceTransport, @unchecked Sendable {
  let answer: JSONValue; private(set) var listCount = 0; private(set) var events: [JSONValue] = []
  var eventError: (any Error)?; var eventReply: JSONValue = .object(["ok": .bool(true)])
  init(_ answer: JSONValue) { self.answer = answer }
  func listUISurfaces() async throws -> JSONValue { listCount += 1; return answer }
  func uiEvent(payload: JSONValue) async throws -> JSONValue { events.append(payload); if let eventError { throw eventError }; return eventReply }
}
private struct RefusingUIList: UISurfaceTransport {
  let code: String
  func listUISurfaces() async throws -> JSONValue { throw BridgeRequestFailure.refused(.init(code: code, message: code)) }
  func uiEvent(payload: JSONValue) async throws -> JSONValue { throw BridgeRequestFailure.refused(.init(code: code, message: code)) }
}
private func uiCard(session: String = "session-aaaa", call: String = "ui:card", state: String = "open", title: String? = "Pick one", html: String = "<!doctype html><p>hi</p>", height: Double? = 220, expiresAt: Double? = 1_760_000_000_000) -> JSONValue {
  var o: [String: JSONValue] = ["sessionId": .string(session), "callId": .string(call), "state": .string(state), "html": .string(html)]
  if let title { o["title"] = .string(title) }; if let height { o["height"] = .double(height) }; if let expiresAt { o["expiresAt"] = .int(Int(expiresAt)) }
  return .object(o)
}
private func uiRow(_ frame: JSONValue) -> JSONValue {
  var o: [String: JSONValue] = ["payload": frame]
  if let s = UISurfaces.parseRequest(frame) { o["key"] = .string(s.key); o["sessionId"] = .string(s.sessionId); o["state"] = .string(s.state.rawValue) }
  return .object(o)
}
private func uiList(_ rows: [JSONValue], complete: Bool = true) -> JSONValue { .object(["cards": .array(rows), "complete": .bool(complete)]) }
private let uiBothCaps: Set<String> = [ProtocolV1.uiCapability, ProtocolV1.uiListCapability]
@Suite("ui.v1 interactive replies") @MainActor struct UISurfaceTests {
  @Test func wireNamesParsingAndEvents() throws {
    #expect((ProtocolV1.uiCapability, ProtocolV1.uiListCapability, ProtocolV1.Method.uiEvent, ProtocolV1.Method.uiList, ProtocolV1.Topic.uiRequest, ProtocolV1.Code.uiUnknown) == ("ui.v1", "ui.list.v1", "ui.event", "ui.list", "ui.request", "ui-unknown"))
    #expect((ProtocolV1.Code.uiSettled, ProtocolV1.Code.uiListUnavailable, ProtocolV1.clientCapabilities.dropFirst(22).prefix(2), ProtocolV1.clientCapabilities.first) == ("ui-settled", "ui-list-unavailable", [ProtocolV1.uiCapability, ProtocolV1.uiListCapability], ProtocolV1.clientCapability))
    #expect(try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload).contains(#""cap":["session.stream.v1","session.snapshot.trim.v1","session.snapshot.page.v1","questions.v1","board.v1","subagent.thread.v1","jobs.v1","delta.v1","session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
    let s1 = try #require(UISurfaces.parseRequest(uiCard())), s2 = try #require(UISurfaces.parseRequest(uiCard(title: nil, height: nil, expiresAt: nil))), s3 = try #require(UISurfaces.parseRequest(uiCard(state: "settled")))
    #expect((s1.sessionId, s1.callId, s1.state, s1.title, s1.html, s1.height) == ("session-aaaa", "ui:card", .open, "Pick one", "<!doctype html><p>hi</p>", 220))
    #expect((s1.expiresAt, s1.key, s2.title, s2.height, s2.expiresAt, s3.state) == (Date(timeIntervalSince1970: 1_760_000_000), "session-aaaa/ui:card", nil, nil, nil, .settled))
    for bad in [JSONValue.object(["sessionId": .string("s1"), "callId": .string("c1"), "html": .string("x")]), uiCard(state: "withdrawn"), uiCard(session: ""), .object(["sessionId": .string("s1"), "state": .string("open"), "html": .string("x")]), .array([]), .null] { #expect(UISurfaces.parseRequest(bad) == nil) }
    let deg = try #require(UISurfaces.parseRequest(.object(["sessionId": .string("s1"), "callId": .string("c1"), "state": .string("open"), "html": .null, "title": .int(3), "height": .string("tall"), "expiresAt": .string("soon"), "futureField": .object(["anything": .null])])))
    #expect((deg.html, deg.title, deg.height, deg.expiresAt) == ("", nil, nil, nil))
    #expect(UISurfaces.eventRequest(sessionId: "s1", callId: "c7", type: "submit", payload: .object(["choice": .string("a")])) == .object(["sessionId": .string("s1"), "callId": .string("c7"), "event": .object(["type": .string("submit"), "payload": .object(["choice": .string("a")])])]))
    #expect(UISurfaces.eventRequest(sessionId: "s1", callId: "c7", type: "run", payload: nil) == .object(["sessionId": .string("s1"), "callId": .string("c7"), "event": .object(["type": .string("run")])]))
    #expect(try Envelope.request(id: 1, method: ProtocolV1.Method.uiEvent, payload: UISurfaces.eventRequest(sessionId: "s1", callId: "c7", type: "submit", payload: .object(["choice": .string("a")]))) == #"{"id":1,"m":"ui.event","p":{"callId":"c7","event":{"payload":{"choice":"a"},"type":"submit"},"sessionId":"s1"},"t":"req"}"#)
  }
  @Test func storeFoldingEventsRefusalsReconciliationAndPersistence() async throws {
    let s0 = makeTestStore()
    deliver(s0, seq: 1, ProtocolV1.Topic.uiRequest, uiCard(html: "<!doctype html><p>one</p>"))
    #expect((s0.uiSurfaces.count, s0.uiSurface(sessionId: "session-aaaa", callId: "ui:card")?.html) == (1, "<!doctype html><p>one</p>"))
    deliver(s0, seq: 2, ProtocolV1.Topic.uiRequest, uiCard(html: "<!doctype html><p>two</p>", expiresAt: 1_760_000_005_000))
    #expect((s0.uiSurfaces.count, s0.uiSurface(sessionId: "session-aaaa", callId: "ui:card")?.html, s0.uiSurface(sessionId: "session-aaaa", callId: "ui:card")?.expiresAt) == (1, "<!doctype html><p>two</p>", Date(timeIntervalSince1970: 1_760_000_005)))
    deliver(s0, seq: 3, ProtocolV1.Topic.uiRequest, uiCard(session: "session-bbbb", call: "ui:other"))
    #expect(s0.uiSurfaces.count == 2)
    deliver(s0, seq: 4, ProtocolV1.Topic.uiRequest, uiCard(state: "settled"))
    #expect((s0.uiSurfaces.count, s0.uiSurface(sessionId: "session-aaaa", callId: "ui:card") == nil) == (1, true))
    let tNoCap = StubUIList(uiList([])), sNoCap = makeTestStore(uiTransport: tNoCap); sNoCap.armLinkForAutomation(.live(paired: true), capabilities: [ProtocolV1.uiListCapability])
    await sNoCap.sendUIEvent(sessionId: "session-aaaa", callId: "ui:card", type: "submit", payload: nil); #expect(tNoCap.events.isEmpty)
    for errCode in [ProtocolV1.Code.uiSettled, "some/future-code"] {
      let t = StubUIList(uiList([])); t.eventError = BridgeRequestFailure.refused(.init(code: errCode, message: "m"))
      let s = makeTestStore(uiTransport: t); s.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
      deliver(s, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); await s.sendUIEvent(sessionId: "session-aaaa", callId: "ui:card", type: "submit", payload: nil)
      #expect(s.uiSurfaces.count == 1)
    }
    struct Unrelated: Error {}
    #expect((UISurfaces.isNoLongerLive(BridgeRequestFailure.notConnected), UISurfaces.isNoLongerLive(BridgeRequestFailure.timeout(method: "ui.event")), UISurfaces.isNoLongerLive(Unrelated())) == (false, false, false))
    let cUnk = try TranscriptCache(inMemory: true), tUnk = StubUIList(uiList([])); tUnk.eventError = BridgeRequestFailure.refused(.init(code: ProtocolV1.Code.uiUnknown, message: "gone"))
    let sUnk = makeTestStore(cache: cUnk, uiTransport: tUnk); sUnk.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
    deliver(sUnk, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); await sUnk.sendUIEvent(sessionId: "session-aaaa", callId: "ui:card", type: "submit", payload: nil); await sUnk.flushCardWrites()
    #expect((sUnk.uiSurfaces.isEmpty, try cUnk.loadUISurfaces().isEmpty) == (true, true))
    let tOk = StubUIList(uiList([])), sOk = makeTestStore(uiTransport: tOk); sOk.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
    deliver(sOk, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); await sOk.sendUIEvent(sessionId: "session-aaaa", callId: "ui:card", type: "submit", payload: .object([:]))
    #expect((tOk.events.count, sOk.uiSurfaces.count, tOk.events.first?["event"]?["type"]?.stringValue) == (1, 1, "submit"))
    let cRet = try TranscriptCache(inMemory: true), sRet = makeTestStore(cache: cRet, uiTransport: StubUIList(uiList([])))
    deliver(sRet, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); sRet.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
    #expect((await sRet.refreshUISurfaces(reason: "test"), sRet.uiSurfaces.isEmpty) == (["session-aaaa/ui:card"], true))
    await sRet.flushCardWrites(); #expect(try cRet.loadUISurfaces().isEmpty)
    for ans in [uiList([uiRow(uiCard())]), uiList([], complete: false), uiList([.object(["key": .string("session-aaaa/ui:card")])]), uiList([uiRow(uiCard(state: "withdrawn"))]), uiList([uiRow(uiCard(state: "settled"))]), uiList([.object(["key": .string("someone/else"), "payload": uiCard(), "sessionId": .string("session-aaaa"), "state": .string("open")])]), .object(["complete": .bool(true)])] {
      let s = makeTestStore(uiTransport: StubUIList(ans)); deliver(s, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); s.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
      #expect((await s.refreshUISurfaces(reason: "test").isEmpty, s.uiSurfaces.count) == (true, 1))
    }
    for code in [ProtocolV1.Code.invalidArgs, ProtocolV1.Code.unknownMethod, ProtocolV1.Code.uiListUnavailable, ProtocolV1.Code.unpaired] {
      let s = makeTestStore(uiTransport: RefusingUIList(code: code)); deliver(s, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); s.armLinkForAutomation(.live(paired: true), capabilities: uiBothCaps)
      #expect((await s.refreshUISurfaces(reason: "test").isEmpty, s.uiSurfaces.count) == (true, 1))
    }
    let tNoList = StubUIList(uiList([])), sNoList = makeTestStore(uiTransport: tNoList); deliver(sNoList, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); sNoList.hostCapabilitiesFixture = [ProtocolV1.uiCapability]
    await sNoList.adoptLink(.live(paired: true)); for _ in 0..<20 { await Task.yield() }
    #expect((tNoList.listCount, sNoList.uiSurfaces.count) == (0, 1))
    let tOnce = StubUIList(uiList([])), sOnce = makeTestStore(uiTransport: tOnce); deliver(sOnce, seq: 1, ProtocolV1.Topic.uiRequest, uiCard()); sOnce.hostCapabilitiesFixture = uiBothCaps
    await sOnce.adoptLink(.live(paired: true)); for _ in 0..<200 where !sOnce.uiSurfaces.isEmpty { await Task.yield() }
    await sOnce.adoptLink(.live(paired: true)); for _ in 0..<20 { await Task.yield() }
    #expect((tOnce.listCount, sOnce.uiSurfaces.isEmpty) == (1, true))
    let cache = try TranscriptCache(inMemory: true), sDisk = makeTestStore(cache: cache), html = "<!doctype html><html><body><p>a whole page</p></body></html>"
    deliver(sDisk, seq: 1, ProtocolV1.Topic.uiRequest, uiCard(html: html)); await sDisk.flushCardWrites()
    let stored = try cache.loadUISurfaces()
    #expect((stored.count, stored.first?.key, stored.first?.payload["html"]?.stringValue) == (1, "session-aaaa/ui:card", html))
    let rest = makeTestStore(cache: cache); await rest.restorePendingCards()
    let surf = try #require(rest.uiSurface(sessionId: "session-aaaa", callId: "ui:card"))
    #expect((surf.html, surf.state, surf.expiresAt) == (html, .open, Date(timeIntervalSince1970: 1_760_000_000)))
    deliver(sDisk, seq: 2, ProtocolV1.Topic.uiRequest, uiCard(state: "settled")); await sDisk.flushCardWrites()
    let rest2 = makeTestStore(cache: cache); await rest2.restorePendingCards()
    #expect((try cache.loadUISurfaces().isEmpty, rest2.uiSurfaces.isEmpty) == (true, true))
    try cache.saveUISurface(.init(key: "s1/c1", payload: uiCard(session: "s1", call: "c1"))); try cache.savePending(question: .init(key: "s1/q1", payload: uiCard(session: "s1", call: "q1")))
    try cache.removeAllPendingCards(); #expect((try cache.loadUISurfaces().isEmpty, try cache.loadPendingCards().questions.isEmpty) == (true, true))
  }
}
