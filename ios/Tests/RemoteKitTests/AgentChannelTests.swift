import Foundation
import Testing
@testable import RemoteKit
@Suite("Agent channel (§17)") struct AgentChannelTests {
  @Test("the method names are the ones §17.1 publishes") func methodNames() {
    #expect(ProtocolV1.Method.presetsList == "presets.list")
    #expect(ProtocolV1.Method.sessionCreate == "session.create")
  }
  @Test("the capability name is the one §17.2 publishes") func capabilityName() { #expect(ProtocolV1.agentsCapability == "agents.v1") }
  @Test("hello declares agents.v1 right after deep-history.v1, with no earlier position moved") func helloDeclaresTheAgentChannel() throws {
    #expect(ProtocolV1.clientCapabilities.contains(ProtocolV1.agentsCapability))
    #expect(ProtocolV1.clientCapabilities.dropLast(29).last == ProtocolV1.agentsCapability)
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(#"session.deep-history.v1","agents.v1","approvals.v1","frame.deflate.v1","session.snapshot.since.v1","session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
  }
  @Test("a hello reply that serves the channel is read as declaring agents.v1") func readsDeclaredCapability() {
    let reply: JSONValue = .object(["proto": .int(1), "minor": .int(7), "server": .string("dsh-remote-bridge"), "capabilities": .array([.string("session.snapshot.trim.v1"),.string("agents.v1"),.string("session.deep-history.v1")]), "auth": .string("paired")])
    let declared = BridgeClient.parseHostCapabilities(reply)
    #expect(declared.contains(ProtocolV1.agentsCapability))
    #expect(declared.count == 3)
  }
  @Test("a host that predates the channel is read as not declaring it") func readsAnOlderHost() {
    let reply: JSONValue = .object(["proto": .int(1), "minor": .int(5), "capabilities": .array([.string("session.snapshot.trim.v1"),.string("jobs.v1")])])
    let declared = BridgeClient.parseHostCapabilities(reply)
    #expect(declared.contains(ProtocolV1.agentsCapability) == false)
    #expect(declared.count == 2)
  }
  @Test("a reply with no usable capability list declares nothing") func readsAMalformedReply() {
    #expect(BridgeClient.parseHostCapabilities(.object([:])).isEmpty)
    #expect(BridgeClient.parseHostCapabilities(.object(["capabilities": .string("agents.v1")])).isEmpty)
    #expect(BridgeClient.parseHostCapabilities(.object(["capabilities": .array([.int(1), .null])])).isEmpty)
  }
  @Test("session.create carries the request itself, with no key invented around it") func createFrameShape() throws {
    let text = try Envelope.request(id: 7, method: ProtocolV1.Method.sessionCreate, payload: .object([:]))
    #expect(text == #"{"id":7,"m":"session.create","p":{},"t":"req"}"#)
  }
  @Test("a create answer is read for its session id and nothing else") func readsCreatedSessionID() {
    #expect(SessionStore.createdSessionID(in: .object(["sessionId": .string("session-c25c7e46"), "agentPreset": .string("liangshen")])) == "session-c25c7e46")
    #expect(SessionStore.createdSessionID(in: .object([:])) == nil)
    #expect(SessionStore.createdSessionID(in: .object(["sessionId": .string("")])) == nil)
    #expect(SessionStore.createdSessionID(in: .object(["sessionId": .int(3)])) == nil)
  }
  @Test("no frame leaves this store for a host that announced no agents.v1") @MainActor func refusesBeforeTheFrame() async {
    let store = makeTestStore(log: EventLog(fileStem: "agent-channel-tests"))
    let outcome = await store.createSession()
    #expect(outcome.sessionID == nil)
    #expect(outcome.report == "This host can't create sessions")
    #expect(store.createUnavailableDiagnostic?.contains("agents.v1") == true)
    #expect(store.hostCapabilities.isEmpty)
  }
}
