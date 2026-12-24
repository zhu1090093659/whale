import RemoteKit
import SwiftUI
import WebKit
enum UISurfacePolicy {
  static let documentBytes = 256 * 1024
  static let payloadBytes = 8 * 1024
  static let channel = "dshui"
  static func acceptsDocument(_ html: String) -> Bool { html.utf8.count <= documentBytes }
  static let contentRules = """
  [
    { "trigger": { "url-filter": "^http:" }, "action": { "type": "block" } },
    { "trigger": { "url-filter": "^ws:" }, "action": { "type": "block" } },
    { "trigger": { "url-filter": "^wss:" }, "action": { "type": "block" } },
    { "trigger": { "url-filter": "^ftp:" }, "action": { "type": "block" } },
    { "trigger": { "url-filter": "^file:" }, "action": { "type": "block" } }
  ]
  """
  static let hardening = """
  (function () {
    var deny = function () {
      return Promise.reject(new Error("dshui: this page may not use that"));
    };
    try { window.open = function () { return null; }; } catch (e) {}
    try {
      Object.defineProperty(navigator, "geolocation", {
        configurable: true,
        get: function () { return undefined; }
      });
    } catch (e) {}
    try { navigator.clipboard.read = deny; } catch (e) {}
    try { navigator.clipboard.readText = deny; } catch (e) {}
    try { navigator.mediaDevices.getUserMedia = deny; } catch (e) {}
    try { navigator.mediaDevices.getDisplayMedia = deny; } catch (e) {}
  })();
  """
}
enum UISurfaceMode: Sendable, Hashable {
  case live
  case snapshot
}
struct UISurfaceChannelMessage: Equatable, Sendable {
  var type: String
  var payload: JSONValue?
}
@MainActor
final class UISurfaceChannel: NSObject, WKScriptMessageHandler {
  var onEvent: ((UISurfaceChannelMessage) -> Void)?
  var onViolation: ((String) -> Void)?
  private(set) var accepted = 0
  func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
    guard let body = message.body as? [String: Any] else { return refuse("a message that is not an object") }
    guard body.keys.allSatisfy({ $0 == "type" || $0 == "payload" }) else {
      return refuse("a message with a field outside {type, payload}")
    }
    guard let type = body["type"] as? String, !type.isEmpty else { return refuse("a message without a type") }
    var payload: JSONValue?
    if let raw = body["payload"], !(raw is NSNull) {
      guard let data = try? JSONSerialization.data(withJSONObject: raw, options: [.fragmentsAllowed]) else {
        return refuse("a payload that is not JSON")
      }
      // APP-02: enforce byte cap BEFORE parsing into JSONValue on @MainActor.
      guard data.count <= UISurfacePolicy.payloadBytes else { return refuse("a payload of \(data.count) bytes") }
      guard let decoded = JSONValue.parse(data) else { return refuse("a payload that is not JSON") }
      payload = decoded
    }
    accepted += 1
    onEvent?(UISurfaceChannelMessage(type: type, payload: payload))
  }
  private func refuse(_ note: String) { onViolation?("refused \(note)") }
}
@MainActor
final class UISurfaceGuard: NSObject, WKNavigationDelegate, WKUIDelegate {
  var onMeasuredHeight: ((CGFloat) -> Void)?
  var onViolation: ((String) -> Void)?
  var onReady: (() -> Void)?
  private var committed = false
  func webView(
    _ webView: WKWebView,
    decidePolicyFor navigationAction: WKNavigationAction,
    decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
  ) {
    let scheme = navigationAction.request.url?.scheme?.lowercased()
    if !committed,
       navigationAction.navigationType == .other,
       scheme == nil || scheme == "about",
       navigationAction.targetFrame?.isMainFrame != false {
      decisionHandler(.allow)
      return
    }
    if let frame = navigationAction.targetFrame, !frame.isMainFrame,
       scheme == "about" || scheme == "data" || scheme == "blob" {
      decisionHandler(.allow)
      return
    }
    onViolation?(
      navigationAction.navigationType == .linkActivated
        ? "refused a link tap to \(scheme ?? "an empty URL")"
        : "refused a scripted navigation to \(scheme ?? "an empty URL")")
    decisionHandler(.cancel)
  }
  func webView(
    _ webView: WKWebView,
    decidePolicyFor navigationResponse: WKNavigationResponse,
    decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void
  ) {
    let scheme = navigationResponse.response.url?.scheme?.lowercased()
    if navigationResponse.isForMainFrame {
      onViolation?("refused a document response from \(scheme ?? "an empty URL")")
      decisionHandler(.cancel)
      return
    }
    decisionHandler((scheme == "data" || scheme == "blob" || scheme == "about") ? .allow : .cancel)
  }
  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
    committed = true
    onReady?()
  }
  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { measure(webView) }
  func webView(
    _ webView: WKWebView,
    createWebViewWith configuration: WKWebViewConfiguration,
    for navigationAction: WKNavigationAction,
    windowFeatures: WKWindowFeatures
  ) -> WKWebView? {
    onViolation?("refused window.open")
    return nil
  }
  func webView(
    _ webView: WKWebView,
    requestMediaCapturePermissionFor origin: WKSecurityOrigin,
    initiatedByFrame frame: WKFrameInfo,
    type: WKMediaCaptureType,
    decisionHandler: @escaping (WKPermissionDecision) -> Void
  ) {
    let what: String
    switch type {
    case .camera: what = "the camera"
    case .microphone: what = "the microphone"
    default: what = "screen capture"
    }
    onViolation?("refused \(what)")
    decisionHandler(.deny)
  }
  func webView(
    _ webView: WKWebView,
    requestDeviceOrientationAndMotionPermissionFor origin: WKSecurityOrigin,
    initiatedByFrame frame: WKFrameInfo,
    decisionHandler: @escaping (WKPermissionDecision) -> Void
  ) {
    onViolation?("refused motion sensors")
    decisionHandler(.deny)
  }
  @available(iOS 27.0, *)
  func webView(
    _ webView: WKWebView,
    requestGeolocationPermissionFor origin: WKSecurityOrigin,
    initiatedByFrame frame: WKFrameInfo,
    decisionHandler: @escaping (WKPermissionDecision) -> Void
  ) {
    onViolation?("refused location")
    decisionHandler(.deny)
  }
  private func measure(_ webView: WKWebView) {
    let script = """
    (function () {
      var root = document.documentElement;
      var body = document.body;
      return Math.ceil(Math.max(
        root ? root.scrollHeight : 0,
        body ? body.scrollHeight : 0));
    })()
    """
    Task { @MainActor in
      guard let value = try? await webView.evaluateJavaScript(script),
            let number = value as? NSNumber else { return }
      onMeasuredHeight?(CGFloat(truncating: number))
    }
  }
}
@MainActor
final class UISurfaceRules {
  enum State: Sendable {
    case idle
    case ready
    case refused
  }
  static let shared = UISurfaceRules()
  private(set) var state: State = .idle
  private(set) var compiled: WKContentRuleList?
  private var task: Task<Void, Never>?
  func prepare() async {
    if let task {
      await task.value
      return
    }
    if state == .ready { return }
    let task = Task { @MainActor in
      let compiled = await UISurfaceRules.compile()
      self.compiled = compiled
      self.state = compiled == nil ? .refused : .ready
      self.task = nil
    }
    self.task = task
    await task.value
  }
  private static func compile() async -> WKContentRuleList? {
    await withCheckedContinuation { continuation in
      WKContentRuleListStore.default().compileContentRuleList(
        forIdentifier: "WhaleUISurfaceSubresources",
        encodedContentRuleList: UISurfacePolicy.contentRules
      ) { list, _ in
        continuation.resume(returning: list)
      }
    }
  }
}
final class UISurfaceHostView: UIView {
  private var installed: UISurfacePool.Entry?
  func install(_ entry: UISurfacePool.Entry) {
    if entry.view.superview === self {
      installed = entry
      return
    }
    installed?.view.removeFromSuperview()
    installed = entry
    let view = entry.view
    view.translatesAutoresizingMaskIntoConstraints = false
    addSubview(view)
    NSLayoutConstraint.activate([
      view.leadingAnchor.constraint(equalTo: leadingAnchor),
      view.trailingAnchor.constraint(equalTo: trailingAnchor),
      view.topAnchor.constraint(equalTo: topAnchor),
      view.bottomAnchor.constraint(equalTo: bottomAnchor),
    ])
  }
}
struct UISurfaceWebView: UIViewRepresentable {
  let key: String
  let html: String
  let mode: UISurfaceMode
  var onEvent: (UISurfaceChannelMessage) -> Void = { _ in }
  var onHeight: (CGFloat) -> Void = { _ in }
  var onViolation: (String) -> Void = { _ in }
  func makeCoordinator() -> Coordinator { Coordinator() }
  func makeUIView(context: Context) -> UISurfaceHostView {
    let host = UISurfaceHostView()
    attach(context.coordinator, to: host)
    return host
  }
  func updateUIView(_ host: UISurfaceHostView, context: Context) { attach(context.coordinator, to: host) }
  static func dismantleUIView(_ host: UISurfaceHostView, coordinator: Coordinator) { coordinator.detach() }
  private func attach(_ coordinator: Coordinator, to host: UISurfaceHostView) {
    coordinator.attach(host, key: key, html: html, mode: mode, onEvent: onEvent, onHeight: onHeight, onViolation: onViolation)
  }
  @MainActor
  final class Coordinator {
    private weak var host: UISurfaceHostView?
    private var entry: UISurfacePool.Entry?
    private var key = ""
    private var html = ""
    private var mode: UISurfaceMode = .snapshot
    private var waitedForRules = false
    private var onEvent: (UISurfaceChannelMessage) -> Void = { _ in }
    private var onHeight: (CGFloat) -> Void = { _ in }
    private var onViolation: (String) -> Void = { _ in }
    func attach(
      _ host: UISurfaceHostView,
      key: String,
      html: String,
      mode: UISurfaceMode,
      onEvent: @escaping (UISurfaceChannelMessage) -> Void,
      onHeight: @escaping (CGFloat) -> Void,
      onViolation: @escaping (String) -> Void
    ) {
      self.host = host
      self.onEvent = onEvent
      self.onHeight = onHeight
      self.onViolation = onViolation
      if self.key == key, self.html == html, self.mode == mode,
         let entry, entry.view.superview === host {
        wire(entry)
        UISurfacePool.shared.touch(entry)
        return
      }
      self.key = key
      self.html = html
      self.mode = mode
      self.waitedForRules = false
      install()
    }
    func detach() {
      if let entry { UISurfacePool.shared.hide(entry) }
      entry = nil
      host = nil
    }
    private func install() {
      guard let host else { return }
      // APP-02: enforce 256 KiB HTML ceiling BEFORE allocating or loading WKWebView.
      guard UISurfacePolicy.acceptsDocument(html) else {
        onViolation("refused a document of \(html.utf8.count) bytes")
        return
      }
      if let previous = entry {
        UISurfacePool.shared.hide(previous)
        entry = nil
      }
      if let entry = UISurfacePool.shared.acquire(key: key, html: html, mode: mode) {
        self.entry = entry
        wire(entry)
        host.install(entry)
        if entry.height > 0 { onHeight(entry.height) }
        return
      }
      guard !waitedForRules else {
        onViolation("refused to render: the subresource rules are not available")
        return
      }
      waitedForRules = true
      let askedKey = key
      let askedHTML = html
      let askedMode = mode
      Task { @MainActor [weak self] in
        await UISurfaceRules.shared.prepare()
        guard let self, self.key == askedKey, self.html == askedHTML, self.mode == askedMode else { return }
        self.install()
      }
    }
    private func wire(_ entry: UISurfacePool.Entry) {
      entry.onEvent = { [weak self] message in self?.onEvent(message) }
      entry.onHeight = { [weak self] height in self?.onHeight(height) }
      entry.onViolation = { [weak self] note in self?.onViolation(note) }
    }
  }
}
