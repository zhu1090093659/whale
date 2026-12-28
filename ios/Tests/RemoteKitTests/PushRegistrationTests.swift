import Foundation
import Testing
@testable import RemoteKit
private actor PushRecorder: PushRegistrationTransport {
  private var payloads: [JSONValue] = []; private let refusal: BridgeFailure?
  init(refusal: BridgeFailure? = nil) { self.refusal = refusal }
  func registerForPush(payload: JSONValue) async throws -> JSONValue { payloads.append(payload); if let refusal { throw BridgeRequestFailure.refused(refusal) }; return .object(["ok": .bool(true)]) }
  var frames: [JSONValue] { payloads }
}
@MainActor private func pushStore(_ rec: PushRecorder, caps: Set<String>, link: LinkState = .live(paired: false)) -> SessionStore {
  let s = makeTestStore(log: EventLog(fileStem: "push-tests"), readTransport: EmptyBaseline(), pushTransport: rec, topicThreadDefaults: scratchDefaults("push"))
  s.armLinkForAutomation(link, capabilities: caps); return s
}
private let pushBytes = Data([0x00, 0xAB, 0x0F, 0xFF]), pushHex = "00ab0fff"
private func pushReq(token: String = pushHex, env: PushRegistration.Environment = .sandbox, bundle: String = "dev.dsh.Whale", locale: String? = "zh-Hans-CN", cards: [PushRegistration.LiveActivityToken] = []) -> PushRegistration.Request? {
  PushRegistration.Request(deviceToken: token, environment: env, bundle: bundle, locale: locale, liveActivityTokens: cards)
}
private func pushCard(_ id: String, _ hex: String, session: String = "sess-1") -> PushRegistration.LiveActivityToken? { .init(activityId: id, token: hex, sessionID: session) }
@Suite("push registration & refresh") struct PushRegistrationTests {
  @Test func wireFormatValidationBackoffAndRefresh() throws {
    let cap = decodeJSON(try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload))["p"]?["cap"]?.arrayValue ?? []
    #expect((ProtocolV1.pushCapability, ProtocolV1.Method.pushRegister, ProtocolV1.clientCapabilities.dropLast(19).last, ProtocolV1.clientCapabilities.dropLast(20).last, cap.dropLast(19).last?.stringValue) == ("push.v1", "push.register", ProtocolV1.pushCapability, ProtocolV1.squadsCapability, "push.v1"))
    let frame = decodeJSON(try Envelope.request(id: 7, method: ProtocolV1.Method.pushRegister, payload: try #require(pushReq()).payload)), sent = try #require(frame["p"])
    #expect((frame["t"]?.stringValue, frame["m"]?.stringValue, sent.objectValue?.keys.sorted(), sent["deviceToken"]?.stringValue, sent["environment"]?.stringValue, sent["bundle"]?.stringValue) == ("req", "push.register", ["bundle", "deviceToken", "environment", "locale"], pushHex, "sandbox", "dev.dsh.Whale"))
    #expect((PushRegistration.hex(pushBytes), PushRegistration.hex(Data()), pushReq(token: pushHex.uppercased())?.deviceToken, PushRegistration.Request(token: pushBytes, environment: .sandbox, bundle: "dev.dsh.Whale")?.deviceToken) == (pushHex, "", pushHex, pushHex))
    for bad in [pushReq(token: ""), pushReq(token: "   "), pushReq(bundle: ""), pushReq(bundle: "   "), pushReq(token: "zz"), pushReq(token: "abc"), pushReq(token: "00ab0ff")] { #expect(bad == nil) }
    #expect((pushReq(locale: nil)?.payload["locale"], pushReq(locale: "  ")?.payload["locale"], pushReq(locale: "zh-Hans-CN")?.payload["locale"]?.stringValue, try #require(pushReq()).payload["liveActivityTokens"]) == (nil, nil, "zh-Hans-CN", nil))
    let c1 = try #require(pushCard("activity-1", pushHex)), c2 = try #require(pushCard("activity-2", "a1b2", session: "sess-2")), reqCards = try #require(pushReq(cards: [c1, c2]))
    let items = try #require(reqCards.payload["liveActivityTokens"]?.arrayValue)
    #expect((items.count, items.first?.objectValue?.keys.sorted(), items.first?["activityId"]?.stringValue, items.first?["token"]?.stringValue, items.first?["sessionId"]?.stringValue, items.last?["token"]?.stringValue) == (2, ["activityId", "sessionId", "token"], "activity-1", pushHex, "sess-1", "a1b2"))
    for bad in [pushCard("", pushHex), pushCard("a", ""), pushCard("a", pushHex, session: ""), pushCard("a", pushHex, session: "   "), pushCard("   ", pushHex), pushCard("a", "   ")] { #expect(bad == nil) }
    let pad = try #require(pushCard(" activity-1 ", " 00ab0fff ", session: " sess-1 "))
    #expect((pad.activityId, pad.token, pad.sessionID) == ("activity-1", pushHex, "sess-1"))
    #if DEBUG
    #expect(PushRegistration.buildEnvironment == .sandbox)
    #else
    #expect(PushRegistration.buildEnvironment == .production)
    #endif
    #expect((PushRegistration.Environment.sandbox.rawValue, PushRegistration.Environment.production.rawValue, PushRegistration.supported(by: []), PushRegistration.supported(by: [ProtocolV1.agentsCapability, ProtocolV1.squadsCapability]), PushRegistration.supported(by: [ProtocolV1.pushCapability])) == ("sandbox", "production", false, false, true))
    #expect((PushRegistration.isRetryable(code: nil), PushRegistration.isRetryable(code: ProtocolV1.Code.internalError), PushRegistration.isRetryable(code: ProtocolV1.Code.unpaired), PushRegistration.isRetryable(code: ProtocolV1.Code.invalidArgs), PushRegistration.isRetryable(code: ProtocolV1.Code.unknownMethod)) == (true, true, false, false, false))
    #expect([0, 1, 2, 3, 4, 5, 6, 40].map { PushRegistration.retryDelaySeconds(afterFailedAttempt: $0) } == [2, 2, 4, 8, 16, 32, 60, 60])
    let rOpen = PushRefresh.reading(linkIsLive: true, arrivalSession: "session-open", openSession: "session-open")
    #expect((rOpen, rOpen?.isEmpty, PushRefresh.reading(linkIsLive: true, arrivalSession: "other", openSession: "session-open"), PushRefresh.reading(linkIsLive: true, arrivalSession: "session-open", openSession: nil), PushRefresh.reading(linkIsLive: true, arrivalSession: nil, openSession: "session-open"), PushRefresh.reading(linkIsLive: false, arrivalSession: "session-open", openSession: "session-open")) == (.init(roster: true, questions: true, page: true), false, .init(roster: true, questions: true, page: false), .init(roster: true, questions: true, page: false), .init(roster: true, questions: true, page: false), nil))
  }
  @MainActor @Test func registrationGateAndRefusals() async throws {
    let r1 = PushRecorder(), s1 = pushStore(r1, caps: [ProtocolV1.questionListCapability, ProtocolV1.squadsCapability, ProtocolV1.forkCapability])
    #expect((await s1.registerPush(try #require(pushReq())), await r1.frames.isEmpty, s1.pushAvailable, s1.pushRegistration) == (.notSent(.hostSilent), true, false, .notSent(.hostSilent)))
    let r2 = PushRecorder(), s2 = pushStore(r2, caps: [ProtocolV1.pushCapability]), body = try #require(pushReq())
    #expect((await s2.registerPush(body), s2.pushAvailable, s2.pushRegistration) == (.registered, true, .registered))
    let f2 = await r2.frames; #expect((f2.count, f2.first == body.payload, f2.first?["liveActivityTokens"] == nil) == (1, true, true))
    let rot = PushRegistration.hex(Data([0xFE, 0xED, 0xFA, 0xCE]))
    _ = await s2.registerPush(try #require(pushReq(token: rot)))
    #expect((await r2.frames.count, await r2.frames.last?["deviceToken"]?.stringValue) == (2, rot))
    let sInt = pushStore(PushRecorder(refusal: .init(code: ProtocolV1.Code.internalError, message: "err")), caps: [ProtocolV1.pushCapability])
    let sUnk = pushStore(PushRecorder(refusal: .init(code: ProtocolV1.Code.unknownMethod, message: "no")), caps: [ProtocolV1.pushCapability])
    #expect((await sInt.registerPush(body), sInt.pushRegistration, await sUnk.registerPush(body)) == (.failed(code: ProtocolV1.Code.internalError, retryable: true), .failed(code: ProtocolV1.Code.internalError, retryable: true), .failed(code: ProtocolV1.Code.unknownMethod, retryable: false)))
    let r3 = PushRecorder(), s3 = pushStore(r3, caps: [ProtocolV1.pushCapability], link: .connecting)
    #expect((await s3.registerPush(body), await r3.frames.isEmpty, s3.pushAvailable) == (.notSent(.noLiveLink), true, false))
  }
}
