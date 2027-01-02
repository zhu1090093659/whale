import Foundation
import Testing
@testable import RemoteKit
@Suite("injected context blocks & predicates") struct InjectedContextTests {
  private let open = "<system-reminder>", close = "</system-reminder>"
  private func skill(name: String = "find-simplifications", heading: String = "# Finding Simplifications", paragraph: String = "Find changes that remove maintained obligations: APIs, representations, lifecycle states, configuration paths, dependencies, tests, or documentation.", tail: String = "## Establish scope and constraints\nRead the project's own authority.") -> String {
    "<skill_content name=\"\(name)\">\n<skill_resources>\nBase directory for this skill: /Users/zcl/.agents/skills/\(name)\n</skill_resources>\n\n<skill_instructions>\n\(heading)\n\n\(paragraph)\n\n\(tail)\n</skill_instructions>\n</skill_content>"
  }
  @Test func framedUnframedAndNegativeBlocks() throws {
    let cases: [(String, InjectedContext.Kind, String, String, String)] = [
      ("\(open)\nThe following workspace instructions are relevant to your work.\nUse two-space indentation.\n\(close)", .workspaceInstructions, "Workspace instructions", "context-block-workspace-instructions", "The following workspace instructions are relevant to your work.\nUse two-space indentation."),
      ("Current runtime context. This snapshot supersedes earlier runtime-context snapshots.\nWorking directory: /tmp", .runtimeContext, "Runtime context", "context-block-runtime-context", "Current runtime context. This snapshot supersedes earlier runtime-context snapshots.\nWorking directory: /tmp"),
      ("\(open)A skill is a reusable set of task-specific instructions. The following skills are available.\n- deep-discuss\(close)", .skillsCatalog, "Skills", "context-block-skills-catalog", "A skill is a reusable set of task-specific instructions. The following skills are available.\n- deep-discuss"),
      ("\(open)The available skill catalog changed. This complete catalog replaces every earlier available-skills list in this session:\n\n<available_skills>\n- deep-discuss\(close)", .skillsCatalog, "Skills", "context-block-skills-catalog", "The available skill catalog changed. This complete catalog replaces every earlier available-skills list in this session:\n\n<available_skills>\n- deep-discuss"),
      ("[Working Context: in progress: reading Remote/Sources/RemoteKit/Transcript.swift]", .workingContext, "Working context", "context-block-working-context", "[Working Context: in progress: reading Remote/Sources/RemoteKit/Transcript.swift]"),
      ("\(open)The following tools are available in this session:\n- bash\n- read\(close)", .toolList, "Tools", "context-block-tool-list", "The following tools are available in this session:\n- bash\n- read"),
      ("\(open)Something the host has decided to say.\(close)", .systemReminder, "System reminder", "context-block-system-reminder", "Something the host has decided to say."),
      ("\(open)nested reminder: <\\/system-reminder> stays literal\(close)", .systemReminder, "System reminder", "context-block-system-reminder", "nested reminder: </system-reminder> stays literal"),
      ("\n\n  \(open)\n  The following tools are available in this session:\n  - bash\n  \(close)\n ", .toolList, "Tools", "context-block-tool-list", "The following tools are available in this session:\n  - bash"),
    ]
    for (text, kind, label, aid, body) in cases {
      let b = try #require(InjectedContext.parse(text))
      #expect((b.kind, b.kind.label, b.accessibilityIdentifier, b.body, !b.summary.contains("\n")) == (kind, label, aid, body, true))
    }
    for non in ["can you look at <system-reminder> in my prompt?", "I keep seeing </system-reminder> in the log", "plain words, no markup at all", "[设计系统出口] 未 commit，只动 3 个文件，等复核。", "\(open)unterminated", "dangling\(close)", "\(open)x\(close) and then a sentence", "note: \(open)x\(close)"] {
      #expect((InjectedContext.parse(non) == nil, TranscriptItem(kind: .user, text: non, sourceKind: "user").author) == (true, .person))
    }
    let multi = InjectedContext.parse("\(open)one\ntwo\nthree\(close)")
    #expect((InjectedContext.parse("Current runtime context. ok")?.summary, multi?.summary, multi?.summary.contains("\n")) == ("27 characters", "one\ntwo\nthree".count.description + " characters · 3 lines", false))
    for t in ["\(open)The following tools are available in this session:\n- bash\(close)", "Current runtime context. This snapshot supersedes earlier ones.", "\(open)Unrecognised reminder.\(close)"] {
      #expect(TranscriptItem(kind: .user, text: t, sourceKind: "user").author == .host)
    }
  }
  @Test func skillBlocksSourceKindsAndPredicates() throws {
    let b = try #require(InjectedContext.parse(skill()))
    #expect((b.kind, b.kind.label, b.accessibilityIdentifier, b.title, b.skill?.name) == (.skillContent, "Skill", "context-block-skill-content", "find-simplifications", "find-simplifications"))
    #expect((b.skill?.description.hasPrefix("Find changes that remove") == true, b.body.hasPrefix("<skill_resources>"), b.body.hasSuffix("</skill_instructions>")) == (true, true, true))
    #expect(InjectedContext.parse(skill(paragraph: "Find changes that remove\nmaintained obligations."))?.skill?.description == "Find changes that remove maintained obligations.")
    #expect(InjectedContext.parse(skill(name: "cf", heading: "# cf CLI", paragraph: "覆盖整个 API（3000+ 操作）、\n默认 JSON 输出，beta 结束后发布最后一个\nmajor。"))?.skill?.description == "覆盖整个 API（3000+ 操作）、默认 JSON 输出，beta 结束后发布最后一个major。")
    let cut = InjectedContext.parse(skill(paragraph: String(repeating: "obligation ", count: 60)))?.skill?.description ?? ""
    #expect((cut.hasSuffix("obligation…"), cut.count <= InjectedContext.excerptLimit + 1) == (true, true))
    let whole = skill()
    for bad in [skill(name: ""), "<skill_content>\n<skill_instructions>\nwords\n</skill_instructions>\n</skill_content>", whole.replacingOccurrences(of: "<skill_content ", with: "<skill_contentx "), String(whole.dropLast("</skill_content>".count)), whole + "\nand then a sentence", "note: " + whole] {
      #expect(InjectedContext.parse(bad) == nil)
    }
    #expect((InjectedContext.parse("\n\n  " + whole + "\n ")?.kind, TranscriptItem(kind: .user, text: whole, sourceKind: "agent-instructions").author, TranscriptItem(kind: .user, text: whole, sourceKind: "user").author) == (.skillContent, .host, .host))
    let folded: [(String, InjectedContext.Kind, String, String)] = [
      ("runtime-context", .runtimeContext, "Runtime context", "Current runtime context."),
      ("agent-instructions", .workspaceInstructions, "Workspace instructions", "The following workspace instructions."),
      ("skill-catalog", .skillsCatalog, "Skills", "A skill is reusable."),
      ("skill-invocation", .skillContent, "Skill", "A skill was loaded."),
      ("liangshen-tool-catalog", .toolList, "Tools", "The following tools are available."),
      ("liangshen-working-context", .workingContext, "Working context", "[Working Context: reading]"),
      ("compact-checkpoint", .compactionCheckpoint, "Checkpoint", "checkpoint"),
      ("working-directory", .workingDirectory, "Working directory", "The working directory changed."),
      ("model-selection", .modelSelection, "Model change", "[model changed]"),
      ("repeat-tool-reminder", .repeatToolReminder, "Repeated tool call", "You are repeating."),
      ("plan-mode", .planMode, "Plan mode", "switched to plan mode."),
    ]
    #expect(Set(InjectedContext.sourceKinds.keys) == Set(folded.map(\.0)))
    for (sk, k, lbl, body) in folded {
      let parsed = InjectedContext.parse(body, sourceKind: sk)
      #expect((parsed?.kind, parsed?.kind.label, parsed?.accessibilityIdentifier, parsed?.body) == (k, lbl, "context-block-\(k.rawValue)", body))
    }
    let cp = "This is an automatically generated checkpoint condensing an earlier span."
    #expect((InjectedContext.parse(cp, sourceKind: "user") == nil, InjectedContext.parse("随便一句话", sourceKind: "user") == nil, InjectedContext.parse("plain", sourceKind: "user-approval") == nil, TranscriptItem(kind: .user, text: cp, sourceKind: "user").author, TranscriptItem(kind: .user, text: "随便", sourceKind: "user-approval").author) == (true, true, true, .person, .person))
    #expect((InjectedContext.parse("\(open)The following tools are available in this session:\n- bash\(close)", sourceKind: "user")?.kind, InjectedContext.parse("[Working Context: in progress: reading]", sourceKind: "user")?.kind, TranscriptItem(kind: .user, text: "[Working Context: in progress: reading]", sourceKind: "user").author) == (.toolList, .workingContext, .host))
    for unk in ["dsh-session-title-llm", "provider", "fallback", "model", "agent-message", "subagent-settled", "team-message", "tool-jobs", "ptc-mode", "webhook", "goal", "schedule", "session-reference", "tool-registry"] {
      #expect((InjectedContext.parse(cp, sourceKind: unk) == nil, InjectedContext.parse("plain words", sourceKind: unk) == nil) == (true, true))
    }
    #expect((InjectedContext.parse("\(open)Something the host said.\(close)", sourceKind: "compact-checkpoint")?.kind, InjectedContext.parse("\(open)Current runtime context. superseded\(close)", sourceKind: "compact-checkpoint")?.kind) == (.compactionCheckpoint, .runtimeContext))
    var shapes: [(String, String?)] = [("", nil), ("   \n\t  ", nil), ("你好", nil), ("你好 \(open)x\(close)", nil), ("\u{00A0}\(open)padded\(close)", nil), ("\u{3000}The following tools are available in this session", nil), ("\u{2028}Current runtime context. x", nil), ("\(open)The following workspace instructions apply\(close)", nil), ("\(open)nobody\(close)", nil), ("\(open)Current runtime context.\(close)", nil), ("\(open)escaped <\\/system-reminder>\(close)", nil), ("\(open)unterminated", nil), ("\(open)whole\(close) extra", nil), ("  \n\(open)padded\(close)\n  ", nil), ("I typed \(open)", nil), ("The following workspace instructions apply", nil), ("Current runtime context. x", nil), ("A skill is a reusable set of task-specific instructions", nil), ("The available skill catalog changed today", nil), ("The following tools are available in this session", nil), ("[Working Context: reading] attached", nil), ("[Not working context]", nil), ("<skill_content name=\"s\">\n# h\n\np\n</skill_content>", nil), ("<skill_content>\nno name\n</skill_content>", nil), ("<skill_contentX name=\"b\">\nb\n</skill_content>", nil), ("<skill_content name=\"c\">\nb", nil), ("plain", "runtime-context"), ("plain", "repeat-tool-reminder"), ("plain", "model"), ("plain", "tool"), ("plain", "ptc-mode"), ("plain", "agent-message"), ("plain", "webhook"), ("", "runtime-context"), ("   ", "skill-catalog")]
    for k in InjectedContext.sourceKinds.keys { shapes.append(("plain", k)); shapes.append(("", k)) }
    for (t, k) in shapes { #expect(InjectedContext.isInjected(t, sourceKind: k) == (InjectedContext.parse(t, sourceKind: k) != nil)) }
    for t in ["你好", "\(open)nobody\(close)", "<skill_content name=\"p\">\n# h\n\nb\n</skill_content>", "The following tools are available in this session", "I typed \(open)"] {
      #expect(TranscriptItem(kind: .user, text: t, sourceKind: "user").author == (InjectedContext.parse(t, sourceKind: "user") != nil ? .host : .person))
    }
    let graphemeText = "Current runtime context. 中文一\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}二三\r\n第四行"
    let gParsed = try #require(InjectedContext.parse(graphemeText))
    #expect((gParsed.body, gParsed.summary) == (graphemeText, "\(graphemeText.count) characters · 2 lines"))
  }
}
