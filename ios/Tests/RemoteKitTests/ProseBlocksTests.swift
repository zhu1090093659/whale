import Foundation
import Testing
@testable import RemoteKit
@Suite("Prose blocks") struct ProseBlocksTests {
  @Test("plain prose is one run, its source unchanged") func plainProse() {
    let markdown = "# Title\n\nOne *two* `three`.\n\n- a\n- b\n\n> quote\n\n---\n\nEnd."
    let blocks = ProseBlocks.split(markdown)
    #expect(blocks == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a fenced code block cuts the run and keeps its fences") func codeBlock() {
    let markdown = "Before.\n\n```swift\nlet a = 1\n| not | a table |\n|---|---|\n```\n\nAfter."
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: "Before."), ProseBlock(kind: .codeBlock, source: "```swift\nlet a = 1\n| not | a table |\n|---|---|\n```"), ProseBlock(kind: .proseRun, source: "After.")])
  }
  @Test("a tilde fence closes only on its own character, and an open fence runs to the end") func fenceRules() {
    #expect(ProseBlocks.split("~~~~\n```\n~~~\nstill code\n~~~~\ntail") == [ProseBlock(kind: .codeBlock, source: "~~~~\n```\n~~~\nstill code\n~~~~"), ProseBlock(kind: .proseRun, source: "tail")])
    #expect(ProseBlocks.split("text\n```\nopen") == [ProseBlock(kind: .proseRun, source: "text"), ProseBlock(kind: .codeBlock, source: "```\nopen")])
  }
  @Test("a GFM table is cut out up to the blank line") func table() {
    let table = "| a | b |\n|:--|--:|\n| 1 | 2 |\n| 3 | 4 |"
    #expect(ProseBlocks.split("Intro\n\(table)\n\nOutro") == [ProseBlock(kind: .proseRun, source: "Intro"), ProseBlock(kind: .table, source: table), ProseBlock(kind: .proseRun, source: "Outro")])
  }
  @Test("a pipe line without a matching delimiter row stays prose, and --- is not a table") func notTables() {
    let markdown = "a | b\n|---|---|---|\n\nTitle\n---"
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a mixed document keeps its order") func mixed() {
    let markdown = """
      ## Plan

      Step one.

      ```sh
      make test
      ```
      | k | v |
      |---|---|
      | x | y |

      1. first
      2. second

      ```
      done
      ```
      """
    #expect(ProseBlocks.split(markdown).map(\.kind) == [.proseRun, .codeBlock, .table, .proseRun, .codeBlock])
    #expect(ProseBlocks.split(markdown)[3].source == "1. first\n2. second")
  }
  @Test("an empty or blank document has no blocks") func empty() {
    #expect(ProseBlocks.split("").isEmpty)
    #expect(ProseBlocks.split("\n  \n\n").isEmpty)
  }
  @Test("paragraphs rebuild headings, lists, quotes and breaks from the intents") func paragraphs() {
    let paragraphs = ProseRun.paragraphs("# H\n\nText *em*\n\n- a\n  - b\n1. one\n\n> q\n\n---")
    #expect(paragraphs.map(\.role) == [.heading(1), .paragraph, .paragraph, .paragraph, .paragraph, .paragraph, .thematicBreak])
    #expect(String(paragraphs[1].content.characters) == "Text em")
    #expect(paragraphs[2].lists == [.init(ordered: false, ordinal: 1)])
    #expect(paragraphs[3].lists == [.init(ordered: false, ordinal: 1), .init(ordered: false, ordinal: 1)])
    #expect(paragraphs[4].lists == [.init(ordered: true, ordinal: 1)])
    #expect(paragraphs[2].opensItem && paragraphs[3].opensItem)
    #expect(paragraphs[5].quoteDepth == 1)
    #expect(ProseRun.paragraphs("").isEmpty)
  }
  @Test("a fence indented inside an ordered item stays in the run") func fenceInOrderedItem() {
    let markdown = "1. 第一步\n   ```sh\n   ls\n   ```\n2. 第二步"
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a fence indented inside a bullet item stays in the run") func fenceInBulletItem() {
    let markdown = "- 项\n  ```\n  x\n  ```\n- 项二"
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a table indented inside a bullet item stays in the run") func tableInBulletItem() {
    let markdown = "- 项\n  | a | b |\n  |---|---|\n  | 1 | 2 |\n- 项二"
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a fence behind a quote prefix stays in the run") func fenceInQuote() {
    let markdown = "> ```\n> x\n> ```"
    #expect(ProseBlocks.split(markdown) == [ProseBlock(kind: .proseRun, source: markdown)])
  }
  @Test("a column-0 fence after a list still cuts a block") func columnZeroFenceAfterList() {
    #expect(ProseBlocks.split("1. 第一步\n```sh\nls\n```\n2. 第二步") == [ProseBlock(kind: .proseRun, source: "1. 第一步"), ProseBlock(kind: .codeBlock, source: "```sh\nls\n```"), ProseBlock(kind: .proseRun, source: "2. 第二步")])
  }
  @Test("a column-0 table still cuts a block and stops before a list item") func columnZeroTableStopsAtList() {
    #expect(ProseBlocks.split("- 项\n| a | b |\n|---|---|\n| 1 | 2 |\n- 项二\n3. 三") == [ProseBlock(kind: .proseRun, source: "- 项"), ProseBlock(kind: .table, source: "| a | b |\n|---|---|\n| 1 | 2 |"), ProseBlock(kind: .proseRun, source: "- 项二\n3. 三")])
  }
  @Test("CRLF and LF inputs produce identical split blocks") func crlfAndLfSplitEquivalence() {
    let lf = "- alpha\n\n```swift\nlet x = 1\n```\n| h1 | h2 |\n|---|---|\n| v1 | v2 |\ntail"
    let crlf = lf.replacingOccurrences(of: "\n", with: "\r\n")
    #expect(ProseBlocks.split(crlf) == ProseBlocks.split(lf))
    #expect(ProseBlocks.split("").isEmpty)
    #expect(ProseBlocks.split("   \n\t\n").isEmpty)
  }
}
