import Foundation
import Testing
@testable import RemoteKit
@Suite("prose quote composition (§3.3)") struct ProseQuoteCompositionTests {
  private func passage(_ text: String, seq: Int? = 12) -> ProseQuote { ProseQuote(seq: seq, text: text) }
  @Test("one passage and one question, byte for byte") func onePassageAndOneQuestion() {
    let prompt = ProseQuoteComposition.prompt([passage("The host retries the frame.")], question: "why does it retry?")
    #expect(prompt == "> The host retries the frame.\n\nwhy does it retry?")
  }
  @Test("a passage keeps its own lines, one marker each") func linesOfOnePassage() {
    let prompt = ProseQuoteComposition.prompt([passage("A retry needs an acknowledgement.\nThe acknowledgement is what is missing.")], question: "q")
    #expect(prompt == "> A retry needs an acknowledgement.\n" + "> The acknowledgement is what is missing.\n\nq")
  }
  @Test("passages keep the order they were added in, and the question comes last") func order() {
    let prompt = ProseQuoteComposition.prompt([passage("one", seq: 3), passage("two", seq: 9), passage("three", seq: 5)], question: "which one?")
    #expect(prompt == "> one\n\n> two\n\n> three\n\nwhich one?")
  }
  @Test("no question sends the passages alone, with no trailing line") func withoutAQuestion() {
    #expect(ProseQuoteComposition.prompt([passage("one"), passage("two")]) == "> one\n\n> two")
    #expect(ProseQuoteComposition.prompt([passage("one")], question: "") == "> one")
    #expect(ProseQuoteComposition.prompt([passage("one")], question: " \n\t\n") == "> one")
  }
  @Test("a blank line stays a blank quote line, and a marker already in the text is kept") func blankLinesAndMarkers() {
    let source = "first paragraph\n\n> a line that was already quoted\nlast"
    let prompt = ProseQuoteComposition.prompt([passage(source)])
    #expect(prompt == "> first paragraph\n>\n> > a line that was already quoted\n> last")
  }
  @Test("leading whitespace goes, and the tail of a line stays") func whitespaceOfALine() {
    let prompt = ProseQuoteComposition.prompt([passage("  indented\n\ttabbed\n　wide\nkept  \nnext")])
    #expect(prompt == "> indented\n> tabbed\n> wide\n> kept  \n> next")
  }
  @Test("a terminator ends the last line instead of opening an empty one") func trailingTerminator() {
    #expect(ProseQuoteComposition.prompt([passage("one\n")]) == "> one")
    #expect(ProseQuoteComposition.prompt([passage("one\n\n")]) == "> one\n>")
  }
  @Test("a carriage return does not reach a quote line") func carriageReturns() { #expect(ProseQuoteComposition.prompt([passage("a\r\nb\rc")]) == "> a\n> b\n> c") }
  @Test("the question is trimmed the way a draft is, and keeps its own line breaks") func questionShape() {
    #expect(ProseQuoteComposition.prompt([passage("a")], question: "\n  why?\n") == "> a\n\nwhy?")
    #expect(ProseQuoteComposition.prompt([passage("a")], question: "why?\nand how?") == "> a\n\nwhy?\nand how?")
  }
  @Test("nothing to send is nil, and an empty passage is not a block") func nothingToSend() {
    #expect(ProseQuoteComposition.prompt([]) == nil)
    #expect(ProseQuoteComposition.prompt([], question: "   ") == nil)
    #expect(ProseQuoteComposition.prompt([passage("")]) == nil)
    #expect(ProseQuoteComposition.prompt([passage("")], question: "why?") == "why?")
  }
  @Test("two quotations of one sentence are two values, because they have two ids") func identity() {
    let first = passage("same sentence")
    let second = passage("same sentence")
    #expect(first != second)
    #expect(Set([first, second]).count == 2)
  }
}
private actor ForkSpy: SessionForkTransport {
  private var seen: [JSONValue] = []
  private let answer: Result<JSONValue, any Error>
  init(answer: Result<JSONValue, any Error>) { self.answer = answer }
  func forkSession(sessionID: String, atSeq: Int?) async throws -> JSONValue {
    seen.append(SessionFork.payload(sessionID: sessionID, atSeq: atSeq))
    return try answer.get()
  }
  var count: Int { seen.count }
  var payloads: [JSONValue] { seen }
}
private actor PromptSpy: SessionPromptTransport {
  private var seen: [JSONValue] = []
  private let answer: Result<JSONValue, any Error>
  init(answer: Result<JSONValue, any Error> = .success(.object(["accepted": .bool(true)]))) { self.answer = answer }
  func sendPrompt(_ payload: JSONValue) async throws -> JSONValue {
    seen.append(payload)
    return try answer.get()
  }
  var count: Int { seen.count }
  var payloads: [JSONValue] { seen }
}
@Suite("prose quote thread: fork, then its first prompt") @MainActor struct ProseQuoteThreadTests {
  private func makeStore(fork: ForkSpy, prompt: PromptSpy, defaults: UserDefaults) -> SessionStore { makeTestStore(log: EventLog(fileStem: "prose-quote-tests"), readTransport: EmptyBaseline(), forkTransport: fork, promptTransport: prompt, topicThreadDefaults: defaults) }
  private func liveStore(fork: ForkSpy, prompt: PromptSpy, defaults: UserDefaults) async -> SessionStore {
    let store = makeStore(fork: fork, prompt: prompt, defaults: defaults)
    store.armLinkForAutomation(.live(paired: false), capabilities: [ProtocolV1.forkCapability])
    await store.open(sessionID: "session-parent")
    return store
  }
  @Test("the fork cuts at the furthest passage, and the prompt is addressed to the child") func forkThenPrompt() async {
    let fork = ForkSpy(answer: .success(.object(["sessionId": .string("session-child")])))
    let prompt = PromptSpy()
    let defaults = scratchDefaults("prosequote")
    let store = await liveStore(fork: fork, prompt: prompt, defaults: defaults)
    let outcome = await store.startProseQuoteThread([ProseQuote(seq: 40, text: "the first passage"), ProseQuote(seq: 12, text: "an earlier one")], question: "why does it retry?", summary: "the row it was quoted from", entry: .messageRow)
    #expect(await fork.count == 1)
    #expect(await fork.payloads.first?["sessionId"]?.stringValue == "session-parent")
    #expect(await fork.payloads.first?["atSeq"]?.intValue == 40)
    #expect(await prompt.count == 1)
    let sent = await prompt.payloads.first
    #expect(sent?["sessionId"]?.stringValue == "session-child")
    #expect(sent?["text"]?.stringValue == "> the first passage\n\n> an earlier one\n\nwhy does it retry?")
    #expect(sent?["requestId"]?.stringValue?.isEmpty == false)
    guard case .started(let thread) = outcome else {
      Issue.record("the fork succeeded and the prompt was accepted, but the outcome is \(outcome)")
      return
    }
    #expect(thread.id == "session-child")
    #expect(thread.atSeq == 40)
    #expect(thread.title == "the row it was quoted from")
    #expect(outcome.report == nil)
    #expect(store.selectedSessionID == "session-parent")
    #expect(store.transcript.isEmpty)
    #expect(store.topicThreads(for: "session-parent").map(\.id) == ["session-child"])
    let persisted = TopicThreadLedger.decode(defaults.data(forKey: TopicThreadLedger.defaultsKey))
    #expect(persisted.threads.map(\.id) == ["session-child"])
    #expect(persisted.threads.first?.atSeq == 40)
  }
  @Test("a fork the host refuses sends no prompt and leaves no row") func refusedFork() async {
    let fork = ForkSpy(answer: .failure(BridgeFailure(code: "session/fork-unavailable", message: "this session cannot be forked")))
    let prompt = PromptSpy()
    let defaults = scratchDefaults("prosequote")
    let store = await liveStore(fork: fork, prompt: prompt, defaults: defaults)
    let outcome = await store.startProseQuoteThread([ProseQuote(seq: 40, text: "a passage")], question: "why?", entry: .messageRow)
    #expect(await fork.count == 1)
    #expect(await prompt.count == 0)
    guard case .notForked(.hostText(let text)) = outcome else {
      Issue.record("a host refusal became \(outcome)")
      return
    }
    #expect(text.contains("session/fork-unavailable"))
    #expect(text.contains("this session cannot be forked"))
    #expect(outcome.report == text)
    #expect(outcome.thread == nil)
    #expect(store.topicThreads.threads.isEmpty)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) == nil)
  }
  @Test("a host that announced no session.fork.v1 is sent neither frame and gains no row") func withheldFork() async {
    let fork = ForkSpy(answer: .success(.object(["sessionId": .string("session-child")])))
    let prompt = PromptSpy()
    let defaults = scratchDefaults("prosequote")
    let store = makeStore(fork: fork, prompt: prompt, defaults: defaults)
    await store.open(sessionID: "session-parent")
    let outcome = await store.startProseQuoteThread([ProseQuote(seq: 4, text: "a passage")], question: "why?", entry: .messageRow)
    #expect(outcome == .notForked(.hostDoesNotServeFork))
    #expect(await fork.count == 0)
    #expect(await prompt.count == 0)
    #expect(store.topicThreads.threads.isEmpty)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) == nil)
  }
  @Test("a prompt the host refuses keeps the row and prints the host's words") func refusedPrompt() async {
    let fork = ForkSpy(answer: .success(.object(["sessionId": .string("session-child")])))
    let prompt = PromptSpy(answer: .failure(BridgeFailure(code: "invalid-args", message: "text must not be empty")))
    let defaults = scratchDefaults("prosequote")
    let store = await liveStore(fork: fork, prompt: prompt, defaults: defaults)
    let outcome = await store.startProseQuoteThread([ProseQuote(seq: 40, text: "a passage")], question: "why?", entry: .messageRow)
    #expect(await fork.count == 1)
    #expect(await prompt.count == 1)
    guard case .promptRefused(let thread, let report) = outcome else {
      Issue.record("a refused first prompt became \(outcome)")
      return
    }
    #expect(thread.id == "session-child")
    #expect(report.contains("invalid-args"))
    #expect(report.contains("text must not be empty"))
    #expect(outcome.report == report)
    #expect(outcome.thread?.id == "session-child")
    #expect(store.topicThreads(for: "session-parent").map(\.id) == ["session-child"])
    let persisted = TopicThreadLedger.decode(defaults.data(forKey: TopicThreadLedger.defaultsKey))
    #expect(persisted.threads.map(\.id) == ["session-child"])
  }
  @Test("nothing to send opens no thread, sends no frame and writes no row") func nothingToSend() async {
    let fork = ForkSpy(answer: .success(.object(["sessionId": .string("session-child")])))
    let prompt = PromptSpy()
    let defaults = scratchDefaults("prosequote")
    let store = makeStore(fork: fork, prompt: prompt, defaults: defaults)
    let outcome = await store.startProseQuoteThread([], question: "  \n ", entry: .messageRow)
    #expect(outcome == .nothingToSend)
    #expect(outcome.thread == nil)
    #expect(outcome.report == nil)
    #expect(await fork.count == 0)
    #expect(await prompt.count == 0)
    #expect(store.topicThreads.threads.isEmpty)
    #expect(defaults.data(forKey: TopicThreadLedger.defaultsKey) == nil)
  }
  @Test("passages that carry no seq ask the host to choose the cut") func noSeq() async {
    let fork = ForkSpy(answer: .success(.object(["sessionId": .string("session-child")])))
    let prompt = PromptSpy()
    let store = await liveStore(fork: fork, prompt: prompt, defaults: scratchDefaults("prosequote"))
    let outcome = await store.startProseQuoteThread([ProseQuote(seq: nil, text: "a passage")], question: "why?", entry: .messageRow)
    #expect(await fork.payloads.first?["atSeq"] == nil)
    #expect(await prompt.count == 1)
    #expect(outcome.thread?.atSeq == nil)
  }
}
