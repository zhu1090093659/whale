import Iconoir
import RemoteKit
import SwiftUI
import UIKit

enum SessionWorkPanel: Identifiable, Equatable {
  case activity(String), files, changes
  var id: String {
    switch self {
    case .activity(let key): "activity/" + key
    case .files: "files"
    case .changes: "changes"
    }
  }
}

@MainActor struct TranscriptProxy {
  let scroll: ScrollViewProxy
  let anchors: [UUID: UUID]
  func scrollTo(_ id: UUID, anchor: UnitPoint) { scroll.scrollTo(anchors[id] ?? id, anchor: anchor) }
  func scrollTo(_ id: String, anchor: UnitPoint) { scroll.scrollTo(id, anchor: anchor) }
}

struct SessionChecklist: View {
  let steps: [PlanStep]
  @State private var expanded = false
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  var body: some View {
    let count = steps.count { $0.status == "completed" }
    let active = steps.first { $0.status == "in_progress" }
    VStack(spacing: DS.Space.xs) {
      Button {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { expanded.toggle() }
      } label: {
        HStack(spacing: DS.Space.s) {
          DSGlyph(.taskList).foregroundStyle(DSColor.supporting)
          Text(!expanded ? active?.title ?? String(localized: "Task progress") : String(localized: "Task progress"))
            .font(DS.Typography.l2).lineLimit(1)
          Spacer(minLength: DS.Space.s)
          Text(verbatim: "\(count)/\(steps.count)").font(DS.Typography.l3).monospacedDigit()
          DSGlyph(expanded ? .navArrowDown : .navArrowRight, size: 14)
        }
        .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .buttonStyle(.plain).accessibilityValue(expanded ? String(localized: "expanded") : String(localized: "collapsed"))
      if expanded {
        Divider()
        ViewThatFits(in: .vertical) {
          checklist.fixedSize(horizontal: false, vertical: true)
          ScrollView { checklist }
        }
        .frame(maxHeight: DS.Metric.rowMinHeight * 4)
      }
      Divider()
    }
  }
  private var checklist: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      ForEach(Array(steps.enumerated()), id: \.offset) { _, step in
        let done = step.status == "completed"
        let running = step.status == "in_progress"
        HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
          DSGlyph(done ? .checkCircle : running ? .clock : .circle, size: 15)
            .dsOpticalMark(.l2).foregroundStyle(running ? DSStatusRole.running.color : DSColor.supporting)
            .accessibilityLabel(done ? String(localized: "finished") : running ? String(localized: "Running") : String(localized: "Pending"))
          Text(step.title).font(DS.Typography.l2).foregroundStyle(done ? DSColor.secondaryLabel : DSColor.onSurface)
            .dsMultiline().dsLeading()
        }
        .accessibilityElement(children: .combine)
      }
    }
    .padding(.vertical, DS.Space.s)
  }
}

/// Live content appends at the bottom; the window follows that edge and pauses while the operator
/// scrolls up. Keeping the chronological order leaves earlier steps in place while the newest step
/// grows, so streaming reads as a downward flow instead of a reordered list.
struct ActivityWindow<Content: View>: View {
  let running: Bool
  @Binding var follows: ScrollFollow
  @ViewBuilder var content: () -> Content
  @Environment(\.widthClass) private var widthClass
  @Namespace private var liveEdge
  @State private var contentHeight: CGFloat?
  @State private var atLiveEdge = true
  @State private var operatorMoving = false

  var body: some View {
    let limit = DS.Metric.liveThoughtHeight(for: widthClass)
    ScrollViewReader { proxy in
      ScrollView {
        LazyVStack(alignment: .leading, spacing: 0) {
          content()
          Color.clear.frame(height: DS.Space.xxs).id(liveEdge)
        }
      }
      .frame(height: min(limit, contentHeight ?? limit))
      .scrollBounceBehavior(.basedOnSize)
      .defaultScrollAnchor(running ? .bottom : .top, for: .initialOffset)
      .onScrollGeometryChange(for: Bool.self) { geometry in
        geometry.contentOffset.y >= geometry.contentSize.height - geometry.containerSize.height - 16
      } action: { _, value in
        atLiveEdge = value
        follows.reconcile(atTail: value, operatorMoving: operatorMoving)
      }
      .onScrollPhaseChange { _, phase in
        operatorMoving = phase == .interacting || phase == .decelerating
        follows.reconcile(atTail: atLiveEdge, operatorMoving: operatorMoving)
      }
      .onScrollGeometryChange(for: CGFloat.self) { $0.contentSize.height } action: { _, height in
        guard height > 0 else { return }
        contentHeight = height
        if running && follows.followsTail && !operatorMoving { proxy.scrollTo(liveEdge, anchor: .bottom) }
      }
    }
  }
}

