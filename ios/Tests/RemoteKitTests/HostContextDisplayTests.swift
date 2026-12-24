import Foundation
import Testing
@testable import RemoteKit
@Suite("host context display") struct HostContextDisplayTests {
  private func block(_ body: String) -> InjectedContext { InjectedContext(kind: .systemReminder, body: body, skill: nil) }
  @Test("every tier round-trips through the raw value it is stored as") func rawValueRoundTrip() {
    #expect(HostContextDisplay(rawValue: "folded") == .folded)
    #expect(HostContextDisplay(rawValue: "summaryOnly") == .summaryOnly)
    #expect(HostContextDisplay(rawValue: "hidden") == .hidden)
    for display in HostContextDisplay.allCases { #expect(HostContextDisplay(rawValue: display.rawValue) == display) }
  }
  @Test("a missing or unknown saved value answers the shipped tier") func storedValueFallsBack() {
    #expect(HostContextDisplay(stored: nil) == .folded)
    #expect(HostContextDisplay(stored: "") == .folded)
    #expect(HostContextDisplay(stored: "collapsed") == .folded)
    #expect(HostContextDisplay(stored: "hidden") == .hidden)
    #expect(HostContextDisplay(stored: "summaryOnly") == .summaryOnly)
  }
  @Test("the preview line is the block's first line, one space between its words") func previewLineTakesTheFirstLine() {
    #expect(block("First line.\nSecond line.").previewLine == "First line.")
    #expect(block("   First   line   here.\nSecond.").previewLine == "First line here.")
    #expect(block("Tabs\tand   spaces\nnext").previewLine == "Tabs and spaces")
    #expect(block("\n  \n The words.\nMore.").previewLine == "The words.")
  }
  @Test("a block with no words has no preview line") func previewLineOfAnEmptyBody() {
    #expect(block("").previewLine == "")
    #expect(block("   \n\t\n  ").previewLine == "")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: block("")) == nil)
  }
  @Test("each tier decides the surface, the body and the chevron") func tierBehaviour() {
    #expect(HostContextDisplay.folded.drawsSurface)
    #expect(HostContextDisplay.folded.allowsBody)
    #expect(HostContextDisplay.folded.showsChevron)
    #expect(HostContextDisplay.summaryOnly.drawsSurface)
    #expect(!HostContextDisplay.summaryOnly.allowsBody)
    #expect(!HostContextDisplay.summaryOnly.showsChevron)
    #expect(!HostContextDisplay.hidden.drawsSurface)
    #expect(!HostContextDisplay.hidden.allowsBody)
    #expect(!HostContextDisplay.hidden.showsChevron)
  }
  @Test("the shipped tier draws the line the page has always drawn") func standardIsThePageAsItIs() {
    let context = block("Current runtime context.\nWorking directory: /tmp")
    #expect(HostContextDisplay.standard == .folded)
    #expect(HostContextDisplay.allCases == [.folded, .summaryOnly, .hidden])
    #expect(HostContextDisplay.standard.drawsSurface)
    #expect(HostContextDisplay.standard.allowsBody)
    #expect(HostContextDisplay.standard.showsChevron)
    #expect(HostContextDisplay.standard.secondaryLine(for: context) == context.summary)
    #expect(HostContextDisplay.standard.secondaryLine(for: context) != "Current runtime context.")
  }
  @Test("the summary tier quotes the block's words where the fold quotes its size") func summaryTierQuotesTheBody() {
    let context = block("Current runtime context.\nWorking directory: /tmp")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: context) == "Current runtime context.")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: context) != context.summary)
    #expect(HostContextDisplay.hidden.secondaryLine(for: context) == nil)
  }
  @Test("each tier names itself once, in a word and in a sentence") func wordsAreTheirOwn() {
    let words = HostContextDisplay.allCases.map(\.word)
    let sentences = HostContextDisplay.allCases.map(\.sentence)
    #expect(words.allSatisfy { !$0.isEmpty })
    #expect(sentences.allSatisfy { !$0.isEmpty })
    #expect(Set(words).count == HostContextDisplay.allCases.count)
    #expect(Set(sentences).count == HostContextDisplay.allCases.count)
  }
  @Test("the three tiers answer one size, one first line, and no line at all") func theMappingInTierOrder() {
    let context = block("Current runtime context.\nWorking directory: /tmp")
    #expect(HostContextDisplay.allCases.map { $0.secondaryLine(for: context) } == [context.summary, "Current runtime context.", nil])
  }
  @Test("the summary line is the block's own first words, wherever the source wrapped it") func summaryLineIsTheFirstWords() {
    let context = block("\n\n  A wrapped line that the source\nwrapped at a column.\nSecond paragraph.")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: context) == "A wrapped line that the source")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: context) != context.summary)
    #expect(HostContextDisplay.folded.secondaryLine(for: context) == context.summary)
  }
  @Test("a block with no words has a size, and no line anywhere else") func emptyBodyAtEveryTier() {
    let empty = block("")
    #expect(HostContextDisplay.folded.secondaryLine(for: empty) == "Empty")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: empty) == nil)
    #expect(HostContextDisplay.hidden.secondaryLine(for: empty) == nil)
    let blanks = block("  \n\t\n ")
    #expect(HostContextDisplay.folded.secondaryLine(for: blanks) == blanks.summary)
    #expect(HostContextDisplay.folded.secondaryLine(for: blanks) != "Empty")
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: blanks) == nil)
  }
  @Test("the line under the name is one line wherever a tier draws one") func everyDrawnLineIsOneLine() {
    for body in ["One.\nTwo.", "  One   line  \nTwo.", "\n\nOne.\nTwo.", "One long line with no break."] {
      for display in [HostContextDisplay.folded, .summaryOnly] {
        let line = display.secondaryLine(for: block(body))
        #expect(line?.contains("\n") == false)
        #expect(line == line?.trimmingCharacters(in: .whitespaces))
      }
    }
  }
  @Test("a loaded skill answers the same line as any other block") func skillAnswersTheSameLine() {
    let skill = InjectedContext(kind: .skillContent, body: "The rules of a skill.\nSecond line.", skill: InjectedContext.LoadedSkill(name: "a-skill", description: "What it does."))
    #expect(HostContextDisplay.folded.secondaryLine(for: skill) == skill.summary)
    #expect(HostContextDisplay.summaryOnly.secondaryLine(for: skill) == "The rules of a skill.")
    #expect(HostContextDisplay.hidden.secondaryLine(for: skill) == nil)
  }
  @Test("the preview line folds every run inside its first line, and takes only that line") func previewLineFoldsEveryRun() {
    #expect(block("\t\tIndented\tline\t\nsecond").previewLine == "Indented line")
    #expect(block("A\nB\nC").previewLine == "A")
    #expect(block("Carriage\r\nreturn").previewLine == "Carriage return")
  }
}
