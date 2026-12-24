import Iconoir
import RemoteKit
import SwiftUI
struct WorkCardRow: View {
  let item: WorkItem
  var isWriting = false
  var hiddenSubtasks = 0
  var opensPage = false
  @Environment(\.widthClass) private var widthClass
  private var card: BoardTask? { item.card }
  private var isSubtask: Bool { card.map(BoardFacts.isSubtask) ?? false }
  var body: some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(item.title.isEmpty ? String(localized: "Untitled card") : item.title).font(DS.Typography.l1Title)
          .foregroundStyle(DSColor.onSurface).lineLimit(2).multilineTextAlignment(.leading).dsLeading()
        stageLine
        if item.isTeam {
          teamLine
        } else {
          if let card, !card.tags.isEmpty { tagLine(card) }
          if hiddenSubtasks > 0 { hiddenSubtaskLine }
        }
      }
      .dsLeading()
      if opensPage {
        DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).dsOpticalMark(.l1).accessibilityHidden(true)
      }
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .frame(minHeight: DS.Metric.rowMinHeight, alignment: .leading).dsContentSurface(DS.Radius.card)
    .overlay(alignment: .trailing) {
      if isWriting {
        ProgressView().controlSize(.small).padding(.trailing, DS.Space.m).accessibilityLabel(String(localized: "Saving"))
      }
    }
    .frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine)
    .accessibilityLabel(accessibilityText)
  }
  @ViewBuilder private var stageLine: some View {
    HStack(spacing: DS.Space.s) {
      if isSubtask { DSBadge(text: "Subtask", role: .neutral, icon: .cornerBottomRight).fixedSize() }
      if let issue = item.issue {
        TeamStatusChip(status: issue.statusLabel, kind: issue.statusKind)
          .fixedSize()
        if let hostWord { Text(hostWord).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1) }
      } else if let card { localState(card) }
      if let age { Text(age).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1) }
      if card?.isArchived == true {
        Text("archived").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
      }
      Spacer(minLength: 0)
    }
  }
  @ViewBuilder private func localState(_ card: BoardTask) -> some View {
    if card.column == .running || card.hasOpenExecution {
      DSBadge(text: "running", role: .running, icon: .play).fixedSize()
    } else if card.column == .failed {
      DSBadge(text: "failed", role: .danger).fixedSize()
    } else { DSStatusDot(role: BoardFacts.role(card.column), label: columnWord(card)) }
  }
  private var teamLine: some View {
    HStack(spacing: DS.Space.s) {
      WorkAssigneeLabel(assignee: item.assignee)
      Spacer(minLength: DS.Space.s)
      if let reference = item.teamReference {
        DSBadge(text: String(format: NSLocalizedString("Team %@", comment: ""), reference), role: .neutral, icon: .group)
          .fixedSize().accessibilityIdentifier("work-team-badge")
      }
    }
  }
  private func tagLine(_ card: BoardTask) -> some View {
    HStack(spacing: DS.Space.xs) {
      ForEach(Array(card.tags.prefix(2)), id: \.name) { tag in
        Text(tag.name).font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).lineLimit(1).truncationMode(.tail)
          .padding(.horizontal, DS.Space.s).padding(.vertical, DS.Space.xxs).background(DSColor.surface2, in: Capsule())
          .layoutPriority(1)
      }
      if card.tags.count > 2 {
        Text("+\(card.tags.count - 2)").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel).fixedSize()
      }
      Spacer(minLength: 0)
    }
    .dsLeading()
  }
  private var hiddenSubtaskLine: some View {
    HStack(spacing: DS.Space.xs) {
      DSGlyph(.viewColumns3, size: 13).foregroundStyle(DSColor.tertiaryLabel)
      Text(
        hiddenSubtasks == 1
          ? String(localized: "1 subtask hidden")
          : String(
            format: NSLocalizedString("%lld subtasks hidden", comment: ""), hiddenSubtasks))
        .font(DS.Typography.l4).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
      Spacer(minLength: 0)
    }
  }
  private var hostWord: String? {
    switch item.execution {
    case .thisHost(let running):
      if running { return String(localized: "Running here") }
      if let column = card?.column {
        return String(format: NSLocalizedString("%@ here", comment: ""), NSLocalizedString(column.title, comment: ""))
      }
      return String(localized: "On this host")
    case .anotherHost: return String(localized: "Another host")
    case .hostUnconfirmed: return String(localized: "Host not confirmed")
    case .noHost: return String(localized: "No host yet")
    case .person, .unassigned: return nil
    }
  }
  private var age: String? {
    if let card, item.issue == nil { return BoardFacts.relative(card.updatedAt ?? card.createdAt) }
    return item.updatedAt.map { DSRelativeTime.string($0) }
  }
  private func columnWord(_ card: BoardTask) -> String {
    guard let column = card.column else { return card.status.isEmpty ? NSLocalizedString("unknown", comment: "") : card.status }
    return NSLocalizedString(column.title, comment: "")
  }
  private func issueWord(_ issue: TeamIssue) -> String {
    guard let kind = issue.statusKind else { return issue.status }
    return NSLocalizedString(kind.label, comment: "")
  }
  private var accessibilityText: String {
    var parts = [item.title.isEmpty ? String(localized: "Untitled card") : item.title]
    if let reference = item.teamReference {
      parts.append(String(format: NSLocalizedString("team issue %@", comment: ""), reference))
    }
    if let issue = item.issue { parts.append(issueWord(issue)) }
    if let hostWord { parts.append(hostWord) }
    if let card, item.issue == nil {
      if isSubtask { parts.append(String(localized: "subtask")) }
      parts.append(columnWord(card))
      if card.hasOpenExecution { parts.append(String(localized: "running")) }
      if !card.tags.isEmpty {
        parts.append(String(format: NSLocalizedString("labels %@", comment: ""), card.tags.map(\.name).joined(separator: ", ")))
      }
    }
    if let who = WorkAssigneeLabel.words(item.assignee) { parts.append(who) }
    if let age { parts.append(String(format: NSLocalizedString("updated %@", comment: ""), age)) }
    if hiddenSubtasks > 0 {
      parts.append(
        hiddenSubtasks == 1
          ? String(localized: "1 subtask hidden")
          : String(
            format: NSLocalizedString("%lld subtasks hidden", comment: ""), hiddenSubtasks))
    }
    return parts.joined(separator: ", ")
  }
}
struct WorkAssigneeLabel: View {
  let assignee: WorkAssignee
  var body: some View {
    switch assignee {
    case .member(let name, let avatarURL):
      HStack(spacing: DS.Space.xs) {
        TeamAvatar(name: name, url: avatarURL, size: 20)
        Text(name).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
      }
    case .agent(let name, let online):
      HStack(spacing: DS.Space.xs) {
        DSGlyph(.cpu, size: 15).foregroundStyle(DSColor.secondaryLabel)
        Text(name).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
        HostDot(online: online)
      }
    case .unassigned: Text("Unassigned").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
    case .none: EmptyView()
    }
  }
  static func words(_ assignee: WorkAssignee) -> String? {
    switch assignee {
    case .member(let name, _): return String(format: NSLocalizedString("for %@", comment: ""), name)
    case .agent(let name, let online):
      let host = online.map {
        $0 ? String(localized: "host online") : String(localized: "host offline")
      } ?? String(localized: "host state unknown")
      return String(format: NSLocalizedString("for agent %1$@, %2$@", comment: ""), name, NSLocalizedString(host, comment: ""))
    case .unassigned: return String(localized: "unassigned")
    case .none: return nil
    }
  }
}
struct HostDot: View {
  let online: Bool?
  var body: some View {
    DSStatusDot(
      role: online == true ? .ok : .neutral,
      label: online.map {
        $0 ? String(localized: "Host online") : String(localized: "Host offline")
      } ?? String(localized: "Host state unknown"),
      showsLabel: false,
      size: .small,
      isHollow: online == nil)
  }
}
struct TeamAvatar: View {
  let name: String
  let url: String?
  var size: CGFloat = DS.Metric.avatar
  var body: some View {
    Group {
      if let url, let parsed = URL(string: url) {
        AsyncImage(url: parsed) { phase in
          if let image = phase.image {
            image.resizable().scaledToFill()
          } else { initial }
        }
      } else { initial }
    }
    .frame(width: size, height: size).clipShape(Circle()).accessibilityHidden(true)
  }
  private var initial: some View {
    Text(name.first.map { String($0).uppercased() } ?? "?")
      .font(size < 32 ? DS.Typography.l4.weight(.semibold) : DS.Typography.l1Title).foregroundStyle(DSColor.accentText)
      .frame(width: size, height: size).background(DSColor.accentField, in: Circle())
  }
}
struct WorkItemJoin {
  private let mirrors: [String: BoardTask]
  init(cards: [BoardTask]) { mirrors = WorkItems.mirrors(in: cards) }
  func mirrorCard(issueID: String) -> BoardTask? { mirrors[issueID] }
}
extension AppModel {
  var boardTasks: [BoardTask] { board.snapshot?.tasks ?? [] }
  var joinableIssues: [TeamIssue] { team.isConnected ? team.store.issues : [] }
  var workItemJoin: WorkItemJoin { WorkItemJoin(cards: boardTasks) }
  func workItem(for issue: TeamIssue, join: WorkItemJoin) -> WorkItem {
    WorkItems.item(
      issue: issue,
      mirror: join.mirrorCard(issueID: issue.id),
      members: team.store.members,
      agents: team.store.agents,
      boardKnown: board.snapshot != nil)
  }
  func loadBoardForJoin() async {
    guard board.snapshot == nil, store.link.isLive && store.paired else { return }
    await board.load()
  }
}