struct ActivitySummary: View {
  let activity: TranscriptActivityRun
  let sessionID: String
  @Binding var choices: [String: Bool]
  let open: () -> Void
  @State private var follows = ScrollFollow()
  private var label: String {
    let cards = activity.members.compactMap(\.card)
    if singleThought != nil { return String(localized: "Reasoning") }
    if activity.members.count == 1, cards.isEmpty { return String(localized: "Turn activity") }
    if cards.isEmpty { return String(localized: "Activity · \(activity.members.count) steps") }
    var names: [String] = []
    for card in cards {
      let name = NSLocalizedString(card.kind.label, comment: "")
      if !names.contains(name) { names.append(name) }
      if names.count == 2 { break }
    }
    let tools = names.joined(separator: " · ")
    return cards.count == 1 ? tools : String(localized: "\(tools) · \(cards.count) calls")
  }
  private var status: String {
    if activity.isRunning { return String(localized: "running") }
    if activity.members.contains(where: { $0.isError || $0.card?.status == .failed }) { return String(localized: "failed") }
    if activity.members.contains(where: { $0.card?.status == .running }) { return String(localized: "No result received") }
    return String(localized: "finished")
  }
  private var singleThought: TranscriptItem? {
    guard activity.members.count == 1, activity.members.first?.kind == .reasoning else { return nil }
    return activity.members.first
  }
  private var expanded: Bool { activity.isExpanded(in: choices) }
  private var hasFailure: Bool {
    activity.members.contains(where: { $0.isError || $0.card?.status == .failed })
  }
  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      Button {
        if !expanded { follows.follow() }
        activity.setExpanded(!expanded, in: &choices)
      } label: {
        HStack(spacing: DS.Space.s) {
          if activity.isRunning && (!expanded || singleThought != nil) {
            ProgressView().controlSize(.mini)
          } else { DSGlyph(.bookStack) }
          Text(label).font(DS.Typography.l2).lineLimit(1)
          if hasFailure {
            DSGlyph(.warningTriangle, size: 14).foregroundStyle(DSColor.danger).accessibilityLabel(Text("failed"))
          }
          Spacer(minLength: DS.Space.s)
          DSFoldChevron(isOpen: expanded, tone: .tertiaryLabel).accessibilityHidden(true)
        }
        .foregroundStyle(DSColor.secondaryLabel)
        .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
      }
      .buttonStyle(.plain).accessibilityValue(Text(status))
      .accessibilityHint(expanded ? String(localized: "Collapse") : String(localized: "Expand"))
      if expanded {
        ActivityWindow(running: activity.isRunning, follows: $follows) {
          if let thought = singleThought {
            DSProseBlocksView(
              thought.text, level: .l3, streaming: thought.streaming,
              color: UIColor(DSColor.secondaryLabel)
            ) { _, _ in }
            .dsLeading()
          } else {
            ForEach(activity.members) { item in
              ActivityStep(
                item: item, sessionID: sessionID, last: item.id == activity.members.last?.id,
                active: activity.liveIDs.contains(item.id), singleInlineStep: activity.members.count == 1,
                keepOpen: {
                  follows.leave()
                  activity.setExpanded(true, in: &choices)
                }
              )
            }
          }
        }
        .accessibilityIdentifier(singleThought == nil ? "activity-window" : "live-thought-window")
        Button(action: open) {
          HStack(spacing: DS.Space.xs) {
            Text("Open full activity").font(DS.Typography.l3)
            DSGlyph(.navArrowRight, size: 12).accessibilityHidden(true)
          }
          .foregroundStyle(DSColor.accentText)
          .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(String(localized: "Open full activity: \(label)")))
      }
    }
    .onChange(of: activity.id, initial: true) {
      if choices[activity.id] == nil, let head = activity.members.first, let choice = choices[head.id.uuidString] {
        choices[activity.id] = choice
      }
    }
  }
}

