import Foundation
@preconcurrency import WebRTC

// Optional direct W1 carrier. WebRTC runs only after a paired, AEAD-protected SDP exchange;
// DTLS identity is not the pairing root, and this path never takes over without a W1 round trip.
final class WebRtcDirect: NSObject, @unchecked Sendable {
  private let lock = NSLock()
  private let queue = DispatchQueue(label: "dev.dsh.whale.webrtc", qos: .userInitiated)
  private let factory: RTCPeerConnectionFactory
  private let iceServers: [RTCIceServer]
  private var exchange: (@Sendable (JSONValue) async throws -> JSONValue)?
  private var pc: RTCPeerConnection?
  private var channel: RTCDataChannel?
  private var lane: BondLane?
  private var finished = false
  private var localReady = false
  private var offerSent = false
  private var disconnectWork: DispatchWorkItem?
  private var gatherWork: DispatchWorkItem?
  private var frames = WebRtcFrameAssembler()
  private let offerID: String = {
    var bytes = [UInt8](repeating: 0, count: 18)
    for index in bytes.indices { bytes[index] = UInt8.random(in: 0...255) }
    return Data(bytes).base64EncodedString().replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
  }()

  // Native threads publish only through these closures; RouteBond turns them into AsyncStream events.
  var onLaneOpened: ((BondLane) -> Void)?
  var onLaneClosed: ((UUID) -> Void)?
  var onLaneMessage: ((UUID, String) -> Void)?
  var onLog: ((String) -> Void)?

  init(iceServers: [RTCIceServer]) {
    self.factory = RTCPeerConnectionFactory()
    self.iceServers = iceServers
    super.init()
  }

  func start(exchange: @escaping @Sendable (JSONValue) async throws -> JSONValue) {
    lock.lock()
    if finished { lock.unlock(); return }
    self.exchange = exchange
    lock.unlock()
    queue.async { [weak self] in self?.begin() }
  }

  private func begin() {
    lock.lock()
    guard !finished else { lock.unlock(); return }
    let config = RTCConfiguration()
    config.iceServers = iceServers
    config.sdpSemantics = .unifiedPlan
    config.bundlePolicy = .maxBundle
    config.rtcpMuxPolicy = .require
    config.tcpCandidatePolicy = .enabled
    config.continualGatheringPolicy = .gatherOnce
    config.iceCandidatePoolSize = 0
    let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
    guard let connection = factory.peerConnection(with: config, constraints: constraints, delegate: self) else {
      lock.unlock(); finish("create-failed"); return
    }
    self.pc = connection
    lock.unlock()
    let channelConfig = RTCDataChannelConfiguration()
    channelConfig.isOrdered = true
    channelConfig.isNegotiated = false
    channelConfig.maxRetransmits = -1
    channelConfig.maxPacketLifeTime = -1
    channelConfig.`protocol` = "whale-w1"
    guard let dataChannel = connection.dataChannel(forLabel: WebRtcWire.label, configuration: channelConfig) else {
      finish("channel-create-failed"); return
    }
    dataChannel.delegate = self
    lock.lock()
    if finished { lock.unlock(); dataChannel.close(); return }
    self.channel = dataChannel
    lock.unlock()
    connection.offer(for: constraints) { [weak self] description, error in
      guard let self else { return }
      guard error == nil, let description else { self.finishFromCallback("offer-failed"); return }
      connection.setLocalDescription(description) { [weak self] error in
        guard let self else { return }
        guard error == nil else { self.finishFromCallback("local-description-failed"); return }
        self.lock.lock()
        self.localReady = true
        self.lock.unlock()
        self.scheduleOfferDeadline()
        self.sendOfferIfGathered()
      }
    }
  }

  private func sendOfferIfGathered(force: Bool = false) {
    lock.lock()
    guard !finished, !offerSent, localReady, let pc, let exchange = self.exchange else { lock.unlock(); return }
    guard force || pc.iceGatheringState == .complete else { lock.unlock(); return }
    guard let local = pc.localDescription?.sdp, !local.isEmpty, local.utf8.count <= WebRtcWire.maxSdpBytes else {
      lock.unlock(); finishFromCallback("local-description-invalid"); return
    }
    offerSent = true
    let id = offerID
    lock.unlock()
    let payload = JSONValue.object(["op": .string("offer"), "id": .string(id), "sdp": .string(local)])
    Task { [weak self] in
      do {
        let answer = try await exchange(payload)
        self?.accept(answer: answer, offerID: id)
      } catch { self?.finish("signal-failed") }
    }
  }

  private func scheduleOfferDeadline() {
    lock.lock()
    if finished || offerSent || gatherWork != nil { lock.unlock(); return }
    let work = DispatchWorkItem { [weak self] in self?.sendOfferIfGathered(force: true) }
    gatherWork = work
    lock.unlock()
    queue.asyncAfter(deadline: .now() + WebRtcWire.gatherTimeoutSeconds, execute: work)
  }

