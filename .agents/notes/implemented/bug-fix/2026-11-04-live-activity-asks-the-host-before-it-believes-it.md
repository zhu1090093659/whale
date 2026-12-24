# Agent Note: 实况卡在结束前先向宿主探活，且启动缓存不再开卡

Status: implemented

## Problem

1. **宿主断电后实况卡永久常驻。** [SessionActivity.swift](../../../../ios/Sources/RemoteKit/SessionActivity.swift) 的既有设计（见 [2026-10-21-live-activity-states-not-content.md](../feature/2026-10-21-live-activity-states-not-content.md)）规定「socket 不 live 不是停机证据」，链路断开永不翻转相位；[ActivityDriver.swift](../../../../ios/App/ActivityDriver.swift) 只在 reducer 判定 claim 结束或会话行离开名册时才结束卡片，而 15 分钟 abandon 门槛又要求人已离开会话且卡片内容不再变化。一旦宿主断电或进程暴毙，既不会发完成事件也不会推新名册，锁屏卡便一直声称 `Running`，除了取消配对别无出路。
2. **启动缓存与未配对链路叠加会凭空开出假卡。** 基线真机读数里，磁盘恢复出的 539 行启动缓存（见 [2026-10-18-ios-launch-cache-and-settings-tab.md](../feature/2026-10-18-ios-launch-cache-and-settings-tab.md)）叠加上 `link state=live-unpaired`，直接开出了一张声称 `Running` 的实况卡——屏幕上挂着上一次存档里的旧运行态，而当前链路连配对都尚未成立。

## Decision