struct ActivitySheet: View {
  let activity: TranscriptActivityRun
  let sessionID: String
  let fork: (Int, String?) -> Void
  @Environment(AppModel.self) private var model
  @Environment(\.dismiss) private var dismiss
  var body: some View {
    NavigationStack {
      ScrollView {
        LazyVStack(alignment: .leading, spacing: 0) {
          ForEach(activity.members) { item in
            ActivityStep(item: item, sessionID: sessionID, last: item.id == activity.members.last?.id,
                         active: activity.liveIDs.contains(item.id))
              .contextMenu {
                if let seq = item.seq {
                  Button("Start a thread from here") { fork(seq, item.text) }.disabled(model.store.forkRefusal != nil)
                }
              }
          }
        }
        .padding(.horizontal, DS.Metric.contentInset)
      }
      .defaultScrollAnchor(.top, for: .initialOffset)
      .navigationTitle("Turn activity").navigationBarTitleDisplayMode(.inline)
      .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
    }
    .presentationDetents([.medium, .large]).presentationDragIndicator(.visible)
  }
}

private struct ActivityStep: View {
  let item: TranscriptItem
  let sessionID: String
  let last: Bool
  let active: Bool
  var singleInlineStep = false
  var keepOpen: (() -> Void)? = nil
  @State private var expandedByHand: Bool?
  private var expanded: Bool { expandedByHand ?? (keepOpen != nil && active && item.isLiveThought) }
  @Environment(AppModel.self) private var model
  private var label: String {
    if let card = item.card { return NSLocalizedString(card.title, comment: "") }
    return item.kind == .reasoning ? String(localized: "Reasoning") : NSLocalizedString(item.author.label, comment: "")
  }
  private var summary: String {
    if let card = item.card {
      if card.kind == .command, case .code(let command)? = card.blocks.first, command.language != nil { return command.text }
      return card.summary
    }
    return String(item.displayText.prefix(220))
  }
  var body: some View {
    if item.card == nil, let block = InjectedContext.parse(item.text, sourceKind: item.sourceKind) {
      ContextBlockRow(context: block)
    } else {
      VStack(alignment: .leading, spacing: DS.Space.s) {
        Button {
          if !expanded { keepOpen?() }
          expandedByHand = !expanded
        } label: {
          HStack(alignment: .top, spacing: DS.Space.s) {
            DSGlyph(item.card?.kind.glyph ?? (item.kind == .reasoning ? .chatLines : .infoCircle))
              .frame(width: DS.Metric.statusSlot).padding(.top, DS.Space.xs)
            VStack(alignment: .leading, spacing: DS.Space.xs) {
              if !singleInlineStep || item.card == nil || item.card?.kind == .other || summary.isEmpty {
                Text(label).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
              }
              if !expanded || item.card != nil {
                Text(summary).font(DS.Typography.l3).foregroundStyle(item.card == nil ? DSColor.secondaryLabel : DSColor.onSurface)
                  .lineLimit(item.card?.kind == .command ? 8 : 2)
              }
              if !active && item.card?.status == .running {
                Text("No result received").font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel)
              }
            }
            .dsLeading()
            if item.isError { DSGlyph(.warningTriangle).foregroundStyle(DSColor.danger) }
            if active { ProgressView().controlSize(.mini) }
            if let timing = item.timing {
              Text(JobElapsed.text((timing.completedAt - timing.startedAt) / 1000)).font(DS.Typography.l4)
            }
            DSFoldChevron(isOpen: expanded, tone: .tertiaryLabel).padding(.top, DS.Space.xs).accessibilityHidden(true)
          }
          .multilineTextAlignment(.leading).frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle())
        }
        .buttonStyle(.plain).foregroundStyle(item.isError ? DSColor.danger : DSColor.supporting)
        if expanded {
          details.padding(.leading, DS.Metric.statusSlot + DS.Space.s)
        }
      }
      .padding(.vertical, DS.Space.s)
      .background(alignment: .topLeading) {
        if !last {
          Rectangle().fill(DSColor.separator).frame(width: DS.Metric.hairline)
            .padding(.top, DS.Space.xxl).padding(.leading, DS.Metric.statusSlot / 2)
        }
      }
    }
  }
  @ViewBuilder private var details: some View {
    if let card = item.card {
      VStack(alignment: .leading, spacing: DS.Space.s) {
        ForEach(Array(card.blocks.enumerated()), id: \.offset) { _, block in
          ToolBlockView(block: block, sessionID: sessionID, isExpanded: true)
        }
        if card.blocks.isEmpty { Text(card.summary).font(DS.Typography.l3).textSelection(.enabled) }
      }
      .task(id: model.store.servesToolImages) {
        for block in card.blocks {
          if case .image(let ref) = block { model.store.requestToolImage(sessionID: sessionID, path: ref.path) }
        }
      }
    } else if item.kind == .reasoning {
      DSProseBlocksView(
        item.text, level: .l3, streaming: item.streaming,
        color: UIColor(DSColor.secondaryLabel)
      ) { _, _ in }
    } else if item.kind == .assistant {
      DSMarkdown(item.text)
    } else {
      Text(item.displayText).font(DS.Typography.l3.monospaced()).textSelection(.enabled).dsMultiline()
    }
  }
}

