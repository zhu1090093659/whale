# Whale Android 架构 · 域职责、恢复与安全边界

<p align="center">
  <strong>Android 客户端的内部分工，以及哪些事已验证、哪些还没有</strong><br>
  <em>单一 WebSocket · 按宿主隔离 · Keystore 配对 · 服务端裁决权益</em>
</p>

Android 与 `ios/` 平级，是协议 v1 的原生客户端。技术栈是 Kotlin 2、Jetpack Compose 与 Material 3，minSdk 31，target 与 compileSdk 35。构建、安装和发布见 [`android/README.md`](../android/README.md)。

- **手机只是遥控器：** 不运行模型、工具或代码，也不引入 Tailscale、VPN 或第二套 DSH 桥协议。
- **宿主说了算：** 本地缓存只用于首屏，联网后一律以宿主基线为准。
- **宿主之间互不相通：** 凭据、数据库与缓存都按规范化 origin 分开。

## 1. 定位

Android 与 iOS 共用 [`protocol-v1.md`](protocol-v1.md) 和路径 `/ios/v1`。界面按 Android 习惯组织，不追求与 iOS 逐屏一致；例如第三个标签页在 Android 上叫「智能体」，在 iOS 上叫「小队」。

## 2. 数据域边界

| 包 | 责任 |
|---|---|
| `core` | 冻结信封、内层协议帧 10 MiB 上限、公网 AEAD、raw DEFLATE、请求关联、每连接 seq、重连、能力与 hello 公告 |
| `security` | Keystore P-256、DER 到 raw `r||s`、AES-GCM 凭据包装、origin 绑定 |
| `session` | 名册、快照/深历史、transcript、composer、审批/提问/UI 卡、outbox、Room 缓存 |
| `orchestration` | 看板、delta/token、调度、小队、Agent 目录、统一工作项 |
| `account` | 账号、OAuth、HostLedger、零知识 vault、FCM relay ticket、Play Billing |
| `team` | Team Hub 独立 HTTP/WS、双 token、401 单 flight、Hub 游标 |
| `platform` | 通知、FCM、分享、扫码、小组件、图片、微前端沙箱；`FcmPushRegistrar` 与 `NotificationActionReceiver` |
| `ops` | minor 23 运维域 Store 与纯模型：Job 字节游标、Schedule CAS、只读文件、ANSI 终端缓冲、队列/搜索/`@`/文件回执、诊断/插件/设备；经 `OpsTransport` 复用主连接 |
| `host` | 多宿主协调 `HostRuntimeRegistry`/`HostAggregationStore`、副连接池隔离、`hostTag` 深链、`push.prefs` 策略、aid 审批/提问通知结算器与 readiness 模型 |
| `ui` | 五个 Compose 标签页与紧凑、宽屏导航；`ui/theme` 是颜色与排版令牌，`ui/components` 是页面共用的组件 |

`AndroidServices` 在 Application 作用域持有全部 Store。当前活跃宿主的所有 DSH 方法与 Team Hub 之外的会话业务共享主 `BridgeClient`；Team Hub 走自己的云通道。多宿主副连接池是唯一例外：`HostAggregationStore` 为非活跃宿主各维护至多一条池连接，且每条池连接只绑定本宿主的 origin、token、credential 与 candidate provider，页面不得自行创建 WebSocket。

## 3. 连接与恢复

