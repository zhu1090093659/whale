import Iconoir
import RemoteKit
import SwiftUI
struct SquadsTabView: View {
  @Binding var path: NavigationPath
  @Environment(AppModel.self) private var model
  private var team: TeamHubModel { model.team }
  private var otherAgents: [AgentLens] {
    let names = Set(model.squads.squads.flatMap { $0.members.map(\.name) })
    return model.agentLenses.filter { !names.contains($0.agent.name) }
  }
  var body: some View {
    List {
      SquadsSections(path: $path)
      Section {
        if !team.isConnected {
          TeamConnectPrompt(team: team, compact: true)
            .listRowInsets(rowInsets).listRowBackground(Color.clear).listRowSeparator(.hidden)
        } else if otherAgents.isEmpty {
          Text(team.store.agents.isEmpty
            ? String(localized: "No squad has been bound to the team hub yet.")
            : String(localized: "Every squad on the team is listed above."))
            .font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel).listRowInsets(rowInsets)
            .listRowBackground(Color.clear).listRowSeparator(.hidden).accessibilityIdentifier("squads-other-agents-empty")
        } else {
          ForEach(otherAgents) { lens in
            AgentRow(lens: lens, opensCard: lens.current != nil) {
              if let current = lens.current { path.append(TeamRoute.issue(current.id)) }
            }
            .listRowInsets(rowInsets).listRowBackground(Color.clear).listRowSeparator(.hidden)
          }
        }
      } header: { DSListHeader("Other squads") }
      .accessibilityIdentifier("squads-other-agents")
    }
    .listStyle(.plain).environment(\.defaultMinListRowHeight, 0).scrollContentBackground(.hidden)
    .contentMargins(.bottom, DS.Metric.tabBarClearance, for: .scrollContent).dshChrome()
    .dsRootBar("Squads", identifier: "root-title-agents")
    .refreshable { await read() }
    .task { await read() }
    .onChange(of: model.store.link.isLive) { _, live in
      guard live else { return }
      Task { await SquadsSections.read(model) }
    }
    .onChange(of: model.store.paired) { _, paired in
      guard paired else { return }
      Task { await SquadsSections.read(model) }
    }
  }
  private var rowInsets: EdgeInsets {
    EdgeInsets(top: DS.Space.xs, leading: DS.Metric.contentInset, bottom: DS.Space.xs, trailing: DS.Metric.contentInset)
  }
  private func read() async {
    await SquadsSections.read(model)
    await model.loadBoardForJoin()
    guard team.account.isSignedIn else { return }
    await team.store.refreshAgents()
    await team.store.refreshIssues()
  }
}
extension AppModel {
  var agentLenses: [AgentLens] {
    WorkItems.agents(team.store.agents, members: team.store.members, issues: joinableIssues, cards: boardTasks)
  }
}
struct AgentRow: View {
  let lens: AgentLens
  var opensCard = false
  var open: () -> Void = {}
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    if opensCard {
      Button(action: open) { face }
        .buttonStyle(.plain).accessibilityElement(children: .combine).accessibilityIdentifier("agents-row-\(lens.agent.id)")
    } else {
      face
        .accessibilityElement(children: .combine).accessibilityIdentifier("agents-row-\(lens.agent.id)")
    }
  }
  private var face: some View {
      HStack(alignment: .top, spacing: DS.Space.s) {
        VStack(alignment: .leading, spacing: DS.Space.xs) {
          HStack(spacing: DS.Space.s) {
            Text(lens.agent.name).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(1)
            Spacer(minLength: DS.Space.s)
            HostState(online: lens.agent.isHostOnline)
          }
          Text(lens.ownerName.map { String(localized: "Owned by \($0)") } ?? String(localized: "Owner not on this team"))
            .font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          AgentWorkLine(lens: lens)
        }
        .dsLeading()
        if opensCard {
          DSGlyph(.navArrowRight, size: 13).foregroundStyle(DSColor.accent).dsOpticalMark(.l1).accessibilityHidden(true)
        }
      }
      .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
      .frame(minHeight: DS.Metric.rowMinHeight, alignment: .leading).dsContentSurface(DS.Radius.card)
      .frame(maxWidth: .infinity, alignment: .center)
  }
}
struct HostState: View {
  let online: Bool
  var body: some View {
    DSStatusDot(
      role: online ? .ok : .neutral,
      label: online ? String(localized: "Host online") : String(localized: "Host offline"))
      .fixedSize()
  }
}
struct AgentWorkLine: View {
  let lens: AgentLens
  var body: some View {
    if let current = lens.current {
      HStack(spacing: DS.Space.s) {
        DSBadge(text: lens.runsOnThisHost ? "Running here" : "Running", role: .running, icon: .play).fixedSize()
        Text(current.reference + " " + current.title).font(DS.Typography.l2).foregroundStyle(DSColor.onSurface).lineLimit(1)
      }
      .accessibilityIdentifier("agents-current-\(current.id)")
    } else if lens.waiting > 0 {
      DSBadge(
        text: lens.waiting == 1
          ? String(localized: "1 card waiting for its host")
          : String(format: NSLocalizedString("%lld cards waiting for its host", comment: ""), lens.waiting),
        role: .warning, icon: .clock)
        .fixedSize()
    } else { Text("Idle").font(DS.Typography.l2).foregroundStyle(DSColor.tertiaryLabel) }
  }
}
