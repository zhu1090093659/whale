# Agent Note: 失败横幅跟着它那条 socket 一起消失，一次刷新只发一帧

Status: implemented

## Problem

真机与模拟器上都出现了同一句话：链接标记是绿的、名册正画着 654 行，横幅还在说"名册没读到 / `session.list timed out`"（改前截图（`docs/evidence/2026-10-18/ui-2026-10-18-stale-failure-after-reconnect-before.png`））。两个原因叠在一起：

- **失败没有主人**。`errorMessage` 只有一个格子，写入之后只在下一次**成功**的名册读里被清空。socket 断掉再连上时没人动它，于是上一根 socket 上挣来的超时，被当成当前链接的事实继续挂着——一直挂到新 socket 上那轮 10–16 秒的读把回答拿回来为止。
- **一次刷新发两帧**。`link.isLive` 与 `paired` 两个边在同一次更新里都会触发名册页的 `loadRoster()`，两端各发一帧 `session.list`（真机日志里成对出现：id 2/3、14/15）。慢宿主上两帧都超时，横幅写两次；一帧超时、另一帧成功时，那句失败描述的是一件已经没有东西在等的事。

## Decision

- **失败属于它所在的 socket**：`SessionStore.adoptLink` 在"从未 live 变成 live"的那一刻清掉 `errorMessage`，并写一行 `the link is live again; the failure from the old socket is withdrawn`。仍然为真的失败会在这一轮重问里拿回来——每个读者都盯着这个边，所以清掉不会藏住东西。同一根 socket 上再报一次 live 不清，那条失败还是当前链接的事。
- **一次刷新一帧**：`refreshSessions()` 记住在飞的 `rosterRead`，后来的调用者 `await` 同一份读，不再发第二帧。这也是"下拉刷新时已经有一份在跑"唯一说得通的语义。
- 两条规则都用测试钉住（`RosterReadTests`）：把实现退回去，前两个用例立刻失败，而"同一根 socket 上的失败仍然留着"那个用例在改前改后都通过——它守的是别把清空范围放大。

## Alternatives considered

- **给横幅加时限、自动过期**。横幅是被人读的句子，不是定时器；过期会造出"刚刚失败但已经自己消失"的状态，而这里真正要区分的是"这条失败属于哪根 socket"。
- **给错误打上 link generation 号，渲染时比对**。等价，但要把世代号从 store 一路穿到 presenter；清在发生时比清在渲染时少一条状态、少一处误判。
- **只在成功读时清（原状）**。慢宿主上新 socket 的第一份答案要 10–16 秒，横幅在这整段时间里都在撒谎，而这正是这张截图。
- **在 `loadRoster()` 里去重（改 App 层）**。去重会被每个调用点各写一遍，而且它本来就该是 store 的语义：一次刷新对应一帧。

## Consequences

- 横幅现在只描述当前这根 socket 上的最近一次尝试：真的超时照样出现（live socket 上真实超时的截图（`docs/evidence/2026-10-18/ui-2026-10-18-timeout-on-the-live-socket.png`）），链接换了一根就消失（改后截图（`docs/evidence/2026-10-18/ui-2026-10-18-stale-failure-after-reconnect-after.png`））。
- 名册刷新对宿主是一帧而不是两帧（A/B 的桩桥日志（`docs/evidence/2026-10-18-failure-outlives-its-socket.log`））：慢宿主上少一半的重复负载，也少一半能被误报的超时。
- 仍然只有**一个** `errorMessage` 格子：两个不同方法同时失败时，屏幕上留的是后到的那个。这次没有动这条设计。
- 横幅的措辞没改：名册明明在屏幕上（缓存）时它仍说"名册没读到"。那句话属于 presenter 的文案，不是这次要修的时序问题。
