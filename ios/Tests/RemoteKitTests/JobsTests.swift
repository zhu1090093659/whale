import Foundation
import Testing
@testable import RemoteKit
@Suite("background jobs") @MainActor struct JobsTests {
  @Test("a session-scoped read adopts the box and counts the work still going") func adoptsASessionBox() async throws {
    let fake = FakeJobsTransport(answers: [.success(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "running"), JobsFixtures.job(id: "j2", status: "stopping"), JobsFixtures.job(id: "j3", status: "completed")]))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    #expect(store.availability == .available)
    #expect(store.scope == .session)
    #expect(store.sessionID == "s1")
    #expect(store.jobs.map(\.id) == ["j1", "j2", "j3"])
    #expect(store.activeCount == 2)
    #expect(store.errorMessage == nil)
    let calls = await fake.calls
    #expect(calls == [FakeJobsTransport.Call(scope: .session, sessionID: "s1")])
  }
  @Test("the unowned read carries no session id, because it is not a total") func unownedOmitsTheSessionID() async throws {
    #expect(JobsRequest.payload(scope: .unowned, sessionID: "s1") == .object([:]))
    #expect(JobsRequest.payload(scope: .session, sessionID: "s1") == .object(["sessionId": .string("s1")]))
    #expect(JobsRequest.payload(scope: .session, sessionID: nil) == .object([:]))
    let fake = FakeJobsTransport(answers: [.success(JobsFixtures.box(scope: .unowned, sessionID: nil, jobs: [JobsFixtures.job(id: "u1", status: "running", owner: nil)]))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .unowned)
    #expect(store.jobs.map(\.id) == ["u1"])
    #expect(store.sessionID == nil)
    let calls = await fake.calls
    #expect(calls == [FakeJobsTransport.Call(scope: .unowned, sessionID: nil)])
  }
  @Test("a session-scoped read with no session is refused locally, not sent") func refusesASessionReadWithNoSession() async {
    let fake = FakeJobsTransport(answers: [])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: nil)
    #expect(await fake.calls.isEmpty)
    #expect(store.jobs.isEmpty)
  }
  @Test("unknown-method is a fact about the host, not a failure") func unknownMethodMeansNoJobs() async {
    let fake = FakeJobsTransport(answers: [.failure(BridgeFailure(code: ProtocolV1.Code.unknownMethod, message: "jobs.list: no such method"))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    #expect(store.availability == .unavailable("unknown-method"))
    #expect(store.availability.isUnavailable)
    #expect(store.errorMessage == nil)
    #expect(store.jobs.isEmpty)
    store.noteEvent(topic: ProtocolV1.Topic.jobsChanged, payload: JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "late", status: "running")]))
    #expect(store.jobs.isEmpty)
    #expect(store.availability == .unavailable("unknown-method"))
  }
  @Test("a refusal that is not the capability gap is reported in the host's words") func otherRefusalsAreFailures() async {
    let fake = FakeJobsTransport(answers: [.failure(BridgeFailure(code: ProtocolV1.Code.internalError, message: "the scheduler threw"))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    #expect(store.availability == .unknown)
    #expect(store.errorMessage == "jobs.list: internal — the scheduler threw")
  }
  @Test("a job with no id is dropped instead of drawn as a blank row") func dropsAJobWithoutAnID() {
    let box = JobsBox.parse(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "running"),.object(["kind": .string("pty"), "label": .string("nameless"), "status": .string("running")])]))
    #expect(box?.jobs.map(\.id) == ["j1"])
  }
  @Test("a status this build has never seen is kept verbatim and is not work") func keepsAnUnknownStatus() {
    let box = JobsBox.parse(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "paused")]))
    let job = box?.jobs.first
    #expect(job?.status == .other("paused"))
    #expect(job?.status.word == "paused")
    #expect(job?.isActive == false)
    #expect(box?.jobs.filter(\.isActive).isEmpty == true)
  }
  @Test("jobs.changed replaces the list of the scope it names") func anEventReplacesItsScope() async {
    let fake = FakeJobsTransport(answers: [.success(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "running")]))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    store.noteEvent(topic: ProtocolV1.Topic.jobsChanged, payload: JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j2", status: "failed")]))
    #expect(store.jobs.map(\.id) == ["j2"])
    #expect(store.activeCount == 0)
  }
  @Test("an event for a scope this phone never asked about changes nothing") func ignoresAnUnrequestedScope() async {
    let fake = FakeJobsTransport(answers: [.success(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "running")]))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    store.noteEvent(topic: ProtocolV1.Topic.jobsChanged, payload: JobsFixtures.box(scope: .unowned, sessionID: nil, jobs: [JobsFixtures.job(id: "u1", status: "running", owner: nil)]))
    store.noteEvent(topic: ProtocolV1.Topic.jobsChanged, payload: JobsFixtures.box(scope: .session, sessionID: "s2", jobs: [JobsFixtures.job(id: "other", status: "running")]))
    #expect(store.jobs.map(\.id) == ["j1"])
  }
  @Test("the two scopes are never added together") func theScopesAreTwoAnswers() async {
    let fake = FakeJobsTransport(answers: [.success(JobsFixtures.box(scope: .session, sessionID: "s1", jobs: [JobsFixtures.job(id: "j1", status: "running"), JobsFixtures.job(id: "j2", status: "running")])),.success(JobsFixtures.box(scope: .unowned, sessionID: nil, jobs: [JobsFixtures.job(id: "u1", status: "running", owner: nil)]))])
    let store = JobsStore(transport: fake)
    await store.load(scope: .session, sessionID: "s1")
    #expect(store.jobs.count == 2)
    await store.load(scope: .unowned)
    #expect(store.jobs.map(\.id) == ["u1"])
    #expect(store.activeCount == 1)
  }
  @Test("a box that names no scope is not attributed to either side") func refusesAnAttributelessBox() {
    let body: JSONValue = .object(["sessionId": .string("s1"), "jobs": .array([JobsFixtures.job(id: "j1", status: "running")])])
    #expect(JobsBox.parse(body) == nil)
  }
  @Test("elapsed runs to the finish stamp, and to now while the job is going") func elapsedReadsTheStamps() {
    let running = JobView.parse(JobsFixtures.job(id: "j1", status: "running", startedAt: 1_000_000, finishedAt: nil))
    let finished = JobView.parse(JobsFixtures.job(id: "j2", status: "completed", startedAt: 1_000_000, finishedAt: 1_090_000))
    let now = Date(timeIntervalSince1970: 1_060)
    #expect(running?.elapsed(now: now) == 60)
    #expect(finished?.elapsed(now: now) == 90)
    #expect(JobView.parse(JobsFixtures.job(id: "j3", status: "running"))?.elapsed() == nil)
  }
  @Test("the store's title falls back to the kind and the id's tail") func titleFallsBackToTheID() {
    #expect(JobView.parse(JobsFixtures.job(id: "job-123456789", status: "running", label: "make check"))?.title == "make check")
    #expect(JobView.parse(JobsFixtures.job(id: "job-123456789", status: "running", label: ""))?.title == "pty 23456789")
  }
}
actor FakeJobsTransport: JobsTransport {
  struct Call: Sendable, Equatable {
    var scope: JobScope
    var sessionID: String?
  }
  private var answers: [Result<JSONValue, BridgeFailure>]
  private(set) var calls: [Call] = []
  init(answers: [Result<JSONValue, BridgeFailure>]) { self.answers = answers }
  func jobsList(scope: JobScope, sessionID: String?) async throws -> JSONValue {
    calls.append(Call(scope: scope, sessionID: sessionID))
    guard !answers.isEmpty else { throw BridgeRequestFailure.notConnected }
    switch answers.removeFirst() {
    case .success(let body): return body
    case .failure(let failure): throw BridgeRequestFailure.refused(failure)
    }
  }
}
enum JobsFixtures {
  static func box(scope: JobScope, sessionID: String?, jobs: [JSONValue]) -> JSONValue {
    var body: [String: JSONValue] = ["scope": .string(scope.rawValue), "jobs": .array(jobs)]
    if let sessionID { body["sessionId"] = .string(sessionID) }
    return .object(body)
  }
  static func job(id: String, status: String, label: String = "make check", kind: String = "pty", owner: String? = "s1", startedAt: Double? = nil, finishedAt: Double? = nil) -> JSONValue {
    var body: [String: JSONValue] = ["id": .string(id), "kind": .string(kind), "label": .string(label), "status": .string(status)]
    if let owner { body["ownerSessionId"] = .string(owner) }
    if let startedAt { body["startedAt"] = .int(Int(startedAt)) }
    if let finishedAt { body["finishedAt"] = .int(Int(finishedAt)) }
    return .object(body)
  }
}
