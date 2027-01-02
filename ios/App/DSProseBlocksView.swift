import MarkdownUI
import RemoteKit
import SwiftUI
import UIKit
struct DSProseBlocksView: View {
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  private let pieces: [Piece]
  private let level: DSMarkdown.Level
  private let color: UIColor
  private let onQuote: (ProseQuoteAction, String) -> Void
  init(
    _ markdown: String,
    level: DSMarkdown.Level,
    streaming: Bool = false,
    color: UIColor = .label,
    onQuote: @escaping (ProseQuoteAction, String) -> Void
  ) {
    self.level = level
    self.color = color
    self.onQuote = onQuote
    self.pieces = streaming
      ? Self.streamingPieces(for: markdown)
      : Self.cachedPieces(for: markdown)
  }
  private static let maxCachedMarkdownBytes = 65_536
  private static let pieceCache: NSCache<NSString, CachedPieces> = {
    let cache = NSCache<NSString, CachedPieces>()
    cache.countLimit = 256
    cache.totalCostLimit = 4 * 1024 * 1024
    return cache
  }()
  private static let runCacheBytes = 4 * 1024 * 1024
  private static let runCache: NSCache<NSString, ProseRunSnapshot> = {
    let cache = NSCache<NSString, ProseRunSnapshot>()
    cache.countLimit = 512
    cache.totalCostLimit = runCacheBytes
    return cache
  }()
  private static let noRun = ProseRunSnapshot(paragraphs: [], top: 0, bottom: 0)
  private static func cachedPieces(for markdown: String) -> [Piece] {
    let byteCount = markdown.utf8.count
    let key = markdown as NSString
    if byteCount <= maxCachedMarkdownBytes, let hit = pieceCache.object(forKey: key) { return hit.pieces }
    let pieces = ProseBlocks.split(markdown).map { block -> Piece in
      switch block.kind {
      case .proseRun:
        let run = snapshot(for: block.source)
        return Piece(block: block, run: run, top: run.top, bottom: run.bottom)
      case .codeBlock, .table: return Piece(block: block, run: noRun, top: 0, bottom: DS.Space.m)
      }
    }
    if byteCount <= maxCachedMarkdownBytes { pieceCache.setObject(CachedPieces(pieces), forKey: key, cost: max(1, byteCount)) }
    return pieces
  }
  private static func streamingPieces(for markdown: String) -> [Piece] {
    var result: [Piece] = []
    for block in ProseBlocks.split(markdown) {
      switch block.kind {
      case .proseRun:
        let chunks = splitStreamingParagraphs(block.source)
        if chunks.count <= 1 {
          let run = snapshot(for: block.source)
          result.append(Piece(block: block, run: run, top: run.top, bottom: run.bottom))
        } else {
          for chunk in chunks {
            let run = snapshot(for: chunk)
            result.append(Piece(block: ProseBlock(kind: .proseRun, source: chunk), run: run, top: run.top, bottom: run.bottom))
          }
        }
      case .codeBlock, .table: result.append(Piece(block: block, run: noRun, top: 0, bottom: DS.Space.m))
      }
    }
    return result
  }
  private static func splitStreamingParagraphs(_ source: String) -> [String] {
    var chunks: [String] = []
    var start = source.startIndex
    var cursor = start
    while cursor < source.endIndex {
      if source[cursor] == "\n" {
        let next = source.index(after: cursor)
        if next < source.endIndex, source[next] == "\n" {
          let chunk = String(source[start..<cursor])
          if !chunk.isEmpty { chunks.append(chunk) }
          var after = source.index(after: next)
          while after < source.endIndex, source[after] == "\n" { after = source.index(after: after) }
          start = after
          cursor = after
          continue
        }
      }
      cursor = source.index(after: cursor)
    }
    if start < source.endIndex {
      let tail = String(source[start..<source.endIndex])
      if !tail.isEmpty { chunks.append(tail) }
    }
    return chunks
  }
  private static func isPlainText(_ source: String) -> Bool {
    var prevWasDigit = false
    for byte in source.utf8 {
      switch byte {
      case 0x09, // \t
           0x21, // !
           0x23, // #
           0x26, // &
           0x2A, // *
           0x2B, // +
           0x2D, // -
           0x3A, // : (autolinks)
           0x3C, // <
           0x3D, // =
           0x3E, // >
           0x5B, // [
           0x5C, // \
           0x5D, // ]
           0x5F, // _
           0x60, // `
           0x7C, // |
           0x7E: // ~
        return false
      case 0x2E where prevWasDigit: // "1." ordered list
        return false
      default: prevWasDigit = (byte >= 0x30 && byte <= 0x39)
      }
    }
    return true
  }
  private static func snapshot(for source: String) -> ProseRunSnapshot {
    let cost = source.utf8.count
    let key = source as NSString
    if let hit = runCache.object(forKey: key) { return hit }
    let run: ProseRunSnapshot
    if isPlainText(source) {
      let plain = splitStreamingParagraphs(source)
      let bottom: CGFloat = plain.isEmpty ? 0 : DS.Space.m
      run = ProseRunSnapshot(plainParagraphs: plain, top: 0, bottom: bottom)
    } else {
      let paragraphs = ProseRun.paragraphs(source)
      let edges = ProseRunText.runMargins(paragraphs)
      run = ProseRunSnapshot(paragraphs: paragraphs, top: edges.top, bottom: edges.bottom)
    }
    if cost <= runCacheBytes { runCache.setObject(run, forKey: key, cost: max(1, cost)) }
    return run
  }
  private final class CachedPieces: NSObject, @unchecked Sendable {
    let pieces: [Piece]
    init(_ pieces: [Piece]) { self.pieces = pieces }
  }
  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      ForEach(Array(pieces.enumerated()), id: \.offset) { index, piece in
        content(piece)
          .padding(.top, index == 0 ? 0 : max(piece.top, pieces[index - 1].bottom))
      }
    }
    .dsLeading()
  }
  @ViewBuilder private func content(_ piece: Piece) -> some View {
    switch piece.block.kind {
    case .proseRun: DSProseRunView(run: piece.run, level: level, color: color, onQuote: onQuote)
    case .codeBlock, .table:
      Markdown(piece.block.source)
        .markdownTextStyle {
          FontSize(ProseRunText.baseSize(level, dynamicTypeSize))
          FontWeight(level.proseSwiftUIWeight)
        }
        .markdownTheme(.ds).tint(DSColor.accentText).foregroundStyle(Color(color)).dsLeading()
    }
  }
  private struct Piece {
    let block: ProseBlock
    let run: ProseRunSnapshot
    let top: CGFloat
    let bottom: CGFloat
  }
}
final class ProseRunSnapshot: Equatable {
  let paragraphs: [ProseParagraph]
  let plainParagraphs: [String]?
  let top: CGFloat
  let bottom: CGFloat
  init(paragraphs: [ProseParagraph], top: CGFloat, bottom: CGFloat) {
    self.paragraphs = paragraphs
    self.plainParagraphs = nil
    self.top = top
    self.bottom = bottom
  }
  init(plainParagraphs: [String], top: CGFloat, bottom: CGFloat) {
    self.paragraphs = []
    self.plainParagraphs = plainParagraphs
    self.top = top
    self.bottom = bottom
  }
  static func == (lhs: ProseRunSnapshot, rhs: ProseRunSnapshot) -> Bool { lhs === rhs }
}
