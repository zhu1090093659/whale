# Agent Note: 流式增量按帧档位合批，界面刷新与线路到达率解耦

Status: implemented

## Problem

用户的要求是"优化流式传输、控制一下速度，让界面更稳、展示更丝滑"。勘察后确认这不是观感措辞，而是一条可定位的机制：客户端把线路的到达率直接当成刷新率。

- 每来一条 `session.delta`，`SessionStore.apply(seq:topic:payload:)`（SessionStore.swift:717-790）就在主 actor 上就地改 `transcript`；`@Observable` 于是在每次增量后唤醒一次视图。
- 视图正文是 `ForEach(Array(model.store.transcript.enumerated()), id: \.element.id)`（SessionDetailView.swift:627），每次 body 求值都为整条 transcript 新建一个 enumerated 副本，并对每一行调 `TopicThreadAnchors.under(index, …)`（O(行数 × 线索数)）。
- 流式行正文走 MarkdownUI 的 `Markdown(text)`（SessionDetailView.swift:2030、2130），每来一个增量就把整段正在增长的文字重新解析一遍。
- 全链路没有任何 throttle/coalesce。所以刷新频率由模型的 token 速度决定，而它并不知道这台手机一帧能解析多少。

第二条线索是行身份：行是按下标来画的，而历史往回翻页会在数组头部插行（SessionHistory 的 `insert(contentsOf:at:0)`）。下标当身份在那里本来就会错位，只是此前没有被流式路径暴露出来。

## Decision

**闸门放在 `SessionStore` 内部，只拦纯文本增量。** `StreamCadence.swift` 承载"多久刷一次"这一件事，`SessionStore` 承载"什么必须等、什么不等"：

- 只有解析成 `.text` 与 `.reasoning` 的增量进 `StreamBuffer`；其余 kind 一律结构性，进 `switch` 之前先 `landStreamBuffer`，因此工具行、工具结果、提示语、turn-end 都不等 tick。
- store 自己的替换动作同样先落地：快照与增量合并、历史页、缓存行、fixture 基线、interrupt 收尾、`send()` 追加用户行之前。换会话（`open`）与关会话直接丢弃缓冲——那些行属于即将离开的页面。
- 档位按"正在增长的流式行字符数"选：不超过 2,000 字符 16ms、2,000 到 20,000 33ms、超过 20,000 50ms。档位在一次 burst 打开时选定，后续增量不重排——一个每来一条就重排一次的 tick 在永不暂停的流下会被饿死，而那正是刷新上限要防的场合。
- 一次 tick 只做一次行列表成员变更（`Array.applyStreamBatch`）：同 kind 相邻先拼接，换 kind 走 `appendStreaming` 原有的收尾规则，所以一段回答、一段思考、一段回答仍落成三行，不会粘字。
- 时钟可注入（`StreamTickScheduling`），生产唯一实现是 `LiveStreamTicker`（一个 sleep Task）。理由是"增量落在 tick 上而不是落在到达时"是一条关于时间的断言，测它不该靠 sleep 真实时间。

**视图侧同时改，因为行身份的那条缺陷就在这条路径上：**

- 行改按 `TranscriptItem.id` 画（`ForEach(model.store.transcript)`），enumerated 副本消失，头部插行不再错位。
- 锚点改为按行 id 分组一次（新增纯函数 `TopicThreadAnchors.byRowID`，既有 `place/under/trailing` 一字未动），行内是 O(1) 查表。
- `placements` 在同一次 body 里只求值一次，两处用处共用。

**证据通道：** DEBUG 下每次 flush 打一行自足的 `STREAM flush reason=… merged=… chars=… tier=…ms row=…`，release 编译不进去（`strings` 在 release 产物里查不到该串，debug 测试二进制里有 7 处）。

## Alternatives considered

- **在视图层节流**（用户访谈里被否掉的一项）。store 仍逐条改数组，每次增量都会触发 `@Observable` 的通知与观察者广播；通知成本省不掉，而且"什么时候刷"会变成视图各自的私事。落选：闸门属于数据路径，不属于某一次绘制。
- **改宿主侧的发送节奏（降频或攒包）。** 客户端零改动，但节奏由一个不该知道屏幕的组件决定，并且会连带影响所有别的客户端。落选。
- **流式期把正文降级为纯文本、结束后再整段转 Markdown。** 能省下最大的一块解析成本，但流式期与结束的一次观感切换是本轮没有证据支撑的赌注。落选（留作拿到真机帧时间后的一条独立决策）。**这条未决已于 2026-10-22 结掉**：见 [会话界面的 UI 帧时间车道](../testing/2026-10-22-session-ui-frame-lane.md) —— 真宿主回合的 48 条单次落盘区间中位 0.214–0.265 ms、不随行长度放大，`transcript-body` 中位 0.023 ms，「整段重解析吃掉一帧」没有发生；叠加用户明确不接受任何格式跳变，这条分支否决，不是暂缓。
- **每个增量都重排 tick（真正的 trailing debounce）。** 永不暂停的流会让 tick 一直往后推，一行字可能几分钟不落盘。落选：刷新上限的目的是限制队列，不是延迟到安静为止。
- **固定 60Hz 或固定 30Hz。** 用户在访谈里选了自适应：短行按帧刷，长行按解析能力退档。落选的是两档固定值，因为行长大到两万字符时每帧一次整段重解析只是把工作排进队列。

