import Foundation
import Testing
@testable import RemoteKit
@Suite("Tool presenters") struct ToolPresenterTests {
  private func card(_ name: String, args: String = "{}", result: String = "", isError: Bool = false, hasResult: Bool = true, meta: JSONValue? = nil) -> ToolCard { ToolPresenters.card(for: ToolCallInput(name: name, arguments: args, result: result, isError: isError, hasResult: hasResult, meta: meta)) }
  @Test("a read renders its numbered window from meta, not the envelope") func readUsesMeta() {
    let meta = JSONValue.object(["path": .string("/Users/zcl/code/site/index.html"), "offset": .int(120), "totalLines": .int(264), "lines": .array([.object(["number": .int(120), "text": .string("</section>")]),.object(["number": .int(121), "text": .string("")]),.object(["number": .int(122), "text": .string("<section id=\"people\">")])])])
    let presented = card("read", args: #"{"file_path":"/Users/zcl/code/site/index.html","offset":120,"limit":35}"#, result: "…envelope…", meta: meta)
    #expect(presented.summary == "/Users/zcl/code/site/index.html")
    #expect(presented.notes == ["3 lines", "of 264"])
    guard case .code(let block) = presented.blocks.first else { Issue.record("no code block"); return }
    #expect(block.language == "html")
    #expect(block.lines?.first?.number == 120)
    #expect(block.text.split(separator: "\n", omittingEmptySubsequences: false).count == 3)
  }
  @Test("a read without meta still shows the envelope's content, never the raw tags") func readFallsBackToEnvelope() {
    let result = "<path>/tmp/a.txt</path>\n<type>file</type>\n<content>\nhello\nworld\n</content>"
    let presented = card("read", args: #"{"file_path":"/tmp/a.txt"}"#, result: result)
    #expect(presented.summary == "/tmp/a.txt")
    guard case .code(let block) = presented.blocks.first else { Issue.record("no code block"); return }
    #expect(block.text == "hello\nworld")
  }
  @Test("an edit renders the applied hunks from meta") func editRendersDiff() {
    let meta = JSONValue.object(["diffs": .array([.object(["path": .string("/tmp/cordis.patch.yml"), "oldText": .string("a\nb"), "newText": .string("a\nc")]),.object(["path": .string("/tmp/cordis.patch.yml"), "newText": .string("d")])])])
    let presented = card("edit", args: #"{"file_path":"/tmp/cordis.patch.yml"}"#, result: "updated", meta: meta)
    #expect(presented.notes == ["2 hunks"])
    guard case .diff(let hunks) = presented.blocks.first else { Issue.record("no diff block"); return }
    #expect(hunks.count == 2)
    #expect(hunks[0].oldText == "a\nb")
    #expect(hunks[1].oldText == nil)
  }
  @Test("a create write says so even when there is nothing to diff") func writeReportsCreate() {
    let meta = JSONValue.object(["operation": .string("create"), "diffs": .array([])])
    let presented = card("write", args: ##"{"file_path":"/tmp/new.md","content":"# hi"}"##, result: "created", meta: meta)
    #expect(presented.notes == ["create"])
    #expect(presented.summary == "/tmp/new.md")
  }
  @Test("grep groups its matches by file and counts them") func grepGroupsMatches() {
    let meta = JSONValue.object(["shape": .string("matches"), "files": .array([
      .object(["path": .string("/tmp/AGENTS.md"), "matches": .array([.object(["lineNumber": .int(3), "line": .string("first")]),.object(["lineNumber": .int(9), "line": .string("second")])])]),
      .object(["path": .string("/tmp/README.md"), "matches": .array([.object(["lineNumber": .int(1), "line": .string("third")])])]),
    ])])
    let presented = card("grep", args: #"{"pattern":"harness/"}"#, result: "…", meta: meta)
    #expect(presented.notes == ["3 matches", "2 files"])
    guard case .matches(let groups) = presented.blocks.first else { Issue.record("no matches block"); return }
    #expect(groups[0].matches[0].lineNumber == 3)
  }
  @Test("glob renders a path list and the scope it searched") func globListsPaths() {
    let meta = JSONValue.object(["shape": .string("paths"), "paths": .array([.string("site/robots.txt"), .string("site/index.html")])])
    let presented = card("glob", args: #"{"path":"site","pattern":"**/*"}"#, result: "…", meta: meta)
    #expect(presented.summary == "**/* in site")
    #expect(presented.notes == ["2 paths"])
    guard case .list(_, let items) = presented.blocks.first else { Issue.record("no list block"); return }
    #expect(items.count == 2)
  }
  @Test("a web search renders its sources") func searchRendersSources() {
    let meta = JSONValue.object(["sources": .array([.object(["url": .string("https://example.com/a"), "title": .string("A"), "snippet": .string("about a")])])])
    let presented = card("web_search", args: #"{"queries":["one","two"]}"#, result: "…", meta: meta)
    #expect(presented.summary == "one · two")
    guard case .links(let links) = presented.blocks.first else { Issue.record("no links block"); return }
    #expect(links[0].title == "A")
  }
  @Test("a shell card leads with the command and keeps the exit code") func shellLeadsWithCommand() {
    let presented = card("bash", args: #"{"command":"ls -la\nmake test"}"#, result: "out\nexit code: 2")
    #expect(presented.summary == "ls -la")
    #expect(presented.notes == ["exit 2"])
    #expect(presented.blocks.count == 2)
    guard case .code(let block) = presented.blocks[0] else { Issue.record("no code block"); return }
    #expect(block.language == "bash")
  }
  @Test("run_code is labelled as the sandbox language it is") func runCodeLanguage() {
    let presented = card("run_code", args: #"{"code":"const a = 1"}"#, result: "1")
    guard case .code(let block) = presented.blocks[0] else { Issue.record("no code block"); return }
    #expect(block.language == "typescript")
  }
  @Test("a question card pairs each question with its answer") func askUserPairsAnswers() {
    let args = #"{"questions":[{"id":"q1","header":"Start","question":"Which way?","options":[{"label":"a"}]}]}"#
    let result = #"{"answers":[{"id":"q1","selected":["a"]}]}"#
    let presented = card("ask_user_question", args: args, result: result)
    #expect(presented.summary == "1 question")
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs[0].key == "Start: Which way?")
    #expect(pairs[0].value == "a")
  }
  @Test("a tool with no presenter still gets a card, and never raw JSON") func genericCardNeverDumpsJSON() {
    let presented = card("some_new_tool", args: #"{"file_path":"/tmp/x.txt","other":1}"#, result: "body")
    #expect(presented.name == "some_new_tool")
    #expect(presented.summary == "/tmp/x.txt")
    #expect(presented.blocks == [.text("body")])
  }
  @Test("status follows the call's own state") func statusFollowsState() {
    #expect(card("read", result: "", hasResult: false).status == .running)
    #expect(card("read", result: "ok").status == .ok)
    #expect(card("read", result: "boom", isError: true).status == .failed)
  }
  @Test("a shell row wears the model's own description, and the command when it wrote none") func shellPrefersDescription() {
    let described = card("bash", args: #"{"description":"Show edited test tail","command":"tail -40 x.log"}"#, result: "…")
    #expect(described.summary == "Show edited test tail")
    let bare = card("run_code", args: #"{"code":"const a = 1"}"#, result: "1")
    #expect(bare.summary == "const a = 1")
  }
  @Test("a row names its tool's family, never the identifier the harness used") func rowsWearFamilyNames() {
    let named: [(String, String)] = [
      ("bash", "Run command"), ("pwsh", "Run command"), ("run_code", "Code"),
      ("read", "Read"), ("read_image", "Read image"), ("edit", "Edit"),
      ("write", "Write"), ("str_replace_editor", "Edit"), ("grep", "Search"),
      ("glob", "Find files"), ("web_search", "Search web"),
      ("ask_user_question", "Question"), ("todo_write", "Todo list"),
      ("skill", "Skill"), ("subagent", "Subagent"),
    ]
    for (name, title) in named { #expect(card(name).title == title) }
  }
  @Test("a tool this build has no family for keeps its own name as the row") func unknownToolKeepsItsName() { #expect(card("some_new_tool", result: "body").title == "some_new_tool") }
  @Test("every tool with a presenter also has a family, so no row reads 'Tool'") func presentersHaveFamilies() {
    for name in ToolPresenters.covered { #expect(ToolKind(toolName: name) != .other) }
  }
  @Test("a run_code row lists the calls its program makes, each with its family, above the code") func runCodeListsInnerCalls() {
    let code = """
    const out = await tools.bash({ description: 'Build the app (debug)', command: 'make build' })
    const log = await tools.job_output({ description: "Collect the \\"build\\" log", job_id: out.jobId })
    await tools.todo_write({ todos: [{ content: 'a', status: 'pending' }, { content: 'b)', status: 'completed' }, { content: 'c', status: 'pending' }] })
    """
    let args = String(data: try! JSONEncoder().encode(["code": code, "description": "Build and log"]), encoding: .utf8)!
    let presented = card("run_code", args: args, result: "done")
    #expect(presented.title == "Code")
    #expect(presented.summary == "Build and log")
    guard case .calls(let calls) = presented.blocks.first else { Issue.record("no calls block"); return }
    #expect(calls == [ToolCallLine(kind: .command, detail: "Build the app (debug)"), ToolCallLine(kind: .jobOutput, detail: #"Collect the "build" log"#), ToolCallLine(kind: .todos, detail: "3 items")])
    #expect(calls.map(\.kind.label) == ["Run command", "Read output", "Todo list"])
    guard presented.blocks.count == 3, case .code(let program) = presented.blocks[1] else { Issue.record("the program's code block moved"); return }
    #expect(program.language == "typescript")
    #expect(program.text == code)
  }
  @Test("a dynamic name, a call inside a string, or a comment is not a call") func runCodeSkipsWhatIsNotACall() {
    let dynamic = ToolPresenters.innerCalls(in: """
    const name = 'bash'
    await tools[name]({ command: 'ls' })
    const text = "tools.bash({ command: 'rm -rf /' })"
    const tpl = `tools.read(\(1))`
    // tools.grep({ pattern: 'x' })
    /* tools.glob({ pattern: '*' }) */
    mytools.bash({ command: 'no' })
    """)
    #expect(dynamic.isEmpty)
    let bare = card("run_code", args: #"{"code":"const a = 'tools.bash('"}"#, result: "1")
    #expect(bare.blocks == [.code(CodeBlock(language: "typescript", text: "const a = 'tools.bash('")),.code(CodeBlock(language: nil, text: "1"))])
    let mixed = ToolPresenters.innerCalls(in: """
    await tools[name]({ command: 'ls' })
    await tools.read({ file_path: "/tmp/a (1).txt" })
    await tools.grep({ pattern: ')' + "(" })
    await tools.bash({ command: 'unterminated'
    """)
    #expect(mixed == [ToolCallLine(kind: .read, detail: "/tmp/a (1).txt"), ToolCallLine(kind: .search, detail: ")"), ToolCallLine(kind: .command, detail: "unterminated")])
  }
  @Test("a program with more than twelve calls lists exactly twelve") func runCodeCapsInnerCalls() {
    let code = (1...20).map { "await tools.read({ file_path: '/tmp/\($0).txt' })" }.joined(separator: "\n")
    let calls = ToolPresenters.innerCalls(in: code)
    #expect(calls.count == ToolPresenters.innerCallLimit)
    #expect(calls.count == 12)
    #expect(calls.last == ToolCallLine(kind: .read, detail: "/tmp/12.txt"))
  }
  @Test("a calls block survives the transcript cache unchanged") func callsBlockRoundTrips() throws {
    let block = ToolBlock.calls([ToolCallLine(kind: .jobList, detail: "List jobs")])
    let decoded = try JSONDecoder().decode(ToolBlock.self, from: JSONEncoder().encode(block))
    #expect(decoded == block)
    #expect(ToolKind(toolName: "job_output").label == "Read output")
    #expect(ToolKind(toolName: "job_list").label == "List jobs")
  }
  @Test("the tools this machine actually runs are all covered") func coverage() {
    let covered = Set(ToolPresenters.covered)
    for name in ["bash", "read", "run_code", "edit", "write", "grep", "glob"] { #expect(covered.contains(name)) }
  }
}
