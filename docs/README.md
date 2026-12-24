# DSH Remote (Whale) 文档全景导航与架构总览

本文档是 Whale (DeepSeek Harness Remote iOS) 工程文档体系的全局总目录与技术全景图谱。宝宝在查阅、开发、调试、评审或演进本项目各功能模块与基础设施时，应将本目录作为权威索引入口。

整个文档体系由「核心三柱」顶层规范、底层协议与冻结契约、应用商店审核与发布清单、历史交付方案与实测证据库，以及面向不同工程角色的快速导航路线组成。

---

## 1. 文档体系导览与核心三柱

项目核心架构、功能特性与研发交付流程统一收敛在三份基础宏观文档中，构成全工程的技术基石。

| 核心文档 | 职责定位 | 核心覆盖维度 |
|---|---|---|
| [FEATURES.md](FEATURES.md) | 功能特性全景手册 | 实时会话与思考链渲染、多代理调度与名册分组、受控微前端 (ui.v1)、系统生态集成（灵动岛/锁屏实时活动/通知）、iPhone Duo 折叠屏自适应、账号认证与 StoreKit 2 订阅。 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 系统技术架构规范 | 控制面/中继面/管理面三平面拓扑、RemoteKit 轻量内核无依赖设计、Go 账号服务与 SQLite 存储、端到端配对加密模型、受控微前端安全沙箱、Tailscale 测量仪起源与实测决断。 |
| [DEVELOPMENT.md](DEVELOPMENT.md) | 构建与开发验证指南 | 根包/RemoteKit/Server 三模块物理隔离、iOS 客户端与 Go 服务端流水线、iPhone 17 真机与 Duo 模拟器双轨设备验证机制、服务端 Systemd/Caddy 运维、Makefile 门禁与研发纪律。 |

### 1.1 功能特性全景手册：[FEATURES.md](FEATURES.md)
系统性记录客户端的端上交互、调度编排与平台级能力：
- 实时智能体交互与会话流：基于 Protocol v1 的流式帧消费、序列号去重排队机制 (SeqTracker)、动态增量渲染防抖；支持 Markdown 复杂渲染、思考链折叠与原生工具卡片。
- 多代理名册与团队协同：支持 DSH 会话名册多维聚合（按工作区、代理线程与树状派生折叠分组）；集成 Squads 动态编排、智能体通讯录与自动派活。
- 受控微前端沙箱：基于 ui.v1 协议规范，在客户端安全运行智能体下发的可交互 HTML/JS 小程序；严格实施 CSP 白名单、外链拦截与双向 JSON RPC 消息桥。
- iOS 原生生态集成：利用 ActivityKit 实现灵动岛与锁屏实时活动 (Live Activity) 状态看板；深度接入 APNs 静默唤醒与本地通知通道。
- 折叠屏与大屏形态自适应：面向 iPhone Duo 及折叠大屏场景，基于 pt 物理档位实施双列分栏 (NavigationSplitView)、跨铰链布局避让与横屏多任务支持。
- 云端服务与订阅权限：接入 Sign in with Apple 与 GitHub OAuth 账号体系；通过 StoreKit 2 落地 Free / Plus / Pro 档位权限裁决与用量配额监控。

### 1.2 系统技术架构规范：[ARCHITECTURE.md](ARCHITECTURE.md)
系统性定义系统宏观物理拓扑、传输中继、密码学安全与安全边界：
- 三平面物理解耦拓扑：
  1. 控制与会话面：移动端与宿主直接通过 Protocol v1 (WebSocket) 长连接交互。
  2. 数据中继面：当双端处于异网或 NAT 穿透不可达时，流量经由极简 Go Relay 进行安全中转。
  3. 平台与管理面：独立部署在 VPS 上的 Go + SQLite 服务，集中托管用户认证、订阅状态与密文 Vault。
- RemoteKit 内核轻量化设计原则：严格禁止链接任何 Tailscale 运行时或重型传输框架，保持二进制无外部侵入（仅 7.6MB），全套网络栈依赖原生 URLSessionWebSocketTask。
- 端到端配对加密模型：跨设备同步配对令牌时，宿主令牌在端上通过 AES-GCM 加密封装为 Vault，解密密钥仅存留在本地与 iCloud Keychain，服务端仅持久化密文。
- 受控微前端安全隔离架构：沙箱内部网络受限，严格禁止加载任意 http/ws 资源；宿主交互严格通过受信 PostMessage 桥接转发。
- Tailscale 测量仪起源与技术路线决断：记录项目早期利用根包对 iOS 锁屏切断 Tailnet 数据面的真机实测（数据面恢复耗时 12-25 秒），由此确立了放弃在客户端内嵌 WireGuard/Tailscale 并转向轻量长连接中继架构的核心决断。