1. **保持「链路状态不直接翻相位」的原设计，改由驱动在失联且有卡时主动向宿主探活。**
   - **为什么不改原设计**：手机在后台或 Wi-Fi 抖动时，系统随时会掐掉 socket，而宿主仍在继续执行回合；如果把链路非 live 直接当成停机证据去翻相位，每张实况卡在锁屏出现几秒后就会误报为「失去宿主」。
   - **探活判定（[HostLiveness.swift](../../../../ios/Sources/RemoteKit/HostLiveness.swift)）**：仅当链路不处于 live 且仍有实况卡需要维持时，驱动才发起探活——通过 [SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 的 `reconnect(reason:)` 强制拨号，每轮等待 8 秒看能否收到宿主亲自发出的 `hello`，连试 2 次。两次都未收到应答时记为 `SessionActivityReach.silent`，reducer 将卡片转入新相位 `.unreachable`（`"Host unreachable"`，词表接缝同步扩充至 [SessionPhaseWord.swift](../../../../ios/Sources/RemoteKit/SessionPhaseWord.swift)）并结束卡片。
2. **为什么只认 WebSocket `hello`，不用 HTTP 探活。**
   - 普通 HTTP GET 打到中继前端时，Cloudflare Worker 对非 WebSocket upgrade 请求固定回 404；任何把「拿到 HTTP 响应」当成存活的探针都会被中继壳骗成「宿主答上了」。只有应用层 `hello` 帧是宿主进程亲自发出的，认 `hello` 才能穿透中继壳检验宿主死活。
3. **按失败性质三分探活结论，避免本地网络异常误杀卡片。**
   - **宿主消失或端到端路断（`noAnswer`）**：两次探活均无人应答，判定 `silent` 并结束卡片；
   - **本地解析或中间人改写（`.dns` / `.tls` → `inconclusive`）**：这是手机侧出口或代理节点把流量拦在了半路，不代表远端宿主停机，因此保持不决、不结束卡片；
   - **宿主拒绝凭据（`.unauthorized` / `.refused` → `answered`）**：拒绝帧本身就是宿主进程活着的直接证据，按已应答处理，交由既有鉴权状态机接管。
4. **启动缓存不得开卡。**
   - 磁盘缓存只服务冷启动列表首屏渲染，不代表此刻宿主上仍有活跃回合。驱动层加硬门禁：只有当 `auth=paired` 且本轮连接的自有实时名册落地后才允许开卡；同条件下改动后基线读数为 `cards=0`。

5. **名册行与卡片说同一句话。** [Roster.swift](../../../../ios/Sources/RemoteKit/Roster.swift) 的 `RosterRow` 新增 `hostReach` 与三态 `runClaim`（`running` / `unreachable` / `idle`），`isRunning` 与 `runningWord` 改读 `runClaim`：宿主沉默时行的主张降级为「宿主无响应」，而 `agentRunning` / `subagentRunning` / `connectionRunning` 三个运行位原样保留——清零会把「宿主在、确实在跑」的证据一并抹掉，宿主答上即刻恢复。名册读 `ActivityDriver.shared.reach`（`@Observable`），探活结果一落地列表就重画。
6. **探活要有周期性保障，不能只靠边沿。** `ActivityDriver` 的 `livenessTask` 原先只在 `pruneCardsTheSystemTookDown()` 收走卡片时才 `scheduleReconcile`，而 active/stale 卡的 `isUp` 恒为真，稳态下从不触发；现在每 30 秒按 [HostLiveness.swift](../../../../ios/Sources/RemoteKit/HostLiveness.swift) 的纯函数 `tickNeedsAPass(linkIsLive:hasCard:)` 判断，链路不 live 且仍有卡片时调度一次 reconcile。
7. **沉默不过期。** `SessionActivityReach.silent` 只由宿主的应答清除，不随时间衰减；否则名册行会在 30 秒后重新声称运行中，等于没修。

## Alternatives considered

- **直接让非 live 的 `LinkState` 在 reducer 里翻转相位**：落选。后台挂起与网络切换都会让 socket 短暂失活，直接翻相位会把正常的后台长回合全部误杀。
- **用 HTTP HEAD/GET 请求探活**：落选。中继前端对非 upgrade 请求恒回 404，HTTP 状态码只反映边缘 Worker 在线，无法证明宿主进程存活。
- **缩短 `staleDate` 代替结束卡片**：落选。卡片变 stale 只会把文案换成陈旧提示，卡片本身仍霸占锁屏与灵动岛，属于自欺，不能解决常驻问题。
- **停掉生产 systemd unit 来复现断电读数**：落选。停服务会把宿主上正在跑的真实回合一并杀死，且正常关机与断电的 TCP 挥手特征不同，无法干净归因。
- **在宿主上用 `iptables` 丢包模拟静默失联**：落选。执行边界内只获授权对服务做成对 `stop`/`start`，不得动宿主防火墙规则。

## Consequences

- **已验证**：单测覆盖探活三分判定（[HostLivenessTests.swift](../../../../ios/Tests/RemoteKitTests/HostLivenessTests.swift)）与新相位词映射（[SessionPhaseWordTests.swift](../../../../ios/Tests/RemoteKitTests/SessionPhaseWordTests.swift)）；真机基线对照证明「539 行启动缓存 + `live-unpaired`」下不再开出假卡（`cards=0`）。
- **能力边界（原话）**：进程醒着时，探活至多每 30 秒发起一次；进程被挂起或被强杀时，本地没有任何手段结束卡片。后者正是用户「关掉通知、杀掉后台以后依旧常驻」的成因：iOS 挂起进程后本地什么都不跑，卡片只能靠 `staleDate` 停止主张，而「把卡片从屏幕上拿掉」只有进程在跑时才做得到。
- **附带行为变化**：宿主沉默时行菜单从「Archive… (stops this run)」退化为「Archive…」，`archiveSession(stopActivity:)` 传 `false`——那条路本来就连不上宿主，不该再承诺它能停掉回合。
- **未证明**：
  - **断电读数缺失**：生产宿主同时挂有两条可达路径，单掐本地隧道只会触发换路，无法在不杀宿主的前提下构造双路全断的真机读数；
  - **探活路径无真机触发读数**：真机运行期间链路保持稳定，从未自然进入「持有实况卡 + 链路非 live」的组合状态；
  - **App 强杀后的卡片收养路径无真机读数**：本轮未在真机上跑完「开卡 → 强杀进程 → 重启收养后再探活」的完整闭环；
  - **名册行胶囊的排版无渲染证据**：文案由 `running` 换成 5 个 CJK 字后胶囊变宽，而名字列是行尾唯一可收缩列，长名字会更早截断。失败形态是截断，不是错乱；不为排版另造第二个词。
