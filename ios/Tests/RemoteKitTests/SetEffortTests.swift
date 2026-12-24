import Foundation
import Testing
@testable import RemoteKit
@Suite("session.setEffort codec") struct SetEffortWireTests {
  private var answer: JSONValue {
    .object([
      "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("high")]),
      "groups": .array([.object([
          "id": .string("deepseek"),
          "name": .string("DeepSeek"),
          "models": .array([
            .object(["id": .string("deepseek-v4"), "name": .string("DeepSeek V4"), "reasoning": .object(["efforts": .array([.object(["id": .string("low"), "name": .string("Low")]),.object(["id": .string("high"), "name": .string("High")])]), "defaultEffort": .string("high")]), "preferredEffort": .string("low")]),
            .object(["id": .string("deepseek-lite"), "name": .string("DeepSeek Lite")]),
          ]),
        ]),
      ]),
    ])
  }
  private func parsed() -> ModelCatalog { ModelCatalog.parse(answer) ?? ModelCatalog(current: ModelSelection(provider: "", model: "")) }
  @Test("preferredEffort rides on the row, and its absence is no gear rather than an empty one") func preferredEffortParses() {
    let catalog = parsed()
    #expect(catalog.groups[0].models[0].preferredEffort == "low")
    #expect(catalog.groups[0].models[0].reasoning?.defaultEffort == "high")
    #expect(catalog.preferredEffort(provider: "deepseek", model: "deepseek-v4") == "low")
    #expect(catalog.groups[0].models[1].preferredEffort == nil)
    #expect(catalog.preferredEffort(provider: "deepseek", model: "deepseek-lite") == nil)
    #expect(catalog.preferredEffort(provider: "deepseek", model: "nowhere") == nil)
  }
  @Test("a payload written before this key existed parses to exactly what it did before") func oldPayloadIsUnchanged() {
    let old = JSONValue.object([
      "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("high")]),
      "default": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4")]),
      "groups": .array([.object([
          "id": .string("deepseek"),
          "name": .string("DeepSeek"),
          "models": .array([.object(["id": .string("deepseek-v4"), "name": .string("DeepSeek V4"), "description": .string("the long one"), "reasoning": .object(["efforts": .array([.object(["id": .string("low"), "name": .string("Low")]),.object(["id": .string("high"), "name": .string("High")])]), "defaultEffort": .string("high")])])]),
        ]),
      ]),
      "failures": .array([]),
    ])
    #expect(ModelCatalog.parse(old) == ModelCatalog(
      current: ModelSelection(provider: "deepseek", model: "deepseek-v4", reasoningEffort: "high"),
      fallback: ModelRef(provider: "deepseek", model: "deepseek-v4"),
      groups: [ModelProviderGroup(id: "deepseek", name: "DeepSeek", models: [ModelChoice(id: "deepseek-v4", name: "DeepSeek V4", description: "the long one", reasoning: ModelReasoning(efforts: [ReasoningEffort(id: "low", name: "Low"), ReasoningEffort(id: "high", name: "High")], defaultEffort: "high"))])],
      failures: []
    ))
  }
  @Test("the write names exactly the four keys, and its gear is required") func writeRequestShape() {
    let payload = ModelCatalog.setEffortRequest(sessionID: "s1", provider: "deepseek", model: "deepseek-v4", effort: "low")
    #expect(payload == .object(["sessionId": .string("s1"), "provider": .string("deepseek"), "model": .string("deepseek-v4"), "effort": .string("low")]))
    #expect(Set(payload.objectValue?.keys.sorted() ?? []) == ["effort", "model", "provider", "sessionId"])
    #expect(ModelCatalog.setEffortMethod == "session.setEffort")
  }
  @Test("the tap moves that row and leaves a model that is not the live one alone") func writeOfANonLiveRowSelectsNothing() {
    let catalog = parsed()
    let written = catalog.replacingPreferredEffort(provider: "deepseek", model: "deepseek-lite", effort: "max")
    #expect(written.preferredEffort(provider: "deepseek", model: "deepseek-lite") == "max")
    #expect(written.current == catalog.current)
    #expect(written.groups[0].models[0].preferredEffort == "low")
  }
  @Test("the tap moves the live selection's gear too when the row is that selection") func writeOfTheLiveRowMovesCurrentsGear() {
    let written = parsed().replacingPreferredEffort(provider: "deepseek", model: "deepseek-v4", effort: "max")
    #expect(written.preferredEffort(provider: "deepseek", model: "deepseek-v4") == "max")
    #expect(written.current.provider == "deepseek")
    #expect(written.current.model == "deepseek-v4")
    #expect(written.current.reasoningEffort == "max")
  }
  @Test("a pair the catalog does not list is not invented") func writeOfAnUnknownRowChangesNothing() {
    let catalog = parsed()
    let written = catalog.replacingPreferredEffort(provider: "deepseek", model: "nowhere", effort: "max")
    #expect(written == catalog)
    #expect(written.preferredEffort(provider: "deepseek", model: "nowhere") == nil)
  }
  @Test("a remembered gear the model no longer lists counts as none") func rememberedGearMustStillBeInTheLadder() {
    let catalog = parsed()
    #expect(catalog.rememberedEffort(provider: "deepseek", model: "deepseek-v4") == "low")
    let tightened = ModelCatalog(current: catalog.current, groups: [ModelProviderGroup(id: "deepseek", name: "DeepSeek", models: [ModelChoice(id: "deepseek-v4", name: "DeepSeek V4", reasoning: ModelReasoning(efforts: [ReasoningEffort(id: "high", name: "High")], defaultEffort: "high"), preferredEffort: "low")])])
    #expect(tightened.rememberedEffort(provider: "deepseek", model: "deepseek-v4") == nil)
    #expect(catalog.rememberedEffort(provider: "deepseek", model: "deepseek-lite") == nil)
    #expect(catalog.rememberedEffort(provider: "deepseek", model: "nowhere") == nil)
  }
  @Test("the host's saved row and echoed current are what get applied") func applyingTheAnswer() {
    let catalog = parsed()
    let reply = JSONValue.object(["ok": .bool(true), "saved": .object(["provider": .string("deepseek"), "model": .string("deepseek-lite"), "effort": .string("low")]), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("high")])])
    let applied = ModelCatalog.applyingEffortAnswer(reply, to: catalog)
    #expect(applied?.preferredEffort(provider: "deepseek", model: "deepseek-lite") == "low")
    #expect(applied?.current.provider == "deepseek")
    #expect(applied?.current.model == "deepseek-v4")
    #expect(applied?.current.reasoningEffort == "high")
  }
  @Test("a reply missing either half confirms nothing") func incompleteAnswerIsRefused() {
    let catalog = parsed()
    #expect(ModelCatalog.applyingEffortAnswer(.object(["ok": .bool(true), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4")])]), to: catalog) == nil)
    #expect(ModelCatalog.applyingEffortAnswer(.object(["ok": .bool(true), "saved": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "effort": .string("low")])]), to: catalog) == nil)
  }
}
private actor FakeComposer: ComposerTransport {
  enum Answer: Sendable {
    case success(JSONValue)
    case failure(String)
  }
  private var modelsAnswer: Answer
  private let setModelAnswer: Answer
  private let setEffortAnswer: Answer
  private(set) var modelsCalls: [String] = []
  private(set) var setModelCalls: [(provider: String, model: String, effort: String?)] = []
  private(set) var setEffortCalls: [(provider: String, model: String, effort: String)] = []
  init(
    models: Answer = .success(.object(["current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4")])])),
    setModel: Answer = .success(.object(["ok": .bool(true), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4")])])),
    setEffort: Answer = .success(.object(["ok": .bool(true), "saved": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "effort": .string("low")]), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("low")])]))
  ) {
    self.modelsAnswer = models
    self.setModelAnswer = setModel
    self.setEffortAnswer = setEffort
  }
  func sessionModels(_ sessionID: String) async throws -> JSONValue {
    modelsCalls.append(sessionID)
    return try answer(modelsAnswer, method: ProtocolV1.Method.sessionModels)
  }
  func answerModels(with answer: Answer) { modelsAnswer = answer }
  func setModel(sessionID: String, provider: String, model: String, effort: String?) async throws -> JSONValue {
    setModelCalls.append((provider: provider, model: model, effort: effort))
    return try answer(setModelAnswer, method: ProtocolV1.Method.sessionSetModel)
  }
  func setEffort(sessionID: String, provider: String, model: String, effort: String) async throws -> JSONValue {
    setEffortCalls.append((provider: provider, model: model, effort: effort))
    return try answer(setEffortAnswer, method: ModelCatalog.setEffortMethod)
  }
  private func answer(_ answer: Answer, method: String) throws -> JSONValue {
    switch answer {
    case .success(let body): return body
    case .failure(let code): throw BridgeRequestFailure.refused(BridgeFailure(code: code, message: method + " refused"))
    }
  }
}
@Suite("§10.4 effort writes reach the right frames") @MainActor struct SetEffortStoreTests {
  private func catalog(preferred: String? = nil) -> ModelCatalog {
    ModelCatalog(
      current: ModelSelection(provider: "deepseek", model: "deepseek-v4", reasoningEffort: "high"),
      groups: [
        ModelProviderGroup(id: "deepseek", name: "DeepSeek", models: [ModelChoice(id: "deepseek-v4", name: "DeepSeek V4", reasoning: ModelReasoning(efforts: [ReasoningEffort(id: "low", name: "Low"), ReasoningEffort(id: "high", name: "High")], defaultEffort: "high"), preferredEffort: preferred), ModelChoice(id: "deepseek-lite", name: "DeepSeek Lite")]),
      ]
    )
  }
  private var hostCatalogWithLiteLow: JSONValue {
    .object([
      "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("high")]),
      "groups": .array([.object(["id": .string("deepseek"), "name": .string("DeepSeek"), "models": .array([.object(["id": .string("deepseek-v4"), "name": .string("DeepSeek V4"), "preferredEffort": .string("high")]),.object(["id": .string("deepseek-lite"), "name": .string("DeepSeek Lite"), "preferredEffort": .string("low")])])])]),
    ])
  }
  private func makeStore(_ composer: FakeComposer) async -> SessionStore {
    let store = makeTestStore(composerTransport: composer)
    await store.adoptLink(.live(paired: true))
    await store.open(sessionID: "s1")
    return store
  }
  @Test("a write for a model that is not the live one never selects it") func writeOfANonLiveRowSendsNoSelect() async {
    let composer = FakeComposer(setEffort: .success(.object(["ok": .bool(true), "saved": .object(["provider": .string("deepseek"), "model": .string("deepseek-lite"), "effort": .string("low")]), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("high")])])))
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(), sessionID: "s1")
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(await composer.setEffortCalls.count == 1)
    #expect(await composer.setModelCalls.isEmpty)
    #expect(store.models?.preferredEffort(provider: "deepseek", model: "deepseek-lite") == "low")
    #expect(store.models?.current.provider == "deepseek")
    #expect(store.models?.current.model == "deepseek-v4")
    #expect(store.models?.current.reasoningEffort == "high")
    #expect(store.composerError == nil)
  }
  @Test("a write for the live selection moves its gear for the next turn") func writeOfTheLiveRowMovesCurrentsGear() async {
    let composer = FakeComposer(setEffort: .success(.object(["ok": .bool(true), "saved": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "effort": .string("low")]), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("low")])])))
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(), sessionID: "s1")
    await store.setEffort(provider: "deepseek", model: "deepseek-v4", effort: "low")
    #expect(store.models?.preferredEffort(provider: "deepseek", model: "deepseek-v4") == "low")
    #expect(store.models?.current.reasoningEffort == "low")
    #expect(store.composerError == nil)
  }
  @Test("a refusal is settled by the host's own catalog, not by a blind rollback") func refusalIsSettledByTheHostsCatalog() async {
    let composer = FakeComposer(models: .success(hostCatalogWithLiteLow), setEffort: .failure(ProtocolV1.Code.invalidArgs))
    let store = await makeStore(composer)
    let before = catalog()
    await store.adoptModelCatalog(before, sessionID: "s1")
    let reads = await composer.modelsCalls.count
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(await composer.modelsCalls.count == reads + 1)
    #expect(store.models?.preferredEffort(provider: "deepseek", model: "deepseek-lite") == "low")
    #expect(store.models?.current.model == "deepseek-v4")
    #expect(store.composerError?.isEmpty == false)
    #expect(!store.effortSaveSupport.isRefused)
  }
  @Test("a refusal whose re-read also fails rolls the row back and says so") func refusalWithAFailedRefreshRollsBack() async {
    let composer = FakeComposer(models: .failure(ProtocolV1.Code.invalidArgs), setEffort: .failure(ProtocolV1.Code.invalidArgs))
    let store = await makeStore(composer)
    let before = catalog()
    await store.adoptModelCatalog(before, sessionID: "s1")
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(store.models == before)
    #expect(store.composerError?.isEmpty == false)
  }
  @Test("a failed write is not allowed to take the model control away") func failedWriteDoesNotJudgeModelSupport() async {
    let composer = FakeComposer(setEffort: .failure(ProtocolV1.Code.invalidArgs))
    let store = await makeStore(composer)
    let before = catalog()
    await store.adoptModelCatalog(before, sessionID: "s1")
    #expect(store.modelSupport == .supported)
    await composer.answerModels(with: .failure(ProtocolV1.Code.invalidArgs))
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(store.modelSupport == .supported)
    #expect(store.models == before)
    #expect(store.composerError?.isEmpty == false)
  }
  @Test("a reply with nothing usable in it is settled by the host, like any refusal") func malformedAnswerIsSettledByTheHostsCatalog() async {
    let composer = FakeComposer(models: .success(hostCatalogWithLiteLow), setEffort: .success(.object(["ok": .bool(true)])))
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(), sessionID: "s1")
    let reads = await composer.modelsCalls.count
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(await composer.modelsCalls.count == reads + 1)
    #expect(store.models?.preferredEffort(provider: "deepseek", model: "deepseek-lite") == "low")
    #expect(store.composerError?.isEmpty == false)
  }
  @Test("an old host is marked once, and the next tap sends nothing at all") func oldHostIsMarkedAndNotAskedAgain() async {
    let composer = FakeComposer(setEffort: .failure(ProtocolV1.Code.unknownMethod))
    let store = await makeStore(composer)
    let before = catalog()
    await store.adoptModelCatalog(before, sessionID: "s1")
    let reads = await composer.modelsCalls.count
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "low")
    #expect(store.effortSaveSupport == .unsupported(ProtocolV1.Code.unknownMethod))
    #expect(store.models == before)
    #expect(await composer.modelsCalls.count == reads)
    #expect(store.composerError?.isEmpty == false)
    await store.setEffort(provider: "deepseek", model: "deepseek-lite", effort: "high")
    #expect(await composer.setEffortCalls.count == 1)
    #expect(await composer.modelsCalls.count == reads)
    #expect(store.models == before)
  }
  @Test("a model chosen with no gear in hand takes the one the host remembers") func setModelFallsBackToTheTable() async {
    let composer = FakeComposer(setModel: .success(.object(["ok": .bool(true), "current": .object(["provider": .string("deepseek"), "model": .string("deepseek-v4"), "reasoningEffort": .string("low")])])))
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(preferred: "low"), sessionID: "s1")
    await store.setModel(provider: "deepseek", model: "deepseek-v4", effort: nil)
    #expect(await composer.setModelCalls.count == 1)
    #expect(await composer.setModelCalls.first?.effort == "low")
    #expect(store.models?.current.reasoningEffort == "low")
  }
  @Test("a model with no row keeps the old frame: no effort key at all") func setModelWithoutARowSendsNoEffort() async {
    let composer = FakeComposer()
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(), sessionID: "s1")
    await store.setModel(provider: "deepseek", model: "deepseek-v4", effort: nil)
    #expect(await composer.setModelCalls.count == 1)
    #expect(await composer.setModelCalls.first?.effort == nil)
  }
  @Test("a named gear still wins over the table") func setModelKeepsTheNamedGear() async {
    let composer = FakeComposer()
    let store = await makeStore(composer)
    await store.adoptModelCatalog(catalog(preferred: "low"), sessionID: "s1")
    await store.setModel(provider: "deepseek", model: "deepseek-v4", effort: "high")
    #expect(await composer.setModelCalls.first?.effort == "high")
  }
  @Test("a remembered gear the ladder dropped is not sent, so the model change still lands") func setModelDropsAGearTheLadderNoLongerHas() async {
    let composer = FakeComposer()
    let store = await makeStore(composer)
    let tightened = ModelCatalog(
      current: ModelSelection(provider: "deepseek", model: "deepseek-v4", reasoningEffort: "high"),
      groups: [ModelProviderGroup(id: "deepseek", name: "DeepSeek", models: [ModelChoice(id: "deepseek-v4", name: "DeepSeek V4", reasoning: ModelReasoning(efforts: [ReasoningEffort(id: "high", name: "High")], defaultEffort: "high"), preferredEffort: "low")])]
    )
    await store.adoptModelCatalog(tightened, sessionID: "s1")
    await store.setModel(provider: "deepseek", model: "deepseek-v4", effort: nil)
    #expect(await composer.setModelCalls.count == 1)
    #expect(await composer.setModelCalls.first?.effort == nil)
  }
}
