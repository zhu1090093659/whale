#if DEBUG
import Foundation
import RemoteKit
@MainActor
enum Automation {
  static func run(model: AppModel) {
    guard let token = UserDefaults.standard.string(forKey: "WhaleBootstrapToken"), !token.isEmpty else { return }
    model.log.write("AUTO", "armed bootstrap token pair")
    Task {
      let deadline = Date().addingTimeInterval(30)
      while !model.store.link.isLive, Date() < deadline { try? await Task.sleep(for: .milliseconds(100)) }
      let paired = await model.pair(withCode: token)
      model.log.write("AUTO", "auto-pair -> \(paired)")
    }
  }
}
#endif
