# iOS 遥控器 · 计划与任务书（v1，已交付）

状态：**已交付**。本文件是本项目的决策载体，任何里程碑的取舍都改这里，不在对话里散落；里程碑的逐项状态只看 §5——那里 M0、M1 记着已完成，M2–M5 没有逐项回填。

## 1. 目标与范围

**交付物**：一个 SwiftUI 原生 iOS App + 一个 macOS host 适配包。手机不做任何实际工作，只负责"看、说、批、断"，真正干活的是 Mac 上那个真实的 DSH 进程（本体）。

**范围约束（2026-10-16 用户确认）**

- 只考虑 iOS 客户端 + macOS host 端。**不引入任何跨平台框架**（Flutter/RN/KMP 一律不用）。
- 先不做 Android、不做 Web 客户端。但**协议保持与端无关**：将来加第二类客户端时，是"照同一套协议再写一个客户端"，不是重新设计架构。

**不变量（不可协商）**

- 手机端零模型调用、零工具执行。可用网络日志证明。
- 被控制的是 Mac 上真实的 `dsh` 进程：同一个 profile、同一批插件、同一批会话。
- host 侧只允许新增一个薄的适配包，不重写 agent、不改插件的既有行为。

## 2.0 当前状态（2026-10-16）

- **WebRTC 分支已关闭**（用户决定）。理由见 D2，不再展开。
- **"额外装第二个 App"这条兜底作废**（用户否决：为手机远程再装一个 App 不可接受）。官方 Tailscale App 路线不再作为推荐。
- **传输层改为"协议与传输解耦"，v1 走 Cloudflare 隧道**（见 D1）。实测本机到 CF 边缘：`colo=SJC`（美西出口）、TTFB ≈ 0.63s（5 样本稳定）、`--noproxy` 完全无效（Clash 为 TUN 模式，系统层劫持）、国内基线 TTFB ≈ 41ms。探针：`scripts/net-probe.sh`。
- **TailscaleKit 内嵌的真机实测降级为可选**，不再是架构闸门：它只影响"要不要追求更低延迟/更强穿透"，不影响手机端与 host 端的协议设计。
- **M1 契约勘察已完成**：`docs/contract-dsh-api.md`（1418 行，commit `36a2de2`）。
- **签名链路已打通且无对外副作用**：用本机现有的通配 profile（Team `P7595YVTRB`，`ProvisionedDevices` 含本机 iPhone UDID，`application-identifier` 为通配）签名构建成功，**未创建任何新 profile**。产物：`build/DerivedDataSigned/Build/Products/Debug-iphoneos/TailscaleMeasure.app`（23M，`codesign --verify --deep --strict` 通过，嵌入的 `CTailscale.framework` 同团队签名）。
- **仅剩的阻塞项全在人侧**：Tailscale 账号 → Mac 装 Tailscale 入 tailnet → 生成 auth key → iPhone 插线信任 + 开发者模式 → 物理锁屏 2 分钟。

## 2. 已锁定的决策