  private func accept(answer: JSONValue, offerID: String) {
    guard answer.string("id") == offerID, let remote = answer.string("sdp"),
          remote.hasPrefix("v=0\r\n"), remote.utf8.count <= WebRtcWire.maxSdpBytes else {
      finishFromCallback("answer-invalid"); return
    }
    lock.lock()
    guard !finished, let pc else { lock.unlock(); return }
    lock.unlock()
    pc.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: remote)) { [weak self] error in
      if error != nil { self?.finishFromCallback("answer-apply-failed") }
    }
  }

  private func promote(_ current: RTCDataChannel) {
    lock.lock()
    if finished || channel !== current || lane != nil { lock.unlock(); return }
    frames.reset()
    var newLane = BondLane(kind: .webrtc, send: { [weak self] packet in self?.send(packet) ?? false })
    newLane.datagramLimit = WebRtcWire.maxMessageBytes
    newLane.retire = { [weak self] in self?.finish("retired") }
    lane = newLane
    lock.unlock()
    onLaneOpened?(newLane)
  }

  private func send(_ packet: String) -> Bool {
    let frames = WebRtcWire.encode(packet)
    guard !frames.isEmpty else { return false }
    let bytes = frames.reduce(UInt64(0)) { $0 + UInt64($1.count) }
    lock.lock()
    guard !finished, lane != nil, let channel, channel.readyState == .open else { lock.unlock(); return false }
    guard channel.bufferedAmount + bytes <= WebRtcWire.sendBufferLimit else { lock.unlock(); return false }
    for frame in frames {
      if !channel.sendData(RTCDataBuffer(data: frame, isBinary: true)) {
        lock.unlock(); finish("send-failed"); return false
      }
    }
    lock.unlock()
    return true
  }

  private func receive(_ buffer: RTCDataBuffer) {
    guard buffer.isBinary else { finishFromCallback("non-binary-frame"); return }
    let bytes = buffer.data
    var broken = false
    var delivered: String?
    var owner: UUID?
    lock.lock()
    if !finished {
      delivered = frames.accept(bytes)
      broken = frames.broken
      owner = lane?.id
    }
    lock.unlock()
    if broken { finishFromCallback("frame-protocol"); return }
    if let delivered, let owner { onLaneMessage?(owner, delivered) }
  }

  private func armDisconnectGrace() {
    lock.lock()
    if finished || disconnectWork != nil { lock.unlock(); return }
    let work = DispatchWorkItem { [weak self] in self?.finish("disconnected") }
    disconnectWork = work
    lock.unlock()
    queue.asyncAfter(deadline: .now() + WebRtcWire.disconnectGraceSeconds, execute: work)
  }

  private func clearDisconnectGrace() {
    lock.lock()
    disconnectWork?.cancel()
    disconnectWork = nil
    lock.unlock()
  }

  func close() { finish("local-close") }

  // Delegate callbacks arrive on WebRTC's signaling queue. Closing a native
  // peer connection or data channel inside that callback can re-enter the
  // WebRTC thread and crash; serialize teardown onto our own queue instead.
  private func finishFromCallback(_ reason: String) {
    queue.async { [weak self] in self?.finish(reason) }
  }

  private func finish(_ reason: String) {
    var oldLane: BondLane?
    var oldPC: RTCPeerConnection?
    var oldChannel: RTCDataChannel?
    lock.lock()
    if finished { lock.unlock(); return }
    finished = true
    disconnectWork?.cancel(); disconnectWork = nil
    gatherWork?.cancel(); gatherWork = nil
    oldLane = lane; lane = nil
    oldPC = pc; pc = nil
    oldChannel = channel; channel = nil
    frames.reset()
    lock.unlock()
    if let oldLane { onLaneClosed?(oldLane.id) }
    oldChannel?.delegate = nil
    oldChannel?.close()
    oldPC?.close()
    onLog?(reason)
  }

  deinit { pc?.close() }
}

extension WebRtcDirect: RTCPeerConnectionDelegate {
  func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
  func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
  func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
  func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
  func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
    switch newState {
    case .failed: finishFromCallback("ice-failed")
    case .disconnected: armDisconnectGrace()
    case .connected, .completed: clearDisconnectGrace()
    default: break
    }
  }
  func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
    if newState == .complete { sendOfferIfGathered() }
  }
  func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
  func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
  func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {
    // The phone creates the only negotiated application channel; a second remote channel is refused.
    dataChannel.close()
  }
  func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
    switch newState {
    case .failed, .closed: finishFromCallback("pc-state")
    case .disconnected: armDisconnectGrace()
    case .connected: clearDisconnectGrace()
    default: break
    }
  }
}

extension WebRtcDirect: RTCDataChannelDelegate {
  func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
    switch dataChannel.readyState {
    case .open: promote(dataChannel)
    case .closing, .closed: finishFromCallback("channel-closed")
    default: break
    }
  }
  func dataChannel(_ dataChannel: RTCDataChannel, didChangeBufferedAmount bufferedAmount: UInt64) {}
  func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
    receive(buffer)
  }
}
