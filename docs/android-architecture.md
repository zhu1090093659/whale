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
| `platform` | 通知、FCM、分享、扫码、小组件、图片、微前端沙箱 |
| `ui` | 五个 Compose 标签页与紧凑、宽屏导航；`ui/theme` 是颜色与排版令牌，`ui/components` 是页面共用的组件 |

`AndroidServices` 在 Application 作用域持有全部 Store。除 Team Hub 自己的云通道外，所有 DSH 方法共享一个 `BridgeClient`，页面不得自行创建 WebSocket。

## 3. 连接与恢复

- 在途请求绑定具体 socket；断连立即失败对应请求，不等 15 秒总超时。
- 每连接拥有自己的看门狗与 seq；快照 `lastSeq` 与连接 seq 永不比较。
- 手动重连立即取消旧 socket；每次只消费一次 skip-backoff；旧连接 finally 不得清理新一代连接。
- 事件广播有界；慢消费者造成溢出时断开并重新拉基线，不用无界队列累积大帧。
- 公网链路的每个内层帧都用 AEAD 密封；10 MiB 上限由信封解码器在解开后执行，不套用于膨胀后的 `aead` 外层信封。
- 连接进入 Live 后，看板快照/选项与预设会自动重拉，不依赖已有启动缓存；应用不可见时保留 socket 并暂停本地空闲过期判定，回前台先进行存活探测，网络实际失效时仍重连。
- 看板与会话分别有启动缓存。缓存只用于首屏，联网后仍以宿主基线为准。

## 4. 安全

- P-256 私钥不可导出；优先 StrongBox/硬件 Keystore。设备 bearer 用 Keystore AES-GCM 包装，且绑定规范化 origin。
- 公网地址禁止明文 `ws://`；私有 LAN、回环与 `.local` 保留直连。切换 Host 不把旧 Bearer 发给新地址。
- 每个规范化 origin 使用独立 Session Room / KV 分仓；切换 Host 时停止旧 Store、取消旧加载任务并重建投影，旧 outbox、审批与 transcript 不在新 Host 上复用。
- 日志每行有大小上限；大帧只记大小，不保留原文。token/deviceToken/Authorization 字段脱敏。
- `ui.v1` 使用 CSP + 原生 WebView 双层沙箱：拒绝顶层导航、iframe、WebSocket、文件访问、相机/麦克风/定位/剪贴板读取；只允许规范允许的 HTTPS 与内联子资源。
- vault key 可通过用户媒介导出/导入；Keystore 包装 key 不冒充跨设备同步机制。

## 5. 推送与订阅

协议 §40 追加 `push.fcm.v1`。Android 只在宿主公告后登记 FCM；远程推送只带固定状态与深链，点开重读事实。在线完整卡片才允许通知内直接作答。

Whale Server 按 `platform` 分流 APNs/FCM，并实现 Play subscriptionsv2 purchaseToken 校验与 Pub/Sub OIDC 通知。App Store 与 Play 统一进入 `subscriptions → entitlements`，客户端购买回调本身不授权益。

## 6. 验证状态

| 项目 | 状态 |
| --- | --- |
| 单元测试、Lint、签名构建 | 每次推送由 [CI](../.github/workflows/android.yml) 执行 |
| 界面版面 | 用示例数据渲染深浅两套图，由人检查 |
| 真机上的配对、重连、通知、宽屏布局 | 未验收 |
| FCM 与 Google Play 端到端 | 未验收；服务端代码只用本地替身测试过 |

以下部分不在本仓，因此本仓的测试不能证明它们可用：

- 宿主侧的 §40 能力公告、设备名册与直连 FCM，属于 `dsh-web` 仓库的 `packages/dsh-remote-bridge`。
- Apple Services ID、Firebase、Play Console、Pub/Sub 与 Team Hub 的实际配置，属于部署环境。