| # | 决策 | 理由（证据见 §4） | 推翻条件 |
|---|---|---|---|
| D1 | **协议与传输解耦**；v1 传输走 Cloudflare 隧道（复用现有资产：零新增服务器、零账号、零额外 App） | 已实测：Mac→CF 边缘 `colo=SJC`、TTFB ≈ 0.63s（5 样本稳定），国内基线 TTFB ≈ 41ms；原生 App 只传 JSON + 事件流，字节数比桌面 Web 面低两个数量级 → "十几秒"被消掉，残留成本 ≈ 每次往返一个 RTT（约 200ms 量级） | 若实测每次往返不可接受，升级为境内轻量云中继（~40 元/月，RTT 可降到几十 ms）；**协议不变，只换传输** |
| D2 | 不自建 WebRTC | iOS 上没有 resume，只有 ICE restart / 整条重建；打洞失败必须 TURN，而 TURN 需要域名 + 受信 CA + coturn，比自写中继更重；仅 iOS 场景下它最大的价值（跨端触达）不存在 | P(direct) ≥ 80% 且愿意为直连多背一个 10MB 级框架 |
| D3 | 不嵌入 libtailscale / TailscaleKit | iOS 锁屏约 30s 后 socket 被内核回收、用户态 netstack 永不恢复，只能新建 tsnet.Server（旧 Close 实测可卡 9 分 28 秒）；上游无 tag、无 release、issues 被禁用；构建还要自建 PrivacyInfo 与重签名管线 | 上游修复 #21353，或我们愿意长期维护一个 fork |
| D4 | 可选注入做两层，先做呈现级 | 呈现级不动主机、可逆、当天可验证；会话级门禁随后补 | — |
| D5 | 与 `dsh-remote-web-ui` 是替代关系，新 App 自带配对，逐步接管手机路径 | 现有方案是"官方 Web GUI + CSS 触摸层"，适配成本随插件数量线性增长，正是要摆脱的东西 | 若配对/隧道资产复用价值被重新评估 |
| D6 | 推送走 APNs alert，由 Mac 端直接发（付费开发者账号） | 用户划掉 App 后静默推送与后台唤醒都失效，只有 alert 由系统呈现；Mac 侧只需出站 HTTP/2 + `.p8` | 若不想维护 APNs 发送端 |
| D7 | 配对用 Secure Enclave P-256 做 challenge-response，二维码只承载一次性 bootstrap token | SE 密钥不可导出、不可迁移，换机/恢复备份/改生物识别都会失效 → **重扫二维码必须是 30 秒内完成的常规流程**，不是异常路径 | — |

## 3. 架构（文字图）

```
iPhone (SwiftUI)                         Mac
┌───────────────────────────┐   QUIC   ┌──────────────────────────────┐
│ 会话/消息/审批/打断 UI     │◄────────►│ dsh 进程（本体，含全部插件）  │
│ NWConnection(QUIC) 状态机  │          │   ▲                          │
│ Keychain（身份 + 凭据）    │          │   │ 官方 /api 契约（子集）    │
│ APNs 注册                  │          │ host 适配包（macOS 插件）    │
└──────────┬────────────────┘          └──────────┬───────────────────┘
           │                                        │
           │        QUIC 中继（境内轻量云 VPS）      │
           └────────────────┬───────────────────────┘
                            │ 只做地址锚点与字节转发
                            │ 不解析业务、不落库
```

- **中继**：两端各向中继建一条 QUIC 连接，中继按会话 id 转发。自签证书 + 两端 pinning，不需要域名与 CA。
- **host 适配包**：跑在 Mac 上，持有一个 `NWListener`，向上暴露一个最小 RPC 面（会话列表 / 发消息 / 事件流 / 审批 / 打断 / 中断 / 附件 / 模型选择），内容以官方 `/api` 契约的子集为准，外加一份**能力清单（capability manifest）**。
- **能力清单**：host 侧声明 base 能力 + 每个已加载插件提供的可选能力块及其"是否提供 mobile descriptor"。手机只渲染它认识的 descriptor，其余落到兜底或隐藏；主机侧照常工作。

## 4. 关键约束（来自已核证据）

1. `NWConnection.restart()` **只对 `.waiting` 态有效**；`.failed` / `.cancelled` 是终止态，不会自动重连，必须新建连接、重握手、重订阅。挂起期间收不到任何回调。
2. **恢复判据必须是"真实 RPC/dial 成功"**，不能是连接状态或 status —— 已证实控制面与数据面会脱钩。
3. 锁屏期间不依赖长连接：靠 APNs alert 把人叫回来，回前台再重建。
4. 数据面不走 `URLSession`，避免撞上 ATS 对 IP 直连的限制（Apple 原文：iOS 17+ "ATS no longer allows connections to IP addresses by default"）。若某天要走 `URLSession`，必须把 IP/CIDR 写进 `NSExceptionDomains`。
5. 公网 QUIC 不需要 entitlement 或 Info.plist 声明；不要为了"保活"加 `UIBackgroundModes`（既会改变被测行为，也踩 App Review 2.5.4）。

## 5. 里程碑与验收

每个里程碑都必须给出**可复核的证据**，不接受"应该可以"。