struct SessionFilesView: View {
  let work: SessionWork
  let sessionID: String
  @State private var changes: Bool
  @State private var query = ""
  @State private var selected: SessionFile?
  @State private var collapsed: Set<String> = []
  init(work: SessionWork, sessionID: String, initialPanel: SessionWorkPanel) {
    self.work = work
    self.sessionID = sessionID
    _changes = State(initialValue: initialPanel == .changes)
  }
  var body: some View {
    DSSheetScaffold(title: changes ? String(localized: "Review changes") : String(localized: "Session files")) {
      Group {
        if changes {
          SessionChangesView(work: work, collapsed: $collapsed)
        } else { files }
      }
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .topBarTrailing) {
          Button(changes ? String(localized: "Session files") : String(localized: "Review changes")) { changes.toggle() }
        }
      }
      .dsCanvas()
      .sheet(item: $selected) { file in SessionFilePreview(file: file, sessionID: sessionID) }
    }
  }
  private var files: some View {
    let filtered = work.files.filter { $0.matches(query) }
    return VStack(spacing: DS.Space.m) {
      HStack(spacing: DS.Space.s) {
        DSGlyph(.search).foregroundStyle(DSColor.tertiaryLabel)
        TextField("Filter files", text: $query).textInputAutocapitalization(.never).autocorrectionDisabled()
        if !query.isEmpty { DSIconButton(icon: .xmark, accessibilityLabel: "Clear") { query = "" } }
      }
      .padding(.horizontal, DS.Space.m).frame(minHeight: DS.Metric.iconOnlyTarget)
      .background(DSColor.surface2, in: RoundedRectangle(cornerRadius: DS.Radius.field))
      .padding(.horizontal, DS.Metric.contentInset)
      if filtered.isEmpty {
        Text(work.files.isEmpty ? String(localized: "No files in the loaded messages.") : String(localized: "No matching files or folders."))
          .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
        Spacer()
      } else {
        List(filtered) { file in
          Button { selected = file } label: {
            DSListRow(icon: file.image ? .mediaImage : .page,
                      title: file.name.isEmpty ? String(localized: "File") : file.name,
                      subtitle: file.path == file.name ? nil : file.path) {
              if !file.fileType.isEmpty, file.fileType.count <= 8 {
                Text(file.fileType).font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
              }
              DSListAccessory(kind: .disclosure)
            }
          }
          .buttonStyle(.plain)
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden).scrollDismissesKeyboard(.interactively)
      }
    }
    .padding(.top, DS.Space.s)
  }
}

private struct SessionFilePreview: View {
  let file: SessionFile
  let sessionID: String
  @Environment(AppModel.self) private var model
  @State private var reader: FileBrowserStore?
  @State private var unavailable = false
  var body: some View {
    Group {
      if let reader, reader.preview != nil {
        FilePreviewSheet(store: reader)
      } else {
        DSSheetScaffold(title: "File preview") {
          ScrollView {
            VStack(alignment: .leading, spacing: DS.Space.m) {
              Text(file.path).font(DS.Typography.l2).textSelection(.enabled).dsMultiline().dsLeading()
              if let attachment = file.attachment {
                if file.image { MessageAttachmentRow(attachments: [attachment]) }
                else { Text("This attachment only includes file details.").font(DS.Typography.l2) }
              } else if file.image && model.store.servesToolImages {
                ToolBlockView(block: .image(ImageRef(path: file.path)), sessionID: sessionID, isExpanded: true)
                  .task {
                    guard model.store.selectedSessionID == sessionID else { return }
                    model.store.requestToolImage(sessionID: sessionID, path: file.path)
                  }
              } else if unavailable {
                Text("Preview unavailable. Check the connection and file access on this host.").font(DS.Typography.l2)
              } else { ProgressView() }
            }
            .padding(DS.Metric.contentInset)
          }
          .dsCanvas()
        }
      }
    }
    .task(id: ObjectIdentifier(model.jobs)) {
      guard file.attachment == nil, model.store.selectedSessionID == sessionID else { unavailable = true; return }
      if file.image && model.store.servesToolImages { return }
      guard let transport = model.jobs.opsTransport, model.store.link.isLive, WorkspacePath.isAbsolute(file.path) else {
        unavailable = true; return
      }
      let store = FileBrowserStore(transport: transport, sessionID: sessionID)
      reader = store
      await store.openFile(absolutePath: file.path, name: file.name)
      if !Task.isCancelled { unavailable = store.preview == nil }
    }
    .onDisappear { reader?.closePreview() }
  }
}

