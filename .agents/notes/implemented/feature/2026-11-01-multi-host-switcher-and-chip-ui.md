# Agent Note: 多主机切换界面交互与设备管理面板决策

Status: implemented

## Problem

在多主机数据底座与云端 Vault 多条目就绪后（见 [2026-11-01-multi-host-hosts-and-vault.md](../architecture/2026-11-01-multi-host-hosts-and-vault.md)），客户端需要将多设备状态与切换能力呈现在手机界面上。但在交互与状态流动上面临若干直接矛盾：
1. **名册首屏空间寸土寸金**：会话名册顶部已有导航栏/状态条（`dshChrome` / `BarCluster`）与计数/控制行（`RosterControls`）两道横向带子。若在有限宽度内再开辟一条带子展示当前主机，会造成界面拥挤与垂直空间浪费；
2. **连接状态与设备身份的割裂风险**：如果主机名与连接状态（`LinkState`）分开展示，用户既难以在同一视觉焦点内辨识「连的是哪台、通不通」，又容易在重连或网络颠簸时出现状态判断打架；
3. **切换与界面动画的竞争**：切换主机会重建底层 WebSocket 与背后的四个 Store（会话、看板、排班、账户状态）。若在用户点击切换弹窗的瞬间即刻触发切换，会导致底层名册在 Sheet 关闭动画尚未完成时突兀重绘；
4. **无空转与点击预期**：用户在设备面板中再次点击当前已连主机时，既期待关闭面板，又不能产生无谓的 socket 重建空转；
5. **值类型账本的响应式滞后**：`HostLedger` 是存储在 `UserDefaults` 里的值类型，SwiftUI 5 的 `@Observable` 无法自动感知其内部写入，直接读取会导致改名、删除或配对返回后列表出现脏读；
6. **凭据解除语义分裂**：如果面板删除、设置页解绑与配对页解绑各自实现一套清除逻辑，极易导致本地账本、两把 Keychain 密钥与云端 Vault 状态不一致；且原状态面板将导航入口冠以动词「Unpair this phone」，动作与目的地严重混淆。

## Decision

本仓在 `Remote/App/` 落地了会话名册主机芯片（`HostChip`）、多设备切换管理面板（`HostSwitcherSheet`）以及跨入口解绑一致性收拢。六个核心界面决策与代码依据如下：

### 1. 芯片置于名册计数行最前，而非标题、状态点或设置页
- **事实与代码依据**：`Remote/App/HostChip.swift:7-26` 与 `Remote/App/SessionListView.swift:1500-1534`。在会话名册的控制带 `RosterControls` 中，`hostChip` 紧贴在 `countLabel` 最前端（`HStack { hostChip; countLabel }`）；只有在本地账本非空时才渲染芯片（`SessionListView.swift:1530-1534`）。（注：原通过 `ViewThatFits` 自适应折行或退化排布在真机上因 `List` 未指定宽度成为死代码，已被 [2026-11-02-roster-head-device-name-and-icon-pair.md](../bug-fix/2026-11-02-roster-head-device-name-and-icon-pair.md) 取代为确定的两行结构）。
- **为什么这么做**：当前屏幕已有状态条与计数行两条带子，多主机切换需要让用户在进入名册的第一眼明确知道「当前正在操作哪台 Mac」，并能触手可及地唤起切换面板。将其放在计数行最前，自然将主机身份与名册会话数（例如「local1 · 12 sessions」）关联成完整的业务上下文，不额外开辟第三条带子，节省了最昂贵的纵向与横向空间。
- **放弃了什么**：放弃了移动端常见的「标题即上下文」（将 NavigationBar 的 Title 设为主机名并挂载下拉菜单）的做法，因为名册顶部导航栏承载着页面层级与全局状态指示（`BarCluster`）；放弃了仅用一个状态圆点代表主机的极简做法（无法一眼认出是哪台 Mac）；也放弃了将切换入口深藏于「设置」页的做法（多机场景下切换是高频主路径，不能增加导航层级）。

### 2. 芯片合一展示 `LinkState` 与主机名，复用 `DSStatusDot` 已有判断
- **事实与代码依据**：`Remote/App/HostChip.swift:33-53`。`HostChip` 将状态点与主机名封装在同一个 44pt 点击区域内（`HStack { DSStatusDot(...); face }`），其状态点直接复用 `LinkPresentation(model.store)` 导出的 `role`、`label`，以及 `model.store.aligning`（同步中转动）与 `model.store.link == .connecting`（连接中 spinner 动画）。（注：原设计中「名字放不下就整枚丢掉」的表述在真机上因 `List` 未指定宽度导致名字从未显示，已不成立；现已被 [2026-11-02-roster-head-device-name-and-icon-pair.md](../bug-fix/2026-11-02-roster-head-device-name-and-icon-pair.md) 取代为常态展示名字并在放不下时中段截断、会话计数优先完整显示）。
- **为什么这么做**：芯片要一站式回答「在连哪台」和「通没通」。底层连接状态直接驱动状态点形态（普通圆点、转轮、三角形警告、叉号失败），使主机芯片与状态栏的视觉语言严格对齐。
- **放弃了什么**：放弃了在视图层另行造一套「连没连上 / 离线 / 连接中」的私有枚举与状态映射逻辑。避免了两套状态定义因时序差异产生冲突（例如状态栏已显示 connecting，而芯片依然显示离线）。