- **M0 · 测量工程与构建管线** —— *已完成*。证据：`docs/measurement-protocol.md`、`scripts/verify-linkage.sh` 的 PASS 输出（8 个入口符号被定义、Go runtime 可达）、`xcodebuild -sdk iphoneos` 成功。该工程在此后降级为"网络层重建耗时"的量具，被测对象从 tsnet 换成 NWConnection。
- **M1 · 契约勘察** —— *已完成，产出 `docs/contract-dsh-api.md`（commit `36a2de2`）*。结论要点：客户端契约是 Typert RPC（`POST /api/<namespace>/<verb>`，141 个端点，payload 为命名参数且 wire 名 ≠ TS 参数名）；事件走 `WS /api/remote.mux`（**不是 SSE**，我此前判断有误）；鉴权是 `GET /?token=` 换 `dsh-auth-*` cookie 且 cookie 名绑定归一化 authority；官方**零版本机制**；能力清单**半挂靠**（`ctx.typert` 有完整模型但无 Remote 面）。原目标：摸清 DSH 本体 `/api` 的最小可复用面：会话列表、发消息、事件流、审批、打断、附件。产出：契约清单 + 明确列出"官方契约覆盖不到、必须自造"的部分。验收证据：清单文件 + 引用到的官方包内类型定义路径。
- **M2 · 最小闭环** —— 手机经中继连到 Mac 上的 DSH，跑通「列会话 → 发一句话 → 看到流式输出」。验收证据：一次真实会话的记录与抓包字节数。
- **M3 · 生命周期** —— 锁屏 → 推送 → 冷启动 → 重建 → **首次 RPC 成功的 P50/P95 毫秒数**。这是原"真机实测"的最终形态。验收证据：真机导出的日志。
- **M4 · 能力清单与呈现级开关** —— 关掉全部插件时正常；打开有 descriptor 的插件时能力以原生面出现；打开没有 descriptor 的插件时不崩不乱，主机侧照常工作。
- **M5 · 会话级门禁** —— 本次远程会话在 host 侧就不挂某些 bundle/工具，并证明模型能力面确实收窄。

## 6. 第一个检查点（不阻塞主线）

5 分钟、零代码：iPhone Safari 打开 `https://webrtc.github.io/samples/src/content/peerconnection/trickle-ice/`，加两个以上国内 STUN（`stun.miwifi.com:3478`、`stun.chat.bilibili.com:3478`、`stun.hitv.com:3478`、`stun.douyucdn.cn:18000`），比较各服务器返回的 srflx 端口。

- 端口相同 = 锥型 NAT → P2P 有戏，可能值得回头测 P(direct)。
- 端口不同 = 对称型 NAT → **P2P 基本没戏，WebRTC 分支当场关闭**，D1 无需再论证。

注意：`github.io` 在大陆的可达性需自测；该页只能测本机 NAT 类型，测不出端到端打洞成功率。

## 7. 风险与未决项

1. **中继的合规灰区**：用 IP + 非标端口可回避域名与备案链条，但这是灰区，需要你明确接受或改走域名+备案。
2. **官方 `/api` 契约无版本承诺**：需要契约探测 + 明确的降级策略，并在 host 适配包里隔离。
3. **APNs 的 dev/prod 环境易配错**（配错表现为静默失败）；force quit 后 alert 仍显示这条我只有机制推断与社区经验，**无 Apple 逐字证据**。
4. **中继带宽**：官方明说"峰值带宽不作为业务承诺指标"；我们的量级约 1GB/月，余量巨大，但晚高峰受争抢的可能要认。
5. **未查清**：`~/.dsh/remote/servers/<hash>/{host,client}` 那对 device.key / trusted-peers 是哪个组件写的（npm 包与桌面 App 的 asar 里都搜不到对应字符串）。不影响设计，记录在案。

## 8. 完成判据

在手机上不开浏览器、不注入任何 CSS，完成：列会话 → 发消息 → 看流式输出与工具调用 → 审批 → 打断 → 换模型 → 传照片/文件 → 查 job/goal/任务看板。且在下列三种插件状态下都正确：全部关闭时完全正常；开有 descriptor 的插件时能力以原生面出现；开没有 descriptor 的插件时不崩、不乱、不消失，主机侧照常工作。手机侧零模型调用，可由网络日志证明。
