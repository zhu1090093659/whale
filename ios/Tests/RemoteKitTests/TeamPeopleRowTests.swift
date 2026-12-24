import Foundation
import Testing
@testable import RemoteKit
private func tpMember(_ id: String, handle: String, name: String, mention: String? = nil, avatar: String? = nil, accountUserID: String? = nil, role: String = "member") -> TeamMember {
  TeamMember(id: id, teamID: "team_1", githubUserID: 7, githubUsername: handle, mentionHandle: mention, displayName: name, avatarURL: avatar, accountUserID: accountUserID, role: role, status: "active", createdAt: Date(timeIntervalSince1970: 0), updatedAt: Date(timeIntervalSince1970: 0))
}
private func tpUser(_ name: String?, _ email: String?) -> AccountUser { AccountUser(id: "user_1", email: email, emailIsPrivate: false, displayName: name, createdAt: Date(timeIntervalSince1970: 0)) }
private func tpRow(_ members: [TeamMember], account: AccountUser? = nil, id: String? = nil) -> TeamPeopleRow? {
  let rows = TeamPeopleRow.rows(members: members, account: account)
  return id.map { k in rows.first { $0.id == k } } ?? rows.first
}
private func tpDecoded(_ fragment: String) throws -> TeamMember {
  try TeamHubClient.decoder.decode(TeamMember.self, from: Data(#"{"id":"mem_1","team_id":"team_1","github_user_id":7,"github_username":"mei","display_name":"Owner","avatar_url":null,"role":"member","status":"active","created_at":0,"updated_at":0\#(fragment)}"#.utf8))
}
@Suite("team people rows") struct TeamPeopleRowTests {
  @Test(arguments: [("", nil as String?), ("  \n ", nil), (" ren ", "ren")])
  func handleTrimming(raw: String, expected: String?) {
    #expect(tpRow([tpMember("m", handle: raw, name: "Owner")])?.handle == expected)
    #expect(TeamPeopleRow.signedIn(tpMember("m", handle: raw, name: "Owner"), account: nil)?.handle == expected)
  }
  @Test func accountNamingBindingAndFallbacks() {
    let ming = tpUser("Ming", "ming@example.com")
    let me = tpMember("mem_me", handle: "", name: "Owner", accountUserID: "user_1")
    let ren = tpMember("mem_ren", handle: "ren", name: "Ren", avatar: "https://example.com/ren.png", accountUserID: "user_2", role: "admin")
    let rMe = tpRow([me], account: ming), rOther = tpRow([me, ren], account: ming, id: "mem_ren")
    #expect((rMe?.name, rMe?.isMe) == ("Ming", true))
    #expect((tpRow([me], account: tpUser(nil, "octocat@example.com"))?.name, tpRow([me], account: tpUser("   ", "octocat@example.com"))?.name) == ("octocat", "octocat"))
    #expect((rOther?.name, rOther?.handle, rOther?.isMe, rOther?.role, rOther?.avatarURL) == ("Ren", "ren", false, "admin", "https://example.com/ren.png"))
    #expect(tpRow([tpMember("b", handle: "bare", name: "Bare")])?.avatarURL == nil)
    let noAcc = tpRow([tpMember("mem_me", handle: "mei", name: "Owner")])
    #expect((noAcc?.name, noAcc?.handle, noAcc?.isMe) == ("Owner", "mei", false))
    #expect(tpRow([tpMember("mem_ren", handle: "ren", name: "  ")])?.name == "ren")
    let sMe = TeamPeopleRow.signedIn(me, account: ming), sRen = TeamPeopleRow.signedIn(ren, account: tpUser("Ming", nil))
    #expect((sMe?.name, sMe?.isMe, sRen?.name, sRen?.isMe) == ("Ming", true, "Ren", false))
    #expect((TeamPeopleRow.signedIn(nil, account: ming) == nil, TeamPeopleRow.signedIn(nil, account: nil) == nil) == (true, true))
    #expect((TeamPeopleRow.isAccountBound(members: [me, ren], account: ming), TeamPeopleRow.isAccountBound(members: [ren], account: ming)) == (true, false))
    let unbound = tpMember("mem_owner", handle: "owner", name: "Owner")
    let uRow = tpRow([unbound], account: ming)
    #expect((uRow?.isMe, uRow?.name, uRow?.handle, TeamPeopleRow.isAccountBound(members: [unbound], account: ming)) == (false, "Owner", "owner", false))
  }
  @Test func labelsMentionHandlesAndDecoding() throws {
    let owner = tpMember("mem_owner", handle: "", name: "Owner")
    #expect((TeamPeopleRow.label(of: owner), owner.label, !TeamPeopleRow.label(of: owner).contains("@"), TeamPeopleRow.handle(of: owner)) == ("Owner", "Owner", true, nil))
    let ren = tpMember("mem_ren", handle: "ren", name: "Ren"), nameless = tpMember("mem_bare", handle: "bare", name: "")
    #expect((TeamPeopleRow.label(of: ren), ren.label, TeamPeopleRow.label(of: nameless), nameless.label) == ("Ren (@ren)", "Ren (@ren)", "bare", "bare"))
    let withMention = tpMember("mem_ren", handle: "gh-51515151", name: "Ren", mention: "ren")
    #expect((TeamPeopleRow.handle(of: withMention), TeamPeopleRow.label(of: withMention), tpRow([withMention])?.handle) == ("ren", "Ren (@ren)", "ren"))
    let blankMention = tpMember("mem_old", handle: "old", name: "Old", mention: "  ")
    #expect((ren.mentionHandle == nil, TeamPeopleRow.handle(of: ren), TeamPeopleRow.handle(of: blankMention), TeamPeopleRow.label(of: blankMention), tpRow([blankMention])?.handle) == (true, "ren", "old", "Old (@old)", "old"))
    let bare = tpMember("mem_bare", handle: "", name: "Bare", mention: "")
    #expect((TeamPeopleRow.handle(of: bare), TeamPeopleRow.label(of: bare), tpRow([bare])?.handle, !TeamPeopleRow.label(of: bare).contains("@")) == (nil, "Bare", nil, true))
    #expect((try tpDecoded(#","account_user_id":"user_1""#).accountUserID, try tpDecoded(#","account_user_id":null"#).accountUserID, try tpDecoded("").accountUserID, try tpDecoded(#","account_user_id":"user_1""#).displayName) == ("user_1", nil, nil, "Owner"))
    #expect((try tpDecoded("").mentionHandle, try tpDecoded(#","mention_handle":"mei""#).mentionHandle, try tpDecoded(#","mention_handle":null"#).mentionHandle) == (nil, "mei", nil))
    #expect((TeamMention.mentions(withMention, in: "hey @ren, take a look"), TeamMention.mentions(withMention, in: "hey @renata, take a look"), TeamMention.mentions(withMention, in: "hey @gh-51515151, take a look"), TeamMention.mentions(bare, in: "hey @ there")) == (true, false, true, false))
    let hyph = try tpDecoded(#","mention_handle":"mei-lin""#)
    let draft = "@" + (TeamPeopleRow.handle(of: hyph) ?? "")
    #expect((hyph.mentionHandle, TeamPeopleRow.handle(of: hyph), TeamMention.handles(in: draft), TeamMention.mentions(hyph, in: "over to you, " + draft)) == ("mei-lin", "mei-lin", ["mei-lin"], true))
    let dotted = try tpDecoded(#","mention_handle":"mei.lin""#)
    #expect((dotted.mentionHandle, TeamPeopleRow.handle(of: dotted), TeamPeopleRow.label(of: dotted), !dotted.githubUsername.isEmpty, TeamMention.handles(in: "@mei.lin"), TeamPeopleRow.label(of: tpMember("x", handle: "octo", name: "", mention: "mei.lin"))) == ("mei.lin", nil, "Owner", true, ["mei"], "octo"))
  }
}
