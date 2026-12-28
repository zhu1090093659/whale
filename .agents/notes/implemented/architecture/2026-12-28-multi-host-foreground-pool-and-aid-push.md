# Agent Note: iOS 多宿主前台轻连接聚合与 aid 对账推送闭环

Status: implemented

## Problem

多宿主账本与切换（[2026-11-01-multi-host-hosts-and-vault.md](2026-11-01-multi-host-hosts-and-vault.md)）落地后，主 `SessionStore` 只连接当前活跃宿主，其余已配对 Mac 在以下环节暴露四类缺口：

- **跨宿主可见性与归属**：切换器只看得到非活跃主机的「remembered」，没有跨机统一待办（待批审批、待答提问、运行中会话与失败项）；推送载荷虽然已由新桥携带顶层 `hostTag` / `approvalId`，`url` 仍是冻结的 `whale://session/<id>`，手机侧点横幅时无法直接把 `hostTag` 对到本地账本 `hostId`。
- **审批 abandon 与审批错配**：桥在 `pairedClients` 从 1 掉到 0 时会立即撤回所有未结算审批（`hub.ts` `detach`）。旧的通知按钮链路走 `IntentRuntime` 临时拨号、用完即拆，且审批按钮只等当前会话的第一张卡（`store.approval`），既不按 `approvalId` 对账，也会在断开瞬间制造「最后一条配对连接断开」；按次并发 `HostRosterProbe` 短连接也有同样问题。
- **推送只登记当前宿主**：`PushRegistrar` 只在活跃 `SessionStore` 上调用 `push.register` 与本地偏好，其他已配对宿主的桥侧 `push.prefs`（`quietHours` / `mutedSessions` / `tier`）与 APNs token 没有登记闭环。
- **本地 forget 与远端 revoke 混称**：设置页的「Unpair this phone」只删手机本地 Keychain，却让用户以为已在 Mac 上吊销；同时缺少长跑前的统一 readiness 预检。

## Decision

### 1. 保留单活主 Store，非活跃宿主用稳定前台轻连接池，切换做 socket 接管而非重建
- 新增 [HostAggregation.swift](../../../../ios/Sources/RemoteKit/HostAggregation.swift)、[HostAggregationStore.swift](../../../../ios/Sources/RemoteKit/HostAggregationStore.swift) 与纯规则 `HostRefreshPolicy`：
  - 池**绝不持有当前活跃宿主**的连接；活跃宿主只由唯一的 `AppModel.store`（主 `BridgeClient`）服务。每个非活跃宿主最多持有**一条持久轻量 `BridgeClient`**，直接复用 `OpsTransport` 读 `session.list` / `approval.list` / `question.list` / `jobs.list`，不创建第二套主 `SessionStore`。
  - **拒绝连接-轮询-断开循环**：自动刷新最小间隔 20 秒（前台定时器每 5 秒只检查到期项），事件提示 1.5 秒防抖且最小间隔 10 秒；手动显式刷新始终放行但共用同一条已连接 socket。退到后台只暂停读取定时器，不把持久 socket 主动拆掉。
  - **切机交接（零目标宿主双 socket、零断开窗口）**：`AppModel.move` 在 `store.stop()` 之前先让旧活跃宿主的池连接上线（上限 6s，使旧宿主 `pairedClients` 不归零）；目标宿主的池连接若已 live，则直接从池中摘下、**不 stop**，交给新主 `SessionStore` 复用（`adoptExternalLink` 绑定现有 live 状态）。新活跃宿主在池中立即除名，稳态绝不出现同宿主主 Store 与池并存的两条 socket。
- 跨宿主聚合以宿主为事实源：非活跃数据来自池的只读拉取与事件提示，活跃数据直接来自主 `store`；`MultiHostAggregator` 只负责排序、计数与待办归并。`HostSwitcherSheet` 展示跨机待办与运行中行、每台宿主的运行/等待/失败摘要及显式刷新按钮，`HostChip` 展示跨机待处理角标。

