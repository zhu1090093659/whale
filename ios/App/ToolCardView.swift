import Iconoir
import RemoteKit
import SwiftUI
import UIKit
struct ToolCardView: View {
  let card: ToolCard
  var callID: String = ""
  var sessionID: String = ""
  var active = true
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  @State private var expandedByHand: Bool?
  private var isExpanded: Bool { expandedByHand ?? false }
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Button {
        expandedByHand = !isExpanded
      } label: { header }
      .buttonStyle(.plain).accessibilityLabel(rowLabel)
      .accessibilityHint(
        isExpanded
          ? String(localized: "Collapses this tool call")
          : String(localized: "Expands this tool call"))
      imageSentence
      reopenControl
      if isExpanded, !card.blocks.isEmpty {
        VStack(alignment: .leading, spacing: DS.Space.s) {
          ForEach(Array(card.blocks.enumerated()), id: \.offset) { _, block in
            ToolBlockView(block: block, sessionID: sessionID, isExpanded: true)
          }
        }
      }
    }
    .task(id: ToolImageAsk(paths: imagePaths, served: model.store.servesToolImages)) {
      for path in imagePaths { model.store.requestToolImage(sessionID: sessionID, path: path) }
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card)
  }
  private struct ToolImageAsk: Equatable {
    let paths: [String]
    let served: Bool
  }
  private var imagePaths: [String] {
    card.blocks.compactMap { block in
      if case .image(let ref) = block { return ref.path }
      return nil
    }
  }
  private var headImage: ToolImagePresentation? {
    guard let path = imagePaths.first else { return nil }
    let state = model.store.toolImagePresentation(path: path)
    return state == .chip ? nil : state
  }
  @ViewBuilder private var imageSentence: some View {
    ForEach(imagePaths, id: \.self) { path in
      let state = model.store.toolImagePresentation(path: path)
      if let sentence = state.sentence {
        let retryable: Bool = { if case .failed = state { return true } else { return false } }()
        Button {
          model.store.retryToolImage(sessionID: sessionID, path: path)
        } label: {
          HStack(spacing: DS.Space.s) {
            DSGlyph(retryable ? .mediaImageXmark : .scaleFrameEnlarge, size: 13).foregroundStyle(DSStatusRole.warning.color)
              .accessibilityHidden(true)
            Text(sentence).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).multilineTextAlignment(.leading)
            Spacer(minLength: DS.Space.xs)
            if retryable { DSGlyph(.refresh, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true) }
          }
        }
        .buttonStyle(.plain).disabled(!retryable).accessibilityHint(retryable ? String(localized: "Tries again") : "")
      }
    }
  }
  @ViewBuilder private var reopenControl: some View {
    if card.name == "ask_user_question" {
      let closed = model.store.hiddenQuestions(sessionID: sessionID)
      let namesOne = closed.contains { !callID.isEmpty && $0.callID == callID }
      if !closed.isEmpty, card.status == .running || namesOne {
        DSActionButton(
          title: closed.count == 1 ? "Open the question" : "Open \(closed.count) hidden questions",
          role: .secondary,
          icon: .chatBubbleQuestion
        ) { model.store.reopenHiddenQuestions(sessionID: sessionID, callID: callID) }
      }
    }
  }
  private var header: some View {
    HStack(alignment: headImage == nil ? .firstTextBaseline : .center, spacing: DS.Space.s) {
      markSlot(DSGlyph(card.kind.glyph, size: 15) .foregroundStyle(DSColor.tertiaryLabel))
      Text(card.title).font(DS.Typography.l2).foregroundStyle(card.status == .failed ? DSColor.danger : DSColor.supporting)
        .lineLimit(1)
      if !card.summary.isEmpty {
        Text(card.summary).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          .truncationMode(.middle)
      }
      Spacer(minLength: DS.Space.xs)
      ForEach(Array(card.notes.enumerated()), id: \.offset) { _, note in
        Text(note).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
      if let headImage { ToolImageTile(state: headImage) }
      statusMark
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).rotationEffect(.degrees(isExpanded ? 90 : 0))
        .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: isExpanded).accessibilityHidden(true)
        .dsOpticalMark(.l2)
    }
    .contentShape(Rectangle())
  }
  @ViewBuilder private var statusMark: some View {
    switch card.status {
    case .running:
      if active { markSlot(ProgressView().controlSize(.mini)) } else { markSlot(Color.clear) }
    case .failed: markSlot(DSGlyph(DSStatusRole.danger.symbol, size: 13) .foregroundStyle(DSColor.danger))
    case .ok: markSlot(Color.clear)
    }
  }
  private var rowLabel: String {
    [card.title, card.summary, statusWord]
      .filter { !$0.isEmpty }.joined(separator: ", ")
  }
  private var statusWord: String {
    switch card.status {
    case .running: return active ? String(localized: "running") : String(localized: "No result received")
    case .failed: return String(localized: "failed")
    case .ok: return String(localized: "finished")
    }
  }
  private func markSlot<Content: View>(_ content: Content) -> some View {
    content
      .frame(width: DS.Metric.statusSlot, height: DS.Metric.statusSlot).dsOpticalMark(.l2).accessibilityHidden(true)
  }
}
struct ToolBlockView: View {
  let block: ToolBlock
  var sessionID: String = ""
  @Environment(AppModel.self) private var model
  var isExpanded: Bool = false
  @ScaledMetric(relativeTo: .caption) private var lineNumberColumn: CGFloat = DS.Metric.lineNumberColumn
  var body: some View {
    switch block {
    case .text(let text): mono(text)
    case .code(let code): codeView(code)
    case .diff(let hunks):
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(Array(hunks.enumerated()), id: \.offset) { _, hunk in
          DiffHunkView(hunk: hunk)
        }
      }
    case .list(_, let items):
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        ForEach(Array(items.enumerated()), id: \.offset) { _, item in
          mono(item)
        }
      }
    case .links(let links):
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(Array(links.enumerated()), id: \.offset) { _, link in
          LinkRow(link: link)
        }
      }
    case .matches(let groups):
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(Array(groups.enumerated()), id: \.offset) { _, group in
          MatchGroupView(group: group)
        }
      }
    case .keyValues(let pairs):
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(Array(pairs.enumerated()), id: \.offset) { _, pair in
          VStack(alignment: .leading, spacing: DS.Space.xxs) {
            Text(pair.key).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).dsMultiline()
            Text(pair.value).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
          }
        }
      }
    case .image(let ref):
      VStack(alignment: .leading, spacing: DS.Space.s) {
        imageChip(ref)
        let state = model.store.toolImagePresentation(path: ref.path)
        if state != .chip { ToolImageLarge(state: state) }
      }
    case .calls(let calls):
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        ForEach(Array(calls.enumerated()), id: \.offset) { _, call in
          ToolCallLineView(line: call, isExpanded: isExpanded)
        }
      }
      .padding(.leading, DS.Space.m)
      .overlay(alignment: .leading) {
        Rectangle()
          .fill(DSColor.separator).frame(width: DS.Metric.hairline).accessibilityHidden(true)
      }
    }
  }
  private func imageChip(_ ref: ImageRef) -> some View {
    HStack(spacing: DS.Space.s) {
        DSGlyph(.mediaImage, size: 13).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
        Text(ref.path.split(separator: "/").last.map(String.init) ?? ref.path).font(DS.Typography.l3.monospaced())
          .foregroundStyle(DSColor.secondaryLabel)
        Spacer(minLength: DS.Space.xs)
        if let width = ref.width, let height = ref.height {
          Text("\(width)x\(height)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
        }
      }
      .padding(DS.Space.s).background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip))
  }
  private func mono(_ text: String) -> some View {
    Text(text).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).textSelection(.enabled).dsMultiline()
      .dsLeading()
  }
  private func codeView(_ code: CodeBlock) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      if code.lines == nil {
        HStack {
          Text(code.language ?? String(localized: "Output")).font(DS.Typography.l4.monospaced())
          Spacer()
          Button { UIPasteboard.general.string = code.text } label: {
            Label { Text("Copy") } icon: { DSGlyph(.copy, size: 14) }
          }
          .buttonStyle(.plain).font(DS.Typography.l3)
        }
        .foregroundStyle(DSColor.secondaryLabel)
        Divider()
      }
      if let lines = code.lines {
        ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
          HStack(alignment: .top, spacing: DS.Space.s) {
            Text("\(line.number)").font(DS.Typography.l4.monospaced()).foregroundStyle(DSColor.tertiaryLabel)
              .frame(width: lineNumberColumn, alignment: .trailing)
            mono(line.text)
          }
        }
      } else { mono(code.text) }
    }
    .padding(DS.Space.s)
    .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip))
  }
}
private struct ToolCallLineView: View {
  let line: ToolCallLine
  let isExpanded: Bool
  private static let fadeWidth: CGFloat = DS.Space.xl
  @State private var naturalWidth: CGFloat = 0
  @State private var availableWidth: CGFloat = 0
  private var overflows: Bool { naturalWidth > availableWidth + 0.5 }
  var body: some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      DSGlyph(line.kind.glyph, size: 13).foregroundStyle(DSColor.tertiaryLabel)
        .frame(width: DS.Metric.statusSlot, height: DS.Metric.statusSlot).dsOpticalMark(.l3).accessibilityHidden(true)
      Text(NSLocalizedString(line.kind.label, comment: "")).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
        .lineLimit(1).fixedSize()
      if line.detail != line.kind.label {
        if isExpanded {
          detailText
            .dsMultiline().dsLeading()
        } else { foldedDetail }
      }
    }
    .dsLeading().accessibilityElement(children: .combine)
  }
  private var detailText: Text { Text(line.detail).font(DS.Typography.l3).foregroundStyle(DSColor.onSurface) }
  private var foldedDetail: some View {
    detailText
      .lineLimit(1).fixedSize(horizontal: true, vertical: false)
      .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { naturalWidth = $0 }
      .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
      .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { availableWidth = $0 }.clipped()
      .mask(alignment: .leading) {
        HStack(spacing: 0) {
          Rectangle().fill(DSColor.onSurface)
          if overflows {
            LinearGradient(colors: [DSColor.onSurface, DSColor.onSurface.opacity(0)], startPoint: .leading, endPoint: .trailing)
            .frame(width: Self.fadeWidth)
          }
        }
      }
  }
}
private struct DiffHunkView: View {
  let hunk: DiffHunk
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      Text(hunk.path.split(separator: "/").suffix(2).joined(separator: "/")).font(DS.Typography.l4.monospaced())
        .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
      lines(hunk.oldText, prefix: "-", tint: DSColor.danger)
      lines(hunk.newText, prefix: "+", tint: DSColor.ok)
    }
    .padding(DS.Space.s).background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.chip))
  }
  @ViewBuilder private func lines(_ text: String?, prefix: String, tint: Color) -> some View {
    if let text, !text.isEmpty {
      let splitLines = text.split(separator: "\n", omittingEmptySubsequences: false)
      if splitLines.count <= 40 {
        VStack(alignment: .leading, spacing: 0) {
          ForEach(Array(splitLines.enumerated()), id: \.offset) { _, line in
            HStack(alignment: .top, spacing: DS.Space.xs) {
              Text(prefix).font(DS.Typography.l3.monospaced()).foregroundStyle(tint)
              Text(String(line)).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).textSelection(.enabled)
                .dsMultiline().dsLeading()
            }
          }
        }
      } else {
        let chunkSize = 40
        let chunkCount = (splitLines.count + chunkSize - 1) / chunkSize
        LazyVStack(alignment: .leading, spacing: 0) {
          ForEach(0..<chunkCount, id: \.self) { chunkIndex in
            let start = chunkIndex * chunkSize
            let end = min(start + chunkSize, splitLines.count)
            Text(Self.attributedChunk(splitLines[start..<end], prefix: prefix, tint: tint)).font(DS.Typography.l3.monospaced())
              .textSelection(.enabled).dsMultiline().dsLeading()
          }
        }
      }
    }
  }
  private static func attributedChunk(_ slice: ArraySlice<Substring>, prefix: String, tint: Color) -> AttributedString {
    var result = AttributedString()
    var prefixAttrs = AttributeContainer()
    prefixAttrs.foregroundColor = tint
    var bodyAttrs = AttributeContainer()
    bodyAttrs.foregroundColor = DSColor.onSurface
    for (offset, line) in slice.enumerated() {
      if offset > 0 { result.append(AttributedString("\n")) }
      result.append(AttributedString(prefix + " ", attributes: prefixAttrs))
      result.append(AttributedString(String(line), attributes: bodyAttrs))
    }
    return result
  }
}
private struct LinkRow: View {
  let link: LinkItem
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      Text(link.title).font(DS.Typography.l2).foregroundStyle(DSColor.accent).lineLimit(2)
      if let host = URL(string: link.url)?.host() { Text(host).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel) }
      if let snippet = link.snippet, !snippet.isEmpty {
        Text(snippet).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).lineLimit(3).dsMultiline()
      }
    }
  }
}
private struct MatchGroupView: View {
  let group: MatchGroup
  @ScaledMetric(relativeTo: .caption) private var lineNumberColumn: CGFloat = DS.Metric.lineNumberColumn
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      Text(group.path.split(separator: "/").suffix(2).joined(separator: "/")).font(DS.Typography.l4.monospaced())
        .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
      ForEach(Array(group.matches.enumerated()), id: \.offset) { _, match in
        HStack(alignment: .top, spacing: DS.Space.s) {
          Text(match.lineNumber.map(String.init) ?? "").font(DS.Typography.l4.monospaced())
            .foregroundStyle(DSColor.tertiaryLabel).frame(width: lineNumberColumn, alignment: .trailing)
          Text(match.text).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.onSurface).dsMultiline().dsLeading()
        }
      }
    }
  }
}
struct RowThread: Equatable {
  let thread: SubagentThread
  let isExpanded: Bool
  let notice: String?
}
/// Keep peer navigation separate: tapping the card, including its padded body, only folds it.
struct SubagentDisclosure<Header: View, Details: View>: View {
  let isExpanded: Bool
  let identifier: String
  let peerID: String?
  let onOpenPeer: ((String) -> Void)?
  let onToggle: () -> Void
  @ViewBuilder var header: () -> Header
  @ViewBuilder var details: () -> Details
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      HStack(spacing: 0) {
        Button(action: onToggle) {
          HStack(spacing: DS.Space.s) {
            header().dsLeading()
            DSFoldChevron(isOpen: isExpanded).accessibilityHidden(true)
          }
          .padding(.horizontal, DS.Space.m).padding(.vertical, DS.Space.s)
          .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
        }
        .buttonStyle(.plain).multilineTextAlignment(.leading)
        .accessibilityValue(isExpanded ? String(localized: "expanded") : String(localized: "collapsed"))
        .accessibilityHint(isExpanded ? String(localized: "Collapse") : String(localized: "Expand"))
        .accessibilityIdentifier(identifier)
        if let peerID, !peerID.isEmpty, let onOpenPeer {
          DSIconButton(icon: .openNewWindow, accessibilityLabel: "Open the other session") { onOpenPeer(peerID) }
            .accessibilityIdentifier("\(identifier)-open-peer")
        }
      }
      if isExpanded {
        details().dsLeading().padding(.horizontal, DS.Space.m).padding(.bottom, DS.Space.m)
          .contentShape(Rectangle()).onTapGesture(perform: onToggle)
      }
    }
    .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .background { Color.clear.contentShape(Rectangle()).onTapGesture(perform: onToggle).accessibilityHidden(true) }
    .dsContentSurface(DS.Radius.card)
    .animation(DS.Motion.enter(reduceMotion: reduceMotion), value: isExpanded)
  }
}

