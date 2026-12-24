import Foundation
import Testing
@testable import RemoteKit
private func tbMember(_ id: String, accountUserID: String? = nil) -> TeamMember {
  TeamMember(id: id, teamID: "team_1", githubUserID: 7, githubUsername: "mei", displayName: "Owner", avatarURL: nil, accountUserID: accountUserID, role: "member", status: "active", createdAt: Date(timeIntervalSince1970: 0), updatedAt: Date(timeIntervalSince1970: 0))
}
private func tbUser(_ id: String = "user_1") -> AccountUser { AccountUser(id: id, email: "mei@example.com", emailIsPrivate: false, displayName: "Mei", createdAt: Date(timeIntervalSince1970: 0)) }
private func appSource(_ path: String) throws -> String {
  try String(contentsOf: URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().appending(path: path), encoding: .utf8)
}
@Suite("team hub binding notice & sign-in entries") struct TeamHubBindingNoticeTests {
  private let sentence = "No member here is bound to your Whale account. Ask an admin to bind it."
  @Test func unboundNoticeRules() {
    #expect(TeamPeopleRow.unboundAccountNotice(members: [tbMember("r", accountUserID: "user_2"), tbMember("m")], account: tbUser()) == sentence)
    #expect(sentence.contains("admin"))
    #expect(TeamPeopleRow.unboundAccountNotice(members: [tbMember("m", accountUserID: "user_1"), tbMember("r")], account: tbUser()) == nil)
    #expect(TeamPeopleRow.unboundAccountNotice(members: [tbMember("r", accountUserID: "user_2")], account: nil) == nil)
    #expect(TeamPeopleRow.unboundAccountNotice(members: [tbMember("r", accountUserID: "user_2")], account: tbUser("")) == nil)
    #expect(TeamPeopleRow.unboundAccountNotice(members: [], account: tbUser()) == nil)
  }
  @Test func screensShareRuleAndKeepSingleAccountSignInPath() throws {
    let settings = try appSource("App/SettingsView.swift"), people = try appSource("App/Team/TeamInboxView.swift")
    #expect((settings.contains("TeamPeopleRow.unboundAccountNotice"), settings.contains("settings-team-binding"), people.contains("TeamPeopleRow.unboundAccountNotice"), people.contains("team-people-binding"), !people.contains("No member here is bound to your Whale account")) == (true, true, true, true, true))
    let panel = try appSource("App/Team/TeamSignInView.swift"), model = try appSource("App/Team/TeamHubModel.swift")
    #expect((panel.contains("Connect with your Whale account"), panel.contains("team-sign-in-account"), !panel.contains("Sign in with GitHub"), !panel.contains("team-sign-in-github"), !panel.contains("GitHubOAuth")) == (true, true, true, true, true))
    #expect((model.contains("func connectWithWhaleAccount"), !model.contains("func signIn(using"), !model.contains("beginSignIn"), !model.contains("finishSignIn"), !model.contains("SignInMethod")) == (true, true, true, true, true))
  }
}