### 2. `hostId` 深链是客户端本地查询参数，不改桥冻结 `url`
- 跨宿主内部深链与通知横幅落地 URL 统一由 `HostDeepLink` 构造：`whale://session/<id>?aid=<aid>&hostId=<localHostId>`（或暂带 `hostTag`）。桥发来的 `url` 本身不改。
- `HostLedger` 在独立 UserDefaults 键 `WhaleHostTags` 持久化「本地 `PairedHost.id` ↔ 桥 `hostTag`」映射（由池或主链路的 `host.readiness.hostTag` 回填），`forget` 时同步清理。`hostTag` 多义（多台宿主同 tag）时拒绝盲选某一台。
- `AppModel.open(url:)` 识别 `hostId` / `hostTag` 查询项：显式 `hostId` 未配对时直接提示不打开别机同名会话；切到目标宿主并等链路 live、名册确认含该会话后才把 `aid` 写入 `ApprovalDeepLinkInbox` 并推页面（避免旧页面跨宿主提前消费 aid），随后 `SessionDetailView` 仍用现成的 `approvalStillOpen` 重读 `approval.list` 验证。找不到 `hostTag` 映射时退回按会话归属定位并保留 `aid`。

### 3. 审批按钮严格 aid 对账，通知动作不再临时拨号
- 桥继续发静态 `dev.dsh.Whale.category.approval`（与 [2026-11-01-approval-banner-names-a-category.md](2026-11-01-approval-banner-names-a-category.md) 一致），按钮动作标识符为静态 `.approval(decision)`；点击时由 `NotificationActionResolver` 把动作里的 `decision` 与推送顶层 `approvalId`（兼容 `aid`）配对。同时支持会话核心已交付的 `ApprovalNotificationAction`（v2 标识符内嵌 aid）：若标识符 aid 与 `userInfo.approvalId` 矛盾，直接拒绝。
- **缺失 `approvalId` 一律失败关闭**，绝不回退 `store.approval` 或最新审批。账号服务 `/v1/push/relay` 代码现已白名单透传 `approvalId`/`hostTag`/`questionKey`/`category`；若实际收到的通知仍缺 `approvalId`（例如对端尚未升级到含该白名单的版本），按钮只报「通知未携带确切审批 ID，未执行审批」；横幅点击仍只导航到会话。
- 点按钮时不走 `IntentRuntime` 临时 socket：活跃宿主走 `SessionStore.resolveNotificationApproval`（重读 `approval.list` 后按 `(id, sessionId)` 对账再 `approval.resolve`）；非活跃宿主通过池里已有的持久连接执行 `NotificationApprovalSettler`（先 `approval.list` 精确匹配 `(sessionID, approvalID)` 再单次 `approval.resolve`）。提问按钮同样先 `question.list` 按 `key + questionID + option` 对账后单次发送。超时/断连只报「结果待确认、未自动重发」。
- 静态未知的 `dev.dsh.Whale.category.question.*` 分类（例如冷启动尚未拉取问题选项）不伪造选项按钮：默认点击或过期分类上的未知按钮只打开对应会话深链；未知非提问自定义 action 与 dismiss 直接忽略。
- 以上取代 [2026-11-06-a-tap-finds-its-mac-by-asking.md](2026-11-06-a-tap-finds-its-mac-by-asking.md) 中「按钮按钮走 `IntentRuntime.withHome` 临时重拨、用完即拆」以及为按钮单独并发拉起短连接探针的部分；仍保留「宿主是唯一权威、找不到归属时不把沉默谎报成没有」的原则，找不到会话的页面深链兜底也改为通过池内持久连接并发读名册（`SessionHome` 仅做纯裁决）；只有池尚未初始化时才回退旧 `HostRosterProbe`。推送依旧只是提示与导航，不是状态（[2026-10-21-push-channel-notification-not-state.md](2026-10-21-push-channel-notification-not-state.md)）。

### 4. 推送与 push.prefs 按设备同步到每台已配对宿主
- 主活跃宿主仍沿用 `PushRegistrar.evaluate` 与 `store.registerPush` 做 `push.register`；非活跃宿主由 `PushRegistrar` 通过池里**已经 live 的** `OpsTransport` 发 `push.register`（不为推送额外开 socket），按请求签名去重、非 `internal`/超时类错误不盲重试、可重试错误受最大次数限制。
- `PushPreferencesWire` 把本地 `NotificationPreferences` 映射为桥 `push-prefs.ts` 契约：`tier`（`all` / `decisions`）、排序去重并截断到 512 条且剔除超长（>200 字符）或含控制字符项的 `mutedSessions`、`quietHours.{enabled,startMinute,endMinute}` 及 `timeZone`。`push.prefs` 在 `push.prefs.v1` 能力存在时上送，不依赖 APNs 权限是否已开。
- Settings 中 tier、免打扰时段和静音会话的每次改动本地持久化后 350ms 防抖同步到所有已配对宿主；静音候选行包含所有池已聚合宿主的会话。桥侧据此在 APNs 发送前执行同一套策略，本地 `willPresent` 策略继续作为前台兜底。