### 3. 主机切换收敛在 Sheet 的 `onDismiss` 执行，避免与关闭动画竞争
- **事实与代码依据**：`Remote/App/SessionListView.swift:96-102, 568-578, 596-601` 及 `Remote/App/HostSwitcherSheet.swift:15-17`。在 `HostSwitcherSheet` 中点选目标设备时，仅记录 `pickedHost = HostPick(...)` 并置 `showingHostSwitcher = false`；实际的 `performHostSwitch` 严格挂在 `.sheet(..., onDismiss: switchToPickedHost)` 回调中。
- **为什么这么做**：切换主机涉及断开现有 WebSocket、重新建链，并重置其背后的四个 Store（会话、看板、排班、账户状态）。若在用户手指点下行的瞬间同步触发切换，Store 的重置与数据清空会与 Sheet 向下退场的交互动画处于同一拍，导致新名册在尚未关闭的旧面板遮罩底下发生重绘与跳变。收敛至 `onDismiss` 保证 Sheet 完全退场后再启动重连，名册平滑过渡并由 `HostSwitchBanner`（`SessionListView.swift:589-594`）接管过渡提示。
- **放弃了什么**：放弃了「点行即刻触发网络切换」的常规直接做法。虽然点行即切能少等待退场动画的毫秒级时延，但牺牲了动画帧率与视图稳定性。

### 4. 点击当前主机不重建 Socket，Sheet 照常退出（无空转）
- **事实与代码依据**：`Remote/App/SessionListView.swift:611-615` 与 `Remote/App/HostSwitcherSheet.swift:126-147`。在设备列表行中，当前连接的主机依然是可点击的 `Button { pick(host) }` 并正常触发 Sheet 关闭；在 `SessionListView.performHostSwitch` 开头，通过 `guard target.id != model.activeHost?.id else { return }` 拦截。
- **为什么这么做**：用户打开设备选择器后再次点击当前已勾选的主机，心理模型是「确认选择并关闭弹窗」。如果直接将该行设为禁用（disabled），用户会误认为界面假死；如果放行执行，则会导致健康的 WebSocket 链路发生无意义的断开、重建与重连提示条闪烁。
- **放弃了什么**：放弃了「禁用/置灰当前主机的点击交互」，也放弃了「不做过滤一律执行断线重连」的粗暴逻辑。

### 5. `HostLedger` 值类型读写采用 `ledgerWrites` 计数强制重读（已知的将就，已由 [2026-11-02-ledger-writes-reach-every-reader.md](../bug-fix/2026-11-02-ledger-writes-reach-every-reader.md) 取代）
- **事实与代码依据**：`Remote/App/HostSwitcherSheet.swift:39-51, 79-86, 427-431, 442-449`（历史代码位置，现已清理）。面板声明 `@State private var ledgerWrites = 0`，在 `body` 顶部执行 `_ = ledgerWrites`，并在设备重命名（`commit`）、删除主机（`forget`）以及配对/计划子 Sheet 关闭（`onDismiss`）时手动执行 `ledgerWrites &+= 1`。（注：该本地计数器将就实现因无法跨视图通知名册头部导致改名不同步，已被 [2026-11-02-ledger-writes-reach-every-reader.md](../bug-fix/2026-11-02-ledger-writes-reach-every-reader.md) 取代：在 `AppModel` 引入 `ledgerRevision`，使所有账本读取入口显式建立观察依赖，并在所有写入入口统一广播，面板本地私有信号已彻底移除）。
- **为什么这么做（已知的将就）**：`HostLedger` 存储在 `UserDefaults` 中，是纯 Swift 值类型（struct），通过 `AppModel.hosts` 重新反序列化暴露。SwiftUI 5 的 `@Observable` 宏基于属性访问追踪，无法监测到 `UserDefaults` 内部持久化状态的修改。若改名或删除后不通知视图，面板会继续沿用旧数组，导致删除确认弹窗显示改名前的旧别名，或子页配对完成后主列表不刷新。为了避免在界面层改动中侵入底层存储模型，通过本地计数器读取与递增作为信号桩，强制触发视图重新计算 `model.hosts`。
- **代价与未来替代**：
  - 代价：视图逻辑与存储刷新深度耦合，所有涉及账本修改的操作及子页退出都必须手动维护 `ledgerWrites &+= 1`，容易漏写引发视图陈旧缺陷（见提交 4c6bbfc 与 3ce3e98）；
  - 未来替代：正规解法应是将 `HostLedger` 封装进一个具备响应式通知能力的引用类型持有者（如受 `@Observable` 宏管理的容器类，或由 `AppModel` 发出专门的账本发布事件），将观察能力沉淀在模型层，彻底移除视图层的人工信号桩。在 2026-11-02 的缺陷修复中，该替代路径已通过 `AppModel.ledgerRevision` 的广播与依赖机制先行兑现。
