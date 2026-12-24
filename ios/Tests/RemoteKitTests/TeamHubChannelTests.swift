import Foundation
import Testing
@testable import RemoteKit
@Suite("team-hub channel (§9)") struct TeamHubChannelTests {
  private let F = TeamHubFixture.self
  private func channel(_ factory: ScriptedSocketFactory, sinceSeq: Int = 0) -> TeamHubChannel {
    TeamHubChannel(client: TeamHubClient(baseURL: F.baseURL, transport: RecordingTeamHubTransport()), teamID: F.teamID, token: "access-token", sinceSeq: sinceSeq, factory: factory)
  }
  @Test func frameCodecAndCursor() throws {
    if case .event(let e) = try TeamHubFrameCodec.decode(F.commentCreatedFrame) {
      #expect((e.seq, e.name, e.rawName, e.timestampMilliseconds, e.payload["comment"]?["content"]?.stringValue?.contains("check the error path") == true) == (5, .commentCreated, "comment.created", F.nowMilliseconds, true))
    } else { Issue.record("expected event") }
    #expect(try TeamHubFrameCodec.decode(F.resyncFrame) == .resyncRequired(reason: "buffer overflow", latestSeq: 4096))
    #expect(try TeamHubFrameCodec.decode(F.pongFrame) == .pong(timestampMilliseconds: F.nowMilliseconds))
    #expect(try TeamHubFrameCodec.decode(#"{"t":"something.new","x":1}"#) == .ignored(type: "something.new"))
    #expect(throws: TeamHubError.self) { try TeamHubFrameCodec.decode(#"{"t":"event","event":"issue.created","payload":{}}"#) }
    #expect(throws: TeamHubError.self) { try TeamHubFrameCodec.decode("not json") }
    let ping = try #require(try JSONSerialization.jsonObject(with: Data(TeamHubFrameCodec.ping(timestampMilliseconds: F.nowMilliseconds).utf8)) as? [String: Any])
    let resume = try #require(try JSONSerialization.jsonObject(with: Data(TeamHubFrameCodec.resume(sinceSeq: 41).utf8)) as? [String: Any])
    #expect((ping["t"] as? String, ping["ts"] as? Int, resume["t"] as? String, resume["since_seq"] as? Int) == ("ping", F.nowMilliseconds, "resume", 41))
    var c = TeamHubCursor()
    #expect((c.accept(1), c.accept(2), c.accept(2), c.accept(5), c.lastSeq, c.accept(6)) == (.applied, .applied, .duplicate, .gap(expected: 3, received: 5), 5, .applied))
    var c2 = TeamHubCursor(lastSeq: 12); c2.requireResync()
    #expect((c2.lastSeq, c2.resyncCount) == (0, 1))
  }
  @Test func reconnectDuplicateResyncAndPingResume() async throws {
    let f1 = ScriptedSocketFactory([[.text(F.commentCreatedFrame), .text(F.questionCreatedFrame)], []])
    let ch1 = channel(f1), first = try await ch1.connect()
    #expect(queryMap(first)["since_seq"] == "0")
    _ = try await ch1.receive(); _ = try await ch1.receive()
    #expect(await ch1.sinceSeq == 6)
    _ = try await ch1.connect()
    #expect((f1.urls.count, queryMap(f1.lastURL)["since_seq"], f1.madeSockets.count, f1.madeSockets[0].isClosed) == (2, "6", 2, true))
    let ch2 = channel(ScriptedSocketFactory([[.text(F.commentCreatedFrame), .text(F.commentCreatedFrame)]]))
    _ = try await ch2.connect()
    if case .event = try await ch2.receive() {} else { Issue.record("first copy expected") }
    #expect(try await ch2.receive() == .ignored(type: "duplicate 5"))
    #expect(await ch2.sinceSeq == 5)
    let f3 = ScriptedSocketFactory([[.text(F.commentCreatedFrame), .text(F.resyncFrame)], []])
    let ch3 = channel(f3, sinceSeq: 4); _ = try await ch3.connect(); _ = try await ch3.receive()
    #expect(await ch3.sinceSeq == 5)
    if case .resyncRequired = try await ch3.receive() {} else { Issue.record("resync expected") }
    #expect((await ch3.sinceSeq, await ch3.resyncCount) == (0, 1))
    _ = try await ch3.connect(); #expect(queryMap(f3.lastURL)["since_seq"] == "0")
    let f4 = ScriptedSocketFactory([[.text(F.commentCreatedFrame), .text(F.pongFrame)]])
    let ch4 = channel(f4); _ = try await ch4.connect(); _ = try await ch4.receive()
    try await ch4.ping(at: F.now); try await ch4.resume()
    let sent = try #require(f4.madeSockets.first?.sent)
    #expect((sent.count, sent[0].contains("\"ping\""), sent[1].contains("\"resume\""), sent[1].contains("\"since_seq\":5")) == (2, true, true, true))
  }
  @Test func closedAndCloseCodesSurfaceErrors() async throws {
    for msg in [TeamHubSocketMessage.closed(code: nil, reason: "the host went away"), .closed(code: .rateLimited, reason: nil)] {
      let ch = channel(ScriptedSocketFactory([[msg]])); _ = try await ch.connect()
      await #expect(throws: TeamHubError.self) { try await ch.receive() }
    }
    let ch = channel(ScriptedSocketFactory([[.closed(code: .payloadTooLarge, reason: nil)]])); _ = try await ch.connect()
    do { _ = try await ch.receive(); Issue.record("1009 must surface") }
    catch let e as TeamHubError { #expect(e.errorDescription?.contains("frame too large") == true) }
  }
}
