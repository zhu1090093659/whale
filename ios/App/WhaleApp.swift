import RemoteKit
import SwiftUI
@main
struct WhaleApp: App {
  @State private var model = AppModel()
  @UIApplicationDelegateAdaptor(PushRegistrar.self) private var push
  @Environment(\.scenePhase) private var scenePhase
  var body: some Scene {
    WindowGroup {
      root
        .environment(model).environment(push)
        .task {
          push.attach(
            store: { model.store },
            account: { model.account },
            open: { model.open(url: $0) },
            log: model.log,
            teamToken: { token in await model.team.registerPushToken(token) },
            teamPush: { target in model.team.handlePush(target) },
            refresh: { reading in await model.readFactsAfterPush(reading) },
            hostHolding: { session in await model.hostHolding(session) })
          await push.start()
          await model.start()
        }
        .onOpenURL { model.open(url: $0) }
        .onChange(of: model.account.isSignedIn) { push.resync() }
        .onChange(of: model.store.credential) { push.resync() }
    }
    .onChange(of: scenePhase) { _, phase in
      switch phase {
      case .active:
        model.store.foregrounded()
        model.flushSharedSnapshot(reason: "scene active")
        push.resync()
      case .background:
        model.store.backgrounded()
        model.flushSharedSnapshot(reason: "scene background")
      case .inactive:
        model.flushSharedSnapshot(reason: "scene inactive")
      @unknown default: break
      }
    }
  }
  @ViewBuilder private var root: some View {
    if model.account.isSignedIn {
      RootView()
    } else { SignInView() }
  }
}