- 在途请求绑定具体 socket；断连立即失败对应请求，不等 15 秒总超时。
- 每连接拥有自己的看门狗与 seq；快照 `lastSeq` 与连接 seq 永不比较。
- 手动重连立即取消旧 socket；每次只消费一次 skip-backoff；旧连接 finally 不得清理新一代连接。
- 事件广播有界；慢消费者造成溢出时断开并重新拉基线，不用无界队列累积大帧。
- 公网链路的每个内层帧都用 AEAD 密封；10 MiB 上限由信封解码器在解开后执行，不套用于膨胀后的 `aead` 外层信封。
- 连接进入 Live 后，看板快照/选项与预设会自动重拉，不依赖已有启动缓存；应用不可见时保留 socket 并暂停本地空闲过期判定，回前台先进行存活探测，网络实际失效时仍重连。
- 看板与会话分别有启动缓存。缓存只用于首屏，联网后仍以宿主基线为准。
- **多宿主切机顺序与审批撤回风险**：`AndroidServices.selectHost` 为保持「同宿主任意时刻最多一条 socket」，先调 `hostRuntime.beforeActiveHostSwitch(target)` 退役目标副连接，再 `hosts.setActive` 与 `rebuildHostStores` 重建目标主连接，最后 `afterActiveHostSwitch` 对齐池。桥在 `pairedClients` 归零时立即撤回未结算审批认领，因此目标宿主从副 socket 断开到新主 socket 完成 `paired`、以及旧宿主从主 socket 断开到池补连之间都存在 `pairedClients=0` 窗口；拨号失败会延长该窗口。这与 iOS 直接移交 live 池 socket 的方案不同，**尚未在真实宿主/真机做切机瞬间审批撤回实测**。退后台只暂停池自动刷新定时器、尽力保留副 socket，不承诺后台保活。

## 4. 安全

- P-256 私钥不可导出；优先 StrongBox/硬件 Keystore。设备 bearer 用 Keystore AES-GCM 包装，且绑定规范化 origin。
- 公网地址禁止明文 `ws://`；私有 LAN、回环与 `.local` 保留直连。切换 Host 不把旧 Bearer 发给新地址。
- 每个规范化 origin 使用独立 Session Room / KV 分仓；切换 Host 时停止旧 Store、取消旧加载任务并重建投影，旧 outbox、审批与 transcript 不在新 Host 上复用。
- 日志每行有大小上限；大帧只记大小，不保留原文。token/deviceToken/Authorization 字段脱敏。
- `ui.v1` 使用 CSP + 原生 WebView 双层沙箱：拒绝顶层导航、iframe、WebSocket、文件访问、相机/麦克风/定位/剪贴板读取；只允许规范允许的 HTTPS 与内联子资源。
- vault key 可通过用户媒介导出/导入；Keystore 包装 key 不冒充跨设备同步机制。

## 5. 推送与订阅

协议 §40 与 §42.6 追加 `push.fcm.v1`、`approvalId`/`hostTag` 字段与 `push.prefs.v1`。Android 只在宿主公告 `push.fcm.v1` 且客户端已声明该能力时发送 `platform:"android"` 登记；没有 `google-services.json` 时如实显示 `UNSUPPORTED / FCM not configured`，只有前台连接与本地通知可用。

- `BridgeClient` 的 `hello.cap` 在 `ProtocolV1.clientCapabilities` 上显式并入 `PUSH_PREFS`（`push.prefs.v1`）并去重，`localCapabilities` 同步包含它，否则桥的 `METHOD_CAPABILITY` 门会回 `unknown-method`。
- 桥在直连 FCM data-only 与 APNs 载荷中下发顶层 `hostTag` 与审批 `approvalId`（FCM `data` 字符串）；冻结 `url` 仍无查询串。客户端本地 `contentIntent` 拼 `whale://session/<id>?aid=<aid>&hostId=<localId>`，通知 tag 与 `PendingIntent` requestCode 按 `hostId` 隔离。
- **横幅点击只导航**；**通知按钮允许精确结算**的前提是带确切 `approvalId`/`aid`（审批）或完整问题标识（提问）：`NotificationActionReceiver` 先 `approval.list` 核对 `(id, sessionId)`（旧桥无 `approval.list` 时仍只发带精确 id 的 `approval.resolve`）再单次发送；提问先 `question.list` 核对 `key/questionId/option`。目标为非活跃宿主时只用池里已 live 的副连接，绝不临时拨短连接；缺 aid、aid 与 `approvalId` 冲突或超时/断连记 `Uncertain` 且绝不盲重试。桥直连与中继请求均已携带 `hostTag`/`approvalId`/`questionKey`/`category`，账号服务代码已按白名单透传并重建 APNs/FCM 载荷；线上部署版本与真机端到端投递未在本轮验证。若实际收到的通知缺确切 `approvalId`，按钮安全失败，横幅仍只导航。
- `push.prefs` 契约对齐桥 `push-prefs.ts`（`tier`、最多 512 条/每项 ≤200 字符的 `mutedSessions`、`quietHours`、`timeZone`），350 ms 防抖同步到所有已 live 的主/池连接；本地 `Forget` 只清本机配对/Vault 记录，远端 `devices.revoke` 单独确认且只发一次。

