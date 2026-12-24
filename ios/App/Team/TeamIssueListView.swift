import Iconoir
import RemoteKit
import SwiftUI
struct TeamCreateIssueSheet: View {
  let team: TeamHubModel
  let members: [TeamMember]
  let agents: [TeamHubAgent]
  @Environment(\.dismiss) private var dismiss
  @State private var title = ""
  @State private var details = ""
  @State private var assigneeKind: TeamAssigneeType = .member
  @State private var assigneeMemberID: String?
  @State private var assigneeAgentID: String?
  @State private var reviewerMemberID: String?
  @State private var isSubmitting = false
  private var store: TeamHubStore { team.store }
  var body: some View {
    DSSheetScaffold(title: "New issue") {
      List {
        Section {
          TextField("Title", text: $title)
            .font(DS.Typography.l1).accessibilityIdentifier("team-create-title")
          TextField("Description", text: $details, axis: .vertical)
            .font(DS.Typography.l1).lineLimit(3...8).accessibilityIdentifier("team-create-description")
        } header: { DSListHeader("What") }
        .dsListRows()
        Section {
          Picker("Assignee", selection: $assigneeKind) {
            Text("A member").tag(TeamAssigneeType.member)
            Text("An agent").tag(TeamAssigneeType.agent)
          }
          .pickerStyle(.segmented).accessibilityIdentifier("team-create-assignee-kind")
          if assigneeKind == .member {
            Picker("Member", selection: $assigneeMemberID) {
              Text("Unassigned").tag(String?.none)
              ForEach(members) { member in
                Text(member.label).tag(String?.some(member.id))
              }
            }
            .accessibilityIdentifier("team-create-assignee-member")
          } else if agents.isEmpty {
            DSListRow(icon: .cpu, title: String(localized: "No agents registered"), subtitle: agentEmptyDetail)
              .accessibilityIdentifier("team-create-agents-empty")
          } else {
            Picker("Agent", selection: $assigneeAgentID) {
              Text("Unassigned").tag(String?.none)
              ForEach(agents) { agent in
                Text(agentLine(agent)).tag(String?.some(agent.id))
              }
            }
            .accessibilityIdentifier("team-create-assignee-agent")
          }
        } header: {
          DSListHeader("Who does it")
        } footer: {
          DSListFooter(assigneeKind == .agent
            ? String(localized: "An agent runs on the host it is bound to. One whose host is offline can still be chosen: the issue waits in waiting_host until that machine is back, and it never moves to another host.")
            : String(localized: "A member finishes the work by hand and asks for review when the reviewer is set."))
        }
        .dsListRows()
        Section {
          Picker("Reviewer", selection: $reviewerMemberID) {
            Text("Nobody").tag(String?.none)
            ForEach(members) { member in
              Text(member.label).tag(String?.some(member.id))
            }
          }
          .accessibilityIdentifier("team-create-reviewer")
        } header: {
          DSListHeader("Who reviews it")
        } footer: {
          DSListFooter("§6 and §8 put the question prompts and the review gate on the reviewer. An agent's issue defaults to its creator when this is left empty.")
        }
        .dsListRows()
        if let error = store.errorMessage {
          Section { DSBanner(kind: .failure, failure: DSFailure(text: error)) }
        }
        Section {
          DSActionButton(title: "Create issue", role: .primary, isLoading: isSubmitting, isTrackWide: true) {
            Task { await create() }
          }
          .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isSubmitting)
          .accessibilityIdentifier("team-create-submit")
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden)
    }
  }
  private func agentLine(_ agent: TeamHubAgent) -> String {
    agent.isHostOnline ? agent.name : String(localized: "\(agent.name) (host offline)")
  }
  private var agentEmptyDetail: String {
    store.isLoading
      ? String(localized: "The hub has not answered yet.")
      : String(localized: "An agent appears here when its host registers with the hub. Until then an issue can be assigned to a member.")
  }
  private func create() async {
    isSubmitting = true
    defer { isSubmitting = false }
    let text = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { return }
    let body = details.trimmingCharacters(in: .whitespacesAndNewlines)
    let draft = TeamIssueDraft(
      title: text,
      description: body.isEmpty ? nil : body,
      assigneeType: assigneeKind,
      assigneeID: assigneeKind == .member ? assigneeMemberID : assigneeAgentID,
      reviewerMemberID: reviewerMemberID)
    if await store.createIssue(draft) != nil {
      await store.refreshInbox()
      dismiss()
    }
  }
}