## Consequences

**同机 release 基准（`make bench`，本机实测，不是引用）：**

- 连续 text 增量 500 条：`stream-text-500` 中位数 0.1030 ms（500 次 transcript 写）对 `gated-text-500` 0.0100 ms（1 次写），约 10.3 倍。
- 交错 burst（100 条 text 各被结构性增量隔开）：`stream-500-events` 1.1013 ms 对 `gated-500-events` 1.1147 ms，即每条事件多一次缓冲数组追加的固定开销 +0.0134 ms（typical）/+0.066 ms（tail）。这一列量到的是闸门的成本；收益在上面那一对连续 text 上。
- 离线门禁 `make check` 全绿：577 个测试、82 个套件；新增 `stream gate` 9 条用例全部用假时钟，不 sleep。既有测试一条未改。

**真机证据（iPhone 17，真实宿主经中继，两轮真实流式回合）：**

- 主证据是一轮 12,967 字符的回答，73 秒内到齐：`STREAM` 行 491 条，合并掉的增量合计 **10,966 条**，即视图写入次数从改动前应有的 10,966 次降到 491 次（约 22 倍）。单次 flush 最多合并 169 条增量。
- 档位在主回合里的分布：95 条 `tier=16ms`、396 条 `tier=33ms`——行越过 2,000 字符后闸门确实换挡。
- **50ms 档当时未触发**：这一轮回答以 `reason=completed` 结束在 12,967 字符，没有到达 20,001 这个档位边界。**阈值决定保持 20,000 不动**（用户 2026-10-19 选定）：这一点上我们没有"单块超过两万字符"的真实样本，也没有帧时间证据说 33ms 那档撑不住，所以第三档按护栏保留、不按未复现的情形下调，避免为不存在的用户路径把长行的刷新从 30Hz 降到 20Hz。会推翻它的证据只有两条同时成立：出现真超过两万字符的单块，且该块在 33ms 档下让滚动或输入出现可感知迟滞。
- **2026-10-27：判据一被满足了，判据二仍然缺席，所以决定不变。** 换了一条要「至少两万四千字符」且禁用工具的提示词后，Duo 模拟器上 9 个真实宿主回合里 8 个的最大行超过 20,000（最大 25,475），`tier=50ms` 第一次在真实流量上触发（50 ms 臂 56 条、收紧到 10,000 的对照臂 142 条）。但判据二在本平台**测不到**：Hitches 仪器不支持模拟器（`Hitches is not supported on this platform`），`scrollDecelerationMetric` 空样本，合成手势按 [Remote/README.md](../../../../ios/README.md) 的口径不做数；能拿到的单次落盘区间不随行长放大（>20k 桶中位 0.162 / 0.188 / 0.192 ms，三个臂），滚动动画在 33 ms 臂上还更短 —— 方向都不支持下调。缺的那台仪器是真机的 hitches，而真机本轮 0 次（锁屏 `Code=-3`）。原始样本与两次先写预测的负向对照见取证记录（`docs/evidence/2026-10-27/stream-tier-over-20k.md`）。
- 结构性截断在两次回合里共出现三次（`reason=tool-call`、`reason=usage`），即工具到达时缓冲先落地、再处理工具行，与单测断言的行为一致。
- 流式中途的页面（头部 `running` 标记、正文停在段落中间、输入框被"a turn is running"锁住、发送键换成停止键）：`docs/evidence/2026-10-19/2026-10-19-stream-mid-shot.png`。
- 采集方法：`scripts/measure-device.sh`（Debug 包 + `--console`），会话由 `-WhaleSession` 指定并核对过 `AUTO auto-open` 行。已知的两次乌龙不要重演：第一次没核对该行，手机打开的是启动缓存里上次的会话；`-WhaleSession` 只在配对成功那一步之后才执行，`AUTO auto-pair -> false` 时整段驱动会停在那里。

**已知限制（都写在这里，不藏在代码注释里）：**

- 基准车道测不到 SwiftUI 层。三档间隔是按帧预算推导的，没有设备帧时间背书；"更丝滑"这件事本仓目前只能给出刷新次数与行解析成本的间接证据。
- 每次 body 求值仍有恰好一次 O(行数) 扫描：`TopicThreadAnchors.place(_:in:)` 为全部行建一张 seq→下标表（改前同一次 body 做两次）。另有一处既有的 O(线程数) 热点：每行 `rowThread(forCall:)` 调 `store.thread(forCall:)`，实现是 `threads.first { … }`（SubagentThread.swift:294-297）。两者都不在本轮边界内。
- DEBUG 下的 `arm*ForAutomation` 系列（SessionStore.swift:2521-2632）直接改 transcript、不过闸门。它们在 release 里编译不进来，只在自动化臂架上可达。
- 真机高吞吐下 tick 实际被推迟多久没有测量；单测覆盖的是排期与切分，不是竞争。

**相关：**

- 基准车道的口径与"SwiftUI 层测不到"这条边界：[四条用户路径的无头性能基准](../testing/2026-10-17-performance-benchmark-lane.md)
- 帧上限与分页的规模裁定（本记录不改变它）：[帧预算与历史分页的规模裁定](2026-10-16-frame-budget-and-history-paging.md)