### 1.3 构建与开发验证指南：[DEVELOPMENT.md](DEVELOPMENT.md)
工程化落地、构建流水线与调试规程：
- 三模块仓库拓扑：根包（锁屏测量仪）、Remote/（iOS 客户端与 RemoteKit 框架）、Server/go/（账号与中继服务端）。
- 双端构建流水线：使用 Swift Package Manager、Xcode CLI 与 Go 工具链完成端上打包与跨平台服务端发布。
- 双轨设备验证调试体系：
  - iPhone 17 物理真机 (00008150-001C225C3EBB401C)：验证硬件级能力、Keychain 访问、原生手势、灵动岛渲染与锁屏表现。
  - iPhone Duo 模拟器 (7FF35C34-5E51-40DF-8A6D-A5B52CE8C477)：承载折叠形态双屏切屏、双列展开与跨栏布局专用验证通道。
- 工程质量门禁：通过 Makefile 统一执行静态检查、单元测试、端到端集成测试与证据留存门禁。

---

## 2. 权威协议与冻结契约

系统底层遵循严格的通信与接口规范，所有数据结构与交互信封均已冻结，任何端上或服务端改造均不得破坏向前兼容性。

| 契约文档 | 状态与版本 | 规格重点 |
|---|---|---|
| [protocol-v1.md](protocol-v1.md) | 已冻结 (v1.0) | Protocol v1 权威传输规格，涵盖 §0 至 §36 全章节：信封格式、RPC 方法集、主题订阅机制、名册元数据扩展、任务看板 board.v1、名册收窄与断线平滑恢复。 |
| [contract-dsh-api.md](contract-dsh-api.md) | 勘察冻结 (0.2.0-rc.2) | DSH 宿主 HTTP/WebSocket 接口契约勘察，定义客户端复刻 Web GUI 所需的最小复用面（两物理通道 + 初始握手）。 |
| [account-and-subscription.md](account-and-subscription.md) | 生效中 (v1.0) | 账号认证流、SQLite 数据库表结构、StoreKit 2 订阅档位规则、配对凭据密文 Vault 封包与 iOS 接缝类型契约。 |
| [ui-liquid-glass.md](ui-liquid-glass.md) | 冻结基线 (v1.0) | 客户端视觉规范：DeepSeek 蓝白品牌色调基准、iOS 26 Liquid Glass 材质运用原则、控制层半透与内容层实色分层系统。 |
| [measurement-protocol.md](measurement-protocol.md) | 冻结规程 | 锁屏后 Tailscale 网络恢复真机人侧实测协议，确立控制面状态与真实 TCP dial 成功脱钩的核心判据。 |

---

## 3. App Store 审核与发布清单

收录提交 App Store 审核所必需的配置说明、账号指南与人工核对清单。

| 文档 | 作用与对象 | 核心内容 |
|---|---|---|
| [app-review-notes.md](app-review-notes.md) | 审核信息 / 苹果审查员 | 提供粘贴至 App Store Connect 的中英文双语审核说明、演示账号设置、自建宿主沙箱验证指引与网络数据合规陈述。 |
| [asc-manual-checklist.md](asc-manual-checklist.md) | 运营与发布 / 提交团队 | App Store Connect 人工配置清单，对齐 scripts/asc/ 脚本生成物，覆盖 Dev DSH Whale Tiers 订阅组、Plus/Pro 产品项元数据、隐私条款链接与截图材料。 |

---

## 4. 历史方案与验收证据库

项目历次关键技术决策方案、UI 演进走查、端到端集成验收及实测证据均在此归档沉淀。

### 4.1 各阶段交付方案索引 (Plan Series)
记录各专项技术路线的技术论证、取舍考量与分期规划：
- [plan-ios-remote.md](plan-ios-remote.md): iOS 遥控器全局任务书与 M0-M5 里程碑交付计划。
- [plan-ios-rooms.md](plan-ios-rooms.md): 会话房间与子代理线程方案（借鉴 Slack 交互体验，保留单一长连接物理拓扑）。
- [plan-ios-platform.md](plan-ios-platform.md): iOS 平台特性深度集成方案（灵动岛、锁屏组件与系统通知分级落地）。
- [plan-foldable-adaptation.md](plan-foldable-adaptation.md): iPhone Duo 折叠大宽度适配分期审计与布局交付计划。
- [plan-interactive-replies.md](plan-interactive-replies.md): 基于 ui.v1 协议的智能体可交互微前端嵌入方案。
- [plan-transport-latency.md](plan-transport-latency.md): 跨洋传输提速与线路优化方案（出口节点 A/B 试验与美区就近中继）。
- [plan-ios-agents.md](plan-ios-agents.md): 多智能体通讯录与自动化派活架构草案。

