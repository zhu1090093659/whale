# Agent Note: 会话栈一次只装一屏，返回只有一个去处

Status: implemented

## Problem

通知中心里逐条点通知，从会话页返回时退回来的不是名册，而是上一条通知打开的那个会话。

根因不在通知：通知只交出一条 `whale://session/<id>`，落地由 [AppModel.landOnSession](../../../../ios/App/AppModel.swift) 写成 `pendingSessionPush`，shell 拿它在**已有的栈上再 append 一层**。所以一条会话栈可以越点越深，而左滑、返回键、系统返回按钮都只弹一层——弹回来的是上一个会话；名册从第一层起就被压在下面，永远不是下一站。

2026-10-27 在真机 iPhone 17 上复现（`scripts/measure-device.sh` 的两个 DEBUG 驱动，两条落地走的是通知点按之后同一条 `pendingSessionPush`）：

    t=+0.295s NAV push session-… branch=compact path=1 roster=holds
    t=+0.302s NAV path 0 -> 1
    t=+1.593s NAV push session-… branch=compact path=2 roster=no
    t=+1.604s NAV path 1 -> 2

## Decision

**一条会话栈装的是"现在读的是哪个会话"，不是"读过哪几个"。** 层数恒为一层，这一层的根是名册，所以返回只有一个去处。

- 入口一个：[RootView.openSession(_:)](../../../../ios/App/RootView.swift) 用 `sessionPath = NavigationPath([id])` **写**这条栈，不再 append。
- 2026-10-31 起，`pendingSessionPush` 那一条落地先过一道前置闸：`RootView.holdPush` 在 id 不在名册里时读一次名册，再挂起推入。规则本身（一个入口、一层）没变，理由见 [账本行上的会话 id 就是进会话页的门](2026-10-31-run-ledger-sessions-open.md)。
- 三类落地共用它：通知与 `whale://session` / `whale://answer` 的 `pendingSessionPush`（`flushHeldPush`）、名册行点击、新建与 fork 之后打开子会话。名册不再持有栈本身——[SessionListView](../../../../ios/App/SessionListView.swift) 收到的是 `openSession: (String) -> Void`，层数这条规则只有一处实现。
- 分栏（折叠屏展开、iPad）同一条规则：右列只画一个会话，点另一行是换一屏，不是叠一屏。
- 同一条通知重复点不会把已经在顶上的页再推一遍：`NavigationPath` 相等时不产生跳转。
- 替换不新建页（目的地是同一屏，只是 `sessionID` 变了），所以 `onAppear` 那一条日志在替换时是沉默的；`openSession` 自己记一条 `replaced the page under …; stack=1`，让"上一屏被换掉"在日志里可读。

## Alternatives considered

**给会话页做"返回到根"的自定义返回键，并接管左滑手势。** 落选：系统手势与 `NavigationStack` 的 pop 绑在一起，接管它等于把平台已经做对的一件事自己做第二遍；而且根因是栈深了，不是返回键指错了。

**保留 append，落点之前先清空再推。** 落选：两次写同一个 `@State` 只渲染一次，效果与一次赋值相同，却多出一条能读错的路。一次赋值把结论写死。

**只修通知落地，名册行点击保持 append。** 落选（用户 2026-10-27 明确选择）：手机上行点击时栈本来是空的，两种写法行为一样；但分栏里列表一直在屏幕上，append 会让右列也叠出一层，"返回回到列表"这条规则在折叠屏上就不成立。规则不分形态。

**把这个规则抽进 RemoteKit 做成可单测的纯函数。** 落选：规则只有一个结论（一层、元素是 `id`），而 `NavigationPath` 是 SwiftUI 的值；抽出去要多一层翻译才对得上，真正需要固定的是"只有一处实现"，由 `openSession` 一个入口满足。

## Consequences

- 左滑、返回键、系统返回按钮在任何入口之后都落到名册；上一条通知的会话不会从返回的路上冒出来。
- **分栏里的阅读历史没有了**：连点两行，右列不再保留上一个会话。这正是这次要的；将来若要"右列有历史"，得先回答它与"返回必回列表"的冲突。
- 线程页不受影响：会话页用 `.navigationDestination(item: $openThreadSessionID)` 把子会话推在自己上面，那一层不在 `sessionPath` 里，返回回到父会话——与"栈里只装一屏会话"不矛盾。
- **未验证的一处交互**：落地时若顶上那一屏是会话页自己推上去的线程子会话，替换会把父页与线程页一起换掉（旧写法在那种情况下是"链接落空、停在原页"）。新的结果更符合"点通知就去看那一屏"，但这一条只有代码路径、没有设备证据，下一轮碰线程页时可以顺手取。
- Agents tab 的 `squadPath` 还是老样子（`SquadsView` 自己 append）。它没有深链落点，本轮不动；同样的形状哪天有了第二条落地，一并收进这条规则。
- 修复后的同一序列（真机 iPhone 17，2026-10-27）：三次落地全部 `path=1`，其中两次记 `replaced the page under …; stack=1`，跟着的 `session.snapshot` 分别向 `session-commands-fixture` 与真实会话发出——新页确实开了那屏会话，而不是停在旧屏上。
- **未证明**：通知点按到 URL 的那一段（`UNNotificationResponse` → `url`）没有走触摸通道取证。本轮用同一条 `pendingSessionPush` 的两个 DEBUG 驱动替代；`simctl push` 与真机通知点按都需要触摸注入，本机没有那条通道。
