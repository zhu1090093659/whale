import AuthenticationServices
import Iconoir
import RemoteKit
import SwiftUI
import UIKit
struct AccountSection: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var isAccountOpen = false
  private var account: AccountStore { model.account }
  private var user: AccountUser? { account.user }
  var body: some View {
    Section {
      accountHead
      if isAccountOpen, let problem = pairingProblem { vaultDetail(problem) }
    }
    .dsSettingsRows()
  }
  @ViewBuilder private var accountHead: some View {
    if pairingProblem != nil {
      Button {
        withAnimation(DS.Motion.stateChange(reduceMotion: reduceMotion)) { isAccountOpen.toggle() }
      } label: { headContent(chevron: true) }
      .buttonStyle(.plain).accessibilityIdentifier("settings-account-fold")
      .accessibilityValue(isAccountOpen ? String(localized: "expanded") : String(localized: "collapsed"))
      .alignmentGuide(.listRowSeparatorLeading) { _ in 0 }
    } else {
      headContent(chevron: false)
        .alignmentGuide(.listRowSeparatorLeading) { _ in 0 }
    }
  }
  private func headContent(chevron: Bool) -> some View {
    HStack(spacing: DS.Space.m) {
      avatar
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(primaryName).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface).lineLimit(1).truncationMode(.middle)
          .accessibilityIdentifier("settings-account-name")
        if let email = secondaryEmail {
          Text(email).font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel).lineLimit(1).truncationMode(.middle)
            .accessibilityIdentifier("settings-account-email")
        }
        if let problem = pairingProblem {
          Text(problem.headline).font(DS.Typography.supporting).foregroundStyle(DSColor.warning).lineLimit(2)
            .accessibilityIdentifier("settings-account-pairing-line")
        }
        HStack(spacing: DS.Space.s) {
          tierSlot
          if user?.emailIsPrivate == true {
            DSBadge(text: "Private Relay", role: .neutral, icon: .shieldCheck).fixedSize()
              .accessibilityIdentifier("settings-account-private-relay")
          }
        }
        .padding(.top, DS.Space.xxs)
      }
      Spacer(minLength: 0)
      if chevron { DSFoldChevron(isOpen: isAccountOpen, tone: .tertiaryLabel) }
    }
    .padding(.vertical, DS.Space.xs).contentShape(Rectangle())
  }
  private var avatar: some View {
    Text(initial).font(DS.Typography.l1Title).foregroundStyle(DSColor.accentText)
      .frame(width: DS.Metric.avatar, height: DS.Metric.avatar).background(DSColor.accentField, in: Circle())
      .accessibilityHidden(true)
  }
  private var initial: String {
    primaryName.first.map { String($0).uppercased() } ?? "?"
  }
  private var primaryName: String {
    if let name = user?.displayName, !name.isEmpty { return name }
    if let email = user?.email, !email.isEmpty { return email }
    return String(localized: "Signed in")
  }
  private var secondaryEmail: String? {
    guard let name = user?.displayName, !name.isEmpty,
      let email = user?.email, !email.isEmpty else { return nil }
    return email
  }
  @ViewBuilder private var tierSlot: some View {
    Group {
      if let entitlement = account.entitlement {
        DSBadge(text: entitlement.tier.title, role: entitlement.tier == .free ? .neutral : .accent)
        .accessibilityIdentifier("settings-account-tier")
      } else { ProgressView().controlSize(.mini).accessibilityIdentifier("settings-account-tier-pending") }
    }
    .frame(minHeight: DS.Metric.statusSlot + DS.Space.xxs)
  }
  private enum PairingProblem {
    case needsPairing(String)
    case failed(String)
    var headline: String {
      switch self {
      case .needsPairing: return String(localized: "Pairing is on another phone")
      case .failed: return String(localized: "Pairing didn't load")
      }
    }
    var reason: String {
      switch self {
      case .needsPairing(let reason), .failed(let reason): return reason
      }
    }
    var actionTitle: LocalizedStringKey {
      switch self {
      case .needsPairing: return "Pair here"
      case .failed: return "Try again"
      }
    }
    var actionIdentifier: String {
      switch self {
      case .needsPairing: return "settings-account-vault-pair"
      case .failed: return "settings-account-vault-retry"
      }
    }
  }
  private var pairingProblem: PairingProblem? {
    switch model.vaultBridge.state {
    case .idle, .restored: return nil
    case .needsPairing(let reason): return .needsPairing(reason)
    case .failed(let reason): return .failed(reason)
    }
  }
  private func vaultDetail(_ problem: PairingProblem) -> some View {
    HStack(spacing: DS.Space.m) {
      DSListIcon(icon: .warningTriangle, tone: .warning)
      Text(problem.reason).font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel).dsMultiline()
        .accessibilityIdentifier("settings-account-vault-reason")
      Spacer(minLength: DS.Space.s)
      Button(problem.actionTitle) { act(on: problem) }
      .buttonStyle(.borderless).font(DS.Typography.l1).foregroundStyle(DSColor.accent).lineLimit(1)
      .fixedSize(horizontal: true, vertical: false).accessibilityIdentifier(problem.actionIdentifier)
    }
    .accessibilityElement(children: .contain).accessibilityIdentifier("settings-account-vault")
  }
  private func act(on problem: PairingProblem) {
    switch problem {
    case .needsPairing: model.connectionSheetRequest = true
    case .failed: model.retryVault()
    }
  }
}
struct LinkedAccountsSection: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.colorScheme) private var colorScheme
  @State private var isOpen = false
  @State private var identityFailure: String?
  @State private var authenticator = WebAuthenticator()
  @State private var appleNonce: AppleNonce?
  @State private var isLinkingGitHub = false
  private var account: AccountStore { model.account }
  var body: some View {
    Section {
      DSListFold(icon: .link, title: "Linked accounts", runtimeSubtitle: linkedSummary, isOpen: $isOpen)
      .accessibilityIdentifier("settings-linked-accounts")
      if isOpen {
        linkedIdentityRows
        if let identityFailure {
          DSBanner(kind: .failure, failure: DSFailure(text: identityFailure)).listRowBackground(Color.clear)
            .listRowSeparator(.hidden).accessibilityIdentifier("settings-identity-failure")
        }
      }
    }
    .dsSettingsRows()
    .task { await account.loadProviders() }
  }
  private var linkedSummary: String {
    let names = rows.rows.compactMap { row -> String? in
      guard case .linked(let identity) = row else { return nil }
      return identity.provider.title
    }
    guard !names.isEmpty else { return String(localized: "No linked accounts yet") }
    return names.joined(separator: "、")
  }
  @ViewBuilder private var linkedIdentityRows: some View {
    ForEach(rows.rows, id: \.self) { row in
      switch row {
      case .linked(let identity): linkedRow(identity)
      case .add(.github): githubLinkRow
      case .add(.apple): appleLinkRow
      }
    }
  }
  private var rows: LinkedIdentityRows {
    LinkedIdentityRows(identities: account.identities, canAddGitHub: account.signInMethods.github)
  }
  private func linkedRow(_ identity: AccountIdentity) -> some View {
    DSListRow(icon: identity.provider.icon, title: identity.provider.title, subtitle: Self.linkedLine(identity.createdAt)) {
      Button("Unlink") {
        Task { await unlink(identity.provider) }
      }
      .buttonStyle(.borderless).font(DS.Typography.l1).foregroundStyle(DSColor.danger).padding(.vertical, DS.Space.s)
      .contentShape(Rectangle()).disabled(account.isBusy)
      .accessibilityIdentifier("settings-identity-unlink-\(identity.provider.rawValue)")
    }
    .accessibilityIdentifier("settings-identity-\(identity.provider.rawValue)")
  }
  private var githubLinkRow: some View {
    Button {
      Task { await linkGitHub() }
    } label: {
      DSListRow(icon: .github, title: "Link GitHub", subtitle: "Another way into this account.") {
        if isLinkingGitHub { ProgressView().controlSize(.mini) }
      }
    }
    .disabled(account.isBusy || isLinkingGitHub).accessibilityIdentifier("settings-identity-link-github")
  }
  private var appleLinkRow: some View {
    SignInWithAppleButton(.continue) { request in
      let fresh = AppleNonce.make()
      appleNonce = fresh
      request.nonce = fresh.hashed
    } onCompletion: { result in
      Task { await completeAppleLink(result) }
    }
    .signInWithAppleButtonStyle(colorScheme == .dark ? .white : .black)
    .frame(maxWidth: .infinity, minHeight: DS.Metric.tapTarget).disabled(account.isBusy)
    .accessibilityIdentifier("settings-identity-link-apple")
  }
  private static func linkedLine(_ date: Date) -> String {
    String(format: NSLocalizedString("Linked %@", comment: ""), DSRelativeTime.string(date))
  }
  private func linkGitHub() async {
    identityFailure = nil
    isLinkingGitHub = true
    defer { isLinkingGitHub = false }
    let state = GitHubOAuth.makeState()
    guard let url = GitHubOAuth.authorizeURL(state: state) else {
      identityFailure = GitHubSignInFailure.notSetUp.errorDescription
      return
    }
    do {
      let callback = try await authenticator.authenticate(url: url)
      let code = try GitHubOAuth.code(from: callback, expectedState: state)
      try await model.linkGitHub(code: code, redirectURI: GitHubOAuth.redirectURI)
    } catch {
      let failure = GitHubOAuth.failure(for: error)
      if failure == .cancelled { return }
      model.log.write("ACCOUNT", "github link failed: \(failure.errorDescription ?? "-")")
      report(identityFailure: failure.errorDescription)
    }
  }
  private func completeAppleLink(_ result: Result<ASAuthorization, any Error>) async {
    switch result {
    case .success(let authorization):
      guard let credential = authorization.credential as? ASAuthorizationAppleIDCredential,
            let data = credential.identityToken,
            let identityToken = String(data: data, encoding: .utf8),
            let nonce = appleNonce else {
        report(identityFailure: String(localized: "Apple didn't return a usable sign-in. Tap again."))
        return
      }
      identityFailure = nil
      do {
        try await model.linkApple(identityToken: identityToken, nonce: nonce.raw)
      } catch {
        model.log.write("ACCOUNT", "apple link failed: \(error.localizedDescription)")
        report(failureOf: error)
      }
    case .failure(let error):
      if let apple = error as? ASAuthorizationError, apple.code == .canceled { return }
      report(identityFailure: error.localizedDescription)
    }
  }
  private func unlink(_ provider: AccountIdentity.Provider) async {
    identityFailure = nil
    do {
      try await model.unlinkIdentity(provider)
    } catch {
      model.log.write("ACCOUNT", "unlinking \(provider.rawValue) failed: \(error.localizedDescription)")
      report(failureOf: error)
    }
  }
  private func report(identityFailure sentence: String?) {
    identityFailure = sentence
    account.clearFailure()
  }
  private func report(failureOf error: any Error) {
    report(identityFailure: (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription)
  }
}
extension AccountIdentity.Provider {
  var icon: Iconoir {
    switch self {
    case .apple: return .apple
    case .github: return .github
    }
  }
}
struct AccountLegalLinks: View {
  var body: some View {
    link("Privacy policy", icon: .privacyPolicy, identifier: "settings-account-privacy", AccountAPI.privacyPolicyURL)
    link("Terms of service", icon: .page, identifier: "settings-account-terms", AccountAPI.termsOfServiceURL)
  }
  private func link(_ title: LocalizedStringKey, icon: Iconoir, identifier: String, _ url: URL) -> some View {
    Link(destination: url) {
      DSListRow(icon: icon, title: title) { DSListAccessory(kind: .external) }
    }
    .accessibilityIdentifier(identifier)
  }
}
struct AccountExitSection: View {
  @Environment(AppModel.self) private var model
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var confirmingDelete = false
  @State private var isOpen = false
  private var account: AccountStore { model.account }
  var body: some View {
    Section {
      DSListFold(icon: .logOut, title: "Sign-in status", runtimeSubtitle: accountLine, isOpen: $isOpen)
      .accessibilityIdentifier("settings-signin-status")
      if isOpen {
        Button {
          account.clearFailure()
          Task { await model.signOut() }
        } label: {
          DSListRow(icon: .logOut, title: "Sign out") { busySlot }
        }
        .disabled(account.isBusy).accessibilityIdentifier("settings-account-signout")
        Button(role: .destructive) {
          account.clearFailure()
          confirmingDelete = true
        } label: {
          DSListRow(icon: .trash, title: "Delete account", tone: .destructive) { busySlot }
        }
        .disabled(account.isBusy).accessibilityIdentifier("settings-account-delete")
        DSListFooter(
          "This deletes your account, its sessions and its saved pairing vault from the server. It cannot be undone. An App Store subscription is cancelled in your Apple ID settings, not here."
        )
        .padding(.leading, DS.Metric.listIconColumn + DS.Space.m).listRowSeparator(.hidden)
        if let failure = account.failure {
          DSBanner(kind: .failure, failure: DSFailure(text: failure)).listRowBackground(Color.clear).listRowSeparator(.hidden)
            .accessibilityIdentifier("settings-account-failure")
        }
      }
    }
    .dsSettingsRows()
    .alert("Delete this account?", isPresented: $confirmingDelete) {
      Button("Delete account", role: .destructive) {
        Task { await deleteAccount() }
      }
      Button("Cancel", role: .cancel) {}
    } message: {
      Text("This deletes your account, its sessions and its saved pairing vault from the server. It cannot be undone. An App Store subscription is cancelled in your Apple ID settings, not here.")
    }
  }
  private var accountLine: String {
    if let email = account.user?.email, !email.isEmpty { return email }
    return String(localized: "Not signed in")
  }
  @ViewBuilder private var busySlot: some View {
    if account.isBusy { ProgressView().controlSize(.small) }
  }
  private func deleteAccount() async {
    do {
      try await model.deleteAccount()
    } catch {
    }
  }
}
