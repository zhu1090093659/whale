import Iconoir
import RemoteKit
import SwiftUI
struct TeamInviteSheet: View {
  let team: TeamHubModel
  @Environment(\.dismiss) private var dismiss
  @State private var email = ""
  @State private var role = "member"
  @State private var isSubmitting = false
  private var store: TeamHubStore { team.store }
  var body: some View {
    DSSheetScaffold(title: "Invite a member") {
      List {
        Section {
          TextField("Email", text: $email)
            .textInputAutocapitalization(.never).keyboardType(.emailAddress).textContentType(.emailAddress)
            .autocorrectionDisabled().font(DS.Typography.l1).accessibilityIdentifier("team-invite-email")
          Picker("Role", selection: $role) {
            Text("Member").tag("member")
            Text("Admin").tag("admin")
          }
          .accessibilityIdentifier("team-invite-role")
        } header: {
          DSListHeader("Who")
        } footer: {
          DSListFooter(
            "The address has to belong to a Whale account already: the hub looks it up before it writes the member, so a person who has never signed in cannot be invited yet.")
        }
        .dsListRows()
        if let error = store.errorMessage {
          Section { DSBanner(kind: .failure, failure: DSFailure(text: error)) }
        }
        Section {
          DSActionButton(title: "Send invite", role: .primary, isLoading: isSubmitting, isTrackWide: true) {
            Task { await send() }
          }
          .disabled(address.isEmpty || isSubmitting).accessibilityIdentifier("team-invite-submit")
        }
      }
      .listStyle(.insetGrouped).scrollContentBackground(.hidden)
    }
  }
  private var address: String { email.trimmingCharacters(in: .whitespacesAndNewlines) }
  private func send() async {
    isSubmitting = true
    defer { isSubmitting = false }
    guard !address.isEmpty else { return }
    if await store.invite(email: address, role: role) != nil { dismiss() }
  }
}
