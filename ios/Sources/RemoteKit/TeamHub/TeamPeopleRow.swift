import Foundation

public struct TeamPeopleRow: Identifiable, Sendable, Equatable {
  public let id: String
  public let name: String
  public let handle: String?
  public let avatarURL: String?
  public let role: String
  public let isMe: Bool
  public init(
    id: String,
    name: String,
    handle: String?,
    avatarURL: String?,
    role: String,
    isMe: Bool
  ) {
    self.id = id; self.name = name; self.handle = handle; self.avatarURL = avatarURL; self.role = role
    self.isMe = isMe
  }
  public static func rows(
    members: [TeamMember],
    account: AccountUser?
  ) -> [TeamPeopleRow] {
    members.map { member in
      TeamPeopleRow(member: member, isMe: isMe(member, account: account), account: account)
    }
  }
  public static func signedIn(
    _ member: TeamMember?,
    account: AccountUser?
  ) -> TeamPeopleRow? {
    guard let member else { return nil }
    return TeamPeopleRow(member: member, isMe: isMe(member, account: account), account: account)
  }
  public static func isMe(_ member: TeamMember, account: AccountUser?) -> Bool {
    guard let accountID = account?.id, !accountID.isEmpty else { return false }
    return member.accountUserID == accountID
  }
  public static func isAccountBound(
    members: [TeamMember],
    account: AccountUser?
  ) -> Bool {
    guard account?.id.isEmpty == false else { return false }
    return members.contains { isMe($0, account: account) }
  }
  public static func unboundAccountNotice(
    members: [TeamMember],
    account: AccountUser?
  ) -> String? {
    guard account?.id.isEmpty == false, !members.isEmpty else { return nil }
    guard !isAccountBound(members: members, account: account) else { return nil }
    return "No member here is bound to your Whale account. Ask an admin to bind it."
  }
  public static func label(of member: TeamMember) -> String {
    let name = name(of: member, isMe: false, account: nil)
    guard let handle = handle(of: member), name != handle else { return name }
    return name + " (@\(handle))"
  }
  init(member: TeamMember, isMe: Bool, account: AccountUser?) {
    self.init(
      id: member.id,
      name: Self.name(of: member, isMe: isMe, account: account),
      handle: Self.handle(of: member),
      avatarURL: member.avatarURL,
      role: member.role,
      isMe: isMe)
  }
  public static func handle(of member: TeamMember) -> String? {
    if let mention = trimmed(member.mentionHandle) { return isMentionable(mention) ? mention : nil }
    return trimmed(member.githubUsername)
  }
  private static func isMentionable(_ handle: String) -> Bool {
    TeamMention.handles(in: "@" + handle) == [handle.lowercased()]
  }
  private static func trimmed(_ handle: String?) -> String? {
    guard let handle else { return nil }
    let trimmed = handle.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? nil : trimmed
  }
  static func name(of member: TeamMember, isMe: Bool, account: AccountUser?) -> String {
    if isMe, let accountName = accountName(account) { return accountName }
    if !member.displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return member.displayName }
    return handle(of: member) ?? trimmed(member.githubUsername) ?? member.displayName
  }
  static func accountName(_ account: AccountUser?) -> String? {
    guard let account else { return nil }
    if let name = account.displayName {
      let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
      if !trimmed.isEmpty { return trimmed }
    }
    if let email = account.email, let local = email.split(separator: "@", maxSplits: 1).first {
      let trimmed = local.trimmingCharacters(in: .whitespacesAndNewlines)
      if !trimmed.isEmpty { return trimmed }
    }
    return nil
  }
}
