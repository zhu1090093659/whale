# Agent Note: 看板线路的探针落到本仓 scripts/board-probe.mjs

Status: implemented

## Problem

§12 的任务看板扩展（[protocol-v1.md](../../../../docs/protocol-v1.md)）只能靠原始帧排障：能力是否声明、未配对回什么码、
`board.apply` 的 `board-refused` 是不是宿主原文、`board.changed` 到底有没有投递，四个问题的答案都只在线上，不在类型里。
本仓已有的 [ios-probe.mjs](../../../../scripts/ios-probe.mjs) 只练名册面（`hello` / `session.*`），拿它验看板要先改脚本；
临时在 /tmp 里写一段 websocket 又不可复用，下一次真机排障要从零再来一遍。

## Decision

新增 scripts/board-probe.mjs (`scripts/board-probe.mjs`, retired)，与 `ios-probe.mjs` 走同一条配对路径：从宿主
loopback 路由 mint 一次性 bootstrap token、P-256 `pair.begin`/`pair.finish`、然后**在同一个 socket 上**调方法
（`pair.finish` 就地升级连接，真机依赖的正是这一点）。差别只在方法选择的方式：

- 位置参数是步骤，不是方法名：裸名按 `{}` 调；`apply:<json>` 发 `board.apply`（同一 `requestId` 连写两次就是幂等验证，
  换新键就是"允许第二张卡"）；`wait:<ms>` 挂住 socket 打印推来的帧——主题不会重放，只有连着才看得到。
- 能力是**声明**不是协商：`PROBE_CAP=` 留空即模拟"写在看板之前的老客户端"，看板方法应当 `unknown-method`；
  `PROBE_PAIR=0` 停在 `hello` 之后，验未配对一律 `unpaired`。
- 帧默认整帧打印（`PROBE_FULL=0` 才截断）：回包信封自己就是证据，摘要会把缺陷藏起来。

## Alternatives considered

**扩展 `ios-probe.mjs`。** 那个脚本已经在 780 行上下，且它的分支是按名册形状写的（`walk=`/`scan`/`titles=`）；
把看板塞进去会让两份互不相关的排障面互相牵制，而看板探针要的"重复同一帧验幂等"在它的参数模型里表达不出来。

**只在 /tmp 写一次性脚本跑完就删。** 首次验证确实只需要它能跑，但 §12.6 的三条已知限制（快照无分页、主题只带 revision、
选项每次要重取）都是真机上才会撞到的，撞到时手里没有可重复的帧打印工具，等于把这次的排障成本推给下一个人。

**用单测替身验这一段。** 桥与插件的单测已经把注册表、能力判据、幂等表覆盖了；这里要验的恰恰是"真宿主上三行都挂载之后
线路通不通"，替身结构性地答不了，所以探针不进 CI，只作为人手排障工具留在仓库里。

## Consequences

- 探针要求一个已配对可达的宿主：`BRIDGE_ORIGIN` 指错了它只会报 `pair/token` 状态码，不会自己发现宿主。
- 它不提交任何看板状态，但 `apply:` 步骤会真写宿主 ledger——用它验幂等时用的标题要带唯一标记，避免污染真实看板。
- 它不替代 §12 的契约测试；方法表与主题名仍以 `packages/dsh-task-board-remote/src/protocol.ts` 为唯一来源，
  那边改名时这里要跟着改，否则探针会以 `unknown-method` 的形式发现漂移。
