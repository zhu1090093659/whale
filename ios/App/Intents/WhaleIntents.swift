import AppIntents
import Foundation
import RemoteKit
enum ShortcutGate {
  static func needsAnAnswer(_ action: ShortcutAction) -> Bool { ShortcutTiers.tier(of: action) == .write }
  static func quoted(_ text: String) -> String {
    let line = text.split(whereSeparator: \.isWhitespace).joined(separator: " ")
    guard line.count > 40 else { return line }
    return String(line.prefix(40)) + "…"
  }
}
extension AppIntent {
  func confirmIfWrite(_ action: ShortcutAction, asking question: String) async throws {
    guard ShortcutGate.needsAnAnswer(action) else { return }
    try await requestConfirmation(conditions: [], actionName: .continue, dialog: IntentText.dialog(question))
  }
}
struct RunningSessionsIntent: AppIntent {
  static var title: LocalizedStringResource { "在跑什么" }
  static var description: IntentDescription? {
    IntentDescription("读一遍宿主的名册，说出现在有哪些会话在跑，以及有没有待答提问。", categoryName: "名册", searchKeywords: ["在跑什么", "会话", "状态"])
  }
  static var supportedModes: IntentModes { .background }
  func perform() async throws -> some IntentResult & ReturnsValue<[SessionEntity]> & ProvidesDialog {
    let report = await IntentRuntime.shared.running()
    if let failure = report.failure { throw failure.report }
    return .result(value: report.entities, dialog: IntentText.dialog(report.summary.sentence))
  }
}
struct OpenSessionIntent: AppIntent {
  static var title: LocalizedStringResource { "打开会话" }
  static var description: IntentDescription? {
    IntentDescription("打开一个会话的页面。", categoryName: "会话", searchKeywords: ["打开", "会话"])
  }
  @Parameter(title: "会话")
  var session: SessionEntity
  static var parameterSummary: some ParameterSummary { Summary("打开 \(\.$session)") }
  func perform() async throws -> some IntentResult & ProvidesDialog {
    guard let url = ShortcutLink.session(session.id) else {
      throw ShortcutFailure.invalid(sentence: "这个会话的 id 做不成链接，请在 App 里打开它。").report
    }
    return .result(opensIntent: OpenURLIntent(url), dialog: IntentText.dialog("打开 " + session.name + "。"))
  }
}
struct SendMessageIntent: AppIntent {
  static var title: LocalizedStringResource { "发一句话" }
  static var description: IntentDescription? {
    IntentDescription("把一个会话里的一句话发给宿主，和输入框里的发送是同一条路径。", categoryName: "会话", searchKeywords: ["发消息", "发送", "一句话"])
  }
  static var supportedModes: IntentModes { .background }
  @Parameter(title: "会话")
  var session: SessionEntity
  @Parameter(title: "要说的话")
  var text: String
  static var parameterSummary: some ParameterSummary { Summary("给 \(\.$session) 发 \(\.$text)") }
  func perform() async throws -> some IntentResult & ReturnsValue<SessionEntity> & ProvidesDialog {
    try await confirmIfWrite(.sendMessage, asking: "给 " + session.name + " 发「" + ShortcutGate.quoted(text) + "」？")
    do {
      let entity = try await IntentRuntime.shared.send(sessionID: session.id, text: text)
      return .result(value: entity, dialog: IntentText.dialog("已发给 " + entity.name + "。"))
    } catch { throw intentFailure(error) }
  }
}
struct StopSessionIntent: AppIntent {
  static var title: LocalizedStringResource { "停止运行" }
  static var description: IntentDescription? {
    IntentDescription("中断一个会话正在跑的回合。", categoryName: "会话", searchKeywords: ["停止", "中断", "取消"])
  }
  static var supportedModes: IntentModes { .background }
  @Parameter(title: "会话")
  var session: SessionEntity
  static var parameterSummary: some ParameterSummary { Summary("停止 \(\.$session) 的运行") }
  func perform() async throws -> some IntentResult & ProvidesDialog {
    try await confirmIfWrite(.stopSession, asking: "停止 " + session.name + " 正在跑的回合？")
    let receipt = await IntentRuntime.shared.interrupt(sessionID: session.id)
    await ActivityDriver.shared.showStopReceipt(receipt, for: session.id)
    return .result(dialog: IntentText.dialog(receipt.stopSentence(name: session.name)))
  }
}
struct CreateSessionIntent: AppIntent {
  static var title: LocalizedStringResource { "新建会话" }
  static var description: IntentDescription? {
    IntentDescription("在宿主上新建一个会话，可以顺手把第一句话发出去。", categoryName: "会话", searchKeywords: ["新建", "创建", "会话"])
  }
  static var supportedModes: IntentModes { .background }
  @Parameter(title: "工作区")
  var workspace: WorkspaceEntity?
  @Parameter(title: "预设")
  var preset: AgentPresetEntity?
  @Parameter(title: "首条消息")
  var message: String?
  static var parameterSummary: some ParameterSummary { Summary("新建会话，工作区 \(\.$workspace)，预设 \(\.$preset)") }
  func perform() async throws -> some IntentResult & ReturnsValue<SessionEntity> & ProvidesDialog {
    try await confirmIfWrite(
      .createSession,
      asking: "在宿主上新建一个会话" + (workspace.map { "，工作区 " + $0.title } ?? "") + (preset.map { "，预设 " + $0.name } ?? "") + "？")
    do {
      let entity = try await IntentRuntime.shared.create(
        workspaceID: workspace?.id,
        cwd: workspace?.path,
        presetID: preset?.id,
        firstMessage: message)
      return .result(value: entity, dialog: IntentText.dialog("新建了 " + entity.name + "。"))
    } catch { throw intentFailure(error) }
  }
}
struct AnswerQuestionIntent: AppIntent {
  static var title: LocalizedStringResource { "回答待答提问" }
  static var description: IntentDescription? {
    IntentDescription("挑一个宿主正在等你回答的提问，选一个或多个选项答掉。要打字的那种会请你回 App 完成。", categoryName: "提问", searchKeywords: ["回答", "提问", "审批"])
  }
  static var supportedModes: IntentModes { .background }
  @Parameter(title: "提问")
  var question: QuestionEntity
  @Parameter(title: "选哪个")
  var option: String
  @Parameter(title: "还要选哪些")
  var alsoPick: [String]?
  static var parameterSummary: some ParameterSummary { Summary("在 \(\.$question) 上选 \(\.$option)") }
  func perform() async throws -> some IntentResult & ProvidesDialog {
    try await confirmIfWrite(
      .answerQuestion,
      asking: "在「" + question.title + "」上选 " + ([option] + (alsoPick ?? [])).joined(separator: "、") + "？")
    do {
      let sentence = try await IntentRuntime.shared.answer(questionID: question.id, picked: [option] + (alsoPick ?? []))
      return .result(dialog: IntentText.dialog(sentence))
    } catch { throw intentFailure(error) }
  }
}
struct ResolveApprovalIntent: AppIntent {
  static var title: LocalizedStringResource { "批一次审批" }
  static var description: IntentDescription? {
    IntentDescription("批准或拒绝一个会话正在等的那一个审批。决定走 App 里审批卡自己的那条路。", categoryName: "审批", searchKeywords: ["审批", "批准", "拒绝", "通过"])
  }
  static var supportedModes: IntentModes { .background }
  @Parameter(title: "会话")
  var session: SessionEntity
  @Parameter(title: "怎么批")
  var decision: ApprovalDecisionParameter
  static var parameterSummary: some ParameterSummary { Summary("在 \(\.$session) 上批 \(\.$decision)") }
  func perform() async throws -> some IntentResult & ProvidesDialog {
    try await confirmIfWrite(.resolveApproval, asking: "在 " + session.name + " 上" + decision.word + "这次审批？")
    do {
      let sentence = try await IntentRuntime.shared.resolveApproval(sessionID: session.id, decision: decision.decision)
      return .result(dialog: IntentText.dialog(sentence))
    } catch { throw intentFailure(error) }
  }
}
enum ApprovalDecisionParameter: String, AppEnum {
  case approve
  case reject
  static var typeDisplayRepresentation: TypeDisplayRepresentation { "怎么批" }
  static var caseDisplayRepresentations: [ApprovalDecisionParameter: DisplayRepresentation] { [.approve: "批准", .reject: "拒绝"] }
  var decision: ShortcutApproval {
    switch self {
    case .approve: return .approve
    case .reject: return .reject
    }
  }
  var word: String {
    switch self {
    case .approve: return "批准"
    case .reject: return "拒绝"
    }
  }
}
