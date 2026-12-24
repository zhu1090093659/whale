# Agent Note: live rows wear their turn, and following is judged on both paths

Status: implemented

## Problem

真机一次会话里两个症状，共用同一个观察窗口（`session-817413cb-41d4-4da6-9d87-14f425209784`，2026-10-19 10:22–10:24，iPhone 17）：

1. **Turns 面板显示 20 turns，宿主只有 1 轮。** 宿主记录里 `turn/start` 与 `turn/end` 各 1 次，96 条带 `data.turn` 的 entry 全是 1。App 自己的日志（设备容器 `Documents/`）写着 `snapshot(open) -> 20 rows, lastSeq=121, 1 turns`：基线算对了。随后 19 行由 `session.delta` 追加进来，锚点被顶到 20。按 App 的投影复算，第 16 个锚点落在 `{"code":"\nconst [flags, persist] = await Promise.all([…` 那一行，第 20 个落在 `<path>/private/tmp/uishots/smoke-roster.png</path>`，与截图逐项一致——即"一行一轮"。
2. **手指上滑离开底部后「Jump to the latest」经常不出现。** 关闭跟随的动作只在几何派生 Bool 发生变化的那一次判定，并且要求同一瞬间 `operatorScrolling == true`。两个状态由两个修饰符写入，SwiftUI 不保证先后；首帧越界被判成"页面自己落后"，派生值此后一直是 false，同一手势内不会再判定。结果是控件不出现、`followsTail` 仍为 true，新 delta 继续把人拽回底部。

第一个的根因在 wire：`session.delta` 帧不携带 turn（真机日志实测 `{"m":"session.delta","p":{"kind":"reasoning","text":…,"blockIndex":0}}`），所以 `TranscriptStreaming` 追加的行 `turn` 全为 nil；`TurnAnchors.turnKeys` 对"无编号且后面也没有编号行"的行逐行 `previous + 1`，一行因此成为一轮。

## Decision

1. **新增 [TurnCursor](../../../../ios/Sources/RemoteKit/TurnCursor.swift)：把宿主编号穿到流式行上。** `rebase(maxTurn:)` 在 transcript 被整体替换/合并/前插处采用窗口里的最大编号；`fold(usageTurn:)` 让 `usage` delta 的宿主权威号覆盖本地猜测；其余 delta 用 `current` 落行并置 `insideTurn`；`turn-end` 清 `insideTurn`；本机发 prompt 走 `openedTurn()` 自增并把号写进乐观行。`SessionStore` 的 11 个 transcript 落地路径都调用同一个私有 `rebaseTurnCursor()`。
2. **`TurnAnchors.turnKeys` 只加一条兜底**：整段没有任何编号时全部归一轮，而不是逐行加一。带编号行与"向后看取下一行为准"的既有规则未动。
3. **新增 [ScrollFollow](../../../../ios/Sources/RemoteKit/ScrollFollow.swift)：规则不变，换掉它被问的时机。** 页面的相位回调与几何回调各自把手里的事实喂给 `reconcile(atTail:operatorMoving:)`，因此任一条通路丢了判定都会被下一次重判补回来。为此新增 `atTail` 这个只存"最近一次几何测量"的状态。
4. **`.tracking` 不再算"操作者在移动"**：只留 `.interacting` 与 `.decelerating`。手指按下尚无位移，此时 pin 落后属于"页面跟不上自己"，不是离开尾部。

## Alternatives considered

- **在桥上给 `session.delta` 补 `turn`**：这是治本，但桥在 DSH 运行时里，不在本仓；本仓单边改 wire 只会让手机与宿主各说一套。放弃。
- **只改 `TurnAnchors`：无编号行并入上一轮**（不动 store）：本轮实测会把 1 轮显示成 4 轮（基线 1 + 三条轮内 harness 通知），数字仍然错。放弃。
- **用"人的 prompt"当开轮判据**：两条通路都拿不到可信 actor——durable entry 只有 `data.source.kind`，live delta 连 source 都没有。放弃。
- **live 行一律并入上一轮、等下一次基线纠正**：人自己那条 prompt 会暂时落进上一轮，"跳到某一轮"在流式期间失去它自己的锚点。放弃。
- **给跟随加阈值或自愈计数**：距离仍然分不清手指与布局，2026-10-17 已经证明猜法是错的（[尝试与撤回](../../rejected/bug-fix/2026-10-17-hold-the-chosen-turn-while-streaming.md)）。放弃。
- **把相位→bool 的映射搬进 RemoteKit 以便单测**：会迫使 RemoteKit 依赖 SwiftUI。放弃，映射留在视图里，规则留在包里。

