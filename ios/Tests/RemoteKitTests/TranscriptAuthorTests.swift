import Foundation
import Testing
@testable import RemoteKit
@Suite("row authors") struct TranscriptAuthorTests {
  private func row(_ kind: TranscriptItem.Kind, _ source: String?) -> TranscriptItem { TranscriptItem(kind: kind, text: "x", sourceKind: source) }
  @Test("a prompt is the person") func prompt() {
    #expect(row(.user, "user").author == .person)
    #expect(row(.user, "user-approval").author == .person)
  }
  @Test("a tool result carried through a user row is the tool") func toolResult() {
    #expect(row(.user, "ptc-mode").author == .tool)
    #expect(row(.toolCall, "tool").author == .tool)
    #expect(row(.toolResult, "tool-result").author == .tool)
  }
  @Test("another agent is an agent") func agent() {
    #expect(row(.user, "agent-message").author == .agent)
    #expect(row(.user, "subagent-settled").author == .agent)
    #expect(row(.assistant, "model").author == .agent)
  }
  @Test("the harness is the host") func host() {
    #expect(row(.user, "runtime-context").author == .host)
    #expect(row(.user, "llm-verifier").author == .host)
    #expect(row(.user, "skill-catalog").author == .host)
  }
  @Test("a row with no recorded source never becomes a person") func unknownSource() {
    #expect(row(.user, nil).author == .host)
    #expect(row(.assistant, nil).author == .agent)
    #expect(row(.toolResult, nil).author == .tool)
  }
  @Test("the tag reads as a word and a glyph") func labels() {
    #expect(TranscriptItem.Author.person.label == "You")
    #expect(TranscriptItem.Author.tool.label == "Tool")
    #expect(TranscriptItem.Author.host.label == "Host")
    #expect(TranscriptItem.Author.agent.symbol == "sparkles")
  }
}
