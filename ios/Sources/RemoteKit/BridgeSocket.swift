import Foundation

protocol BridgeSocket: AnyObject, Sendable {
  var maximumMessageSize: Int { get set }
  var taskIdentifier: Int { get }
  var closeCode: URLSessionWebSocketTask.CloseCode { get }
  var closeReason: Data? { get }
  var response: URLResponse? { get }
  func resume()
  func cancel(with closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?)
  func send(_ message: URLSessionWebSocketTask.Message) async throws
  func receive() async throws -> URLSessionWebSocketTask.Message
}

extension URLSessionWebSocketTask: BridgeSocket {}