### 4.2 审计报告与验收基线
- [ui-audit-2026-10-19.md](ui-audit-2026-10-19.md): 客户端全量 UI/UX 深度审计基线，涵盖极值场景、字阶反差与排版走查。
- [ui-liquid-glass-audit.md](ui-liquid-glass-audit.md): Liquid Glass 设计语言改造后的验收结论与视觉走查证据。
- [m2-acceptance.md](m2-acceptance.md): M2 阶段端到端全链路集成验收报告与父卡裁定记录。
- [ios-m2-evidence.md](ios-m2-evidence.md): iOS 客户端真实闭环与后台挂起恢复日志。

### 4.3 真实测试与实测证据库 (`docs/evidence`)
归档在真实物理设备、模拟器与公网线路上执行的硬核证据：
- 网络与中继性能：`docs/evidence/2026-10-23-egress-colo-ab.md`（边缘节点 A/B 延迟对比）、`docs/evidence/2026-10-19-frame-compression-ab.md`（帧压缩算法对比）。
- 设备级度量与日志：`evidence/raw/` 目录保存锁屏测量仪在 iPhone 17 真机上的原始编译与网络恢复日志；`docs/evidence/2026-10-19-device-link-measurement.md`。
- 折叠屏与界面走查截图：包含 `evidence/duo-*.png` 与 `evidence/ui-*/` 目录下的多主题、无障碍 (AX5) 与折叠形态实测截图。
- `docs/evidence/2026-10-23-usage-card``docs/evidence/2026-10-26-usage-trend` 及 `docs/evidence/2026-10-27/session-open-crash-repro.md`。

### 4.4 法律条款与服务政策 ([legal/](legal/))
承载用户服务协议与隐私合规文本的真实源文件（通过 Cloudflare Worker 同步直出至公网）：
- [legal/README.md](legal/README.md): 法律文案正文源与线上部署对应机制。
- [legal/privacy-policy.md](legal/privacy-policy.md): Whale 隐私政策权威正文。
- [legal/terms-of-service.md](legal/terms-of-service.md): Whale 服务条款权威正文。

---

## 5. 快速导航矩阵

为不同岗位的工程人员提供高效定位关键信息的针对性查阅路线。

| 角色 | 核心关注诉求 | 推荐首选阅读链路 |
|---|---|---|
| 开发者 | 快速搭建开发环境、实现 UI 交互、接入通信协议 | 1. 查阅 [DEVELOPMENT.md](DEVELOPMENT.md) 完成本地环境配置与构建。<br>2. 研读 [protocol-v1.md](protocol-v1.md) 理解消息信封与 RPC 接口。<br>3. 参照 [FEATURES.md](FEATURES.md) 与 [ui-liquid-glass.md](ui-liquid-glass.md) 编写符合规范的 SwiftUI 界面。 |
| 架构师 | 顶层拓扑设计、通信协议演进、端到端安全性 | 1. 深度研读 [ARCHITECTURE.md](ARCHITECTURE.md) 掌握三平面模型与 RemoteKit 内核原则。<br>2. 审视 [protocol-v1.md](protocol-v1.md) 与 [contract-dsh-api.md](contract-dsh-api.md) 明确协议向前兼容约束。<br>3. 评估 [account-and-subscription.md](account-and-subscription.md) 掌握 Vault 加密与数据面隔离。 |
| 测试人员 | 执行多设备调试、质量门禁准入、专项实测 | 1. 遵循 [DEVELOPMENT.md](DEVELOPMENT.md) 跑通 Makefile 测试门禁。<br>2. 参考 [measurement-protocol.md](measurement-protocol.md) 在 iPhone 17 真机上复现数据面延迟。<br>3. 依据 [ui-audit-2026-10-19.md](ui-audit-2026-10-19.md) 与 `docs/evidence` 进行界面回归比对。 |
| 产品负责人 | 跟踪产品特性、跟进审核上架、商业化订阅与合规 | 1. 查阅 [FEATURES.md](FEATURES.md) 掌握全量产品能力清单与状态。<br>2. 依据 [app-review-notes.md](app-review-notes.md) 与 [asc-manual-checklist.md](asc-manual-checklist.md) 准备 App Store 提交资料。<br>3. 核对 [legal/README.md](legal/README.md) 及法律政策文案的公网配置。 |
