import Iconoir
import RemoteKit
import SwiftUI
enum TeamRoute: Hashable {
  case issue(String)
}
struct TeamInboxView: View {
  @Binding var path: NavigationPath
  @Environment(AppModel.self) private var model
  @State private var chrome = Chrome()
  @State private var creating = false
  @State private var inviting = false
  private var team: TeamHubModel { model.team }
  private var store: TeamHubStore { team.store }
  var body: some View {
    Group {
      if team.isConnected {
        lens
      } else {
        ScrollView {
          TeamConnectPrompt(team: team)
            .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
        }
      }
    }
    .dsCanvas().dshChrome(chrome: chrome).dsRootBar("Team", identifier: "root-title-team")
    .toolbar {
      ToolbarItem(placement: .topBarTrailing) {
        BarCluster(model: model, chrome: chrome) {
          if team.isConnected {
            DSIconButton(
              icon: .plus,
              accessibilityLabel: "New issue",
              slot: DS.Metric.barGlyphSlot
            ) { creating = true }
          }
        }
      }
    }
    .task { await read() }
    .onChange(of: team.account.isSignedIn) { _, signedIn in
      guard signedIn else { return }
      Task { await read() }
    }
    .onChange(of: team.pendingPush) { _, target in
      guard let target else { return }
      team.pendingPush = nil
      path.append(TeamRoute.issue(target.issueID))
    }
    .sheet(isPresented: $creating) { TeamCreateIssueSheet(team: team, members: store.members, agents: store.agents) }
    .sheet(isPresented: $inviting) { TeamInviteSheet(team: team) }
  }
  private var owesNothing: Bool {
    store.inbox.review.isEmpty && store.inbox.questions.isEmpty && store.inbox.mentions.isEmpty && store.inbox.assigned.isEmpty
  }
  @ViewBuilder private var lens: some View {
    let join = model.workItemJoin
    List {
      if let notice = team.notice { bannerRow(DSBanner(kind: .notice, failure: DSFailure(text: notice))) }
      if let error = store.errorMessage { bannerRow(DSBanner(kind: .failure, failure: DSFailure(text: error))) }
      if owesNothing {
        Section {
          DSEmptyState(
            icon: .bell,
            title: store.isLoading
              ? String(localized: "Reading your team")
              : String(localized: "Nothing needs you"),
            detail: store.isLoading
              ? String(localized: "The hub has not answered yet.")
              : String(localized: "Reviews, agent questions and @mentions for you land here. The first one arrives when a teammate makes you a reviewer or an agent asks you something."))
            .listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(rowInsets)
            .accessibilityIdentifier("team-inbox-empty")
        }
      }
      cards("Needs your review", store.inbox.review, join: join, identifier: "review")
      if !store.inbox.questions.isEmpty {
        Section {
          ForEach(store.inbox.questions) { question in
            Button {
              path.append(TeamRoute.issue(question.issueID))
            } label: { TeamQuestionRow(question: question, issue: store.issue(id: question.issueID)) }
            .buttonStyle(.plain).listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(rowInsets)
            .accessibilityIdentifier("team-question-row-\(question.id)")
          }
        } header: { DSListHeader("Questions for you") }
        .accessibilityIdentifier("team-inbox-questions")
      }
      if !store.inbox.mentions.isEmpty {
        Section {
          ForEach(store.inbox.mentions) { mention in
            Button {
              Task { await store.markMentionRead(commentID: mention.comment.id) }
              path.append(TeamRoute.issue(mention.issueID))
            } label: {
              TeamMentionRow(
                mention: mention,
                issue: store.issue(id: mention.issueID),
                author: store.memberName(id: mention.comment.authorMemberID))
            }
            .buttonStyle(.plain).listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(rowInsets)
            .accessibilityIdentifier("team-mention-\(mention.comment.id)")
          }
        } header: { DSListHeader("Mentions") }
        .accessibilityIdentifier("team-inbox-mentions")
      }
      cards("Assigned to you", store.inbox.assigned, join: join, identifier: "assigned")
      let recent = WorkItems.recent(store.issues, limit: 6)
      if !recent.isEmpty {
        Section {
          ForEach(recent) { issue in
            Button {
              path.append(TeamRoute.issue(issue.id))
            } label: { TeamRecentRow(issue: issue) }
            .buttonStyle(.plain).listRowBackground(Color.clear).listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: DS.Space.xxs, leading: DS.Metric.contentInset,
                                      bottom: DS.Space.xxs, trailing: DS.Metric.contentInset))
          }
        } header: { DSListHeader("Recent activity") }
        .accessibilityIdentifier("team-recent")
      }
      if !store.members.isEmpty {
        Section {
          ForEach(people) { row in
            TeamMemberRow(row: row)
              .listRowBackground(DSColor.surface1)
          }
        } header: {
          HStack(alignment: .firstTextBaseline) {
            DSListHeader("People")
            Spacer(minLength: DS.Space.s)
            if isTeamAdmin {
              Button("Invite") { inviting = true }
                .font(DS.Typography.l2).accessibilityIdentifier("team-people-invite")
            }
          }
        } footer: {
          if let notice = unboundAccountNotice { DSListFooter(notice).accessibilityIdentifier("team-people-binding") }
        }
        .accessibilityIdentifier("team-people")
      }
    }
    .listStyle(.plain).environment(\.defaultMinListRowHeight, 0).scrollContentBackground(.hidden)
    .contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent)
    .refreshable { await read() }
  }
  private var isTeamAdmin: Bool { team.account.member?.role == "admin" }
  private var people: [TeamPeopleRow] { TeamPeopleRow.rows(members: store.members, account: model.account.user) }
  private var unboundAccountNotice: String? {
    TeamPeopleRow.unboundAccountNotice(members: store.members, account: model.account.user)
  }
  private var rowInsets: EdgeInsets {
    EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset, bottom: DS.Space.xs, trailing: DS.Metric.contentInset)
  }
  private func bannerRow(_ banner: DSBanner) -> some View {
    Section {
      banner
        .listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(rowInsets)
    }
  }
  @ViewBuilder private func cards(
    _ title: LocalizedStringKey, _ issues: [TeamIssue], join: WorkItemJoin, identifier: String
  ) -> some View {
    if !issues.isEmpty {
      Section {
        ForEach(issues) { issue in
          Button {
            path.append(TeamRoute.issue(issue.id))
          } label: { WorkCardRow(item: model.workItem(for: issue, join: join), opensPage: true) }
          .buttonStyle(.plain).listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(rowInsets)
          .accessibilityIdentifier("team-issue-row-\(issue.id)")
        }
      } header: { DSListHeader(title) }
      .accessibilityIdentifier("team-inbox-\(identifier)")
    }
  }
  private func read() async {
    await model.loadBoardForJoin()
    guard team.account.isSignedIn else { return }
    await store.refreshIdentity()
    await team.refreshEverything()
  }
}
private struct TeamQuestionRow: View {
  let question: TeamQuestion
  let issue: TeamIssue?
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(question.text).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(3)
          .multilineTextAlignment(.leading).dsLeading()
        HStack(spacing: DS.Space.s) {
          DSBadge(text: "Question", role: .accent, icon: .chatBubbleQuestion).fixedSize()
          Text(cardLine).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          Spacer(minLength: 0)
          Text(DSRelativeTime.string(question.createdAt)).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
            .lineLimit(1)
        }
      }
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).dsOpticalMark(.l1).accessibilityHidden(true)
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine)
  }
  private var cardLine: String {
    guard let issue else { return String(localized: "A team card") }
    return issue.reference + " " + issue.title
  }
}
private struct TeamMentionRow: View {
  let mention: TeamInboxMention
  let issue: TeamIssue?
  let author: String?
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    HStack(alignment: .top, spacing: DS.Space.s) {
      VStack(alignment: .leading, spacing: DS.Space.xs) {
        Text(mention.comment.content).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).lineLimit(3)
          .multilineTextAlignment(.leading).dsLeading()
        HStack(spacing: DS.Space.s) {
          DSGlyph(.atSign, size: 13).foregroundStyle(DSColor.secondaryLabel)
          Text(Self.mentionLine(author: author, reference: issue?.reference)).font(DS.Typography.l2)
            .foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          Spacer(minLength: 0)
          Text(DSRelativeTime.string(mention.comment.createdAt)).font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
            .lineLimit(1)
        }
      }
      DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).dsOpticalMark(.l1).accessibilityHidden(true)
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine)
  }
  private static func mentionLine(author: String?, reference: String?) -> String {
    switch (author, reference) {
    case let (.some(author), .some(reference)):
      return String(format: NSLocalizedString("%1$@ on %2$@", comment: ""), author, reference)
    case let (.some(author), .none): return author
    case let (.none, .some(reference)): return reference
    case (.none, .none): return ""
    }
  }
}
private struct TeamRecentRow: View {
  let issue: TeamIssue
  var body: some View {
    HStack(spacing: DS.Space.s) {
      Text(issue.reference).font(DS.Typography.l2.monospacedDigit()).foregroundStyle(DSColor.tertiaryLabel)
      Text(issue.title).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1)
      Spacer(minLength: DS.Space.s)
      TeamStatusChip(status: issue.statusLabel, kind: issue.statusKind)
        .fixedSize()
      Text(DSRelativeTime.string(issue.updatedAt, presentation: .numeric)).font(DS.Typography.l2)
        .foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).fixedSize()
    }
    .frame(minHeight: DS.Metric.tapTarget).contentShape(Rectangle()).accessibilityElement(children: .combine)
  }
}
private struct TeamMemberRow: View {
  let row: TeamPeopleRow
  var body: some View {
    HStack(spacing: DS.Space.m) {
      TeamAvatar(name: row.name, url: row.avatarURL, size: DS.Metric.listIconColumn)
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(row.isMe ? String(localized: "\(row.name) (you)") : row.name).font(DS.Typography.l1)
          .foregroundStyle(DSColor.onSurface)
        if let handle = row.handle { Text("@" + handle).font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel) }
      }
      Spacer(minLength: DS.Space.s)
      if row.role != "member" { DSBadge(text: row.role.capitalized, role: .neutral, icon: .user).fixedSize() }
    }
    .padding(.vertical, DS.Space.xxs).accessibilityElement(children: .combine).accessibilityIdentifier("team-member-\(row.id)")
  }
}
struct TeamQuestionCard: View {
  let question: TeamQuestion
  let store: TeamHubStore
  @State private var selected: Set<String> = []
  @State private var custom = ""
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      HStack(spacing: DS.Space.s) {
        DSBadge(text: "Question", role: .accent, icon: .chatBubbleQuestion)
        Spacer(minLength: 0)
        Text(DSRelativeTime.string(question.createdAt)).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
          .accessibilityIdentifier("team-question-age")
      }
      Text(question.text).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline()
      ForEach(options, id: \.label) { option in
        Button {
          toggle(option.label)
        } label: {
          HStack(spacing: DS.Space.s) {
            DSGlyph(selected.contains(option.label) ? .checkCircle : .circle, size: 16)
              .foregroundStyle(selected.contains(option.label) ? DSColor.accent : DSColor.tertiaryLabel)
            VStack(alignment: .leading, spacing: DS.Space.xxs) {
              Text(option.label).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface)
              if let description = option.description {
                Text(description).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
              }
            }
            Spacer(minLength: 0)
          }
          .contentShape(Rectangle())
        }
        .buttonStyle(.plain).accessibilityIdentifier("team-question-option-" + option.label)
      }
      HStack(alignment: .bottom, spacing: DS.Space.s) {
        TextField("Or write an answer", text: $custom, axis: .vertical)
          .font(DS.Typography.l1).lineLimit(1...4).accessibilityIdentifier("team-question-custom")
        DSIconButton(icon: .sendDiagonal, accessibilityLabel: "Answer") {
          Task {
            await store.answer(questionID: question.id, selected: Array(selected), custom: custom.isEmpty ? nil : custom)
            if store.questionNotice != nil || store.errorMessage != nil {
              selected = []
              custom = ""
            }
          }
        }
        .disabled(selected.isEmpty && custom.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        .accessibilityIdentifier("team-question-answer")
      }
      if let notice = store.questionNotice {
        Text(notice).font(DS.Typography.l3).foregroundStyle(DSColor.secondaryLabel)
          .accessibilityIdentifier("team-question-notice")
      }
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center)
    .accessibilityIdentifier("team-question-\(question.id)")
  }
  private var options: [TeamQuestionOption] { question.options ?? [] }
  private func toggle(_ label: String) {
    if question.multiSelect {
      if selected.contains(label) { selected.remove(label) } else { selected.insert(label) }
    } else { selected = selected.contains(label) ? [] : [label] }
  }
}
