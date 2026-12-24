import RemoteKit
import SwiftUI
import UserNotifications
@MainActor
@Observable
final class PushRegistrar: NSObject, UIApplicationDelegate {
  enum Authorization: Sendable, Equatable {
    case unknown
    case notDetermined
    case denied
    case allowed
  }
  private(set) var authorization: Authorization = .unknown
  private(set) var tokenHex: String?
  private(set) var liveActivityTokens: [PushRegistration.LiveActivityToken] = []
  private(set) var registration: PushRegistration.Sink?
  private var store: (@MainActor () -> SessionStore)?
  private var account: (@MainActor () -> AccountStore)?
  private var openURL: (@MainActor (URL) -> Void)?
  private var refresh: (@MainActor (PushRefresh.Reading) async -> Void)?
  private var hostHolding: (@MainActor (String) async -> PairedHost?)?
  private var teamToken: (@MainActor (String) async -> Void)?
  private var teamPush: (@MainActor (TeamPushTarget) -> Void)?
  private var log: EventLog?
  private var pendingURL: URL?
  private var askedForToken = false
  private var attempts = 0
  private var retry: Task<Void, Never>?
  private var ledger = PushRegistration.Ledger()
  private var inFlight: [(epoch: Int, request: PushRegistration.Request, task: Task<PushRegistration.Sink, Never>)] = []
  private var linkWasLive = false
  private let relay = PushNotificationRelay()
  private var registeredCategoryIDs: Set<String> = []
  private(set) static weak var current: PushRegistrar?
  private static let maximumAttempts = 5
  func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    relay.owner = self
    UNUserNotificationCenter.current().delegate = relay
    if let item = launchOptions?[.shortcutItem] as? UIApplicationShortcutItem {
      note("quick action \(item.type) launched the app; handed to the router")
      Task { @MainActor in _ = await WhaleQuickActionRouter.handle(item) }
    }
    return true
  }
  func application(
    _ application: UIApplication,
    performActionFor shortcutItem: UIApplicationShortcutItem,
    completionHandler: @escaping (Bool) -> Void
  ) {
    note("quick action \(shortcutItem.type) handed to the router")
    Task { @MainActor in
      completionHandler(await WhaleQuickActionRouter.handle(shortcutItem))
    }
  }
  func attach(
    store: @escaping @MainActor () -> SessionStore,
    account: @escaping @MainActor () -> AccountStore,
    open: @escaping @MainActor (URL) -> Void,
    log: EventLog,
    teamToken: (@escaping @MainActor (String) async -> Void) = { _ in },
    teamPush: (@escaping @MainActor (TeamPushTarget) -> Void) = { _ in },
    refresh: (@escaping @MainActor (PushRefresh.Reading) async -> Void) = { _ in },
    hostHolding: (@escaping @MainActor (String) async -> PairedHost?) = { _ in nil }
  ) {
    Self.current = self
    self.store = store
    self.account = account
    self.openURL = open
    self.log = log
    self.teamToken = teamToken
    self.teamPush = teamPush
    self.refresh = refresh
    self.hostHolding = hostHolding
    relay.owner = self
    ActivityDriver.shared.liveActivityTokensChanged = { [weak self] tokens in
      self?.liveActivityTokensChanged(tokens)
    }
    liveActivityTokensChanged(ActivityDriver.shared.liveActivityTokens)
    if let pending = pendingURL {
      pendingURL = nil
      note("a held link is landing now: \(pending.absoluteString)")
      open(pending)
    }
  }
  func start() async {
    await readSettings()
    armLinkWatch()
    armQuestionWatch()
    refreshCategories()
    await evaluate()
    if let token = tokenHex { await teamToken?(token) }
  }
  func resync() {
    retry?.cancel()
    retry = nil
    attempts = 0
    askedForToken = false
    armLinkWatch()
    Task { @MainActor in
      await self.readSettings()
      await self.evaluate()
    }
  }
  func hostChanged() {
    let epoch = ledger.nextEpoch()
    inFlight.removeAll()
    retry?.cancel()
    retry = nil
    attempts = 0
    askedForToken = false
    note("host changed: registration generation " + String(epoch)
      + " starts with no memory of the previous Mac; the next link registers this device with it")
    Task { @MainActor in
      self.linkWasLive = false
      self.armLinkWatch()
      await self.readSettings()
      await self.evaluate()
    }
  }
  private func observeLink() {
    guard let store = store?() else { return }
    let live = store.link.isLive
    if live && !linkWasLive {
      let epoch = ledger.nextEpoch()
      inFlight.removeAll()
      note("link is live again; registration generation \(epoch) starts with no memory")
    }
    linkWasLive = live
  }
  private func evaluate() async {
    guard let store = store?() else { return }
    observeLink()
    guard store.pushAvailable else { return }
    if authorization == .unknown || authorization == .notDetermined { await requestAuthorization() }
    guard authorization == .allowed else { return }
    guard let token = tokenHex else {
      guard !askedForToken else { return }
      askedForToken = true
      note("asking the system for an APNs token")
      UIApplication.shared.registerForRemoteNotifications()
      return
    }
    await register(token: token)
  }
  private func register(token: String) async {
    guard let store = store?() else { return }
    let relayToken = await relayToken(for: token, store: store)
    guard let bundle = Bundle.main.bundleIdentifier, !bundle.isEmpty,
          let request = PushRegistration.Request(
            deviceToken: token,
            environment: PushRegistration.buildEnvironment,
            bundle: bundle,
            locale: Locale.current.identifier(.bcp47),
            liveActivityTokens: liveActivityTokens,
            relayToken: relayToken) else {
      registration = .notSent(.invalidRequest)
      note("this build has no token or no bundle id to register; nothing sent")
      return
    }
    let epoch = ledger.epoch
    let decision = ledger.begin(epoch: epoch, request: request)
    if decision == .skip {
      note("push.register already landed on this link for this body "
        + "(\(request.liveActivityTokens.count) card(s)); not sending it twice")
      return
    }
    if decision == .join, let running = inFlight.first(where: { $0.epoch == epoch && $0.request == request }) {
      note("push.register for this body is already in flight; joining that one")
      registration = await running.task.value
      return
    }
    attempts += 1
    let send = Task { @MainActor in await store.registerPush(request) }
    inFlight.append((epoch: epoch, request: request, task: send))
    let sink = await send.value
    inFlight.removeAll { $0.epoch == epoch && $0.request == request }
    ledger.settle(epoch: epoch, request: request, outcome: sink)
    registration = sink
    switch sink {
    case .registered: attempts = 0
    case .failed(_, let retryable):
      guard retryable, attempts < Self.maximumAttempts else {
        note("registration is not retried; push is absent and every other feature is unchanged")
        return
      }
      scheduleRetry()
    case .notSent: break
    }
  }
  private func relayToken(for token: String, store: SessionStore) async -> String? {
    guard let account = account?(), account.isSignedIn else { return nil }
    guard store.credential == .present else { return nil }
    guard let bundle = Bundle.main.bundleIdentifier, !bundle.isEmpty,
          let fingerprint = store.deviceFingerprint(),
          let registration = PushRelay.Registration(
            deviceToken: token,
            environment: PushRegistration.buildEnvironment,
            bundle: bundle,
            fingerprint: fingerprint,
            liveActivities: liveActivityTokens) else {
      note("no centre registration: this phone has no bundle id, no pairing identity or no "
        + "usable token; push.register goes out without a relay token")
      return nil
    }
    _ = await account.registerPushRelay(registration)
    return account.pushRelay?.relayToken
  }
  func liveActivityTokensChanged(_ tokens: [PushRegistration.LiveActivityToken]) {
    guard tokens != liveActivityTokens else { return }
    liveActivityTokens = tokens
    note("live activity tokens: \(tokens.count) card(s); registering the set")
    Task { @MainActor in await self.evaluate() }
  }
  private func scheduleRetry() {
    let delay = PushRegistration.retryDelaySeconds(afterFailedAttempt: attempts)
    note("registration retry \(attempts) of \(Self.maximumAttempts) in \(Int(delay))s")
    retry?.cancel()
    retry = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .seconds(delay))
      guard let self, !Task.isCancelled else { return }
      self.retry = nil
      guard let token = self.tokenHex else { return }
      await self.register(token: token)
    }
  }
  private func readSettings() async {
    let settings = await UNUserNotificationCenter.current().notificationSettings()
    switch settings.authorizationStatus {
    case .authorized, .provisional, .ephemeral: authorization = .allowed
    case .denied: authorization = .denied
    case .notDetermined: authorization = .notDetermined
    @unknown default: authorization = .notDetermined
    }
  }
  private func requestAuthorization() async {
    guard authorization != .denied else { return }
    do {
      let granted = try await UNUserNotificationCenter.current()
        .requestAuthorization(options: [.alert, .sound])
      note("notification permission \(granted ? "granted" : "refused"); "
        + "push is an addition and nothing else changed")
    } catch { note("notification permission could not be asked: \(error.localizedDescription)") }
    await readSettings()
  }
  func retry() async {
    retry?.cancel()
    retry = nil
    attempts = 0
    askedForToken = false
    await readSettings()
    switch authorization {
    case .denied:
      note("permission was refused; opening the system settings for this app")
      if let url = URL(string: UIApplication.openNotificationSettingsURLString) { await UIApplication.shared.open(url) }
    case .unknown, .notDetermined, .allowed: await evaluate()
    }
  }
  func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
    let token = PushRegistration.hex(deviceToken)
    tokenHex = token
    attempts = 0
    note("APNs token, \(token.count) hex digit(s); registering it with the bridge and the hub")
    Task { @MainActor in
      await self.register(token: token)
      await self.teamToken?(token)
    }
  }
  func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: any Error) {
    askedForToken = false
    note("no APNs token: \(error.localizedDescription); nothing registered, nothing else changed")
  }
  private func refreshCategories() {
    guard let store = store?() else { return }
    let plan = NotificationCategories.categories(for: store.questions)
    var categories: Set<UNNotificationCategory> = []
    for category in plan.categories {
      let actions = category.buttons.map { button in
        UNNotificationAction(identifier: button.identifier, title: button.title, options: [])
      }
      categories.insert(
        UNNotificationCategory(
          identifier: category.identifier,
          actions: actions,
          intentIdentifiers: [],
          options: []))
    }
    let ids = Set(plan.categories.map(\.identifier))
    for refusal in plan.refusals { note("no buttons for \(refusal.key): \(refusal.failure.sentence)") }
    guard ids != registeredCategoryIDs else { return }
    registeredCategoryIDs = ids
    UNUserNotificationCenter.current().setNotificationCategories(categories)
    note("notification categories registered: \(ids.count) (" + "\(ids.count - 1) question card(s) with option buttons)")
  }
  private func armQuestionWatch() {
    guard let store = store?() else { return }
    withObservationTracking {
      _ = store.questions
    } onChange: { [weak self] in
      Task { @MainActor in
        guard let self else { return }
        self.armQuestionWatch()
        self.refreshCategories()
      }
    }
  }
  func perform(_ decision: NotificationDecision, sessionID: String?) async -> (ok: Bool, sentence: String) {
    switch decision {
    case .answer(let key, let questionID, let option):
      note("button: answer one option on \(key)")
      do {
        let sentence = try await IntentRuntime.shared.answer(
          questionID: "\(key)/\(questionID)", picked: [option], resolveHost: hostHolding)
        note("button: \(sentence)")
        return (true, sentence)
      } catch { return (false, Self.sentence(for: error, action: "question.answer")) }
    case .approval(let value):
      guard let sessionID, !sessionID.isEmpty else { return (false, "通知没有说明是哪个会话，什么都没批。") }
      guard let approval = ShortcutApproval.from(wire: value) else { return (false, "这个按钮带的决策不是协议里的两个值之一，什么都没批。") }
      note("button: \(value) on \(sessionID)")
      do {
        let sentence = try await IntentRuntime.shared.resolveApproval(
          sessionID: sessionID, decision: approval, resolveHost: hostHolding)
        note("button: \(sentence)")
        return (true, sentence)
      } catch { return (false, Self.sentence(for: error, action: "approval.resolve")) }
    }
  }
  func reportOutcome(_ sentence: String) {
    note("button outcome: \(sentence)")
    guard authorization != .denied else {
      note("notification permission is refused; the sentence goes to the log only")
      return
    }
    let content = UNMutableNotificationContent()
    content.title = "没有送达"
    content.body = sentence
    UNUserNotificationCenter.current().add(
      UNNotificationRequest(
        identifier: "whale-outcome-" + UUID().uuidString, content: content, trigger: nil))
  }
  private static func sentence(for error: any Error, action: String) -> String {
    if let failure = error as? ShortcutFailure { return failure.sentence }
    return "\(action): \(error.localizedDescription)"
  }
  private func readAfterArrival(sessionID: String?, what: String) async {
    guard let refresh, let store = store?() else { return }
    guard let reading = PushRefresh.reading(
      linkIsLive: store.link.isLive,
      arrivalSession: sessionID,
      openSession: store.selectedSessionID) else {
      note("\(what) arrived with no live link; nothing read, the next socket reads the same tables")
      return
    }
    note("\(what) arrived in the foreground; reading the facts (roster, questions"
      + (reading.page ? ", and the open page)" : ")"))
    await refresh(reading)
  }
  func deliveryDecided(_ verdict: NotificationPolicy.Verdict, sessionID: String?, event: String?) async {
    let what = "s=\(sessionID ?? "-"), st=\(event ?? "-")"
    switch verdict {
    case .present: note("notification presented (\(what)); no state read out of it")
    case .suppressed(let reason): note("notification held back before it landed (\(what)): \(reason.rawValue)")
    }
    await readAfterArrival(sessionID: sessionID, what: what)
  }
  func openedTeam(_ target: TeamPushTarget) {
    note("team notification opened: \(target.event.rawValue) on \(target.issueID)")
    teamPush?(target)
  }
  func opened(url: URL) {
    guard let openURL else {
      pendingURL = url
      note("a link arrived before the scene attached; held")
      return
    }
    note("notification opened \(url.absoluteString); the page reads its own facts")
    openURL(url)
  }
  private func armLinkWatch() {
    guard let store = store?() else { return }
    withObservationTracking {
      _ = store.link
      _ = store.hostCapabilities
    } onChange: { [weak self] in
      Task { @MainActor in
        guard let self else { return }
        self.armLinkWatch()
        await self.evaluate()
      }
    }
  }
  fileprivate func note(_ text: String) { log?.write("PUSH", text) }
}
struct NotificationResponseHandler: @unchecked Sendable {
  private let body: () -> Void
  init(_ body: @escaping () -> Void) { self.body = body }
  func call() { body() }
}
final class PushNotificationRelay: NSObject, UNUserNotificationCenterDelegate {
  weak var owner: PushRegistrar?
  func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    let info = notification.request.content.userInfo
    let session = info["s"] as? String
    let event = info["st"] as? String
    let verdict = NotificationPolicy.verdict(
      NotificationPreferencesStore.shared.read(),
      sessionID: session,
      subject: .init(st: event),
      at: Date())
    let registrar = owner
    if let registrar {
      Task { @MainActor in
        await registrar.deliveryDecided(verdict, sessionID: session, event: event)
      }
    }
    completionHandler(verdict.isPresented ? [.banner, .list] : [])
  }
  func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    if let decision = NotificationDecision.parse(response.actionIdentifier) {
      let session = response.notification.request.content.userInfo["s"] as? String
      let registrar = owner
      let finish = NotificationResponseHandler(completionHandler)
      Task { @MainActor in
        guard let registrar else {
          finish.call()
          return
        }
        let outcome = await registrar.perform(decision, sessionID: session)
        if !outcome.ok { registrar.reportOutcome(outcome.sentence) }
        finish.call()
      }
      return
    }
    let info = response.notification.request.content.userInfo
    let url = (info["url"] as? String).flatMap { URL(string: $0) }
    let target = TeamPushTarget(userInfo: info)
    let registrar = owner
    Task { @MainActor in
      guard let registrar else { return }
      if let target {
        registrar.openedTeam(target)
        return
      }
      guard let url else {
        registrar.note("a notification carried no usable url; nothing opened")
        return
      }
      registrar.opened(url: url)
    }
    completionHandler()
  }
}
