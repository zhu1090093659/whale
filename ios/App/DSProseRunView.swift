import RemoteKit
import SwiftUI
import UIKit
enum ProseQuoteAction {
  case askHere
  case newThread
}
/// Selectable TextKit 1 prose view with quote actions in the edit menu.
struct DSProseRunView: UIViewRepresentable {
  let run: ProseRunSnapshot
  let level: DSMarkdown.Level
  var color: UIColor = .label
  let onQuote: (ProseQuoteAction, String) -> Void
  @Environment(\.dynamicTypeSize) private var typeSize
  func makeCoordinator() -> Coordinator { Coordinator() }
  func makeUIView(context: Context) -> ProseTextView {
    let view = ProseTextView.make()
    view.isEditable = false
    view.isSelectable = true
    view.isScrollEnabled = false
    view.textContainerInset = .zero
    view.textContainer.lineFragmentPadding = 0
    view.backgroundColor = .clear
    view.adjustsFontForContentSizeCategory = false
    view.tintColor = UIColor(DSColor.accentText)
    view.linkTextAttributes = [.foregroundColor: UIColor(DSColor.accentText)]
    view.delegate = context.coordinator
    view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
    view.setContentHuggingPriority(.defaultLow, for: .horizontal)
    return view
  }
  func updateUIView(_ view: ProseTextView, context: Context) {
    context.coordinator.onQuote = onQuote
    let key = ProseRunText.Key(run: run, level: level, typeSize: typeSize, color: color)
    guard context.coordinator.key != key else { return }
    context.coordinator.key = key
    view.attributedText = ProseRunText.build(run, level: level, typeSize: typeSize, color: color).text
    view.setNeedsLayout()
  }
  func sizeThatFits(_ proposal: ProposedViewSize, uiView: ProseTextView, context: Context) -> CGSize? {
    let width = proposal.width ?? uiView.window?.windowScene?.screen.bounds.width ?? 320
    guard width > 0, width.isFinite else { return nil }
    let fitted = uiView.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude))
    return CGSize(width: width, height: ceil(fitted.height))
  }
  final class Coordinator: NSObject, UITextViewDelegate {
    var onQuote: (ProseQuoteAction, String) -> Void = { _, _ in }
    var key: ProseRunText.Key?
    func textView(_ textView: UITextView, editMenuForTextIn range: NSRange, suggestedActions: [UIMenuElement]) -> UIMenu? {
      let text = ProseRunText.quotedText(textView.attributedText, range: range)
      guard !text.isEmpty else { return UIMenu(children: suggestedActions) }
      let ask = UIAction(title: String(localized: "prose.quote.ask", defaultValue: "追问")) {
        [weak self] _ in self?.onQuote(.askHere, text)
      }
      let fork = UIAction(title: String(localized: "prose.quote.newThread", defaultValue: "开新线程")) {
        [weak self] _ in self?.onQuote(.newThread, text)
      }
      return UIMenu(children: [ask, fork] + suggestedActions)
    }
  }
}
/// TextKit 1 text view drawing quote bars and thematic-break hairlines aligned to glyph fragments.
final class ProseTextView: UITextView {
  private var decorations: [UIView] = []
  /// Manual TextKit 1 stack (init(usingTextLayoutManager:) skips Swift stored properties).
  static func make() -> ProseTextView {
    let storage = NSTextStorage()
    let manager = NSLayoutManager()
    let container = NSTextContainer(size: CGSize(width: 0, height: CGFloat.greatestFiniteMagnitude))
    container.widthTracksTextView = true
    manager.addTextContainer(container)
    storage.addLayoutManager(manager)
    return ProseTextView(frame: .zero, textContainer: container)
  }
  override func layoutSubviews() {
    super.layoutSubviews()
    placeDecorations()
  }
  private func placeDecorations() {
    var rects: [(CGRect, UIColor)] = []
    let storage = textStorage
    let manager = layoutManager
    let whole = NSRange(location: 0, length: storage.length)
    if whole.length > 0 {
      manager.ensureLayout(for: textContainer)
      var bars: [Int: (x: CGFloat, top: CGFloat, bottom: CGFloat)] = [:]
      var order: [Int] = []
      storage.enumerateAttribute(.proseQuoteBars, in: whole) { value, range, _ in
        guard let marks = value as? ProseQuoteBars else { return }
        let box = textBox(manager, range)
        for mark in marks.bars {
          if let held = bars[mark.id] {
            bars[mark.id] = (held.x, min(held.top, box.minY), max(held.bottom, box.maxY))
          } else {
            bars[mark.id] = (mark.x, box.minY, box.maxY)
            order.append(mark.id)
          }
        }
      }
      for id in order {
        guard let bar = bars[id] else { continue }
        rects.append((CGRect(x: bar.x, y: bar.top, width: DS.Space.xxs, height: bar.bottom - bar.top),
          UIColor(DSColor.tertiaryLabel)))
      }
      storage.enumerateAttribute(.proseRule, in: whole) { value, range, _ in
        guard value != nil else { return }
        let box = textBox(manager, range)
        rects.append((CGRect(x: 0, y: box.midY - DS.Metric.hairline / 2,
          width: textContainer.size.width, height: DS.Metric.hairline), UIColor(DSColor.separator)))
      }
    }
    while decorations.count < rects.count {
      let view = UIView()
      view.isUserInteractionEnabled = false
      addSubview(view)
      decorations.append(view)
    }
    for (index, view) in decorations.enumerated() {
      if index < rects.count {
        view.isHidden = false
        view.frame = rects[index].0
        view.backgroundColor = rects[index].1
      } else { view.isHidden = true }
    }
  }
  private func textBox(_ manager: NSLayoutManager, _ range: NSRange) -> CGRect {
    let glyphs = manager.glyphRange(forCharacterRange: range, actualCharacterRange: nil)
    var box = CGRect.null
    manager.enumerateLineFragments(forGlyphRange: glyphs) { _, used, _, lineGlyphs, _ in
      var line = used
      let lineChars = manager.characterRange(forGlyphRange: lineGlyphs, actualGlyphRange: nil)
      let end = NSMaxRange(lineChars)
      if end < self.textStorage.length,
        let style = self.textStorage.attribute(.paragraphStyle, at: lineChars.location, effectiveRange: nil)
          as? NSParagraphStyle,
        (self.textStorage.string as NSString).character(at: end - 1) == 0x0A
      { line.size.height -= style.lineSpacing }
      box = box.union(line)
    }
    return box.isNull ? .zero : box
  }
}
final class ProseQuoteBars: NSObject {
  let bars: [(id: Int, x: CGFloat)]
  init(_ bars: [(id: Int, x: CGFloat)]) { self.bars = bars }
}
extension NSAttributedString.Key {
  static let proseQuoteBars = NSAttributedString.Key("dev.dsh.prose.quoteBars")
  static let proseRule = NSAttributedString.Key("dev.dsh.prose.rule")
  static let proseMarker = NSAttributedString.Key("dev.dsh.prose.marker")
}
enum ProseRunText {
  struct Key: Equatable {
    let run: ProseRunSnapshot
    let level: DSMarkdown.Level
    let typeSize: DynamicTypeSize
    let color: UIColor
  }
  struct Built {
    let text: NSAttributedString
    let top: CGFloat
    let bottom: CGFloat
  }
  static func baseSize(_ level: DSMarkdown.Level, _ typeSize: DynamicTypeSize) -> CGFloat {
    let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(typeSize))
    return UIFont.preferredFont(forTextStyle: level.proseTextStyle, compatibleWith: traits).pointSize
  }
  static func quotedText(_ text: NSAttributedString, range: NSRange) -> String {
    guard range.length > 0, NSMaxRange(range) <= text.length else { return "" }
    var result = ""
    text.enumerateAttributes(in: range) { attributes, piece, _ in
      guard attributes[.proseMarker] == nil, attributes[.proseRule] == nil else { return }
      result += (text.string as NSString).substring(with: piece)
    }
    return result.replacingOccurrences(of: "\u{2028}", with: "\n")
      .trimmingCharacters(in: .whitespacesAndNewlines)
  }
  static func margins(_ role: ProseParagraph.Role) -> (top: CGFloat, bottom: CGFloat) {
    switch role {
    case .paragraph, .codeBlock: return (0, DS.Space.m)
    case .heading(let level): return (level <= 2 ? DS.Space.l : DS.Space.m, DS.Space.xs)
    case .thematicBreak: return (DS.Space.m, DS.Space.m)
    }
  }
  static func build(_ snapshot: ProseRunSnapshot, level: DSMarkdown.Level, typeSize: DynamicTypeSize, color: UIColor = .label) -> Built {
    if let plain = snapshot.plainParagraphs { return buildPlain(plain, level: level, typeSize: typeSize, color: color) }
    return build(snapshot.paragraphs, level: level, typeSize: typeSize, color: color)
  }
  static func buildPlain(_ paragraphs: [String], level: DSMarkdown.Level, typeSize: DynamicTypeSize, color: UIColor = .label) -> Built {
    guard !paragraphs.isEmpty else { return Built(text: NSAttributedString(), top: 0, bottom: 0) }
    let base = baseSize(level, typeSize)
    let textFont = font(base, level.proseWeight)
    let lineSpacing = 0.15 * base
    let firstStyle = NSMutableParagraphStyle()
    firstStyle.lineSpacing = lineSpacing
    let firstAttrs: [NSAttributedString.Key: Any] = [
      .font: textFont, .foregroundColor: color, .paragraphStyle: firstStyle,
    ]
    if paragraphs.count == 1 {
      let body = paragraphs[0].replacingOccurrences(of: "\n", with: "\u{2028}")
      return Built(text: NSAttributedString(string: body, attributes: firstAttrs), top: 0, bottom: DS.Space.m)
    }
    let nextStyle = NSMutableParagraphStyle()
    nextStyle.lineSpacing = lineSpacing
    nextStyle.paragraphSpacingBefore = max(0, DS.Space.m - lineSpacing)
    let nextAttrs: [NSAttributedString.Key: Any] = [
      .font: textFont, .foregroundColor: color, .paragraphStyle: nextStyle,
    ]
    let output = NSMutableAttributedString()
    for (index, paragraph) in paragraphs.enumerated() {
      if index > 0 { output.append(NSAttributedString(string: "\n", attributes: index == 1 ? firstAttrs : nextAttrs)) }
      let body = paragraph.replacingOccurrences(of: "\n", with: "\u{2028}")
      output.append(NSAttributedString(string: body, attributes: index == 0 ? firstAttrs : nextAttrs))
    }
    return Built(text: output, top: 0, bottom: DS.Space.m)
  }
  static func build(_ paragraphs: [ProseParagraph], level: DSMarkdown.Level, typeSize: DynamicTypeSize, color: UIColor = .label) -> Built {
    let base = baseSize(level, typeSize)
    let weight = level.proseWeight
    let output = NSMutableAttributedString()
    var previous: ProseParagraph?
    var previousLineSpacing: CGFloat = 0
    var previousStyle: NSParagraphStyle?
    for (index, paragraph) in paragraphs.enumerated() {
      let role = paragraph.role
      let size: CGFloat
      var paragraphWeight = weight
      switch role {
      case .heading(let n):
        size = base * [1.5, 1.3, 1.15, 1, 0.94, 0.88][min(max(n, 1), 6) - 1]
        paragraphWeight = .semibold
      case .codeBlock: size = base * 0.94
      default: size = base
      }
      let lineSpacing: CGFloat = {
        switch role {
        case .paragraph, .codeBlock: return 0.15 * size
        default: return 0
        }
      }()
      let style = NSMutableParagraphStyle()
      style.lineSpacing = lineSpacing
      if let previous, index > 0 {
        let spacing = blockSpacing(previous, paragraph)
        style.paragraphSpacingBefore = max(0, spacing - previousLineSpacing)
      }
      var indent: CGFloat = 0
      var bars: [(id: Int, x: CGFloat)] = []
      var marker: NSAttributedString?
      var markerEnd: CGFloat = 0
      let innermostItemIndex = paragraph.containers.lastIndex {
        if case .listItem = $0 { return true } else { return false }
      }
      var listLevel = 0
      for (offset, container) in paragraph.containers.enumerated() {
        switch container {
        case .quote(let id):
          bars.append((id, indent))
          indent += DS.Space.xxs + DS.Space.s
        case .listItem(let ordered, let ordinal, _, _):
          listLevel += 1
          let markerText = listMarker(ordered: ordered, ordinal: ordinal, level: listLevel, size: base,
            weight: weight, color: color)
          let column = max(1.5 * base, ceil(markerText.size().width))
          if offset == innermostItemIndex, paragraph.opensItem {
            marker = markerText
            markerEnd = indent + column
          }
          indent += column + ProseRunText.markerGap
        }
      }
      style.firstLineHeadIndent = indent
      style.headIndent = indent
      if marker != nil {
        style.firstLineHeadIndent = 0
        style.tabStops = [
          NSTextTab(textAlignment: .right, location: markerEnd),
          NSTextTab(textAlignment: .left, location: indent),
        ]
        style.defaultTabInterval = 0
      }
      if role == .thematicBreak {
        style.minimumLineHeight = DS.Metric.hairline
        style.maximumLineHeight = DS.Metric.hairline
      }
      if let previousStyle, output.length > 0 {
        var attributes = output.attributes(at: output.length - 1, effectiveRange: nil)
        for key in [NSAttributedString.Key.link, .backgroundColor, .proseMarker, .strikethroughStyle, .attachment] {
          attributes.removeValue(forKey: key)
        }
        attributes[.paragraphStyle] = previousStyle
        output.append(NSAttributedString(string: "\n", attributes: attributes))
      }
      let line = NSMutableAttributedString()
      if let marker {
        let tab: [NSAttributedString.Key: Any] = [.font: font(size, paragraphWeight), .proseMarker: true]
        line.append(NSAttributedString(string: "\t", attributes: tab))
        line.append(marker)
        line.append(NSAttributedString(string: "\t", attributes: tab))
      }
      if role == .thematicBreak {
        line.append(NSAttributedString(string: "\u{00A0}", attributes: [
          .font: UIFont.systemFont(ofSize: 1), .foregroundColor: UIColor.clear, .proseRule: true,
        ]))
      } else {
        line.append(inline(paragraph.content, size: size, weight: paragraphWeight, color: color,
          monospaced: role == .codeBlock))
      }
      let all = NSRange(location: 0, length: line.length)
      line.addAttribute(.paragraphStyle, value: style, range: all)
      if !bars.isEmpty { line.addAttribute(.proseQuoteBars, value: ProseQuoteBars(bars), range: all) }
      output.append(line)
      previous = paragraph
      previousStyle = style
      previousLineSpacing = lineSpacing
    }
    let edges = runMargins(paragraphs)
    return Built(text: output, top: edges.top, bottom: edges.bottom)
  }
  static func runMargins(_ paragraphs: [ProseParagraph]) -> (top: CGFloat, bottom: CGFloat) {
    var top = paragraphs.first.map { margins($0.role).top } ?? 0
    if paragraphs.first?.opensItem == true { top = max(top, DS.Space.xxs) }
    let bottom: CGFloat = paragraphs.last.map { last in
      let own = margins(last.role).bottom
      return last.containers.isEmpty ? own : max(own, DS.Space.m)
    } ?? 0
    return (top, bottom)
  }
  static let markerGap: CGFloat = 8
  static func blockSpacing(_ previous: ProseParagraph, _ next: ProseParagraph) -> CGFloat {
    let nextTop = margins(next.role).top
    if case .listItem(_, _, _, let outerNext)? = next.containers.first(where: { if case .listItem = $0 { return true } else { return false } }),
      case .listItem(_, _, _, let outerPrevious)? = previous.containers.first(where: { if case .listItem = $0 { return true } else { return false } }),
      outerNext == outerPrevious
    { return max(nextTop, next.opensItem ? DS.Space.xxs : 0) }
    var top = nextTop
    if next.opensItem { top = max(top, DS.Space.xxs) }
    var previousBottom = margins(previous.role).bottom
    if !previous.containers.isEmpty { previousBottom = max(previousBottom, DS.Space.m) }
    return max(top, previousBottom)
  }
  static func font(_ size: CGFloat, _ weight: UIFont.Weight, italic: Bool = false, monospaced: Bool = false) -> UIFont {
    var font = monospaced ? UIFont.monospacedSystemFont(ofSize: size, weight: weight)
      : UIFont.systemFont(ofSize: size, weight: weight)
    if italic, let descriptor = font.fontDescriptor.withSymbolicTraits(font.fontDescriptor.symbolicTraits.union(.traitItalic)) {
      font = UIFont(descriptor: descriptor, size: size)
    }
    return font
  }
  private static func listMarker(ordered: Bool, ordinal: Int, level: Int, size: CGFloat,
    weight: UIFont.Weight, color: UIColor) -> NSAttributedString
  {
    if ordered {
      let font = UIFont.monospacedDigitSystemFont(ofSize: size, weight: weight)
      return NSAttributedString(string: "\(ordinal).", attributes: [
        .font: font, .foregroundColor: color, .proseMarker: true,
      ])
    }
    let names = ["circle.fill", "circle", "square.fill"]
    let name = names[min(level, names.count) - 1]
    let configuration = UIImage.SymbolConfiguration(pointSize: round(size / 3))
    guard let image = UIImage(systemName: name, withConfiguration: configuration)?
      .withTintColor(color, renderingMode: .alwaysOriginal)
    else { return NSAttributedString(string: "•", attributes: [.proseMarker: true]) }
    let attachment = NSTextAttachment(image: image)
    let text = font(size, weight)
    let y = (text.capHeight - image.size.height) / 2
    attachment.bounds = CGRect(x: 0, y: y, width: image.size.width, height: image.size.height)
    let marker = NSMutableAttributedString(attachment: attachment)
    marker.addAttributes([.proseMarker: true, .font: text], range: NSRange(location: 0, length: marker.length))
    return marker
  }
  private static func inline(_ content: AttributedString, size: CGFloat, weight: UIFont.Weight,
    color: UIColor, monospaced: Bool) -> NSAttributedString
  {
    let result = NSMutableAttributedString()
    for run in content.runs {
      var string = String(content[run.range].characters)
      let intent = run.inlinePresentationIntent ?? []
      if intent.contains(.lineBreak) || string == "\n" { string = "\u{2028}" }
      string = string.replacingOccurrences(of: "\n", with: "\u{2028}")
      let code = intent.contains(.code) || monospaced
      let strong = intent.contains(.stronglyEmphasized)
      let runSize = intent.contains(.code) ? size * 0.94 : size
      var attributes: [NSAttributedString.Key: Any] = [
        .font: font(runSize, strong ? .semibold : weight, italic: intent.contains(.emphasized), monospaced: code),
        .foregroundColor: color,
      ]
      if code { attributes[.backgroundColor] = UIColor(DSColor.surface2) }
      if intent.contains(.strikethrough) { attributes[.strikethroughStyle] = NSUnderlineStyle.single.rawValue }
      if let link = run.link { attributes[.link] = link }
      result.append(NSAttributedString(string: string, attributes: attributes))
    }
    return result
  }
}
extension DSMarkdown.Level {
  var proseTextStyle: UIFont.TextStyle {
    switch self {
    case .l1: return .body
    case .l2: return .footnote
    case .l3: return .caption1
    case .l4: return .caption2
    }
  }
  var proseWeight: UIFont.Weight {
    switch self {
    case .l2: return .medium
    case .l1, .l3, .l4: return .regular
    }
  }
  var proseSwiftUIWeight: Font.Weight {
    switch self {
    case .l2: return .medium
    case .l1, .l3, .l4: return .regular
    }
  }
}
