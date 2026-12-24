import Foundation
import Testing
@testable import RemoteKit
@Suite("Ask-user card") struct AskUserPresenterTests {
  private func card(args: String, result: String = "", hasResult: Bool = true) -> ToolCard { ToolPresenters.card(for: ToolCallInput(name: "ask_user_question", arguments: args, result: result, hasResult: hasResult)) }
  private let unanswered = #"{"questions":[{"id":"q1","header":"Start","question":"Which way?","options":[{"label":"a","description":"left"},{"label":"b"}]}]}"#
  @Test("an unanswered question lists every option and claims no answer") func unansweredListsOptions() {
    let presented = card(args: unanswered)
    #expect(presented.summary == "1 question")
    #expect(presented.blocks.count == 2)
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs.count == 1)
    #expect(pairs[0].key == "Start: Which way?")
    #expect(pairs[0].value == "")
    guard case .list(let title, let items) = presented.blocks[1] else { Issue.record("no list block"); return }
    #expect(title == nil)
    #expect(items == ["a", "b"])
    for block in presented.blocks {
      if case .text(let text) = block { Issue.record("unexpected text block: \(text)") }
      if case .keyValues(let pairs) = block {
        for pair in pairs { #expect(pair.value != "no answer") }
      }
    }
  }
  @Test("a single-select answer keeps the option and marks the chosen one") func singleSelectMarksTheChoice() {
    let presented = card(args: unanswered, result: #"{"answers":[{"id":"q1","selected":["b"]}]}"#)
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs[0].value == "b")
    guard case .list(_, let items) = presented.blocks[1] else { Issue.record("no list block"); return }
    #expect(items == ["a", "[x] b"])
  }
  @Test("a multi-select answer marks each choice and keeps the free text") func multiSelectAddsCustom() {
    let args = #"{"questions":[{"id":"q1","question":"Which ones?","multiSelect":true,"options":[{"label":"a"},{"label":"b"},{"label":"c"}]}]}"#
    let presented = card(args: args, result: #"{"answers":[{"id":"q1","selected":["a","c"],"custom":"and this"}]}"#)
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs[0].value == "a, c, and this")
    guard case .list(_, let items) = presented.blocks[1] else { Issue.record("no list block"); return }
    #expect(items == ["[x] a", "b", "[x] c"])
  }
  @Test("a single-select free-text answer replaces the choice it overrides") func singleSelectCustomOverrides() {
    let presented = card(args: unanswered, result: #"{"answers":[{"id":"q1","selected":["a"],"custom":"neither"}]}"#)
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs[0].value == "neither")
    guard case .list(_, let items) = presented.blocks[1] else { Issue.record("no list block"); return }
    #expect(items == ["a", "b"])
  }
  @Test("a free-text-only question carries the text and no list") func freeTextOnlyHasNoList() {
    let args = #"{"questions":[{"id":"q1","question":"Name it"}]}"#
    let presented = card(args: args, result: #"{"answers":[{"id":"q1","selected":[],"custom":"cordis"}]}"#)
    #expect(presented.blocks.count == 1)
    guard case .keyValues(let pairs) = presented.blocks.first else { Issue.record("no key-value block"); return }
    #expect(pairs[0].value == "cordis")
  }
  @Test("two questions get two lists, each titled with its own question") func twoQuestionsGetTitledLists() {
    let args = #"{"questions":[{"id":"q1","header":"Start","question":"Which way?","options":[{"label":"a"}]},{"id":"q2","question":"And then?","options":[{"label":"x"}]}]}"#
    let presented = card(args: args, result: #"{"answers":[{"id":"q1","selected":["a"]}]}"#)
    #expect(presented.summary == "2 questions")
    #expect(presented.blocks.count == 3)
    guard case .list(let title, let items) = presented.blocks[1] else { Issue.record("no first list"); return }
    #expect(title == "Start")
    #expect(items == ["[x] a"])
    guard case .list(let secondTitle, let secondItems) = presented.blocks[2] else { Issue.record("no second list"); return }
    #expect(secondTitle == "And then?")
    #expect(secondItems == ["x"])
  }
  @Test("a running question with no result still shows its options") func runningShowsOptions() {
    let presented = card(args: unanswered, hasResult: false)
    #expect(presented.status == .running)
    guard case .list(_, let items) = presented.blocks.last else { Issue.record("no list block"); return }
    #expect(items == ["a", "b"])
  }
}
