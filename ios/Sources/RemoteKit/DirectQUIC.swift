import Foundation
import Network
import Security

// One TLS-verified native QUIC stream to the paired desktop. No regional session or HTTP fallback.
struct DirectQUIC: Sendable {
  private let host: String
  private let port: UInt16
  private let slot: String
  private static let alpn = "whale-v1"
  private static let maximum = 10 << 20
  private enum Event: Sendable { case ready, incoming(Data), outgoing(String) }

  init?(_ offer: JSONValue?) {
    guard let offer, let origin = offer.string("origin"), let url = URL(string: origin),
          url.scheme == "https", url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
          url.path.isEmpty, let host = url.host(percentEncoded: false), !host.contains("%"),
          (host.contains(".") || host.contains(":")), BridgeClient.isPublicAEADOrigin(url),
          let port = UInt16(exactly: url.port ?? 443), port > 0,
          let slot = offer.string("slot"), Base64URL.decode(slot)?.count == 32 else { return nil }
    self.host = host; self.port = port; self.slot = slot
  }

  func start(_ feed: BondEdge.Feed) -> Task<Void, Never> {
    Task {
      var backoff = 1
      while !Task.isCancelled {
        if await exchange(feed) { backoff = 1 }
        do { try await Task.sleep(for: .seconds(backoff)) } catch { return }
        backoff = min(30, backoff * 2)
      }
    }
  }

  private func exchange(_ feed: BondEdge.Feed) async -> Bool {
    guard let endpointPort = NWEndpoint.Port(rawValue: port) else { return false }
    let options = NWProtocolQUIC.Options(alpn: [Self.alpn])
    sec_protocol_options_set_tls_server_name(options.securityProtocolOptions, host)
    let connection = NWConnection(host: NWEndpoint.Host(host), port: endpointPort, using: NWParameters(quic: options))
    let (events, input) = AsyncStream.makeStream(of: Event.self, bufferingPolicy: .bufferingOldest(128))
    let lane = BondLane(kind: .quic, send: { packet in
      guard packet.utf8.count <= Self.maximum else { return false }
      if case .enqueued = input.yield(.outgoing(packet)) { return true }
      return false
    })
    connection.stateUpdateHandler = { state in
      switch state {
      case .ready: input.yield(.ready)
      case .failed, .cancelled: input.finish()
      default: break
      }
    }
    let timeout = Task {
      do { try await Task.sleep(for: .seconds(6)) } catch { return }
      connection.cancel(); input.finish()
    }
    connection.start(queue: DispatchQueue(label: "dev.whale.direct-quic"))
    defer { timeout.cancel(); input.finish(); connection.cancel(); feed.yield(.down(lane.id)) }
    return await withTaskCancellationHandler {
      var buffer = Data(), started = false, confirmed = false
      for await event in events {
        if Task.isCancelled { break }
        switch event {
        case .ready:
          if started { continue }
          guard let metadata = connection.metadata(definition: NWProtocolQUIC.definition) as? NWProtocolQUIC.Metadata,
                let protocolName = sec_protocol_metadata_get_negotiated_protocol(metadata.securityProtocolMetadata),
                String(cString: protocolName) == Self.alpn else { return false }
          started = true
          guard await Self.write("WQ1 " + ProtocolV1.wsPath + " " + slot, to: connection) else { return false }
          Self.read(connection, into: input)
        case .incoming(let bytes):
          buffer.append(bytes)
          while let boundary = buffer.firstIndex(of: 10) {
            let line = buffer[..<boundary]
            guard line.count <= Self.maximum, let packet = String(data: line, encoding: .utf8) else { return confirmed }
            if confirmed {
              guard packet.hasPrefix("W1.") else { return true }
              feed.yield(.receive(lane.id, packet))
            } else {
              guard packet == "WQ1 OK" else { return false }
              timeout.cancel(); confirmed = true; feed.yield(.up(lane))
            }
            buffer.removeSubrange(...boundary)
          }
          guard buffer.count <= (confirmed ? Self.maximum : 16) else { return confirmed }
          Self.read(connection, into: input)
        case .outgoing(let packet):
          guard confirmed, await Self.write(packet, to: connection) else { return confirmed }
        }
      }
      return confirmed
    } onCancel: { connection.cancel(); input.finish() }
  }

  private static func read(_ connection: NWConnection, into input: AsyncStream<Event>.Continuation) {
    connection.receive(minimumIncompleteLength: 1, maximumLength: 32768) { bytes, _, finished, error in
      if let bytes, !bytes.isEmpty {
        if case .dropped = input.yield(.incoming(bytes)) { input.finish() }
      }
      if finished || error != nil || bytes?.isEmpty != false { input.finish() }
    }
  }

  private static func write(_ packet: String, to connection: NWConnection) async -> Bool {
    let data = Data((packet + "\n").utf8)
    return await withCheckedContinuation { reply in
      connection.send(content: data, contentContext: .defaultMessage, isComplete: false,
        completion: .contentProcessed { error in reply.resume(returning: error == nil) })
    }
  }
}
