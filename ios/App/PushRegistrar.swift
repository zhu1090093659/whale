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
  private var multiHosts: (@MainActor () -> [PairedHost])?
  private var activeHostIDProvider: (@MainActor () -> String?)?
  private var hostIDForTagLookup: (@MainActor (String) -> String?)?
  private var mainTransportProvider: (@MainActor () -> (any OpsTransport)?)?
  private var poolTransportProvider: (@MainActor (String) -> (any OpsTransport)?)?
  private var livePoolTransportProvider: (@MainActor (String, TimeInterval) async -> (any OpsTransport)?)?
  private var refreshHostAggregate: (@MainActor (String) async -> Void)?
  private(set) var hostPushStatuses: [String: HostPushRegistrationStatus] = [:]
  private var hostSentSignatures: [String: String] = [:]
  private var hostNonRetryableSignatures: [String: String] = [:]
  private var prefsSentSignatures: [String: String] = [:]
  private var hostPushAttempts: [String: Int] = [:]
  private var batchTask: Task<Void, Never>?
  private var batchDirty = false
  private var prefsTask: Task<Void, Never>?
  private var prefsRevision = 0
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
    syncAllPairedHostsSoon()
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
      self.syncAllPairedHostsSoon()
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
    updateActivePushStatus(sink)
    if case .registered = sink { syncAllPairedHostsSoon() }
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
    hostPushAttempts.removeAll()
    hostNonRetryableSignatures.removeAll()
    hostSentSignatures.removeAll()
    askedForToken = false
    await readSettings()
    switch authorization {
    case .denied:
      note("permission was refused; opening the system settings for this app")
      if let url = URL(string: UIApplication.openNotificationSettingsURLString) { await UIApplication.shared.open(url) }
    case .unknown, .notDetermined, .allowed: await evaluate()
    }
    syncAllPairedHostsSoon()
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
  func configureMultiHost(
    hosts: @escaping @MainActor () -> [PairedHost],
    activeHostID: @escaping @MainActor () -> String?,
    hostIDForTag: @escaping @MainActor (String) -> String?,
    mainTransport: @escaping @MainActor () -> (any OpsTransport)?,
    poolTransport: @escaping @MainActor (String) -> (any OpsTransport)?,
    livePoolTransport: @escaping @MainActor (String, TimeInterval) async -> (any OpsTransport)?,
    refreshHostAggregate: @escaping @MainActor (String) async -> Void
  ) {
    multiHosts = hosts
    activeHostIDProvider = activeHostID
    hostIDForTagLookup = hostIDForTag
    mainTransportProvider = mainTransport
    poolTransportProvider = poolTransport
    livePoolTransportProvider = livePoolTransport
    self.refreshHostAggregate = refreshHostAggregate
    syncAllPairedHostsSoon()
  }

  func hostForgotten(_ id: String) {
    hostSentSignatures.removeValue(forKey: id)
    hostNonRetryableSignatures.removeValue(forKey: id)
    prefsSentSignatures.removeValue(forKey: id)
    hostPushAttempts.removeValue(forKey: id)
    hostPushStatuses.removeValue(forKey: id)
  }

  func preferencesDidChange(_ preferences: NotificationPreferences) {
    NotificationPreferencesStore.shared.write(preferences)
    prefsRevision &+= 1
    let revision = prefsRevision
    prefsTask?.cancel()
    prefsTask = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .milliseconds(350))
      guard let self, !Task.isCancelled, revision == self.prefsRevision else { return }
      await self.syncPreferencesOnAllHostsNow()
    }
  }

  func syncAllPairedHostsSoon() {
    if batchTask != nil { batchDirty = true; return }
    batchDirty = true
    batchTask = Task { @MainActor [weak self] in
      guard let self else { return }
      while self.batchDirty, !Task.isCancelled {
        self.batchDirty = false
        await self.runAllHostsBatch()
      }
      self.batchTask = nil
    }
  }

  private func syncPreferencesOnAllHostsNow() async {
    let preferences = NotificationPreferencesStore.shared.read()
    let hosts = multiHosts?() ?? []
    let activeID = activeHostIDProvider?()
    if let transport = mainTransportProvider?(), let activeID {
      await uploadPreferences(
        transport: transport, preferences: preferences, host: hosts.first { $0.id == activeID }, hostID: activeID)
    }
    for host in hosts where host.id != activeID {
      guard let transport = await livePoolTransportProvider?(host.id, 0) ?? nil else {
        if var status = hostPushStatuses[host.id] {
          status.preferencesSynced = false; hostPushStatuses[host.id] = status
        }
        continue
      }
      await uploadPreferences(
        transport: transport, preferences: preferences, host: host, hostID: host.id)
    }
  }

  private func uploadPreferences(
    transport: any OpsTransport, preferences: NotificationPreferences,
    host: PairedHost?, hostID: String
  ) async {
    let signature = (host?.deviceID ?? "") + "|" + PushPreferencesWire.signature(preferences)
    guard prefsSentSignatures[hostID] != signature else {
      if var status = hostPushStatuses[hostID] {
        status.preferencesSynced = true; hostPushStatuses[hostID] = status
      }
      return
    }
    let outcome = await PushPreferencesSync.send(transport: transport, preferences: preferences)
    switch outcome {
    case .synced:
      prefsSentSignatures[hostID] = signature
      var status = hostPushStatuses[hostID] ?? HostPushRegistrationStatus(hostID: hostID, state: .pending)
      status.preferencesSynced = true
      hostPushStatuses[hostID] = status
      note("push.prefs synced to host \(hostID) (quietHours/mutedSessions/tier uploaded)")
    case .unsupported:
      note("push.prefs is not supported by host \(hostID); bridge-side policy skipped")
    case .failed(let code, let message):
      note("push.prefs to host \(hostID) failed (\(code ?? "-"): \(message)); preferences are still local")
    }
  }

  private func runAllHostsBatch() async {
    let hosts = multiHosts?() ?? []
    let activeID = activeHostIDProvider?()
    if let activeID, let transport = mainTransportProvider?() {
      let host = hosts.first { $0.id == activeID }
      await uploadPreferences(
        transport: transport, preferences: NotificationPreferencesStore.shared.read(),
        host: host, hostID: activeID)
      if hostPushStatuses[activeID] == nil {
        let state: HostPushRegistrationStatus.State = (store?().link.isLive ?? false) ? .pending : .offline
        hostPushStatuses[activeID] = HostPushRegistrationStatus(
          hostID: activeID, state: state,
          preferencesSynced: hostPushStatuses[activeID]?.preferencesSynced ?? false)
      }
    }
    for host in hosts where host.id != activeID {
      await registerAndSyncPoolHost(host)
    }
    let known = Set(hosts.map(\.id))
    for id in hostPushStatuses.keys where !known.contains(id) { hostPushStatuses.removeValue(forKey: id) }
    if var activeStatus = activeID.flatMap({ hostPushStatuses[$0] }) {
      let live = store?().link.isLive ?? false
      if !live, activeStatus.state != .registered { activeStatus.state = .offline }
      if let id = activeID { hostPushStatuses[id] = activeStatus }
    }
  }

  private func registerAndSyncPoolHost(_ host: PairedHost) async {
    let preferences = NotificationPreferencesStore.shared.read()
    guard let transport = await livePoolTransportProvider?(host.id, 0) ?? nil else {
      let previousPrefs = hostPushStatuses[host.id]?.preferencesSynced ?? false
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .offline, preferencesSynced: previousPrefs, detail: "Foreground link not live")
      return
    }
    await uploadPreferences(
      transport: transport, preferences: preferences, host: host, hostID: host.id)
    let prefsOK = hostPushStatuses[host.id]?.preferencesSynced ?? false
    let caps = await transport.opsCapabilities() ?? []
    guard caps.isEmpty || caps.contains(ProtocolV1.pushCapability) else {
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .unsupported, preferencesSynced: prefsOK, detail: "push.v1 missing")
      return
    }
    guard authorization == .allowed else {
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .pending, preferencesSynced: prefsOK, detail: "Notification permission off")
      return
    }
    guard let token = tokenHex,
          let request = await poolPushRequest(token: token) else {
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .pending, preferencesSynced: prefsOK, detail: "APNs token pending")
      return
    }
    let payloadData = try? request.payload.encodeUTF8(sortedKeys: true)
    let payloadText = payloadData.map { String(decoding: $0, as: UTF8.self) } ?? ""
    let signature = host.deviceID + "|" + payloadText
    if hostSentSignatures[host.id] == signature {
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .registered, preferencesSynced: prefsOK)
      return
    }
    if hostNonRetryableSignatures[host.id] == signature { return }
    if (hostPushAttempts[host.id] ?? 0) >= Self.maximumAttempts {
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .failed, preferencesSynced: prefsOK, detail: "Retry limit reached")
      return
    }
    do {
      _ = try await transport.opsRequest(ProtocolV1.Method.pushRegister, payload: request.payload)
      hostSentSignatures[host.id] = signature
      hostPushAttempts[host.id] = 0
      hostPushStatuses[host.id] = HostPushRegistrationStatus(
        hostID: host.id, state: .registered, preferencesSynced: prefsOK)
      note("push.register landed on non-active host \(host.alias) (\(host.id)) via persistent pool link")
    } catch {
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap() {
        hostPushStatuses[host.id] = HostPushRegistrationStatus(
          hostID: host.id, state: .unsupported, preferencesSynced: prefsOK, detail: info.message)
        return
      }
      if PushRegistration.isRetryable(code: info.code) {
        hostPushAttempts[host.id] = (hostPushAttempts[host.id] ?? 0) + 1
        hostPushStatuses[host.id] = HostPushRegistrationStatus(
          hostID: host.id, state: .failed, preferencesSynced: prefsOK, detail: info.message)
      } else {
        hostNonRetryableSignatures[host.id] = signature
        hostPushStatuses[host.id] = HostPushRegistrationStatus(
          hostID: host.id, state: .failed, preferencesSynced: prefsOK, detail: info.message)
      }
      note("push.register on pool host \(host.alias) failed (\(info.code ?? "-")): \(info.message)")
    }
  }

  private func poolPushRequest(token: String) async -> PushRegistration.Request? {
    guard let bundle = Bundle.main.bundleIdentifier, !bundle.isEmpty else { return nil }
    var relayToken: String? = nil
    if let account = account?(), account.isSignedIn, let mainStore = store?(), mainStore.credential == .present,
       let fingerprint = mainStore.deviceFingerprint(),
       let registration = PushRelay.Registration(
         deviceToken: token, environment: PushRegistration.buildEnvironment, bundle: bundle,
         fingerprint: fingerprint, liveActivities: liveActivityTokens) {
      _ = await account.registerPushRelay(registration)
      relayToken = account.pushRelay?.relayToken
    }
    return PushRegistration.Request(
      deviceToken: token, environment: PushRegistration.buildEnvironment, bundle: bundle,
      locale: Locale.current.identifier(.bcp47), liveActivityTokens: liveActivityTokens,
      relayToken: relayToken)
  }

  private func updateActivePushStatus(_ sink: PushRegistration.Sink) {
    guard let id = activeHostIDProvider?() else { return }
    let prefs = hostPushStatuses[id]?.preferencesSynced ?? false
    switch sink {
    case .registered:
      hostPushStatuses[id] = HostPushRegistrationStatus(hostID: id, state: .registered, preferencesSynced: prefs)
    case .notSent(let reason):
      let state: HostPushRegistrationStatus.State = reason == .noLiveLink || reason == .hostSilent ? .offline : .pending
      hostPushStatuses[id] = HostPushRegistrationStatus(hostID: id, state: state, preferencesSynced: prefs, detail: reason.rawValue)
    case .failed(let code, _):
      hostPushStatuses[id] = HostPushRegistrationStatus(hostID: id, state: .failed, preferencesSynced: prefs, detail: code)
    }
  }

  var registeredHostPushCount: Int { hostPushStatuses.values.filter { $0.state == .registered }.count }
  var trackedHostPushCount: Int {
    let ids = Set((multiHosts?() ?? []).map(\.id))
    return ids.isEmpty ? (activeHostIDProvider?() != nil ? 1 : 0) : ids.count
  }

  func perform(_ decision: NotificationDecision, sessionID: String?) async -> (ok: Bool, sentence: String) {
    await perform(decision, sessionID: sessionID, approvalID: nil, hostID: nil, hostTag: nil)
  }
  func perform(
    _ decision: NotificationDecision, sessionID: String?,
    approvalID: String? = nil, hostID: String? = nil, hostTag: String? = nil
  ) async -> (ok: Bool, sentence: String) {
    switch decision {
    case .answer(let key, let questionID, let option):
      return await performAnswer(
        key: key, questionID: questionID, option: option,
        sessionID: sessionID, hostID: hostID, hostTag: hostTag)
    case .approval(let value):
      guard let sessionID, !sessionID.isEmpty else { return (false, "通知没有说明是哪个会话，什么都没批。") }
      guard let approvalID, !approvalID.isEmpty else {
        note("approval button ignored: push had no approvalId/aid (never falling back to latest)")
        return (false, "通知未携带确切的审批 ID（approvalId），未执行审批。")
      }
      guard NotificationDecision.isKnownApprovalDecision(value) else {
        return (false, "这个按钮带的决策不是协议里的两个值之一，什么都没批。")
      }
      return await performApproval(
        sessionID: sessionID, approvalID: approvalID, decision: value, hostID: hostID, hostTag: hostTag)
    }
  }

  private func performApproval(
    sessionID: String, approvalID: String, decision: String, hostID: String?, hostTag: String?
  ) async -> (ok: Bool, sentence: String) {
    let explicitTarget = hostID != nil || (hostTag != nil && hostIDForTagLookup?(hostTag!) != nil)
    var candidates = orderedCandidateHosts(hostID: hostID, hostTag: hostTag)
    if candidates.isEmpty, hostID == nil, hostTag == nil, let fallback = fallbackActiveHost() { candidates = [fallback] }
    for candidate in candidates {
      let isActive = candidate.id == activeHostIDProvider?()
      if isActive {
        guard let current = store?(), current.link.isLive else {
          if explicitTarget || hostID != nil { return (false, "\(candidate.alias) 当前未连接，审批未发送。") }
          continue
        }
        let ok = await current.resolveNotificationApproval(
          sessionID: sessionID, approvalID: approvalID, decision: decision)
        if ok {
          note("button: approval.resolve id=\(approvalID) decision=\(decision) on active \(candidate.alias)")
          let word = ShortcutApproval.from(wire: decision)?.sentence ?? decision
          return (true, "已发送「\(word)」（审批 \(String(approvalID.suffix(8)))）。")
        }
        if explicitTarget || hostID != nil {
          return (false, "该审批已不在 \(candidate.alias) 的等待列表中，未回退到其他审批。")
        }
        continue
      }
      guard let transport = await livePoolTransportProvider?(candidate.id, 5) ?? nil else {
        if explicitTarget || hostID != nil { return (false, "\(candidate.alias) 当前未连接，审批未发送。") }
        continue
      }
      let outcome = await NotificationApprovalSettler.settle(
        transport: transport, sessionID: sessionID, approvalID: approvalID, decision: decision, linkIsLive: true)
      switch outcome {
      case .resolved:
        await refreshHostAggregate?(candidate.id)
        note("button: approval.resolve id=\(approvalID) decision=\(decision) on pool host \(candidate.alias)")
        let word = ShortcutApproval.from(wire: decision)?.sentence ?? decision
        return (true, "已在 \(candidate.alias) 上发送「\(word)」。")
      case .notOpen:
        if explicitTarget || hostID != nil {
          return (false, "该审批已不在 \(candidate.alias) 的等待列表中，未回退到其他审批。")
        }
      case .notSent(let message):
        return (false, "审批未发送（\(message)），未自动重发。")
      case .uncertain(let message):
        return (false, "审批结果待确认（\(message)）；请刷新宿主核对，未自动重发。")
      }
    }
    return (false, "该审批已不在任何已配对宿主的等待列表中，未回退到其他审批。")
  }

  private func performAnswer(
    key: String, questionID: String, option: String, sessionID: String?, hostID: String?, hostTag: String?
  ) async -> (ok: Bool, sentence: String) {
    let derivedSession = key.split(separator: "/").first.map(String.init) ?? ""
    let resolvedSession = (sessionID?.isEmpty == false ? sessionID! : derivedSession)
    let candidates = orderedCandidateHosts(hostID: hostID, hostTag: hostTag)
    for candidate in candidates {
      if candidate.id == activeHostIDProvider?() {
        guard let current = store?(), current.link.isLive else {
          if hostID != nil { return (false, "\(candidate.alias) 当前未连接，未回答。") }
          continue
        }
        _ = await current.refreshPendingQuestions(reason: "notification button")
        guard let request = current.questions.first(where: { $0.key == key && $0.sessionID == resolvedSession }),
              let question = request.questions.first(where: { $0.id == questionID }),
              !question.multiSelect,
              question.options.contains(where: { $0.label == option }) else {
          if hostID != nil || hostTag != nil { return (false, "该提问已不在等待列表中，未回退到其他提问。") }
          continue
        }
        let before = current.errorMessage
        await current.answerQuestion(request, answers: [QuestionAnswer(id: question.id, selected: [option])])
        if current.errorMessage != before, let failure = current.errorMessage { return (false, failure) }
        note("button: question.answer \(key) id=\(question.id)")
        return (true, "已回答 \(option)。")
      }
      guard let transport = await livePoolTransportProvider?(candidate.id, 5) ?? nil else {
        if hostID != nil || hostTag != nil { return (false, "\(candidate.alias) 当前未连接，未回答。") }
        continue
      }
      let outcome = await NotificationQuestionSettler.settle(
        transport: transport, sessionID: resolvedSession.isEmpty ? nil : resolvedSession,
        key: key, questionID: questionID, option: option, linkIsLive: true)
      switch outcome {
      case .resolved:
        await refreshHostAggregate?(candidate.id)
        note("button: question.answer \(key) via pool \(candidate.alias)")
        return (true, "已在 \(candidate.alias) 上回答 \(option)。")
      case .notOpen:
        if hostID != nil || hostTag != nil { return (false, "该提问已不在等待列表中。") }
      case .notSent(let message), .uncertain(let message):
        return (false, "未回答（\(message)），未自动重发。")
      }
    }
    return (false, "这个提问已不在任何已配对宿主的等待列表里，什么都没答。")
  }

  private func orderedCandidateHosts(hostID: String?, hostTag: String?) -> [PairedHost] {
    let all = multiHosts?() ?? []
    if let hostID { return all.filter { $0.id == hostID } }
    if let hostTag, let mapped = hostIDForTagLookup?(hostTag) { return all.filter { $0.id == mapped } }
    let active = fallbackActiveHost()
    var result = all.filter { $0.id == active?.id }
    if let active, result.isEmpty { result = [active] }
    result.append(contentsOf: all.filter { $0.id != active?.id })
    return result
  }

  private func fallbackActiveHost() -> PairedHost? {
    let all = multiHosts?() ?? []
    if let id = activeHostIDProvider?() { return all.first { $0.id == id } }
    return all.first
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
  private func readAfterArrival(sessionID: String?, what: String, hostTag: String? = nil) async {
    if let hostTag, let mapped = hostIDForTagLookup?(hostTag),
       let activeID = activeHostIDProvider?(), mapped != activeID {
      note("\(what) belongs to non-active host \(mapped); refreshing that host's pool summary")
      await refreshHostAggregate?(mapped)
      return
    }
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
  func deliveryDecided(
    _ verdict: NotificationPolicy.Verdict, sessionID: String?, event: String?, hostTag: String? = nil
  ) async {
    let what = "s=\(sessionID ?? "-"), st=\(event ?? "-")"
    switch verdict {
    case .present: note("notification presented (\(what)); no state read out of it")
    case .suppressed(let reason): note("notification held back before it landed (\(what)): \(reason.rawValue)")
    }
    await readAfterArrival(sessionID: sessionID, what: what, hostTag: hostTag)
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
/// The immutable parts of a notification response, carried into the main-actor task.
struct NotificationPayload: @unchecked Sendable {
  let actionIdentifier: String
  let categoryIdentifier: String
  let userInfo: [AnyHashable: Any]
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
    let hostTag = info["hostTag"] as? String
    let verdict = NotificationPolicy.verdict(
      NotificationPreferencesStore.shared.read(),
      sessionID: session,
      subject: .init(st: event),
      at: Date())
    let registrar = owner
    if let registrar {
      Task { @MainActor in
        await registrar.deliveryDecided(verdict, sessionID: session, event: event, hostTag: hostTag)
      }
    }
    completionHandler(verdict.isPresented ? [.banner, .list] : [])
  }
  func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    let content = response.notification.request.content
    let payload = NotificationPayload(
      actionIdentifier: response.actionIdentifier,
      categoryIdentifier: content.categoryIdentifier,
      userInfo: content.userInfo)
    let registrar = owner
    let finish = NotificationResponseHandler(completionHandler)
    Task { @MainActor in
      defer { finish.call() }
      guard let registrar else { return }
      let isCustomButton = ApprovalNotificationAction.parse(payload.actionIdentifier) != nil
        || NotificationDecision.parse(payload.actionIdentifier) != nil
      if !isCustomButton, let target = TeamPushTarget(userInfo: payload.userInfo) {
        registrar.openedTeam(target)
        return
      }
      let resolved = NotificationActionResolver.resolve(
        actionIdentifier: payload.actionIdentifier,
        categoryIdentifier: payload.categoryIdentifier,
        userInfo: payload.userInfo)
      switch resolved {
      case .ignore(let reason):
        registrar.note("notification response ignored: \(reason)")
      case .approval(let session, let aid, let decision, let hostID, let hostTag):
        let outcome = await registrar.perform(
          .approval(decision: decision), sessionID: session,
          approvalID: aid, hostID: hostID, hostTag: hostTag)
        if !outcome.ok { registrar.reportOutcome(outcome.sentence) }
      case .answer(let key, let questionID, let option, let hostID, let hostTag):
        let outcome = await registrar.perform(
          .answer(key: key, questionID: questionID, option: option), sessionID: nil,
          approvalID: nil, hostID: hostID, hostTag: hostTag)
        if !outcome.ok { registrar.reportOutcome(outcome.sentence) }
      case .openSession(let url, _, _):
        registrar.opened(url: url)
      }
    }
  }
}
