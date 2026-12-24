import Foundation
import Observation
import RemoteKit
@Observable
@MainActor
final class TeamHubModel {
  static let teamIDKey = "WhaleTeamID"
  private(set) var hubURL: URL
  var hubDraft: String
  private let addresses: ServiceAddressStore
  private let whaleAccount: AccountStore
  private let accountSignIn = TeamHubAccountSignIn()
  private(set) var teamID: String?
  private(set) var hubError: String?
  enum SignInPhase: Equatable {
    case idle
    case working
    case failed(String)
  }
  private(set) var signInPhase: SignInPhase = .idle
  var isSigningIn: Bool { signInPhase == .working }
  var isConnected: Bool { account.isSignedIn }
  private(set) var account: TeamHubAccount
  private(set) var store: TeamHubStore
  private(set) var pushState = "Off"
  var notice: String?
  var pendingPush: TeamPushTarget?
  #if DEBUG
  let debugOpensConnect = UserDefaults.standard.bool(forKey: "WhaleTeamConnect")
  #endif
  private var channelSeq = 0
  private var channelGeneration: UInt64 = 0
  private var channelTask: Task<Void, Never>?
  private var pingTask: Task<Void, Never>?
  private var refreshTask: Task<Void, Never>?
  private var pendingHint: TeamHubRefreshHint = .nothing
  private var latestDeviceToken: String?
  private var registeredPushToken: String?
  private var currentChannel: TeamHubChannel?
  private let log: EventLog?
  init(addresses: ServiceAddressStore, whaleAccount: AccountStore, log: EventLog?) {
    self.log = log
    self.addresses = addresses
    self.whaleAccount = whaleAccount
    let url = addresses.teamHub
    let team = UserDefaults.standard.string(forKey: Self.teamIDKey)
    self.hubURL = url
    self.hubDraft = url.absoluteString
    self.teamID = team
    let account = TeamHubAccount(baseURL: url, log: log)
    self.account = account
    self.store = TeamHubStore(account: account, log: log)
    store.setTeam(team)
  }
  func start() async {
    account.restoreFromVault()
    guard account.isSignedIn else {
      log?.write("TEAM", "no stored team session")
      return
    }
    await adoptIdentity()
    await refreshEverything()
    connect()
  }
  @discardableResult
  func applyHubDraft() -> Bool {
    do {
      let origin = try ServiceOrigin(hubDraft)
      try addresses.setTeamHub(origin)
      hubError = nil
      setHub(origin.url)
      return true
    } catch {
      hubError = (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription
      return false
    }
  }
  func adoptHub(_ url: URL) { setHub(url) }
  /// Switch hub origin, signing out ONLY the captured previous account (CE-15 / APP-01).
  private func setHub(_ url: URL) {
    guard url != hubURL else { return }
    let oldAccount = self.account
    let sessionWasOpen = oldAccount.isSignedIn
    disconnect()
    hubURL = url
    hubDraft = url.absoluteString
    rebuild(baseURL: url)
    if sessionWasOpen { Task { await oldAccount.signOut() } }
    log?.write("TEAM", "hub address set to \(url.absoluteString)")
  }
  private func rebuild(baseURL: URL) {
    let account = TeamHubAccount(baseURL: baseURL, log: log)
    self.account = account
    self.store = TeamHubStore(account: account, log: log)
    store.setTeam(teamID)
    registeredPushToken = nil
    channelSeq = 0
  }
  func connectWithWhaleAccount() async {
    guard signInPhase != .working else { return }
    guard applyHubDraft() else {
      signInPhase = .idle
      return
    }
    signInPhase = .working
    do {
      let grant = try await accountSignIn.signIn(accountSessionToken: whaleAccount.sessionToken, addresses: addresses.addresses)
      await account.completeAccountSignIn(grant)
      await afterSignIn()
      signInPhase = account.isSignedIn
        ? .idle
        : .failed(notice ?? String(localized: "The hub did not open a session. Try again."))
      if account.isSignedIn { notice = nil }
    } catch {
      signInPhase = .failed(Self.sentence(for: error))
      log?.write("TEAM", "account sign-in failed: \(Self.rawDescription(error))")
    }
  }
  func signOut() async {
    disconnect()
    await deletePushToken()
    await account.signOut()
    store.setTeam(teamID)
    pushState = "Off"
  }
  private func afterSignIn() async {
    await adoptIdentity()
    await refreshEverything()
    connect()
    await registerPushIfPossible()
  }
  private func adoptIdentity() async {
    do {
      try await account.refreshIdentity()
      log?.write("TEAM", "identity: \(account.member?.githubUsername ?? "-"), \(account.teams.count) team(s)")
    } catch {
      log?.write("TEAM", "identity read failed: \(Self.rawDescription(error))")
    }
    if (teamID ?? "").isEmpty, let first = account.teams.first?.teamID {
      teamID = first
      UserDefaults.standard.set(first, forKey: Self.teamIDKey)
      store.setTeam(first)
      log?.write("TEAM", "team adopted from the identity: \(first)")
    }
  }
  func refreshEverything() async {
    await store.refreshMembers()
    await store.refreshAgents()
    await store.refreshInbox()
    await store.refreshIssues()
  }
  private func scheduleRefresh(_ hint: TeamHubRefreshHint) {
    guard hint != .nothing else { return }
    pendingHint = TeamHubRefreshHint.combined(pendingHint, hint)
    guard refreshTask == nil else { return }
    refreshTask = Task { @MainActor in
      try? await Task.sleep(for: .milliseconds(250))
      let hint = pendingHint
      pendingHint = .nothing
      refreshTask = nil
      await apply(hint)
    }
  }
  private func apply(_ hint: TeamHubRefreshHint) async {
    switch hint {
    case .nothing: return
    case .inbox: await store.refreshInbox()
    case .issue(let id): await store.loadIssue(id: id)
    }
  }
  private func connect() {
    guard teamID != nil, account.tokens?.accessToken != nil else { return }
    channelGeneration &+= 1
    let generation = channelGeneration
    channelTask?.cancel()
    pingTask?.cancel()
    let client = account.anonymousClient()
    channelTask = Task { @MainActor in
      var attempt = 0
      while !Task.isCancelled, self.channelGeneration == generation {
        guard let live = account.tokens?.accessToken, let team = teamID else { return }
        let channel = TeamHubChannel(client: client, teamID: team, token: live, sinceSeq: channelSeq, log: log)
        currentChannel = channel
        var heardFromHub = false
        do {
          try await channel.connect()
          while !Task.isCancelled, self.channelGeneration == generation {
            let update = try await channel.receive()
            guard !Task.isCancelled, self.channelGeneration == generation else { break }
            if !heardFromHub {
              heardFromHub = true
              attempt = 0
              log?.write("TEAM", "channel open from seq \(channelSeq)")
            }
            channelSeq = await channel.sinceSeq
            let hint = store.apply(update)
            scheduleRefresh(hint)
          }
          await channel.close()
          if self.channelGeneration == generation, self.currentChannel === channel { self.currentChannel = nil }
        } catch {
          await channel.close()
          if !Task.isCancelled, self.channelGeneration == generation, self.currentChannel === channel {
            self.currentChannel = nil
          }
          guard !Task.isCancelled, self.channelGeneration == generation else { return }
          attempt += 1
          let delay = Self.reconnectDelay(afterAttempt: attempt)
          log?.write("TEAM", "channel dropped (\(error.localizedDescription)); "
            + "reconnect \(attempt) in \(Int(delay))s")
          try? await Task.sleep(for: .seconds(delay))
        }
      }
    }
    pingTask = Task { @MainActor in
      while !Task.isCancelled, self.channelGeneration == generation {
        try? await Task.sleep(for: .seconds(25))
        guard !Task.isCancelled, self.channelGeneration == generation, let currentChannel else { continue }
        try? await currentChannel.ping()
      }
    }
  }
  private func disconnect() {
    channelGeneration &+= 1
    channelTask?.cancel()
    channelTask = nil
    pingTask?.cancel()
    pingTask = nil
    refreshTask?.cancel()
    refreshTask = nil
    pendingHint = .nothing
    let channel = currentChannel
    currentChannel = nil
    channelSeq = 0
    Task { await channel?.close() }
  }
  static func reconnectDelay(afterAttempt attempt: Int) -> Double { min(pow(2, Double(max(attempt, 1) - 1)), 30) }
  func registerPushToken(_ hex: String) async {
    latestDeviceToken = hex
    await registerPushIfPossible()
  }
  private func registerPushIfPossible() async {
    guard account.isSignedIn, teamID != nil else { return }
    guard let token = latestDeviceToken, token != registeredPushToken else { return }
    let registration = TeamPushRegistration(
      deviceToken: token,
      bundleID: Bundle.main.bundleIdentifier ?? "dev.dsh.Whale",
      environment: Self.pushEnvironment)
    do {
      try await account.reauthorized { client in
        try await client.registerPushToken(registration)
      }
      registeredPushToken = token
      pushState = "On"
      log?.write("TEAM", "device token registered with the hub (\(registration.environment))")
    } catch {
      pushState = "Not registered"
      log?.write("TEAM", "device token registration failed: \(Self.rawDescription(error))")
    }
  }
  private func deletePushToken() async {
    guard let token = registeredPushToken else { return }
    registeredPushToken = nil
    do {
      try await account.reauthorized { client in
        try await client.deletePushToken(token)
      }
      log?.write("TEAM", "device token removed from the hub")
    } catch {
      log?.write("TEAM", "device token removal failed: \(Self.rawDescription(error))")
    }
  }
  private static var pushEnvironment: String {
    #if DEBUG
      return "sandbox"
    #else
      return "production"
    #endif
  }
  func handlePush(_ target: TeamPushTarget) {
    pendingPush = target
    log?.write("TEAM", "push opened \(target.event.rawValue) on \(target.issueID)")
  }
  private static func sentence(for error: any Error) -> String {
    (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription
  }
  private static func rawDescription(_ error: any Error) -> String {
    switch error {
    case TeamHubError.refused(let status, let code, let message):
      let detail = message.map { ": \($0)" } ?? ""
      return "status \(status) \(code?.rawValue ?? "-")\(detail)"
    case TeamHubAccountSignInError.hubRefused(let status, let code, let message):
      let detail = message.map { ": \($0)" } ?? ""
      return "hub status \(status) \(code?.rawValue ?? "-")\(detail)"
    case TeamHubAccountSignInError.accountServiceRefused(let status, let message):
      let detail = message.map { ": \($0)" } ?? ""
      return "account status \(status)\(detail)"
    case TeamHubAccountSignInError.unreachable(let service, let detail): return "\(service.rawValue) unreachable: \(detail)"
    case TeamHubAccountSignInError.malformed(let detail): return "malformed: \(detail)"
    default: return error.localizedDescription
    }
  }
}
