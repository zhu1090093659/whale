import AuthenticationServices
import RemoteKit
import SwiftUI
struct SignInView: View {
  @Environment(AppModel.self) private var model
  @Environment(\.widthClass) private var widthClass
  @Environment(\.colorScheme) private var colorScheme
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var nonce: AppleNonce?
  @State private var attempt: Attempt?
  @State private var localFailure: String?
  @State private var authenticator = WebAuthenticator()
  @State private var viewportHeight: CGFloat = 0
  @State private var isServerOpen = false
  private struct Attempt: Equatable {
    let identityToken: String
    let nonce: String
  }
  private var account: AccountStore { model.account }
  private var failure: String? { localFailure ?? account.failure }
  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: DS.Space.xl) {
        header
        if let failure {
          DSBanner(kind: .failure, failure: DSFailure(text: failure)).dsBannerTransition(reduceMotion: reduceMotion)
            .accessibilityIdentifier("signin-failure")
        }
        VStack(alignment: .leading, spacing: DS.Space.l) {
          entries
          if account.isBusy {
            HStack(spacing: DS.Space.s) {
              ProgressView().controlSize(.mini)
              Text("Signing in…").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
            }
            .frame(height: DS.Metric.statusSlot + DS.Space.xxs, alignment: .leading).accessibilityElement(children: .combine)
            .accessibilityIdentifier("signin-busy")
          }
          if let attempt, failure != nil, !account.isBusy {
            DSActionButton(
              title: "Try again",
              role: .secondary,
              icon: .refreshDouble,
              isTrackWide: true,
              titleFont: DS.Typography.l1Title,
              trackRadius: DS.Radius.control,
              faceAlignment: .center,
              iconSize: DS.Metric.iconGlyph
            ) {
              Task { await post(attempt) }
            }
            .accessibilityIdentifier("signin-retry")
          }
          if SignInServerRow(accountFailure: account.failure).isOffered { serverRow }
          legal
        }
      }
      .padding(.horizontal, DS.Metric.contentInset).padding(.vertical, DS.Space.xxl)
      .frame(maxWidth: DS.Metric.contentColumn(for: widthClass), alignment: .leading)
      .frame(maxWidth: .infinity, alignment: .center).frame(minHeight: viewportHeight, alignment: .center)
      .animation(DS.Motion.stateChange(reduceMotion: reduceMotion), value: failure)
    }
    .scrollBounceBehavior(.basedOnSize)
    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { viewportHeight = $0 }.dsCanvas().readsWidthClass()
    .task { await account.loadProviders() }
    .sheet(isPresented: $isServerOpen) { ServerSheet() }
  }
  private var header: some View {
    VStack(alignment: .leading, spacing: DS.Space.s) {
      Text("Sign in to Whale").font(DS.Typography.sectionTitle).foregroundStyle(DSColor.onSurface)
        .accessibilityAddTraits(.isHeader).accessibilityIdentifier("signin-title")
      Text("Whale keeps your subscription and your paired hosts on your account, so a new phone picks them up instead of starting over.")
        .font(DS.Typography.l1).foregroundStyle(DSColor.secondaryLabel).dsMultiline().accessibilityIdentifier("signin-why")
    }
  }
  private var entries: some View {
    VStack(spacing: DS.Space.s) {
      if account.signInMethods.apple { appleButton }
      if account.signInMethods.github { githubButton }
    }
  }
  private var appleButton: some View {
    SignInWithAppleButton(.signIn) { request in
      let fresh = AppleNonce.make()
      nonce = fresh
      request.requestedScopes = [.fullName, .email]
      request.nonce = fresh.hashed
    } onCompletion: { result in
      Task { await complete(result) }
    }
    .signInWithAppleButtonStyle(colorScheme == .dark ? .white : .black).frame(maxWidth: .infinity)
    .frame(height: DS.Metric.tapTarget).clipShape(RoundedRectangle(cornerRadius: DS.Radius.control, style: .continuous))
    .accessibilityIdentifier("signin-apple")
  }
  private var githubButton: some View {
    DSActionButton(
      title: "Sign in with GitHub",
      role: .secondary,
      icon: .github,
      isLoading: account.isBusy,
      isTrackWide: true,
      titleFont: DS.Typography.l1Title,
      trackRadius: DS.Radius.control,
      faceAlignment: .center,
      iconSize: DS.Metric.iconGlyph
    ) {
      Task { await startGitHub() }
    }
    .accessibilityIdentifier("signin-github")
  }
  private var serverRow: some View {
    Button {
      isServerOpen = true
    } label: {
      HStack(spacing: DS.Space.s) {
        Text("Server").font(DS.Typography.l2.weight(.semibold)).foregroundStyle(DSColor.accentText)
        Text(model.serviceAddresses.accountService.host() ?? "").font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel)
      }
      .frame(minHeight: DS.Metric.tapTarget, alignment: .leading).contentShape(Rectangle())
    }
    .buttonStyle(.plain).accessibilityIdentifier("signin-server")
  }
  private var legal: some View {
    Text(legalNotice).font(DS.Typography.l3).foregroundStyle(DSColor.tertiaryLabel).tint(DSColor.accentText).dsMultiline()
      .accessibilityIdentifier("signin-legal")
  }
  private var legalNotice: AttributedString {
    var terms = AttributedString(String(localized: "Terms of Service"))
    terms.link = AccountAPI.termsOfServiceURL.absoluteURL
    var privacy = AttributedString(String(localized: "Privacy Policy"))
    privacy.link = AccountAPI.privacyPolicyURL.absoluteURL
    return AttributedString(String(localized: "By continuing, you agree to Whale's ")) + terms
      + AttributedString(String(localized: " and acknowledge the ")) + privacy + AttributedString(String(localized: "."))
  }
  private func complete(_ result: Result<ASAuthorization, any Error>) async {
    switch result {
    case .success(let authorization):
      guard let credential = authorization.credential as? ASAuthorizationAppleIDCredential,
            let data = credential.identityToken,
            let identityToken = String(data: data, encoding: .utf8),
            let nonce else {
        localFailure = String(localized: "Apple didn't return a usable sign-in. Tap Sign in with Apple again.")
        return
      }
      let attempt = Attempt(identityToken: identityToken, nonce: nonce.raw)
      self.attempt = attempt
      await post(attempt)
    case .failure(let error):
      if let apple = error as? ASAuthorizationError, apple.code == .canceled { return }
      localFailure = error.localizedDescription
    }
  }
  private func post(_ attempt: Attempt) async {
    localFailure = nil
    do {
      try await model.signIn(identityToken: attempt.identityToken, nonce: attempt.nonce)
      self.attempt = nil
    } catch {
    }
  }
  private func startGitHub() async {
    localFailure = nil
    let state = GitHubOAuth.makeState()
    guard let url = GitHubOAuth.authorizeURL(state: state) else {
      localFailure = GitHubSignInFailure.notSetUp.errorDescription
      return
    }
    do {
      let callback = try await authenticator.authenticate(url: url)
      let code = try GitHubOAuth.code(from: callback, expectedState: state)
      try await model.signInWithGitHub(code: code, redirectURI: GitHubOAuth.redirectURI)
    } catch {
      let failure = GitHubOAuth.failure(for: error)
      if failure == .cancelled { return }
      model.log.write("ACCOUNT", "github sign-in failed: \(failure.errorDescription ?? "-")")
      localFailure = failure.errorDescription
    }
  }
}