private struct SessionChangesView: View {
  let work: SessionWork
  @Binding var collapsed: Set<String>
  @State private var reviews: [ReviewDiff]?
  var body: some View {
    ScrollView {
      LazyVStack(alignment: .leading, spacing: 0) {
        if let reviews {
          if reviews.isEmpty {
            Text("No file changes were reported in the loaded messages.").font(DS.Typography.l2)
              .dsMultiline().foregroundStyle(DSColor.secondaryLabel)
          } else {
            HStack {
              Text("Files changed: \(reviews.count)").font(DS.Typography.l2)
              Spacer()
              counts(reviews.reduce(0) { $0 + $1.added }, reviews.reduce(0) { $0 + $1.removed })
            }
            .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
            ForEach(reviews) { file in
              header(file).padding(.top, DS.Space.m)
              if !collapsed.contains(file.id) {
                ForEach(Array(file.parts.enumerated()), id: \.offset) { part, lines in
                  Text("Excerpt \(part + 1)").font(DS.Typography.l4).foregroundStyle(DSColor.supporting)
                    .padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xs).dsLeading().background(DSColor.surface2)
                  ForEach(Array(lines.enumerated()), id: \.offset) { _, line in reviewLine(line) }
                }
              }
            }
            Text("Changes reported in loaded messages. Counts are cumulative; line numbers are relative to each excerpt.")
              .font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel).padding(.vertical, DS.Space.m)
          }
        } else { ProgressView() }
      }
      .padding(DS.Metric.contentInset)
    }
    .task(id: work.changes) {
      let changes = work.changes
      let paths = work.files.filter { $0.attachment == nil }.map(\.path)
      let result = await Task.detached(priority: .userInitiated) {
        paths.compactMap { path in changes[path].map { ReviewDiff(path: path, hunks: $0) } }
      }.value
      if !Task.isCancelled { reviews = result }
    }
  }
  private func counts(_ added: Int, _ removed: Int) -> some View {
    HStack(spacing: DS.Space.s) {
      Text(verbatim: "+\(added)").foregroundStyle(DSColor.ok)
      Text(verbatim: "−\(removed)").foregroundStyle(DSColor.danger)
    }
    .font(DS.Typography.l3.weight(.semibold)).monospacedDigit().fixedSize()
  }
  private func header(_ file: ReviewDiff) -> some View {
    let folded = collapsed.contains(file.id)
    return Button {
      if folded { collapsed.remove(file.id) } else { collapsed.insert(file.id) }
    } label: {
      HStack(spacing: DS.Space.s) {
        VStack(alignment: .leading, spacing: DS.Space.xs) {
          Text(WorkspacePath.lastComponent(of: file.id)).font(DS.Typography.l2).lineLimit(2).truncationMode(.middle)
          Text(file.id).font(DS.Typography.l4.monospaced()).foregroundStyle(DSColor.secondaryLabel)
            .lineLimit(1).truncationMode(.middle)
        }
        Spacer(minLength: DS.Space.xs)
        counts(file.added, file.removed)
        DSGlyph(folded ? .navArrowRight : .navArrowDown, size: 14)
      }
      .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
    }
    .buttonStyle(.plain)
  }
  private func reviewLine(_ line: ReviewLine) -> some View {
    let tint = line.kind == .added ? DSColor.ok : line.kind == .removed ? DSColor.danger : DSColor.tertiaryLabel
    return HStack(alignment: .top, spacing: DS.Space.s) {
      Text(verbatim: String(line.number)).foregroundStyle(DSColor.tertiaryLabel).frame(minWidth: DS.Metric.lineNumberColumn, alignment: .trailing)
      Text(verbatim: line.kind == .added ? "+" : line.kind == .removed ? "−" : " ").foregroundStyle(tint)
      Text(verbatim: line.text).textSelection(.enabled).dsMultiline().dsLeading()
    }
    .font(DS.Typography.l3.monospaced()).padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xxs)
    .background(line.kind == .context ? DSColor.surface1 : tint.opacity(0.16))
  }
}
