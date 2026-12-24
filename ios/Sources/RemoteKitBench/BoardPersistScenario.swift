import Foundation
import RemoteKit

extension Scenarios {
  /// The disk half of one adopted `board.snapshot` answer.
  ///
  /// 用户操作: 任务板读到一条 `board.snapshot` 答案，把它采纳成屏幕上的板；同一条答案还要
  ///           写进本机的启动缓存，下次冷启动才有东西先画。
  /// 工作量: 一张 300 张卡的任务板 —— 整板 JSON 编码、两次同目录原子写（body 与 meta）、
  ///         再把 meta 读回来数它的字节。
  /// 计时区间: `LaunchCache.write(.board, …)` 加一次 `LaunchCache.meta()`。这就是一枚
  ///           被采纳的 body 原来在 main actor 上同步做完的那两件事（BoardStore 的
  ///           `persistBoardBody` 曾整段在这里跑），所以这一列问的是「每次采纳要把多少
  ///           磁盘工作搬离主线程」。
  /// 排除了什么: 任务板 body 与临时目录的构造（在 `prepare` 里，启动时钟之前）、1 次不计数
  ///             warm-up、聚合与打印、以及收尾删目录。
  ///
  /// 为什么是控制列而不是前后对照: 这条 lane 驱动不了 `BoardStore.load()`（它要求
  /// `MainActor`，而 `main.swift` 是同步的顶层代码），所以这里量的是被搬走的那段工作本身 ——
  /// 它的大小不随修复变化，变的是它还在不在主线程上。落地后主线程那一段的时长由
  /// `BoardStoreTests` 的 flush 约定与代码形状证明，不在这一列里。
  static func boardPersist() -> PathReport {
    var report = PathReport(
      title: "路径 6 · 任务板落盘（无头代理）",
      userAction: "任务板收到一条 board.snapshot 答案并采纳；这条答案要写进本机的启动缓存",
      workload: "300 张卡：整板 JSON 编码 + 两次同目录原子写（body 与 meta）+ 一次 meta 读回",
      timedRegion: "LaunchCache.write(.board, …) + LaunchCache.meta().entry(.board)",
      excluded: "board body 与临时目录的构造、1 次不计数 warm-up、聚合与打印、删目录",
    )

    let directory = FileManager.default.temporaryDirectory
      .appendingPathComponent("whale-bench-board-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let cache = LaunchCache(directory: directory)
    let cards = Fixtures.boardCards(count: 300)
    let payload = Fixtures.boardBody(revision: 4_182, cards: cards)

    let result = measure(
      prepare: { (cache: cache, payload: payload, rows: cards.count, token: "bench-base-4182") },
      exercise: { state in
        _ = state.cache.write(.board, payload: state.payload, rows: state.rows, token: state.token)
        _ = state.cache.meta().entry(.board)?.bytes
      }
    )
    let bytes = cache.meta().entry(.board)?.bytes ?? 0
    report.auxiliary.append(Series(
      scenario: "board-persist",
      scale: "300",
      samples: result.samples,
      notes: [
        "cards=\(cards.count)",
        "bytes=\(bytes)",
        "writes=2",
        "perCardMs=\(String(format: "%.5f", Stats.median(result.samples) / Double(max(1, cards.count))))",
      ]
    ))
    report.diagnostics.append(
      "一枚被采纳的 body 的价格: 中位数 \(String(format: "%.4f", Stats.median(result.samples))) ms"
        + "（\(cards.count) 张卡、\(bytes) 字节、两次原子写），随板的大小线性。"
        + "这笔工作原来整段跑在 main actor 上，就在 socket 的循环里；现在它在 BoardStore 的"
        + "一条串行后台链上，答案本身不再等它。"
    )
    return report
  }
}

extension Fixtures {
  /// `count` 张任务板卡片，形状是一个真板子会有的那样: §12 的必填字段加一两个可选的。
  ///
  /// 卡片正文写得比讨论用的短一些 —— 这里量的是编码与写盘，不是摘要的排版。
  static func boardCards(count: Int) -> [JSONValue] {
    (0..<count).map { index in
      .object([
        "id": .string(String(format: "card-%04d", index)),
        "title": .string("把第 \(index) 张卡的落盘从主线程搬走"),
        "status": .string(["todo", "doing", "done", "backlog"][index % 4]),
        "description": .string(
          "一行说明，长度大致是真板上的一条注释: 采纳的 body 要编码、要写两次、要读回一次。"),
        "createdAt": .int(1_760_000_000_000 + index * 1_000),
        "updatedAt": .int(1_760_000_000_000 + index * 2_000),
        "tags": .array([.string("optimization"), .string("board")]),
      ])
    }
  }

  /// 一条完整的 `board.snapshot` 答案体：`{snapshot: {revision, tasks}}`，外加 §15 的 base。
  static func boardBody(revision: Int, cards: [JSONValue]) -> JSONValue {
    .object([
      "snapshot": .object([
        "schemaVersion": .int(6),
        "revision": .int(revision),
        "tasks": .array(cards),
      ]),
      "token": .string("bench-base-\(revision)"),
    ])
  }
}
