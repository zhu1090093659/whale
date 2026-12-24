import Iconoir
import RemoteKit
import SwiftUI
struct SquadDetailView: View {
  let squadID: String
  @Environment(AppModel.self) private var model
  @State private var goal = ""
  @State private var reported: String?
  @State private var runningMember: SquadMember?
  private var store: SquadsStore { model.squads }
  private var squad: Squad? { store.squad(id: squadID) }
  var body: some View {
    Group {
      if let squad {
        content(squad)
      } else { gone }
    }
    .navigationTitle(squad?.title ?? String(localized: "Squad")).navigationBarTitleDisplayMode(.inline)
    .sheet(item: $runningMember) { member in
      MemberRunSheet(squadID: squadID, member: member)
    }
  }
  private func content(_ squad: Squad) -> some View {
    List {
      if let error = store.errorMessage {
        Section {
          DSBanner(kind: .failure, failure: DSFailure(text: error)).listRowSeparator(.hidden)
            .accessibilityIdentifier("squad-error")
        }
      }
      summarySection(squad)
      runSection(squad)
      membersSection(squad)
      historySection(squad)
    }
    .listStyle(.plain).scrollContentBackground(.hidden).dsCanvas()
    .refreshable { await store.refresh() }
  }
  private func summarySection(_ squad: Squad) -> some View {
    Section {
      VStack(alignment: .leading, spacing: DS.Space.s) {
        if let summary = squad.summary {
          Text(summary).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).dsMultiline()
            .accessibilityIdentifier("squad-summary")
        }
        DSMetaLine {
          DSBadge(
            text: squad.memberCount == 1 ? "1 member" : "\(squad.memberCount) members",
            role: .neutral,
            icon: .group)
          if let lead = squad.leadPreset { DSBadge(text: "lead \(lead)", role: .accent, icon: .user) }
        }
        if let workspace = squad.workspaceID {
          Text("Workspace \(workspace)").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1)
            .truncationMode(.middle)
        }
      }
      .padding(.vertical, DS.Space.xs).accessibilityIdentifier("squad-header")
    } header: { Text("About") }
  }
  private func runSection(_ squad: Squad) -> some View {
    Section {
      TextField("Goal for the Lead (optional)", text: $goal, axis: .vertical)
        .lineLimit(1...4).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).accessibilityIdentifier("squad-goal")
      DSActionButton(title: "Run squad", role: .primary, icon: .play, isLoading: store.runningSquadID == squad.id) {
        Task { await runSquad(squad.id) }
      }
      .disabled(store.hasRunInFlight).listRowSeparator(.hidden).accessibilityIdentifier("squad-run")
      if let run = store.lastRun, run.squadID == squad.id {
        VStack(alignment: .leading, spacing: DS.Space.xs) {
          Text("Started by this screen").font(DS.Typography.l4).foregroundStyle(DSColor.tertiaryLabel)
          SquadRunRow(run: run, openSession: openRunSession)
        }
        .accessibilityIdentifier("squad-last-run")
      }
      if let reported {
        DSBanner(kind: .failure, failure: DSFailure(text: reported)).listRowSeparator(.hidden)
          .accessibilityIdentifier("squad-run-failure")
      }
    } header: {
      Text("Run the squad")
    } footer: {
      Text("The goal becomes the Lead session's context and is not sent as its first message, so an empty field starts the squad with no goal rather than with an empty one.")
    }
  }
  private func runSquad(_ id: String) async {
    reported = nil
    let outcome = await store.runSquad(squadID: id, goal: goal)
    guard let failure = outcome.failure else {
      goal = ""
      return
    }
    reported = failure
  }
  private func membersSection(_ squad: Squad) -> some View {
    Section {
      if squad.members.isEmpty {
        Text("This squad defines no member, so there is nobody to run on their own. A member is a definition in the squad, written in the dsh-agents plugin on the Mac.")
          .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
          .accessibilityIdentifier("squad-no-members")
      } else {
        let lenses = model.agentLensesByMemberName
        ForEach(squad.members) { member in
          SquadMemberCard(
            member: member,
            agent: lenses[member.name],
            hubConnected: model.team.isConnected,
            isRunning: store.runningMemberID == member.id,
            isDisabled: store.hasRunInFlight
          ) { runningMember = member }
        }
      }
    } header: { Text("Members") }
  }
  private func openRunSession(_ id: String) { model.pendingSessionPush = id }
  private func historySection(_ squad: Squad) -> some View {
    let runs = store.runs(for: squad.id)
    return Section {
      if runs.isEmpty {
        Text("No run recorded for this squad. Starting a member or the squad itself adds the host's own run row here.")
          .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).dsMultiline().accessibilityIdentifier("squad-no-runs")
      } else {
        ForEach(runs) { run in
          SquadRunRow(run: run, openSession: openRunSession)
        }
      }
    } header: { Text("Run history") }
  }
  private var gone: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: DS.Space.l) {
        DSEmptyState(
          icon: .minusSquare,
          title: "This squad is gone",
          detail: "It is no longer in the host's squad definitions, so there is nothing left to run here."
        )
        DSActionButton(title: "Read again", role: .primary, icon: .refresh) {
          Task { await store.refresh() }
        }
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.l)
    }
    .dsCanvas().accessibilityIdentifier("squad-gone")
  }
}
private struct SquadMemberCard: View {
  let member: SquadMember
  let agent: AgentLens?
  let hubConnected: Bool
  let isRunning: Bool
  let isDisabled: Bool
  let started: () -> Void
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
        Text(member.title).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(2).dsLeading()
        if let agent { HostState(online: agent.agent.isHostOnline) }
      }
      agentLine
      if hasStatedFields {
        VStack(alignment: .leading, spacing: DS.Space.xxs) {
          if let preset = member.preset { field("Preset", preset) }
          if let permission = member.permission { field("Permission", permission) }
          if let model = member.model { field("Model", model) }
          if let effort = member.reasoningEffort { field("Thinking", effort) }
        }
      } else {
        Text("No preset, permission, model or effort stated: this member runs under the host's own defaults.")
          .font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
      }
      if let brief = member.brief {
        DSDisclosure(
          summary: briefClamp(brief),
          detail: brief,
          title: "Brief",
          identifier: "member-brief-\(member.id)")
      }
      DSActionButton(title: "Run member", role: .secondary, icon: .play, isLoading: isRunning, isTrackWide: true) { started() }
      .disabled(isDisabled).accessibilityIdentifier("squad-run-member-\(member.id)")
    }
    .padding(DS.Space.m).dsLeading().dsContentSurface(DS.Radius.card).accessibilityElement(children: .contain)
    .accessibilityIdentifier("squad-member-\(member.id)")
  }
  @ViewBuilder private var agentLine: some View {
    if let agent {
      if let current = agent.current {
        NavigationLink(value: TeamRoute.issue(current.id)) {
          HStack(spacing: DS.Space.s) {
            AgentWorkLine(lens: agent)
            Spacer(minLength: 0)
            DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).accessibilityHidden(true)
          }
        }
        .buttonStyle(.plain)
      } else { AgentWorkLine(lens: agent) }
    } else {
      Text(hubConnected
        ? "Not bound to the team hub: no host state or running card to show."
        : "Host state and running card need the team hub.")
        .font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
        .accessibilityIdentifier("squad-member-agent-unavailable-\(member.id)")
    }
  }
  private var hasStatedFields: Bool {
    member.preset != nil || member.permission != nil || member.model != nil || member.reasoningEffort != nil
  }
  private func field(_ name: LocalizedStringKey, _ value: String) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: DS.Space.s) {
      Text(name).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
      Text(value).font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
        .truncationMode(.middle).dsLeading()
    }
  }
  private func briefClamp(_ brief: String) -> String {
    let limit = 120
    guard brief.count > limit else { return brief }
    let head = brief.prefix(limit)
    if let space = head.lastIndex(of: " "), head.distance(from: head.startIndex, to: space) > 60 { return head[..<space] + "…" }
    return head + "…"
  }
}
struct SquadRunRow: View {
  let run: SquadRun
  var openSession: ((String) -> Void)?
  var body: some View {
    if let sessionID = run.sessionID, let openSession {
      Button {
        openSession(sessionID)
      } label: { readout(showsWayThrough: true) }
      .buttonStyle(.plain).accessibilityHint(String(localized: "Opens this session's transcript"))
      .accessibilityIdentifier("squad-run-\(run.id)")
    } else {
      readout(showsWayThrough: false)
        .accessibilityIdentifier("squad-run-\(run.id)")
    }
  }
  private func readout(showsWayThrough: Bool) -> some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      DSMetaLine {
        DSBadge(text: NSLocalizedString(run.status.word, comment: ""), role: role, icon: role.symbol)
        Text(run.kind == .squad ? "Squad run" : "Member run").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel)
        if let stamp { Text(stamp).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel) }
        Spacer(minLength: 0)
      }
      if showsWayThrough {
        HStack(spacing: DS.Space.s) {
          sessionLine
          Spacer(minLength: 0)
          DSListAccessory(kind: .disclosure)
        }
      } else {
        sessionLine
          .textSelection(.enabled)
      }
      if let failure = run.failure { Text(failure).font(DS.Typography.l4).foregroundStyle(DSColor.danger).dsMultiline() }
    }
    .padding(.vertical, DS.Space.xxs).contentShape(Rectangle()).accessibilityElement(children: .combine)
    .accessibilityLabel(spoken)
  }
  private var sessionLine: some View {
    Text(run.sessionID ?? "No session named").font(DS.Typography.l3.monospaced()).foregroundStyle(DSColor.tertiaryLabel)
      .lineLimit(1).truncationMode(.middle)
      .accessibilityLabel(
        run.sessionID.map { String(localized: "Session \($0)") } ?? String(localized: "No session named"))
  }
  private var role: DSStatusRole {
    switch run.status {
    case .running: return .running
    case .settled: return .ok
    case .failed: return .danger
    case .other: return .warning
    }
  }
  private var stamp: String? {
    guard run.createdAt > 0 else { return nil }
    return DSRelativeTime.string(Date(timeIntervalSince1970: Double(run.createdAt) / 1000))
  }
  private var spoken: String {
    var parts = [
      run.kind == .squad ? String(localized: "Squad run") : String(localized: "Member run"),
      NSLocalizedString(run.status.word, comment: ""),
    ]
    if let stamp { parts.append(stamp) }
    parts.append(
      run.sessionID.map { String(format: NSLocalizedString("session %@", comment: ""), $0) }
        ?? String(localized: "no session named"))
    if let failure = run.failure { parts.append(failure) }
    return parts.joined(separator: ", ")
  }
}
extension AppModel {
  var agentLensesByMemberName: [String: AgentLens] {
    guard team.isConnected else { return [:] }
    var table: [String: AgentLens] = [:]
    for lens in agentLenses where table[lens.agent.name] == nil { table[lens.agent.name] = lens }
    return table
  }
}
