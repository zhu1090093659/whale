import Iconoir
import RemoteKit
import SwiftUI
struct TeamStatusChip: View {
  let status: String
  let kind: TeamIssueStatus?
  var body: some View { DSBadge(text: NSLocalizedString(status, comment: ""), role: role, icon: icon) }
  private var role: DSStatusRole {
    switch kind {
    case .done: return .ok
    case .failed, .canceled: return .danger
    case .inReview: return .accent
    case .running: return .running
    case .waitingHost: return .warning
    case .todo, .assigned, .none: return .neutral
    }
  }
  private var icon: Iconoir {
    switch kind {
    case .done: return .checkCircle
    case .failed, .canceled: return .warningTriangle
    case .inReview: return .eye
    case .running: return .refresh
    case .waitingHost: return .clock
    case .todo, .assigned, .none: return .taskList
    }
  }
}
struct TeamCommentRow: View {
  let comment: TeamComment
  let author: String?
  @Environment(\.widthClass) private var widthClass
  var body: some View {
    VStack(alignment: .leading, spacing: DS.Space.xs) {
      HStack(spacing: DS.Space.s) {
        Text(author ?? (comment.authorType == "agent" ? String(localized: "An agent") : String(localized: "A member")))
          .font(DS.Typography.l2).foregroundStyle(DSColor.onSurface)
        if comment.authorType == "agent" { DSBadge(text: "Agent", role: .neutral, icon: .cpu) }
        Spacer(minLength: 0)
        Text(DSRelativeTime.string(comment.createdAt)).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
      }
      Text(comment.content).font(DS.Typography.l1).foregroundStyle(DSColor.onSurface).multilineTextAlignment(.leading)
        .dsLeading().textSelection(.enabled)
    }
    .padding(DS.Space.m).frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
    .dsContentSurface(DS.Radius.card).frame(maxWidth: .infinity, alignment: .center).accessibilityElement(children: .combine)
    .accessibilityIdentifier("team-comment-\(comment.id)")
  }
}
enum TeamActivityWords {
  static func sentence(
    for activity: TeamActivity,
    memberName: (String?) -> String?,
    agentName: (String?) -> String? = { _ in nil }
  ) -> String {
    let actor = actorWord(activity, memberName: memberName, agentName: agentName)
    func said(_ key: String) -> String { String(format: NSLocalizedString(key, comment: ""), actor) }
    switch activity.activityType {
    case "issue.assigned": return said("%@ assigned this issue")
    case "issue.waiting_host": return String(localized: "Waiting for the execution host")
    case "issue.claimed": return said("%@ started work")
    case "issue.host_offline": return String(localized: "The execution host went offline")
    case "issue.settled_in_review": return said("%@ submitted this for review")
    case "issue.submitted_for_review": return said("%@ submitted this for review")
    case "issue.approved": return said("%@ approved this")
    case "issue.rework_requested": return said("%@ sent this back with rework instructions")
    case "issue.completed": return said("%@ completed this")
    case "issue.canceled": return said("%@ canceled this")
    case "issue.failed": return String(localized: "Execution failed")
    case "issue.retried": return said("%@ retried the execution")
    case "comment.created": return said("%@ commented")
    case "question.created": return String(localized: "An agent asked a question")
    case "question.answered": return said("%@ answered the question")
    case "question.expired": return String(localized: "A question expired unanswered")
    case "question.withdrawn": return String(localized: "The agent withdrew its question")
    case "comment.mentioned": return said("%@ mentioned a teammate")
    default: return activity.activityType
    }
  }
  private static func actorWord(
    _ activity: TeamActivity,
    memberName: (String?) -> String?,
    agentName: (String?) -> String?
  ) -> String {
    if activity.actorType == "member" { return memberName(activity.actorID) ?? String(localized: "A member") }
    switch activity.actorType {
    case "agent": return agentName(activity.actorID) ?? String(localized: "An agent")
    case "host": return String(localized: "The host")
    default: return String(localized: "The hub")
    }
  }
}
