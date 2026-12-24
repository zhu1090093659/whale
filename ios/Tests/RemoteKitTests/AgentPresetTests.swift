import Foundation
import Testing
@testable import RemoteKit
@Suite("Agent preset roster (§17.1)") struct AgentPresetTests {
  @Test("a complete row keeps every field the registry sent") func parsesAFullRow() throws {
    let row = try #require(AgentPreset.parse(.object(["id": .string("liangshen"), "isDefault": .bool(true), "name": .string("亮神"), "description": .string("General-purpose builder")])))
    #expect(row.id == "liangshen")
    #expect(row.isDefault)
    #expect(row.name == "亮神")
    #expect(row.description == "General-purpose builder")
    #expect(row.broken == nil)
    #expect(row.isUsable)
    #expect(row.title == "亮神")
  }
  @Test("a row missing its optional fields is read as saying nothing, not as false loudly") func readsOptionalFieldsAsAbsent() throws {
    let row = try #require(AgentPreset.parse(.object(["id": .string("planner")])))
    #expect(row.isDefault == false)
    #expect(row.name == nil)
    #expect(row.description == nil)
    #expect(row.broken == nil)
    #expect(row.title == "planner")
    let blank = try #require(AgentPreset.parse(.object(["id": .string("planner"), "name": .string("   "), "broken": .string("")])))
    #expect(blank.name == "   ")
    #expect(blank.title == "planner")
    #expect(blank.broken == nil)
    #expect(blank.isUsable)
  }
  @Test("a broken row keeps the host's reason and cannot be composed") func keepsABrokenReason() throws {
    let row = try #require(AgentPreset.parse(.object(["id": .string("ghost"), "name": .string("Ghost"), "broken": .string("the plugin it needs is not installed")])))
    #expect(row.broken == "the plugin it needs is not installed")
    #expect(row.isUsable == false)
    #expect(row.title == "Ghost")
  }
  @Test("a row with no usable id is dropped rather than repaired") func dropsRowsWithoutAnId() {
    #expect(AgentPreset.parse(.object([:])) == nil)
    #expect(AgentPreset.parse(.object(["id": .string("")])) == nil)
    #expect(AgentPreset.parse(.object(["id": .int(7)])) == nil)
    #expect(AgentPreset.parse(.array([.string("liangshen")])) == nil)
  }
  @Test("the published body is read as a roster, in the host's own order") func parsesARoster() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("a"), "isDefault": .bool(false)]),.object(["id": .string("b"), "isDefault": .bool(true), "name": .string("B")])])])))
    #expect(roster.presets.map(\.id) == ["a", "b"])
    #expect(roster.isEmpty == false)
    #expect(roster.preset(id: "b")?.name == "B")
    #expect(roster.preset(id: "missing") == nil)
  }
  @Test("an empty registry parses into an empty roster, which is a claim the host made") func readsAnEmptyRegistry() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([])])))
    #expect(roster.isEmpty)
    #expect(roster.presets.isEmpty)
  }
  @Test("a body that is not the published answer parses into nothing at all") func refusesABodyThatIsNotARoster() {
    #expect(AgentPresetRoster.parse(.string("presets.list")) == nil)
    #expect(AgentPresetRoster.parse(.array([])) == nil)
    #expect(AgentPresetRoster.parse(.null) == nil)
    #expect(AgentPresetRoster.parse(.object([:])) == nil)
    #expect(AgentPresetRoster.parse(.object(["presets": .string("none")])) == nil)
    #expect(AgentPresetRoster.parse(.object(["presets": .null])) == nil)
  }
  @Test("rows without an id are dropped and the rest of the roster survives") func dropsUnnamedRowsOutOfTheRoster() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["isDefault": .bool(true), "name": .string("nameless")]),.object(["id": .int(3)]),.object(["id": .string("planner")]),.string("not a row")])])))
    #expect(roster.presets.map(\.id) == ["planner"])
  }
  @Test("the registry's default is preselected, and it beats the board's card default") func selectsTheRegistryDefault() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("planner"), "isDefault": .bool(false)]),.object(["id": .string("liangshen"), "isDefault": .bool(true)])])])))
    #expect(roster.selection(cardDefaultMode: "planner") == "liangshen")
    #expect(roster.selection(cardDefaultMode: nil) == "liangshen")
  }
  @Test("with no registry default the board's card default is used, but only while the roster knows it") func fallsBackToTheCardDefault() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("planner")]),.object(["id": .string("reviewer")])])])))
    #expect(roster.selection(cardDefaultMode: "reviewer") == "reviewer")
    #expect(roster.selection(cardDefaultMode: "retired") == nil)
    #expect(roster.selection(cardDefaultMode: "") == nil)
    #expect(roster.selection(cardDefaultMode: "   ") == nil)
    #expect(roster.selection(cardDefaultMode: nil) == nil)
  }
  @Test("a broken preset is never preselected, in either arm") func neverPreselectsABrokenPreset() throws {
    let brokenDefault = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("ghost"), "isDefault": .bool(true), "broken": .string("missing plugin")]),.object(["id": .string("planner")])])])))
    #expect(brokenDefault.selection(cardDefaultMode: "planner") == "planner")
    #expect(brokenDefault.selection(cardDefaultMode: nil) == nil)
    let brokenFallback = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("ghost"), "broken": .string("missing plugin")])])])))
    #expect(brokenFallback.selection(cardDefaultMode: "ghost") == nil)
  }
  @Test("no default and no known card default preselects nothing, which leaves the field alone") func selectsNothingWhenNeitherNamesOne() throws {
    let roster = try #require(AgentPresetRoster.parse(.object(["presets": .array([.object(["id": .string("planner")])])])))
    #expect(roster.selection(cardDefaultMode: nil) == nil)
    #expect(AgentPresetRoster(presets: []).selection(cardDefaultMode: "planner") == nil)
  }
  @Test("presets.list carries an empty request and nothing around it") func presetsListFrameShape() throws {
    let text = try Envelope.request(id: 9, method: ProtocolV1.Method.presetsList, payload: .object([:]))
    #expect(text == #"{"id":9,"m":"presets.list","p":{},"t":"req"}"#)
  }
  @Test("no frame leaves this store for a host that announced no agents.v1") @MainActor func refusesBeforeTheFrame() async {
    let store = makeTestStore(log: EventLog(fileStem: "agent-preset-tests"))
    await store.loadAgentPresets()
    #expect(store.agentPresets == nil)
    #expect(store.agentPresetFailure?.contains("agents.v1") == true)
    #expect(store.hostCapabilities.isEmpty)
  }
  @Test("a second caller waits for the read in flight, sees its roster, and costs no second frame") @MainActor func awaitsTheReadInFlight() async {
    let log = EventLog(fileStem: "agent-preset-tests")
    let client = BridgeClient(configuration: BridgeConfiguration(origin: URL(string: "ws://127.0.0.1:1")!), log: log)
    let spy = PresetsSpy()
    let store = SessionStore(client: client, log: log, secrets: SecretStore(service: "dev.dsh.Whale.tests"), cache: nil, presetsTransport: spy)
    store.hostCapabilitiesFixture = [ProtocolV1.agentsCapability]
    await store.adoptLink(.live(paired: true))
    let first = Task { await store.loadAgentPresets() }
    await spy.waitForFirstCall()
    await store.loadAgentPresets()
    #expect(store.agentPresets?.presets.map(\.id) == ["planner", "xundong"])
    #expect(store.agentPresetFailure == nil)
    await first.value
    #expect(await spy.callCount() == 1)
  }
}
private actor PresetsSpy: SessionPresetsTransport {
  private var calls = 0
  private var firstCallWaiters: [CheckedContinuation<Void, Never>] = []
  func listPresets() async throws -> JSONValue {
    calls += 1
    if calls == 1 {
      let waiters = firstCallWaiters
      firstCallWaiters = []
      for waiter in waiters { waiter.resume() }
    }
    try await Task.sleep(for: .milliseconds(120))
    return .object(["presets": .array([.object(["id": .string("planner")]),.object(["id": .string("xundong"), "isDefault": .bool(true), "name": .string("寻冬")])])])
  }
  func callCount() -> Int { calls }
  func waitForFirstCall() async {
    if calls > 0 { return }
    await withCheckedContinuation { firstCallWaiters.append($0) }
  }
}