### 5. 长跑前 readiness 预检与 revoke / forget 分离
- `LongRunReadinessGate`（`HostReadinessGate.swift`）单次读取 `host.readiness`：链路不 live 或要求域（默认 `session`）显式 unavailable 时阻断；push 不可用默认只警告（`requirePush` 可设为阻断）；旧桥无 `host.ops.v1` 或 `unknown-method` 时降级为「链路 live 即放行并给出警告」，读取超时不误杀长跑。已接入 `IntentRuntime.send`、带首条消息的 `create` 与分享长文本投递，并在切换器与 Settings 诊断页提供显式预检 UI。
- 远端吊销与本地遗忘在 UI 与行为上彻底分开：Settings「Revoke this phone on the host」单次发 `devices.revoke`（吊销宿主凭据并关闭 socket），确认后清理本地失效配对；「Forget on this phone only」保留原 `settings-unpair` 标识与纯本地 `forgetHost` 行为并明确说明不吊销 Mac 端访问。切换器删除文案改为「Forget locally」。在本机发起的远端自吊销成功后自动清理本地凭据；忘记最后一台宿主时会用空内存凭据重建主 Store，不再残留已删宿主的活连接。

## Alternatives considered

- **每次聚合或点通知时为非活跃宿主开短连接探针、用完即断**：放弃。桥 `detach` 在 `pairedClients` 归零时立即 `abandonAll` 审批，短轮询和按钮探针会直接杀死用户正要批的审批；持久轻连接池把连接生命周期从读取频率里解耦。
- **为每条审批 aid 预注册动态 UNNotificationCategory**：放弃。静态 `aps.category` 的按钮标识符无法随通知动态变化，且需要 NSE 或提前注册未知分类；静态按钮 + 点击时取 `userInfo.approvalId`（以及本地 v2 aid 标识符解析）更简单，也与桥现有 `aps.category` 完全兼容。
- **切机时先把池里目标宿主的 socket 关掉，再让主 Store 重连**：放弃。目标宿主若只有这一条配对连接，关闭瞬间就会触发审批 abandon。改为把池的 live `BridgeClient` 原样移交给新主 `SessionStore`，稳态仍只有一条 socket。
- **本地 forget 同时自动调 `devices.revoke`**：放弃。本机临时清理/换地址不应静默破坏宿主侧凭据或把「忘记」伪装成「远端吊销」；两个动作分开命名、分开确认，远端自吊销单独提供。
- **用协议新增字段把本地 `PairedHost.id` 写进桥 `url`**：放弃。本地 id 是手机账本私有标识，桥和其他设备并不共享；把 `hostId` 放在客户端自己生成的 URL 查询项里，配合本地 `hostTag` 映射即可闭环且不改冻结契约。

## Consequences

- 多宿主后台实时性依赖池连接在前台保持存活；iOS 锁屏/后台回收 socket 后仍回到 APNs 提醒，符合既有「不申请后台保活」约束。池连接在切换交接窗口内与旧活跃主 socket 在旧宿主机上短暂重叠（至多 6s 预算，通常一次往返内），换得旧宿主审批不 abandon；新目标宿主不重叠。
- 本地 `hostTag` 映射尚未建立时收到审批按钮，会在活跃宿主与各池宿主上用 `approval.list` 精确匹配唯一 `(sessionID, approvalID)`；匹配不到即拒绝，绝不猜测。
- 验证边界：新增纯逻辑单测 [HostMultiHostTests.swift](../../../../ios/Tests/RemoteKitTests/HostMultiHostTests.swift)，覆盖 `hostTag` 唯一映射与持久化、深链往返与剥离、跨宿主待办排序、20s 刷新节流、静态/v2 aid 解析与矛盾拒绝、未知 question 分类降级、`approval.list` 先读后写且拒绝回退与盲重试、多子问题精确选项、`push.prefs` 512/200 上限与 `quietHours.enabled` 线形、readiness 旧宿主降级，以及池不连接活跃宿主和持久 socket 复用。
- **未宣称 APNs 或 iOS 真机验证**：当前执行环境为 Windows，无 Swift/Xcode 工具链，未运行 `xcrun swift test` 与 `xcodebuild`，未做真机 APNs 投递或通知按钮实测；已运行的替代验证与桥契约测试如实记录在交付汇报中。桥中继请求与账号服务白名单透传代码已交付；公网账号服务是否已部署该版本、以及经中继的真实 APNs 投递尚未在本机验证，届时若有通知实际缺 `hostTag`/`approvalId`，审批按钮仍按设计失败关闭。
