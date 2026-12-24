import RemoteKit
extension AppModel {
  var sessionRun: SessionRun {
    SessionRun(
      sessions: store.sessions,
      liveTurnSessionID: liveTurnSessionID,
      subagentRunningChildIDs: subagentRunningChildIDs,
      jobs: backgroundJobs)
  }
  private var liveTurnSessionID: String? {
    guard store.turnRunning else { return nil }
    return store.selectedSessionID
  }
  private var subagentRunningChildIDs: Set<String> {
    Set(store.threads.threads.filter { $0.state == .running }.map(\.childID))
  }
  private var backgroundJobs: [JobView] { jobs.jobs }
}
