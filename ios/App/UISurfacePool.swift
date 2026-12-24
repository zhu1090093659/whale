import Foundation
import RemoteKit
import SwiftUI
import WebKit
@MainActor
final class UISurfacePool {
  static let defaultCapacity = 3
  static let shared = UISurfacePool()
  @MainActor
  final class Entry: NSObject {
    let key: String
    let mode: UISurfaceMode
    let signature: Int
    let view: WKWebView
    let channel: UISurfaceChannel
    let guardrail: UISurfaceGuard
    private(set) var height: CGFloat = 0
    private(set) var ready = false
    private var tornDown = false
    var visible = false
    var used = 0
    var onEvent: ((UISurfaceChannelMessage) -> Void)?
    var onHeight: ((CGFloat) -> Void)?
    var onViolation: ((String) -> Void)?
    init(key: String, mode: UISurfaceMode, html: String, rules: WKContentRuleList) {
      self.key = key
      self.mode = mode
      self.signature = html.hashValue
      let configuration = WKWebViewConfiguration()
      configuration.websiteDataStore = .nonPersistent()
      configuration.defaultWebpagePreferences.allowsContentJavaScript = true
      configuration.mediaTypesRequiringUserActionForPlayback = .all
      configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
      configuration.userContentController.add(rules)
      configuration.userContentController.addUserScript(
        WKUserScript(
          source: UISurfacePolicy.hardening,
          injectionTime: .atDocumentStart,
          forMainFrameOnly: false))
      let channel = UISurfaceChannel()
      let guardrail = UISurfaceGuard()
      if mode == .live { configuration.userContentController.add(channel, name: UISurfacePolicy.channel) }
      let view = WKWebView(frame: .zero, configuration: configuration)
      view.navigationDelegate = guardrail
      view.uiDelegate = guardrail
      view.allowsBackForwardNavigationGestures = false
      view.allowsLinkPreview = false
      view.isOpaque = false
      view.backgroundColor = .clear
      view.scrollView.contentInsetAdjustmentBehavior = .never
      #if DEBUG
      view.isInspectable = true
      #else
      view.isInspectable = false
      #endif
      self.view = view
      self.channel = channel
      self.guardrail = guardrail
      super.init()
      guardrail.onMeasuredHeight = { [weak self] height in self?.note(height) }
      guardrail.onViolation = { [weak self] note in self?.onViolation?(note) }
      guardrail.onReady = { [weak self] in self?.ready = true }
      channel.onEvent = { [weak self] message in self?.onEvent?(message) }
      channel.onViolation = { [weak self] note in self?.onViolation?(note) }
      view.scrollView.addObserver(self, forKeyPath: UISurfacePool.contentSizeKeyPath, options: [.new], context: nil)
      view.loadHTMLString(html, baseURL: nil)
    }
    override nonisolated func observeValue(
      forKeyPath keyPath: String?,
      of object: Any?,
      change: [NSKeyValueChangeKey: Any]?,
      context: UnsafeMutableRawPointer?
    ) {
      guard keyPath == UISurfacePool.contentSizeKeyPath else {
        super.observeValue(forKeyPath: keyPath, of: object, change: change, context: context)
        return
      }
      MainActor.assumeIsolated { note(view.scrollView.contentSize.height) }
    }
    func note(_ height: CGFloat) {
      let rounded = max(0, height.rounded())
      guard rounded != self.height else { return }
      self.height = rounded
      onHeight?(rounded)
    }
    /// Idempotent teardown: guaranteed to run at most once per entry (APP-03).
    func teardown() {
      guard !tornDown else { return }
      tornDown = true
      view.scrollView.removeObserver(self, forKeyPath: UISurfacePool.contentSizeKeyPath)
      guardrail.onMeasuredHeight = nil
      guardrail.onViolation = nil
      guardrail.onReady = nil
      channel.onEvent = nil
      channel.onViolation = nil
      onEvent = nil
      onHeight = nil
      onViolation = nil
      let controller = view.configuration.userContentController
      controller.removeAllScriptMessageHandlers()
      controller.removeAllUserScripts()
      controller.removeAllContentRuleLists()
      view.stopLoading()
      view.navigationDelegate = nil
      view.uiDelegate = nil
      view.removeFromSuperview()
      let store = view.configuration.websiteDataStore
      store.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast) {}
    }
  }
  nonisolated static let contentSizeKeyPath = "contentSize"
  private(set) var capacity: Int
  private var entries: [String: Entry] = [:]
  private var clock = 0
  private(set) var evicted: [String] = []
  init(capacity: Int = UISurfacePool.defaultCapacity) { self.capacity = max(1, capacity) }
  var liveCount: Int { entries.count }
  var visibleCount: Int { entries.values.filter(\.visible).count }
  func acquire(key: String, html: String, mode: UISurfaceMode) -> Entry? {
    // APP-02: reject oversized HTML before touching pool or allocating WKWebView.
    guard UISurfacePolicy.acceptsDocument(html) else { return nil }
    if let entry = entries[key] {
      if entry.mode == mode, entry.signature == html.hashValue {
        clock += 1
        entry.used = clock
        entry.visible = true
        return entry
      }
      evict(key)
    }
    guard let rules = UISurfaceRules.shared.compiled else { return nil }
    makeRoom()
    let entry = Entry(key: key, mode: mode, html: html, rules: rules)
    clock += 1
    entry.used = clock
    entry.visible = true
    entries[key] = entry
    return entry
  }
  func touch(_ entry: Entry) {
    guard entries[entry.key] === entry else { return }
    clock += 1
    entry.used = clock
    entry.visible = true
  }
  func hide(_ entry: Entry) {
    guard entries[entry.key] === entry else { return }
    entry.visible = false
    trim()
  }
  func release(_ key: String) { evict(key) }
  /// APP-03: enforce hard capacity ceiling — evict oldest non-visible first, then oldest overall.
  private func nextVictim() -> String? {
    if let hidden = entries.values.filter({ !$0.visible }).min(by: { $0.used < $1.used }) { return hidden.key }
    return entries.values.min(by: { $0.used < $1.used })?.key
  }
  private func makeRoom() {
    while entries.count >= capacity, let victim = nextVictim() { evict(victim) }
  }
  private func trim() {
    while entries.count > capacity, let victim = nextVictim() { evict(victim) }
  }
  private func evict(_ key: String) {
    guard let entry = entries.removeValue(forKey: key) else { return }
    entry.teardown()
    evicted.append(key)
    if evicted.count > 32 { evicted.removeFirst(evicted.count - 32) }
  }
}
