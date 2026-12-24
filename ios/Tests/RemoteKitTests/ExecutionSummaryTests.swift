import Foundation
import Testing
@testable import RemoteKit
@Suite("execution summary") struct ExecutionSummaryTests {
  private func execution(id: String = "e1", _ extra: [String: JSONValue] = [:]) -> JSONValue {
    .object(["id": .string(id), "sessionId": .string("s1"), "startedAt": .int(1_757_000_050_000), "endedAt": .int(1_757_000_060_000), "result": .string("succeeded")].merging(extra) { _, added in added })
  }
  private func summary(text: JSONValue, seq: JSONValue? = .int(1)) -> JSONValue {
    var object: [String: JSONValue] = ["text": text]
    if let seq { object["seq"] = seq }
    return .object(object)
  }
  private func task(_ executions: [JSONValue]) -> JSONValue {
    .object(["id": .string("t1"), "title": .string("Bo · protocol research"), "description": .string(""), "prompt": .string("Read the wire before writing it down."), "status": .string("todo"), "executions": .array(executions)])
  }
  @Test("carries the recorded body and its event seq") func carriesTheRecordedBody() throws {
    let body = "Landed the fix.\n\nWhat I left: nothing outstanding."
    let parsed = try #require(BoardExecution.parse(execution(["summary": summary(text: .string(body), seq: .int(1_284))])))
    #expect(parsed.id == "e1")
    #expect(parsed.result == "succeeded")
    #expect(parsed.summary?.text == body)
    #expect(parsed.summary?.seq == 1_284)
  }
  @Test("an execution with no summary parses with none, not with an empty one") func absenceIsNotAnEmptyBody() throws {
    let parsed = try #require(BoardExecution.parse(execution()))
    #expect(parsed.summary == nil)
    #expect(parsed.id == "e1")
    #expect(parsed.sessionID == "s1")
    #expect(parsed.endedAt == 1_757_000_060_000)
    #expect(parsed.result == "succeeded")
  }
  @Test("an empty body stays an empty body") func emptyBodyStaysAnEmptyBody() throws {
    let parsed = try #require(BoardExecution.parse(execution(["summary": summary(text: .string(""), seq: .int(7))])))
    #expect(parsed.summary?.text == "")
    #expect(parsed.summary?.seq == 7)
    #expect(parsed.summary != nil)
  }
  @Test("a body that is not a string costs the summary and nothing else") func bodyThatIsNotAStringIsDropped() throws {
    let bodies: [JSONValue] = [.int(42), .bool(true), .null, .object(["text": .string("nested")])]
    for body in bodies {
      let parsed = try #require(BoardExecution.parse(execution(["summary": summary(text: body, seq: .int(3))])))
      #expect(parsed.summary == nil)
      #expect(parsed.id == "e1")
      #expect(parsed.result == "succeeded")
    }
  }
  @Test("a body with no event seq is not citeable, so it is dropped") func bodyWithoutAnEventSeqIsDropped() throws {
    let parsed = try #require(BoardExecution.parse(execution(["summary": summary(text: .string("Landed."), seq: nil)])))
    #expect(parsed.summary == nil)
    #expect(parsed.id == "e1")
    #expect(parsed.endedAt == 1_757_000_060_000)
  }
  @Test("a summary that is not an object is dropped, whatever it is") func summaryThatIsNotAnObjectIsDropped() throws {
    let shapes: [JSONValue] = [.string("Landed."), .int(1), .array([]), .bool(false), .null]
    for shape in shapes {
      let parsed = try #require(BoardExecution.parse(execution(["summary": shape])))
      #expect(parsed.summary == nil)
      #expect(parsed.result == "succeeded")
    }
  }
  @Test("a body over the host's cap is kept exactly as the record holds it") func longBodyIsKeptVerbatim() throws {
    let kept = String(repeating: "x", count: 4_000)
    let recorded = "[truncated 1,240 chars]\n" + kept
    let parsed = try #require(BoardExecution.parse(execution(["summary": summary(text: .string(recorded), seq: .int(9_001))])))
    #expect(parsed.summary?.text == recorded)
    #expect(parsed.summary?.text.count == recorded.count)
    #expect(parsed.summary?.text.hasPrefix("[truncated 1,240 chars]\n") == true)
    #expect(parsed.summary?.seq == 9_001)
  }
  @Test("a malformed summary leaves its siblings, the task and the snapshot intact") func malformedSummaryCostsOnlyTheSummary() throws {
    let tasks = [task([execution(id: "bad", ["summary": summary(text: .int(1), seq: .int(2))]), execution(id: "good", ["summary": summary(text: .string("Second run."), seq: .int(9))]), execution(id: "none")]), BoardFixtures.task(id: "t2", status: "done")]
    let snapshot = try #require(BoardSnapshot.parseResponse(BoardFixtures.snapshot(revision: 3, tasks: tasks)))
    #expect(snapshot.revision == 3)
    #expect(snapshot.tasks.count == 2)
    let parsed = try #require(snapshot.task(id: "t1"))
    #expect(parsed.executions.count == 3)
    #expect(parsed.executions[0].summary == nil)
    #expect(parsed.executions[0].id == "bad")
    #expect(parsed.executions[1].summary?.text == "Second run.")
    #expect(parsed.executions[1].summary?.seq == 9)
    #expect(parsed.executions[2].summary == nil)
    #expect(snapshot.task(id: "t2")?.id == "t2")
  }
}
