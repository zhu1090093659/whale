import Foundation
import Testing
@testable import RemoteKit
private actor CommandRecorder: SessionCommandTransport {
  private var lists: [String] = []
  private var lines: [String] = []
  private let catalog: JSONValue
  private let known: Set<String>
  private let refuses: Bool
  private let unavailable: Bool
  init(catalog: JSONValue, known: Set<String> = [], refuses: Bool = false, unavailable: Bool = false) {
    self.catalog = catalog
    self.known = known
    self.refuses = refuses
    self.unavailable = unavailable
  }
  func sessionCommands(sessionID: String) async throws -> JSONValue {
    lists.append(sessionID)
    try refuseIfNeeded()
    return catalog
  }
  func runSessionCommand(sessionID: String, line: String) async throws -> JSONValue {
    lines.append(line)
    try refuseIfNeeded()
    return .object(["matched": .bool(known.contains(line))])
  }
  private func refuseIfNeeded() throws {
    if unavailable { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.commandsUnavailable, message: "session.commands: the harness has no such command")) }
    if refuses { throw BridgeRequestFailure.refused(BridgeFailure(code: ProtocolV1.Code.internalError, message: "the host threw")) }
  }
  var listCalls: [String] { lists }
  var commandCalls: [String] { lines }
}
private actor PromptRecorder: SessionPromptTransport {
  private var payloads: [JSONValue] = []
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    payloads.append(payload)
    return .object(["accepted": .bool(true)])
  }
  var count: Int { payloads.count }
  var texts: [String] { payloads.compactMap { $0["text"]?.stringValue } }
}
private func item(_ name: String, _ kind: String, _ line: String, _ description: String = "d")
  -> JSONValue
{ .object(["name": .string(name), "description": .string(description), "kind": .string(kind), "line": .string(line)]) }
@Suite("slash catalog wire") struct SlashCatalogWireTests {
  @Test("hello declares commands.v1 last, and no earlier position moved") func helloDeclaresIt() throws {
    #expect(ProtocolV1.commandsCapability == "commands.v1")
    #expect(ProtocolV1.Method.sessionCommands == "session.commands")
    #expect(ProtocolV1.Method.sessionCommand == "session.command")
    #expect(ProtocolV1.clientCapabilities.contains(ProtocolV1.commandsCapability))
    #expect(ProtocolV1.clientCapabilities.dropLast(24).last == ProtocolV1.commandsCapability)
    #expect(ProtocolV1.clientCapabilities.dropLast(25).last == ProtocolV1.forkCapability)
    let text = try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload)
    #expect(text.contains(#""session.fork.v1","commands.v1","questions.list.v1","workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"]"#))
  }
  @Test("the two request bodies carry exactly the keys the contract names") func requestBodies() throws {
    #expect(SessionCommandsRequest.listPayload(sessionID: "s1") == .object(["sessionId": .string("s1")]))
    #expect(SessionCommandsRequest.commandPayload(sessionID: "s1", line: "/compact ") == .object(["sessionId": .string("s1"), "line": .string("/compact ")]))
    let text = try Envelope.request(id: 7, method: ProtocolV1.Method.sessionCommand, payload: SessionCommandsRequest.commandPayload(sessionID: "s1", line: "/compact "))
    #expect(text == #"{"id":7,"m":"session.command","p":{"line":"/compact ","sessionId":"s1"},"t":"req"}"#)
  }
  @Test("both kinds decode, the line arrives byte for byte, and the order is the host's") func decodesBothKinds() {
    let payload = JSONValue.object(["sessionId": .string("s1"), "items": .array([item("review", "command", "/review ", "Read the working tree"), item("adversarial-acceptance", "skill", "/adversarial-acceptance ", "Review before delivery"), item("compact", "command", "/compact ")])])
    let catalog = SlashCommandCatalog.parse(payload, expecting: "s1")
    #expect(catalog?.sessionID == "s1")
    #expect(catalog?.items.map(\.name) == ["review", "adversarial-acceptance", "compact"])
    #expect(catalog?.items.map(\.kind) == [.command, .skill, .command])
    #expect(catalog?.items.first?.line == "/review ")
    #expect(catalog?.items.first?.description == "Read the working tree")
    #expect(catalog?.commands.map(\.name) == ["review", "compact"])
    #expect(catalog?.skills.map(\.name) == ["adversarial-acceptance"])
  }
  @Test("a kind this build has never seen is kept, not dropped") func keepsAnUnknownKind() {
    let payload = JSONValue.object(["sessionId": .string("s1"), "items": .array([item("prompt-pack", "pack", "/prompt-pack ")])])
    let catalog = SlashCommandCatalog.parse(payload, expecting: "s1")
    #expect(catalog?.items.count == 1)
    #expect(catalog?.items.first?.kind == .other("pack"))
    #expect(catalog?.items.first?.kind.heading == "pack")
    #expect(catalog?.commands.isEmpty == true)
    #expect(catalog?.skills.isEmpty == true)
    #expect(catalog?.others.map(\.name) == ["prompt-pack"])
  }
  @Test("an answer that is not a catalog for this session is refused") func refusesUnusableAnswers() {
    #expect(SlashCommandCatalog.parse(.object(["sessionId": .string("s1")]), expecting: "s1") == nil)
    #expect(SlashCommandCatalog.parse(.object(["items": .string("nope")]), expecting: "s1") == nil)
    #expect(SlashCommandCatalog.parse(.object(["sessionId": .string("s2"), "items": .array([])]), expecting: "s1") == nil)
    let partial = SlashCommandCatalog.parse(
      .object(["sessionId": .string("s1"), "items": .array([.object(["name": .string("nameless-command")]),.object(["line": .string("/nameless ")]),.object(["name": .string(""), "line": .string("/blank ")]),.object(["name": .string("compact"), "kind": .string("command"), "line": .string("/compact ")])])]),
      expecting: "s1")
    #expect(partial?.items.map(\.name) == ["compact"])
    #expect(partial?.items.first?.description == "")
  }
  @Test("the line rule is the same one the composer and the send path judge") func lineRule() {
    #expect(SlashCommandLine.isCandidate("/compact "))
    #expect(SlashCommandLine.isCandidate("   /compact"))
    #expect(SlashCommandLine.isCandidate("/"))
    #expect(!SlashCommandLine.isCandidate("hello /compact"))
    #expect(!SlashCommandLine.isCandidate(""))
    #expect(SlashCommandLine.wireLine("  /compact  ") == "/compact")
  }
}
@Suite("slash catalog store") @MainActor struct SlashCatalogStoreTests {
  private func makeStore(commands: CommandRecorder, prompt: PromptRecorder, capabilities: Set<String>) -> SessionStore {
    let store = makeTestStore(log: EventLog(fileStem: "commands-tests"), readTransport: EmptyBaseline(), commandTransport: commands, promptTransport: prompt, topicThreadDefaults: scratchDefaults("commands"))
    store.armLinkForAutomation(.live(paired: false), capabilities: capabilities)
    return store
  }
  @Test("a host that never announced commands.v1 is asked nothing and shows no key") func capabilityGatesEveryFrame() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), known: ["/compact"])
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "s1")
    #expect(store.commandsAvailable == false)
    await store.loadCommands()
    #expect(await commands.listCalls.isEmpty)
    #expect(store.commands == nil)
    #expect(store.commandFailure == nil)
    #expect(await store.send("/compact ") == true)
    #expect(await commands.commandCalls.isEmpty)
    #expect(await prompt.texts == ["/compact"])
  }
  @Test("the announcement is what makes the catalog readable") func readsTheCatalogOnOpen() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 3))
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(store.commandsAvailable)
    await store.loadCommands()
    #expect(await commands.listCalls == ["s1"])
    #expect(store.commands?.items.count == 5)
    #expect(store.commands?.commands.count == 3)
    #expect(store.commands?.skills.count == 2)
    #expect(store.commandFailure == nil)
  }
  @Test("an answer this build cannot read draws a sentence, not an empty panel") func saysWhyTheCatalogIsMissing() async {
    let commands = CommandRecorder(catalog: .object(["sessionId": .string("s1")]))
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    await store.loadCommands()
    #expect(store.commands == nil)
    #expect(store.commandFailure != nil)
    #expect(store.composerError == nil)
  }
  @Test("a matched command clears the draft and no prompt follows it") func matchedCommandStopsBeforeThePrompt() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), known: ["/compact"])
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(await store.send("  /compact  ") == true)
    #expect(await commands.commandCalls == ["/compact"])
    #expect(await prompt.count == 0)
    #expect(store.transcript.isEmpty)
    #expect(store.composerError == nil)
    #expect(store.turnRunning == false)
  }
  @Test("an unmatched line is the message it also is") func unmatchedLineGoesOutAsAPrompt() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), known: ["/compact"])
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(await store.send("/notacommand with words") == true)
    #expect(await commands.commandCalls == ["/notacommand with words"])
    #expect(await prompt.texts == ["/notacommand with words"])
    #expect(store.composerError == nil)
  }
  @Test("an ordinary draft never touches the command method") func ordinaryTextKeepsTodayPath() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2))
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(await store.send("  hello there  ") == true)
    #expect(await commands.commandCalls.isEmpty)
    #expect(await prompt.texts == ["hello there"])
  }
  @Test("a host with no endpoint at all loses the entry instead of reporting a failure") func unavailableEndpointWithdrawsTheEntry() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), unavailable: true)
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(store.commandsAvailable)
    await store.loadCommands()
    #expect(store.commandsAvailable == false)
    #expect(store.commands == nil)
    #expect(store.commandFailure == nil)
    #expect(store.composerError == nil)
  }
  @Test("a line on such a host goes out as the message it also is") func unavailableEndpointFallsBackToThePrompt() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), unavailable: true)
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(await store.send("/compact ") == true)
    #expect(await commands.commandCalls == ["/compact"])
    #expect(await prompt.texts == ["/compact"])
    #expect(store.commandsAvailable == false)
    #expect(store.composerError == nil)
  }
  @Test("a command that answers nothing sends nothing else") func refusedCommandStopsTheSend() async {
    let commands = CommandRecorder(catalog: CommandsFixture.catalog(sessionID: "s1", commands: 2), refuses: true)
    let prompt = PromptRecorder()
    let store = makeStore(commands: commands, prompt: prompt, capabilities: [ProtocolV1.commandsCapability])
    await store.open(sessionID: "s1")
    #expect(await store.send("/compact ") == false)
    #expect(await prompt.count == 0)
    #expect(store.composerError?.contains("session.command") == true)
  }
}