- **放弃了什么**：放弃了在当前界面变更中对底层 `HostLedger` 与 `AppModel` 展开跨层的大规模响应式重构。

### 6. 凭据移除统一为单一语义，状态面板按钮更名为导航目标
- **事实与代码依据**：
  - 解绑逻辑收拢：`Remote/App/PairingView.swift:321-345`、`Remote/App/HostSwitcherSheet.swift:442-449` 以及 `Remote/App/SettingsView.swift:152-164`。三处入口（面板内删除设备、设置页解除配对、配对页解除配对）统一收敛至同一语义：若存在 `model.activeHost?.id`，统一调用 `model.forgetHost(id)`（原子清理本地账本行、移除 Keychain 中的 `device-token.<id>` 与 `device-id.<id>`、删除云端 `pairing_vaults` 记录）；若无活跃主机（仅存在历史单机凭据的兼容态），退化调用 `model.store.unpair()`；
  - 导航入口更名：`Remote/App/RootView.swift:769-779`（提交 `4fd68f7`）。连接状态面板（`dshChrome`）中的主操作按钮原名为动词「Unpair this phone」，改名为「Pairing & devices」。
- **为什么这么做**：
  - 多主机场景下，「解绑」不再只是丢弃单条本地 token，必须彻底清理本地账本、钥匙串槽位及云端加密同步记录。三处入口统一走同一分支，杜绝了凭据残留与幽灵主机；
  - 状态面板上的按钮本质是打开配对页面（`chrome.showingPairing = true`），而配对页内兼有「配对新设备」与「解除现有设备」两项能力。原名称「Unpair this phone」不仅是把导航误写成了单一动作动词，而且「this phone」在多主机语境下无法表达具体指代哪台 Mac。更名为「Pairing & devices」准确表明了目的地与页面职能。
- **放弃了什么**：放弃了三个入口各自定制部分清除逻辑的分散实现；放弃了状态面板主按钮使用动作动词的做法。

## Alternatives considered

- **将当前主机选择器放置在导航栏标题处（Title Menu）**：否决。会话名册顶部的导航区域已经承担了 `BarCluster` 全局链路状态指示，在导航栏叠加下拉选择会造成标题与状态拥挤，且在大字号动态类型下极易截断；将其下沉至名册计数行头部兼顾了层级与排版弹性。
- **在用户点击设备行时立即执行 `switchHost`**：否决。立即执行会导致 WebSocket 与 Store 在 Sheet 退场动画期间被替换重绘，新旧名册在旧遮罩下发生视觉抖动与撕裂。
- **点击当前已连接主机时在视图层禁用点击（Disabled）**：否决。禁用点击破坏了列表弹窗「点击确认并关闭」的用户交互直觉；而在执行函数头部做 `guard target.id != model.activeHost?.id` 即可在零空转的同时提供自然的交互反馈。
- **重命名和删除立即对 `HostLedger` 进行响应式架构重写**：否决。当前改动集中于 UI 层，为了避免引入过大的重构风险，采用 `ledgerWrites` 作为已知将就，明确记录其代价与演进路径是更稳妥的工程决策。
- **保持状态面板主按钮原名「Unpair this phone」**：否决。该按钮行为是导航而非直接解绑，且在多主机架构下「this phone」语义模糊，更名为「Pairing & devices」符合导航组件的真实语义。

## Consequences

- **界面层交互闭环**：主机芯片（`HostChip`）、设备选择与管理面板（`HostSwitcherSheet`）以及切换过渡横幅（`HostSwitchBanner`）完整交付，与数据底座（[2026-11-01-multi-host-hosts-and-vault.md](../architecture/2026-11-01-multi-host-hosts-and-vault.md)）无缝衔接；
- **状态表达一致稳定**：连接状态点全局复用 `DSStatusDot` 与 `LinkPresentation`，各入口解绑逻辑全局收拢为 `forgetHost` / `unpair` 单一分流；
- **遗留技术债明确**：`HostSwitcherSheet` 的 `ledgerWrites` 信号桩已明确标记为已知将就，后续计划通过封装 Observable 持有者彻底替代。