struct SubagentThreadView: View {
  let thread: SubagentThread
  let isExpanded: Bool
  let notice: String?
  var isKnownRunning: Bool = false
  var onOpenPeer: ((String) -> Void)?
  let onToggle: () -> Void
  @Environment(AppModel.self) private var model
  private static let textInset = DS.Metric.statusSlot + DS.Space.s
  private static let childInset = textInset - DS.Space.m
  private var title: String { subagentTitle(thread.childID, in: model.store, label: thread.label) }
  var body: some View {
    SubagentDisclosure(
      isExpanded: isExpanded, identifier: "subagent-run-\(thread.childID)",
      peerID: thread.childID, onOpenPeer: onOpenPeer, onToggle: onToggle
    ) {
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          markSlot(DSGlyph(.group, size: 13) .foregroundStyle(DSColor.tertiaryLabel))
          .dsOpticalMark(.l2)
          Text("Subagent run").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
          Text(title).font(DS.Typography.l2)
            .foregroundStyle(thread.state == .failed ? DSColor.danger : DSColor.supporting).lineLimit(1).truncationMode(.middle)
            .layoutPriority(1).dsLeading()
        }
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          markSlot(RunStateDot(state: thread.state, size: .small, isKnownRunning: isKnownRunning))
            .dsOpticalMark(.l4)
          if let mode = thread.mode, !mode.isEmpty { Text(mode) }
          Text(NSLocalizedString(thread.state.rawValue, comment: ""))
          Spacer(minLength: DS.Space.xs)
          Text(summaryLine)
        }
        .font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).dsLeading()
        if let notice, !notice.isEmpty {
          DSMarkdown(notice, level: .l4).foregroundStyle(DSColor.secondaryLabel).padding(.leading, Self.textInset)
        }
      }
      .accessibilityElement(children: .combine).accessibilityLabel(accessibilityLabel)
    } details: {
      rows
    }
  }
  private func markSlot<Content: View>(_ content: Content) -> some View {
    content
      .frame(width: DS.Metric.statusSlot, height: DS.Metric.statusSlot).accessibilityHidden(true)
  }
  private var summaryLine: String {
    var parts = [thread.eventCount == 1 ? String(localized: "1 event") : String(localized: "\(thread.eventCount) events")]
    if let elapsed = thread.elapsed() {
      let seconds = Int(elapsed.rounded())
      parts.append(thread.state == .running ? String(localized: "\(seconds)s so far") : String(localized: "\(seconds)s"))
    }
    if let tokens = thread.tokens { parts.append(String(localized: "ctx \(WireSize.tokens(tokens))")) }
    return parts.joined(separator: " · ")
  }
  @ViewBuilder private var rows: some View {
    if thread.isLoaded {
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(thread.process) { item in
          TranscriptRow(item: item, isCompact: true)
        }
      }
      .padding(.leading, Self.childInset)
    } else if thread.replies.isEmpty {
      Text("Nothing from this agent yet.").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).dsLeading()
        .padding(.leading, Self.textInset)
    } else {
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(thread.replies) { row in
          threadRow(row)
        }
      }
      .padding(.leading, Self.textInset)
    }
  }
  private func threadRow(_ row: SubagentThreadRow) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xxs) {
      if row.kind == .notice { Divider().overlay(DSColor.tertiaryLabel) }
      HStack(spacing: DS.Space.xs) {
        DSGlyph(row.kind == .notice ? .whiteFlag : .cornerBottomRight, size: 13).foregroundStyle(DSColor.tertiaryLabel)
          .accessibilityHidden(true)
        Text(row.kind == .notice ? String(localized: "Settled") : String(localized: "Reply")).font(DS.Typography.l4)
          .foregroundStyle(DSColor.tertiaryLabel)
        if let stamp = row.time, stamp > 0 {
          Text(DSRelativeTime.string(Date(timeIntervalSince1970: stamp / 1000))).font(DS.Typography.l4)
            .foregroundStyle(DSColor.tertiaryLabel)
        }
      }
      DSMarkdown(row.text, level: .l3)
        .foregroundStyle(DSColor.onSurface)
    }
  }
  private var accessibilityLabel: String {
    var parts = [String(localized: "Subagent run"), title]
    if let mode = thread.mode, !mode.isEmpty { parts.append(mode) }
    parts.append(NSLocalizedString(thread.state.rawValue, comment: ""))
    parts.append(summaryLine)
    if let notice, !notice.isEmpty { parts.append(notice) }
    return parts.joined(separator: ", ")
  }
}
extension ToolKind {
  var glyph: Iconoir {
    switch self {
    case .code: .code
    case .command: .terminal
    case .read, .readImage: .page
    case .edit, .write: .editPencil
    case .search, .findFiles: .search
    case .webSearch: .globe
    case .question: .chatBubbleQuestion
    case .todos: .taskList
    case .skill: .book
    case .subagent: .group
    case .image: .mediaImage
    case .jobOutput: .alignLeft
    case .jobList: .list
    case .other: .tools
    }
  }
}
private let toolImageSide = DS.Space.xxl + DS.Space.s
private struct ToolImageTile: View {
  let state: ToolImagePresentation
  @Environment(\.displayScale) private var displayScale
  @State private var thumbnail: UIImage?
  var body: some View {
    ZStack {
      switch state {
      case .image:
        if let thumbnail {
          Image(uiImage: thumbnail).resizable().scaledToFill()
        } else { Color.clear }
      case .waiting: DSGlyph(.mediaImage, size: DS.Metric.iconGlyph).foregroundStyle(DSColor.tertiaryLabel)
      case .loading: ProgressView().controlSize(.mini)
      case .failed: DSGlyph(.mediaImageXmark, size: DS.Metric.iconGlyph).foregroundStyle(DSStatusRole.warning.color)
      case .tooLarge: DSGlyph(.scaleFrameEnlarge, size: DS.Metric.iconGlyph).foregroundStyle(DSStatusRole.warning.color)
      case .chip: EmptyView()
      }
    }
    .frame(width: toolImageSide, height: toolImageSide).background(DSColor.surface2)
    .clipShape(RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous)).accessibilityElement(children: .ignore)
    .accessibilityLabel(label)
    .task(id: state) {
      guard case .image(let data) = state else { thumbnail = nil; return }
      let pixels = toolImageSide * displayScale
      thumbnail = await Task.detached(priority: .utility) {
        UIImage(data: data)?.preparingThumbnail(of: CGSize(width: pixels, height: pixels))
      }.value
    }
  }
  private var label: String {
    switch state {
    case .image: String(localized: "image")
    case .waiting: String(localized: "image not loaded yet")
    case .loading: String(localized: "image loading")
    case .failed, .tooLarge: state.sentence ?? ""
    case .chip: ""
    }
  }
}
private struct ToolImageLarge: View {
  let state: ToolImagePresentation
  @State private var decoded: UIImage?
  var body: some View {
    switch state {
    case .image:
      Group {
        if let decoded {
          Image(uiImage: decoded).resizable().scaledToFit().frame(maxWidth: .infinity)
        } else { ProgressView().controlSize(.mini).frame(maxWidth: .infinity) }
      }
      .clipShape(RoundedRectangle(cornerRadius: DS.Radius.chip, style: .continuous))
      .task(id: state) {
        guard case .image(let data) = state else { return }
        decoded = await Task.detached(priority: .utility) { UIImage(data: data) }.value
      }
    case .waiting: status(.mediaImage, String(localized: "Not loaded yet"))
    case .loading:
      HStack(spacing: DS.Space.s) {
        ProgressView().controlSize(.mini)
        Text("Loading").font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
      }
    case .failed, .tooLarge, .chip: EmptyView()
    }
  }
  private func status(_ glyph: Iconoir, _ text: String) -> some View {
    HStack(spacing: DS.Space.s) {
      DSGlyph(glyph, size: 13).foregroundStyle(DSColor.tertiaryLabel).accessibilityHidden(true)
      Text(text).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
    }
  }
}