Whale Server 按 `platform` 分流 APNs/FCM，并实现 Play subscriptionsv2 purchaseToken 校验与 Pub/Sub OIDC 通知。App Store 与 Play 统一进入 `subscriptions → entitlements`，客户端购买回调本身不授权益。

## 6. 验证状态

| 项目 | 状态 |
| --- | --- |
| 单元测试、Lint、签名构建 | 每次推送由 [CI](../.github/workflows/android.yml) 执行 |
| 界面版面 | 用示例数据渲染深浅两套图，由人检查 |
| 真机上的配对、重连、通知、宽屏布局 | 未验收 |
| minor 23 运维台、终端、队列、`@`、多宿主池、aid 按钮、readiness/revoke | JVM 单测（`--rerun` 71 套件 / 477 测试，测试 JVM 环回 hosts 覆盖下全过；裸跑因本机 TUN 把主机名解析到 198.18.0.1 导致 38 项既有路由测试失败）与 `assembleDebug` 本机通过；真机与真实宿主未验收 |
| 切机瞬间 `pairedClients=0` 审批撤回窗口 | 源码已确认存在（见 §3），真实宿主/真机未验证 |
| FCM 与 Google Play 端到端 | 未验收；桥 FCM 测试用内存 RSA 密钥与 stub fetch，手机无 Firebase 配置时 FCM 关闭 |

以下部分不在本仓，因此本仓的测试不能证明它们可用：

- 宿主侧的 §40 能力公告、设备名册与直连 FCM，属于 `dsh-web` 仓库的 `packages/dsh-remote-bridge`。
- Apple Services ID、Firebase、Play Console、Pub/Sub 与 Team Hub 的实际配置，属于部署环境。

## 7. 运维域实现位置与未验证清单（minor 23 追加）

- **UI 挂载**：会话内由 `ui/session/SessionToolbarSheets.kt` 在 `SessionDetailScreen.kt` 溢出菜单挂载（不改动共享 `DetailSheet` 枚举，避免与既有 `JobsSheet`/审批逻辑耦合）；宿主级由 `ui/settings/SettingsOpsEntry.kt` 挂在 `SettingsHome` 内部 `opsDestination` 导航状态与独立 `BackHandler` 上（`WhaleAppRoot` 只渲染既有 Settings 页面枚举值）。多宿主总览与推送偏好页位于 `ui/settings/HostOverviewSettings.kt`，通过 `SettingsOpsEntry` 的 `OVERVIEW`/`PUSH` 分支进入。
- **终端纯 Kotlin 网格**：`ops/` 下 `AnsiScreenBuffer` 处理跨帧拆开的 CSI/OSC 与 UTF-8 切口，`sequence <= lastSequence` 去重；附件槽位在 `terminal.attach` await 前登记并带代次号；`end` 帧保留最后一屏并禁止输入，`detach` 与 `close` 分别对应保活 shell 与终止进程。
- **敏感信息边界**：`EventLog` 对终端输入/屏幕/输出、文件正文、Job 输出及写方法体做正文抑制；日志只写宿主 id、稳定错误码与计数。终端屏幕、文件正文不持久化到 Room 或 SharedPreferences；草稿与既有名册缓存继续走 `SessionCache`。
- **本轮未验证**：无物理 Android 手机安装或 PTY/交互 shell 联调；无真实 `schedule` 域端点（默认 web profile 未挂载）端到端 CRUD；无真实 Firebase 服务账号与 FCM 消息收发；无多机切机压力测试。iOS 端对照实现不在本节验收范围内。
