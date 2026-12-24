import Iconoir
import RemoteKit
import SwiftUI
struct TeamSignInView: View {
  let team: TeamHubModel
  @Environment(\.widthClass) private var widthClass
  @Environment(AppModel.self) private var model
  var body: some View {
    @Bindable var team = team
    List {
      if team.account.isSignedIn {
        signedIn
      } else {
        Section {
          TextField("https://hub.example.com", text: $team.hubDraft)
            .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL).submitLabel(.go)
            .accessibilityIdentifier("team-hub-address")
            .onSubmit { _ = team.applyHubDraft() }
        } header: { DSListHeader("Hub address") }
        .dsListRows()
        if let error = team.hubError {
          Section {
            DSBanner(kind: .failure, failure: DSFailure(text: error)).accessibilityIdentifier("team-hub-address-error")
          }
          .listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(EdgeInsets())
        }
        Section {
          DSActionButton(
            title: "Connect with your Whale account",
            role: .primary,
            icon: .userCircle,
            isLoading: team.isSigningIn,
            isTrackWide: true
          ) {
            Task { await team.connectWithWhaleAccount() }
          }
          .accessibilityIdentifier("team-sign-in-account")
        } footer: { DSListFooter("Your Whale account proves who you are; the hub opens a session for the member bound to it.") }
        .listRowBackground(Color.clear).listRowSeparator(.hidden)
        if case .failed(let reason) = team.signInPhase {
          Section {
            DSBanner(kind: .failure, failure: DSFailure(title: String(localized: "Sign-in did not finish"), detail: reason))
              .accessibilityIdentifier("team-sign-in-failure")
          }
          .listRowBackground(Color.clear).listRowSeparator(.hidden).listRowInsets(EdgeInsets())
        }
      }
    }
    .listStyle(.insetGrouped).listSectionSpacing(.custom(DS.Space.xl)).scrollContentBackground(.hidden).tint(DSColor.accent)
    .frame(maxWidth: DS.Metric.contentColumn(for: widthClass)).frame(maxWidth: .infinity)
    .accessibilityIdentifier("team-sign-in")
  }
  @ViewBuilder private var signedIn: some View {
    Section {
      signedInPerson
      DSListRow(icon: .server, title: "Hub") {
        Text(team.hubURL.host() ?? "-").font(DS.Typography.l2).foregroundStyle(DSColor.secondaryLabel).lineLimit(1)
          .truncationMode(.middle)
      }
      .accessibilityElement(children: .combine)
    }
    .dsListRows()
    Section {
      DSActionButton(title: "Sign out", role: .destructive, isTrackWide: true) {
        Task { await team.signOut() }
      }
      .accessibilityIdentifier("team-sign-out")
    }
    .listRowBackground(Color.clear).listRowSeparator(.hidden)
  }
  private var signedInRow: TeamPeopleRow? { TeamPeopleRow.signedIn(team.account.member, account: model.account.user) }
  private var signedInPerson: some View {
    HStack(spacing: DS.Space.m) {
      TeamAvatar(name: signedInRow?.name ?? "?", url: signedInRow?.avatarURL, size: DS.Metric.avatar)
      VStack(alignment: .leading, spacing: DS.Space.xxs) {
        Text(signedInRow?.name ?? String(localized: "Signed in")).font(DS.Typography.l1Title).foregroundStyle(DSColor.onSurface)
        if let handle = signedInRow?.handle {
          Text("@" + handle).font(DS.Typography.supporting).foregroundStyle(DSColor.tertiaryLabel)
        }
      }
      Spacer(minLength: 0)
    }
    .padding(.vertical, DS.Space.xs).accessibilityElement(children: .combine).accessibilityIdentifier("team-signed-in")
  }
}
struct TeamConnectPrompt: View {
  let team: TeamHubModel
  var compact = false
  @State private var presenting = false
  var body: some View {
    Group {
      if compact {
        Button { presenting = true } label: {
          DSListRow(
            icon: .group,
            title: "Connect your team hub",
            subtitle: "See each team agent, its host and the card it is running."
          ) { DSListAccessory(kind: .disclosure) }
          .padding(DS.Space.m).dsContentSurface(DS.Radius.card)
        }
        .buttonStyle(.plain).accessibilityIdentifier("team-connect-row")
      } else {
        DSEmptyState(
          icon: .group,
          title: "Connect your team",
          detail: "Team cards, reviews and agent questions show up beside your own tasks."
        ) {
          DSActionButton(title: "Connect team hub", role: .primary) { presenting = true }
            .padding(.top, DS.Space.s).accessibilityIdentifier("team-connect")
        }
        .accessibilityIdentifier("team-connect-prompt")
      }
    }
    .sheet(isPresented: $presenting) {
      DSSheetScaffold(title: "Team hub") { TeamSignInView(team: team) }
        .presentationDetents([.medium, .large])
    }
    .onChange(of: team.account.isSignedIn) { _, signedIn in
      if signedIn { presenting = false }
    }
    .onAppear {
      #if DEBUG
        if team.debugOpensConnect && !team.isConnected { presenting = true }
      #endif
    }
  }
}