## Consequences

- **多开一轮的代价一**：`liveUserMessage()` 的判据是"上一轮是否已结束"，所以轮结束紧跟的一条 harness 通知会多开一轮；下一次基线 `rebase` 把它抹掉。
- **代价二**：翻历史页会触发 `rebase` 并把 `insideTurn` 置 false，一轮进行中翻页时其后的通知可能多开一轮，由下一条 output delta 或下一次基线修正。
- **代价三**：从未对齐过基线就发 prompt，乐观行穿 0（宿主记 1），等基线。
- `rebase` 在 `maxTurn == nil` 时保留旧号，避免缓存或没有编号的窗口把已知号清掉；send 失败撤回乐观行后也 `rebase` 一次，否则 cursor 上已自增的号会让下一次 prompt 多一位。
- 面板入口不再按"超过两轮"隐藏（改成"只要有一轮"）。诚实计数之后，尾部窗口常常只有一两轮，那条阈值会让入口消失；而整个历史只有打开面板才会往前翻，入口一消失，计数就永远停在窗口自带的轮数上。
- 跟随侧：`.tracking` 排除后纯点按不再能关门；越界若发生在按下期间，由随后的 `.interacting` 用已存的 `atTail == false` 补判。
- 残余未变、本轮不动：点状态栏"滚到顶部"是程序化滚动，相位 `.animating`，按设计不关门，下一次增量会把视口拉回底部。
- `atTail` 与 2026-10-18 删掉的 `reachedTail` 不是一回事：后者承载收敛规则（别把一次失败的 pin 读成操作者离开），前者只存最近一次测量，判断只有一处。
- 本条不改 2026-10-18 那条决策的规则（[finger-only gate](2026-10-18-follow-closes-only-on-a-thumb.md)），只改它的判定时机；两条记录互链。

## Evidence

- `make test`：518 tests / 73 suites 通过。新增 `TurnCursorTests`（8 例，含"20 行基线 + 19 行流式追加 → 1 个锚点"的复现、轮末 prompt 开新轮、轮内通知不开新轮、`fold` 覆盖猜测号、合并不覆盖已有号）、`ScrollFollowTests`（5 例，含"丢一次判定后必须被下一次重判补回"）、`TurnAnchorsTests.unnumberedWindowIsOneTurn`。
- `make structure` 通过。
- store 级用例（`TurnCursorTests`，接线层而不是纯类型）：20 行基线（1 条无编号 prompt + 19 条 `data.turn = 1`）再喂 19 条真实形状 delta（reasoning/text/tool-call/tool-result 各 4 组 + 轮内 1 条 user-message）→ 39 行、`dropFirst().allSatisfy { $0.turn == 1 }`、锚点 1 个；另一条 output → `turn-end` → `user-message` → 22 行、末行 turn 2、锚点 2 个。
- 反向对照：临时摘掉 `SessionStore` 里 `.text` 分支的传号，第一条用例立刻在行级断言上红，说明它不是空转；同时暴露一件事——只漏接一处时锚点数仍是 1（漏掉的行被 `TurnAnchors` 向后解析回原轮），所以抓"漏接一处"靠的是行级断言，不是锚点数。
- 真机（`iPhone`，iPhone 17 / iOS 27.0）：Debug 包构建后 `devicectl` 安装并启动两次；打开本机正在跑的会话时日志是 `snapshot(open) -> 49 rows, lastSeq=714, 2 turns`（同一时刻宿主记录里 `turn/start` 已 3 次，窗口内 2 个回合外壳）。这台设备没有截图服务，流式期间的锚点数没有在设备上量化——那条链的证据是上面两条 store 级用例，不是截图。
