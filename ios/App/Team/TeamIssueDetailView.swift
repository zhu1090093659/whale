import Iconoir
import RemoteKit
import SwiftUI
struct TeamIssueDetailView: View {
  let issueID: String
  let team: TeamHubModel
  @Environment(AppModel.self) private var model
  @Environment(\.widthClass) private var widthClass
  @State private var rejecting = false
  @State private var cardSheet: BoardTarget?
  @State private var instructions = ""
  @State private var commentDraft = ""
  private var store: TeamHubStore { team.store }
  var body: some View {
    let join = model.workItemJoin
    List {
      if let error = store.errorMessage {
        Section {
          DSBanner(kind: .failure, failure: DSFailure(text: error)).listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
      }
      header(join)
      if issue != nil {
        zone("Execution", icon: .server, identifier: "execution-zone")
        execution(join)
        zone("Team", icon: .group, identifier: "team-zone")
        review
        questions
        reworkAndFailure
        actions
        comments
        composer
        activity
        people
      }
    }
    .listStyle(.plain).environment(\.defaultMinListRowHeight, 0).scrollContentBackground(.hidden)
    .contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent).dshChrome()
    .navigationTitle(issue?.reference ?? String(localized: "Issue")).navigationBarTitleDisplayMode(.inline)
    .refreshable { await read() }
    .task {
      await model.loadBoardForJoin()
      await read()
    }
    .sheet(item: $cardSheet) { target in
      TaskDetailView(taskID: target.id) { subtaskID in
        cardSheet = BoardTarget(id: subtaskID)
      }
      .presentationDetents([.large]).id(target.id)
    }
    .sheet(isPresented: $rejecting) {
      DSSheetScaffold(title: "Send back") {
        List {
          Section {
            TextField("What has to change", text: $instructions, axis: .vertical)
              .font(DS.Typography.l1).lineLimit(3...10).accessibilityIdentifier("team-reject-instructions")
          } header: {
            DSListHeader("Rework instructions")
          } footer: { DSListFooter("The agent reruns the card with exactly these words.") }
          .dsListRows()
          Section {
            DSActionButton(title: "Send back", role: .destructive, isLoading: store.isWriting, isTrackWide: true) {
              Task {
                if await store.reject(issueID: issueID, instructions: instructions).isSettled {
                  rejecting = false
                  instructions = ""
                }
              }
            }
            .disabled(instructions.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            .accessibilityIdentifier("team-reject-submit")
          }
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden)
      }
    }
  }
  private var issue: TeamIssue? { store.issue(id: issueID) }
  @ViewBuilder private func header(_ join: WorkItemJoin) -> some View {
    Section {
      if let issue {
        VStack(alignment: .leading, spacing: DS.Space.s) {
          HStack(spacing: DS.Space.s) {
            Text(issue.reference).font(DS.Typography.l3.monospacedDigit()).foregroundStyle(DSColor.tertiaryLabel)
            TeamStatusChip(status: issue.statusLabel, kind: issue.statusKind)
            Spacer(minLength: 0)
          }
          Text(issue.title).font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface).dsMultiline()
          if !issue.description.isEmpty {
            Text(issue.description).font(DS.Typography.l1).foregroundStyle(DSColor.secondaryLabel).dsMultiline()
              .textSelection(.enabled)
          }
          HStack(spacing: DS.Space.s) {
            WorkAssigneeLabel(assignee: item(join)?.assignee ?? .unassigned)
            Spacer(minLength: DS.Space.s)
            DSBadge(
        text: String(format: NSLocalizedString("Team %@", comment: ""), issue.reference),
        role: .neutral,
        icon: .group)
              .fixedSize()
          }
        }
        .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
        .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center)
        .accessibilityIdentifier("team-issue-header")
      } else {
        DSEmptyState(
          icon: .taskList,
          title: store.isLoading
            ? String(localized: "Reading the issue")
            : String(localized: "This issue is not here"),
          detail: store.isLoading
            ? String(localized: "The hub has not answered yet.")
            : String(localized: "The hub has no issue with this id. It may have been deleted on the Mac, or this phone is pointed at another team."))
      }
    }
    .listRowBackground(Color.clear).listRowSeparator(.hidden)
  }
  @ViewBuilder private var people: some View {
    Section {
      row("Assignee", value: issue.map { $0.assigneeLabel(
        member: { store.member(id: $0)?.label },
        agent: { store.agentName(id: $0) }) } ?? "-", icon: .user)
      row("Reviewer", value: memberName(issue?.reviewerMemberID) ?? String(localized: "Nobody"), icon: .eye)
      row("Created by", value: memberName(issue?.creatorMemberID) ?? "-", icon: .plus)
    } header: { DSListHeader("People") }
    .dsListRows()
  }
  private func row(_ title: LocalizedStringKey, value: String, icon: Iconoir) -> some View {
    DSListRow(icon: icon, title: title) {
      Text(value).font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
    }
    .accessibilityElement(children: .combine)
  }
  @ViewBuilder private var reworkAndFailure: some View {
    if let failure = issue?.failureError, !failure.isEmpty {
      Section {
        DSBanner(kind: .failure, failure: DSFailure(text: failure)).listRowBackground(Color.clear).listRowSeparator(.hidden)
          .accessibilityIdentifier("team-issue-failure")
      } header: { DSListHeader("Why it failed") }
    }
    if let instructions = issue?.reworkInstructions, !instructions.isEmpty {
      Section {
        Text(instructions).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline().textSelection(.enabled)
          .accessibilityIdentifier("team-issue-rework")
      } header: { DSListHeader("Rework instructions") }
      .dsListRows()
    }
  }
  @ViewBuilder private var actions: some View {
    if let issue {
      let member = store.currentMember
      let available = TeamHubStore.IssueAction.allCases.filter { TeamHubStore.allows($0, issue: issue, member: member) }
      if !available.isEmpty {
        Section {
          VStack(spacing: DS.Space.s) {
            ForEach(available, id: \.rawValue) { action in
              DSActionButton(
                title: action.title,
                role: action == .cancel ? .destructive : .secondary,
                isLoading: store.isWriting,
                isTrackWide: true) {
                Task {
                  if await store.perform(action, on: issueID) {
                    await store.refreshInbox()
                    await read()
                  }
                }
              }
              .accessibilityIdentifier("team-issue-action-" + action.rawValue)
            }
          }
          .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
          .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).listRowBackground(Color.clear)
          .listRowSeparator(.hidden)
          .listRowInsets(EdgeInsets(
            top: DS.Space.xs, leading: DS.Metric.contentInset,
            bottom: DS.Space.xs, trailing: DS.Metric.contentInset))
        } header: { DSListHeader("Actions") }
      }
    }
  }
  @ViewBuilder private var questions: some View {
    let waiting = store.pendingQuestions(issueID: issueID)
    if !waiting.isEmpty {
      Section {
        ForEach(waiting) { question in
          TeamQuestionCard(question: question, store: store)
            .listRowBackground(Color.clear).listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset,
                                      bottom: DS.Space.xs, trailing: DS.Metric.contentInset))
        }
      } header: { DSListHeader("Waiting on you") }
      .accessibilityIdentifier("team-issue-questions")
    }
  }
  @ViewBuilder private var review: some View {
    if canReview {
      Section {
        VStack(spacing: DS.Space.s) {
          DSActionButton(title: "Approve", role: .primary, icon: .checkCircle, isLoading: store.isWriting, isTrackWide: true) {
            Task { await store.approve(issueID: issueID) }
          }
          .accessibilityIdentifier("team-issue-approve")
          DSActionButton(title: "Send back with instructions", role: .secondary, isTrackWide: true) { rejecting = true }
          .accessibilityIdentifier("team-issue-reject")
        }
        .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
        .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).listRowBackground(Color.clear)
        .listRowSeparator(.hidden)
        .listRowInsets(EdgeInsets(
          top: DS.Space.xs, leading: DS.Metric.contentInset,
          bottom: DS.Space.xs, trailing: DS.Metric.contentInset))
      } header: { DSListHeader("Review") }
    }
  }
  @ViewBuilder private var comments: some View {
    if !store.comments(issueID: issueID).isEmpty {
      Section {
        ForEach(store.comments(issueID: issueID)) { comment in
          TeamCommentRow(
            comment: comment,
            author: comment.authorType == "agent"
              ? store.agentName(id: comment.authorAgentID) : memberName(comment.authorMemberID))
            .listRowBackground(Color.clear).listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset,
                                      bottom: DS.Space.xs, trailing: DS.Metric.contentInset))
        }
      } header: { DSListHeader("Comments") }
      .accessibilityIdentifier("team-issue-comments")
    }
  }
  @ViewBuilder private var composer: some View {
    Section {
      TextField("Reply, or @name a teammate", text: $commentDraft, axis: .vertical)
        .font(DS.Typography.l1).lineLimit(2...6).accessibilityIdentifier("team-comment-draft")
      HStack(spacing: DS.Space.s) {
        Menu {
          ForEach(store.members.filter { $0.status == "active" }) { member in
            if let handle = TeamPeopleRow.handle(of: member) {
              Button(TeamPeopleRow.label(of: member)) { commentDraft += (commentDraft.isEmpty ? "" : " ") + "@" + handle + " " }
            }
          }
        } label: {
          Label { Text("Mention") } icon: { DSGlyph(.atSign, size: 14) }
            .font(DS.Typography.l2)
        }
        .accessibilityIdentifier("team-comment-mention")
        Spacer(minLength: 0)
        DSActionButton(title: "Post", role: .primary, isLoading: store.isWriting) {
          Task { await post() }
        }
        .disabled(commentDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        .accessibilityIdentifier("team-comment-post")
      }
    } header: { DSListHeader("Comment") }
    .dsListRows()
  }
  @ViewBuilder private var activity: some View {
    let rows = store.activity(issueID: issueID)
    if !rows.isEmpty {
      Section {
        ForEach(rows) { entry in
          HStack(alignment: .top, spacing: DS.Space.s) {
            DSGlyph(.clock, size: 13).foregroundStyle(DSColor.tertiaryLabel).dsOpticalMark(.l2)
            VStack(alignment: .leading, spacing: DS.Space.xxs) {
              Text(TeamActivityWords.sentence(
                for: entry,
                memberName: { store.memberName(id: $0) },
                agentName: { store.agentName(id: $0) }))
                .font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
              Text(DSRelativeTime.string(entry.createdAt)).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
            }
            Spacer(minLength: 0)
          }
          .listRowBackground(Color.clear).listRowSeparator(.hidden)
          .listRowInsets(EdgeInsets(top: DS.Space.xxs, leading: DS.Metric.contentInset,
                                    bottom: DS.Space.xxs, trailing: DS.Metric.contentInset))
          .accessibilityIdentifier("team-activity-\(entry.id)")
        }
        if store.activityCursors[issueID] != nil {
          Button("Load older activity") {
            Task { await store.loadMoreActivity(issueID: issueID) }
          }
          .font(DS.Typography.l2).foregroundStyle(DSColor.accentText).listRowBackground(Color.clear).listRowSeparator(.hidden)
          .listRowInsets(EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset,
                                    bottom: DS.Space.xs, trailing: DS.Metric.contentInset))
          .accessibilityIdentifier("team-activity-more")
        }
      } header: { DSListHeader("Activity") }
      .accessibilityIdentifier("team-issue-activity")
    }
  }
  private func item(_ join: WorkItemJoin) -> WorkItem? {
    issue.map { model.workItem(for: $0, join: join) }
  }
  private func zone(_ title: LocalizedStringKey, icon: Iconoir, identifier: String) -> some View {
    Section {
      HStack(spacing: DS.Space.s) {
        DSGlyph(icon, size: 18).foregroundStyle(DSColor.accent)
        Text(title).font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface)
        Spacer(minLength: 0)
      }
      .padding(.top, DS.Space.l).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
      .frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine).accessibilityAddTraits(.isHeader)
      .accessibilityIdentifier(identifier).listRowBackground(Color.clear).listRowSeparator(.hidden)
      .listRowInsets(EdgeInsets(top: 0, leading: DS.Metric.contentInset, bottom: 0, trailing: DS.Metric.contentInset))
    }
  }
  @ViewBuilder private func execution(_ join: WorkItemJoin) -> some View {
    let boardKnown = model.board.snapshot != nil
    Section {
      if let card = join.mirrorCard(issueID: issueID) {
        DSListRow(icon: card.hasOpenExecution ? .play : .taskList,
                  title: String(localized: "Card on this host"),
                  subtitle: runLine(card)) {
          if card.hasOpenExecution {
            DSBadge(text: "running", role: .running, icon: .play).fixedSize()
          } else if let column = card.column {
            DSBadge(text: NSLocalizedString(column.title, comment: ""), role: BoardFacts.role(column)).fixedSize()
          }
        }
        .accessibilityElement(children: .combine).accessibilityIdentifier("execution-card")
        if let session = card.latestExecution?.sessionID, !session.isEmpty {
          Button {
            model.pendingSessionPush = session
          } label: {
            DSListRow(icon: .chatLines, title: "Open the run's session") { DSListAccessory(kind: .disclosure) }
          }
          .buttonStyle(.plain).accessibilityIdentifier("execution-open-session")
        }
        Button {
          cardSheet = BoardTarget(id: card.id)
        } label: {
          DSListRow(icon: .settings, title: "Card settings and history") { DSListAccessory(kind: .disclosure) }
        }
        .buttonStyle(.plain).accessibilityIdentifier("execution-card-settings")
      } else {
        if !boardKnown {
          DSListRow(icon: .flash, title: "This host's board is not connected",
                    subtitle: "A card this host holds shows here once the link is up.",
                    tone: .warning)
            .accessibilityIdentifier("execution-board-unknown")
        }
        hubExecutionRow(join)
      }
      if let summary = issue?.executionSummary, !summary.isEmpty {
        VStack(alignment: .leading, spacing: DS.Space.xs) {
          Text("Host report").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel)
          Text(summary).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline().textSelection(.enabled)
        }
        .padding(.vertical, DS.Space.xs).accessibilityIdentifier("execution-host-report")
      }
    }
    .dsListRows()
  }
  @ViewBuilder private func hubExecutionRow(_ join: WorkItemJoin) -> some View {
    switch item(join)?.execution ?? .unassigned {
    case .anotherHost(let hostID):
      DSListRow(icon: .server, title: String(localized: "Running on another host"), subtitle: hostID)
        .accessibilityIdentifier("execution-other-host")
    case .hostUnconfirmed(let hostID):
      DSListRow(icon: .server, title: String(localized: "The hub names this execution host"), subtitle: hostID)
        .accessibilityIdentifier("execution-host-unconfirmed")
    case .noHost:
      DSListRow(icon: .clock, title: String(localized: "No host is executing this yet"),
                subtitle: waitingLine(join), tone: .warning)
        .accessibilityIdentifier("execution-no-host")
    case .person:
      DSListRow(icon: .user, title: "Assigned to a person", subtitle: "Nothing runs on a host for this card.")
        .accessibilityIdentifier("execution-person")
    case .unassigned:
      DSListRow(icon: .user, title: "Not assigned yet")
        .accessibilityIdentifier("execution-unassigned")
    case .thisHost: EmptyView()
    }
  }
  private func waitingLine(_ join: WorkItemJoin) -> String {
    if case .agent(let name, let online) = item(join)?.assignee {
      switch online {
      case .some(false): return String(format: NSLocalizedString("It starts when %@'s host comes online.", comment: ""), name)
      case .some(true):
        return String(format: NSLocalizedString("%@'s host is online and has not claimed it.", comment: ""), name)
      case .none: return String(format: NSLocalizedString("The hub does not list %@'s host.", comment: ""), name)
      }
    }
    return String(localized: "Waiting for a host to claim it.")
  }
  private func runLine(_ card: BoardTask) -> String {
    let run: String
    if let latest = card.latestExecution {
      if latest.isOpen {
        run = BoardFacts.relative(latest.startedAt)
          .map { String(format: NSLocalizedString("Running, started %@", comment: ""), $0) } ?? String(localized: "Running")
      } else {
        let outcome = latest.result.map { NSLocalizedString($0.capitalized, comment: "") } ?? String(localized: "Ended")
        run = BoardFacts.relative(latest.endedAt)
          .map { String(format: NSLocalizedString("%@, %@", comment: ""), outcome, $0) } ?? outcome
      }
    } else { run = String(localized: "Not run yet") }
    guard let lease = leaseWord(card) else { return run }
    return String(format: NSLocalizedString("%@, %@", comment: ""), run, lease)
  }
  private func leaseWord(_ card: BoardTask) -> String? {
    guard let expiry = TeamMirrorLink.of(card)?.leaseExpiresAt else { return nil }
    let instant = Date(timeIntervalSince1970: TimeInterval(expiry) / 1000)
    let when = DSRelativeTime.string(instant)
    return instant > Date()
      ? String(format: NSLocalizedString("lease ends %@", comment: ""), when)
      : String(format: NSLocalizedString("lease ended %@", comment: ""), when)
  }
  private var canReview: Bool {
    guard let issue else { return false }
    return TeamHubStore.allowsReview(issue, member: store.currentMember, reviewing: store.inbox)
  }
  private func memberName(_ id: String?) -> String? {
    guard let id else { return nil }
    return store.member(id: id)?.displayName
  }
  private func read() async { await store.loadIssue(id: issueID) }
  private func post() async {
    let text = commentDraft.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return }
    if await store.postComment(issueID: issueID, content: text) { commentDraft = "" }
  }
}
