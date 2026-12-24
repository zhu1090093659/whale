import Foundation
import RemoteKit
import WidgetKit

/// One render of one widget: when this process looked, and what it found.
struct WhaleTimelineEntry: TimelineEntry {
  let date: Date
  let state: WidgetSnapshotState
}

/// The one provider both cards use: one read, one entry, one fifteen-minute appointment.
struct WhaleTimelineProvider: TimelineProvider {
  func placeholder(in context: Context) -> WhaleTimelineEntry {
    WhaleTimelineEntry(date: .now, state: .neverWritten)
  }

  func getSnapshot(in context: Context, completion: @escaping (WhaleTimelineEntry) -> Void) {
    completion(WhaleTimelineEntry(date: .now, state: WidgetSnapshotReader.read()))
  }

  func getTimeline(
    in context: Context, completion: @escaping (Timeline<WhaleTimelineEntry>) -> Void
  ) {
    let entry = WhaleTimelineEntry(date: .now, state: WidgetSnapshotReader.read())
    completion(Timeline(entries: [entry], policy: .after(Date().addingTimeInterval(15 * 60))))
  }
}
