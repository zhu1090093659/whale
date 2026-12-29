# whale — 仓库指令

本仓是 **Whale**（DeepSeek Harness (DSH) 的移动遥控客户端与配套服务）仓库，开源协议为 Apache License 2.0（见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)）。已交付 iOS 客户端，并提供平级 `android/` 原生 Android 客户端源码。

本仓各子系统彼此解耦：

- **`ios/`**（`ios/Package.swift` + `ios/Whale.xcodeproj`）：协议 v1 iOS 遥控器（`RemoteKit` + SwiftUI App + Widgets/Share 扩展）。**硬约束：不得链接任何 Tailscale 或 VPN/传输框架**，理由见 [ios/README.md](ios/README.md)，线路规格见 [docs/protocol-v1.md](docs/protocol-v1.md)。原根包锁屏测量仪（根 `Package.swift` / `MeasureKit`）已于 `79d9334` 退役删除，历史规格仅留档于 [docs/measurement-protocol.md](docs/measurement-protocol.md)。
- **`android/`**（Gradle + Kotlin + Jetpack Compose）：Android 12+ 遥控器，分域实现协议、会话、看板、小队、账号、Team Hub、通知与 Room 缓存。继续使用冻结路径 `/ios/v1`，**不得引入 Tailscale 或 VPN/传输框架**；`google-services.json`、Firebase/Play 服务账号和配对 token 不入库。Android 构建与真机证据未完备时不得宣称已验收。
- **`Server/`**：Go 1.23 账号与中继服务（`Server/go`：`cmd/accountservice` 与 `cmd/relayservice`），契约见 [docs/account-and-subscription.md](docs/account-and-subscription.md)，端点与环境变量见 [Server/go/README.md](Server/go/README.md)。
- **`formal/`**：TLA+ / Z3 形式化模型与复跑脚本（`bash formal/run.sh`，工具路径可用环境变量覆盖）。
- **`discord/`**：跑在本机的零依赖 Node 运维子系统（Discord 社区机器人），客户端构建与运行均不依赖它。
- **宿主桥接边界**：宿主侧 `dsh-remote-bridge` 不在本仓，位于 `dsh-web` 仓库（`packages/dsh-remote-bridge`）。
- **分发约束**：官方 App **不在欧盟地区上架**（App Store 审核与分发配置均排除 EU）；该分发策略与 Apache-2.0 开源许可相互独立。

## iOS / Android 双端开发规范（必读）

**同一产品，两套原生实现。** 除必要的平台差异和用户明确指定的单端需求外，功能默认双端交付。用户在相同宿主、权限、数据和连接条件下，应能找到同等入口、完成同一任务、得到相同结果。对齐的是行为、信息层级和反馈，不是逐像素复制另一端。

### 开发前、开发中、交付前

1. **先查两端再改。** 新增、修复、改默认值、改入口或下线功能，都从用户入口追到状态管理、协议请求和结果回显。先写清「用户怎么进入 → 做什么 → 看到什么 → 失败或返回后停在哪」。已有一端可用时，先以其行为为参照，再按对端原生方式实现；修一端的缺陷时，检查另一端能否复现，不机械复制补丁。
2. **按同一场景实现。** 对齐前置条件、默认筛选与排序、计数口径、操作范围、确认与撤销、错误提示、重连恢复和深链落点。设置、会话菜单、通知等多个入口复用同一业务规则。只有协议常量、数据模型、隐藏页面或不可点击按钮，不算支持。
3. **有差异就说明原因。** 对端已等价时不做无效改动。需求明确限单端时不擅自扩改；系统能力、宿主版本或产品决策导致无法对齐时，给出替代路径或明确不可用原因。未完成的缺口与有意差异分开列出，不能用「平台不同」代替说明，也不能把缺少工具链当作验收通过。

常用入口（相对 [iOS App](ios/App/) 和 [Android UI](android/app/src/main/java/dev/dsh/whale/ui/)，还须跟进各自的 Store、协议与测试）：

| 功能 | iOS | Android |
|---|---|---|
| 导航、宿主切换、收件箱 | `RootView`、`SessionListView`、`HostSwitcherSheet` | `WhaleAppRoot`、`session/HostSwitcher`、`settings/HostOverviewSettings` |
| 会话、消息、子代理 | `SessionListView`、`SessionDetailView`、`SessionToolbarSheets` | `session/` 下的 `SessionsRoute`、`SessionRosterScreen`、`SessionDetailScreen`、`SessionSheets` |
| 任务看板、智能体、团队 | `TaskBoardView`、`SquadsTabView`、`Team/TeamInboxView` | `orchestration/BoardScreen`、`orchestration/SquadsScreen`、`team/TeamRoute` |
| 设置、工作区文件、任务输出、终端、定时任务 | `SettingsView`、`SessionToolbarSheets` | `settings/SettingsHome`、`settings/SettingsOpsEntry`、`ops/` |

### 必须保留的平台差异

| 边界 | iOS | Android |
|---|---|---|
| 登录与付费 | 保留登录墙、StoreKit 和服务端权益判断 | 无需登录即可配对，账号及加密保险库保留；不接入付费订阅、Play Billing、购买入口或套餐自动切线 |
| 宿主数量 | 沿用 [HostQuota](ios/Sources/RemoteKit/Hosts/HostQuota.swift)：Free 1 台，Plus / Pro 不限 | 每份本地账本使用官方中继的宿主合计最多 **2 台**；自建中继、纯局域网不限。直连有官方备用线路也占一台，不按账号档位判断 |
| 推送与系统集成 | APNs、Live Activities、系统分享与小组件按原生能力接入 | FCM 可选，不能要求 Google 账号或 Play 服务才能使用核心功能。无配置或服务不可用时保留在线本地提醒与 `push.prefs` 同步，不承诺后台送达。扫码用 CameraX + ZXing 离线解码 |

Android 按[中继与通知规则](docs/android-architecture.md#5-宿主限额与本地通知)判断实际路由：拿到地址后、拨号前检查，写入账本前复查。满额也要能添加自建宿主；恢复时跳过超额项、继续其余项，不删除旧记录。不要把本地数量限制套到[云端保险库、服务端鉴权或订阅](docs/account-and-subscription.md)上。

### 业务与安全注意事项

- **协议先行。** 按[协议 v1](docs/protocol-v1.md)核对两端 `ProtocolV1`、请求、事件、错误码及能力协商。改契约时同步文档、两端解析与测试，明确外部桥或服务端依赖。旧宿主不支持时给出可理解的提示，不伪造成功，不把不支持展示成空数据。
- **宿主与会话隔离。** 凭据、缓存、任务、通知和深链都要确认所属宿主；切机时丢弃旧连接迟到的结果，配对失败或取消要恢复原上下文。跨宿主同名会话、未知或冲突的宿主标识不能误投到当前宿主。
- **写操作只发给确认过的目标。** 区分本机忘记配对与远端吊销；审批核对准确的审批 ID，提问核对会话、问题和选项。超时或断线后先查真实状态，结果不明不自动重发。部分成功要报告剩余项。日志、截图和错误提示不得泄露令牌或私密内容。
- **会话归属一致。** 只按 `origin == "subagent"` 判断子代理，不能仅凭父 ID 把普通分叉归进去。默认收进父会话，运行数不重复累计，待办保留真实目标。级联归档只处理用户确认且仍属该会话的后代，不波及新出现的会话。

## Whale 移动端 UI 规范

**先看同端相邻页面，复用共享组件。** 缺少通用样式时先扩展组件库，不在业务页复制控件或直接套用默认 Material 控件。沿用会话、任务、智能体、团队、设置五个主入口。新增功能优先放回所属页面，不擅自新增一级导航、修改品牌色或另起一套视觉风格。

| 用途 | iOS · SwiftUI | Android · Jetpack Compose |
|---|---|---|
| 设计系统 | [DesignSystem.swift](ios/App/DesignSystem.swift)：`DS.Space`、`DS.Radius`、`DS.Typography`、`DS.Motion`、`DSColor`，Iconoir 走 `DSGlyph` | [WhaleTheme](android/app/src/main/java/dev/dsh/whale/ui/theme/Theme.kt) 与[共享组件](android/app/src/main/java/dev/dsh/whale/ui/components/)，字体与形状取主题，Lucide 图标按语义登记到 `WhaleIcons` |
| 列表、状态、反馈 | `DSListRow`、`DSStatusDot`、`DSBadge`、`DSBanner`、`DSEmptyState` | `ListGroup` / `ListRow`、`StatusPill`、`MetaTag`、`NoticeBanner`、`EmptyState` |
| 导航、弹层、操作 | 原生导航、`DSSheetScaffold`、`DSActionButton`、`DSIconButton` | `PageHeader` / `WhaleTopBar`、`WhaleSheet`、`WhaleMenu`、`PrimaryButton`、`IconAction`、`WhaleTextField` |

- **视觉层级**：品牌蓝用于主操作与选中态；在线、运行、待办和危险使用各端语义色，配文字、图标或无障碍标签，不只靠颜色。按标题、正文、辅助信息分层，对齐列表图标、文本首行和尾部操作。
- **材质与排版**：iOS 玻璃只铺控制层，正文和长列表保持实底，首基线图标用 `dsOpticalMark`；Android 用 `canvas` / `card` / `raised` 区分层次，不仿玻璃。禁止页面散写颜色、字号或用重描边、渐变、卡片套卡片代替层级。
- **操作与导航**：一屏突出一个主要动作。高频操作直接可达，低频选项、原始参数和诊断详情收进菜单或折叠区。危险操作分开摆放，二次确认写清宿主、对象、影响范围。短选择用弹层，复杂编辑进详情；返回先关当前层，再回来源，保留筛选、滚动位置与草稿。已有会话上下文时不重复要求选择宿主或工作区。
- **会话与内容**：首页显示当前宿主、连接状态和待办，优先展示用户命名，完整 ID 和路径可查看、可复制。对话突出用户消息和助手回复，思考、工具过程默认收起。Markdown 复用现有渲染器，Markdown 文件可切换预览与源码。
- **状态反馈**：区分加载中、无数据、无匹配、缓存、离线、失败和权限不足；给出下一步操作，提交中防重复点击，重连不让布局反复跳动。
- **适配与无障碍**：沿用窄屏单栏、宽屏分栏和原生返回手势；安全区、底栏和键盘避让只处理一次。检查长宿主名、长路径、大字号、深浅色，不能挤掉返回、发送和确认按钮。图标按钮保留足够点击区和可读名称，支持 VoiceOver / TalkBack，动效尊重减少动态效果设置。
- **中英文同步**：短句描述用户能做什么，不把协议字段、异常堆栈当主文案。iOS 用英文运行时键并补对应目标的 `zh-Hans.lproj/Localizable.strings`；Android 同步 `values` 与 `values-zh-rCN`。检查插值、数量、时间、截断及无障碍文案，禁止在页面硬编码单一语言。

## 双端交付检查（按改动范围执行）

- [ ] 对照同一组输入走查双端入口、成功、取消、失败重试和返回；涉及切机、权限、旧宿主、推送时补对应回归用例。先验用户可见结果，再看内部状态。
- [ ] 按[开发指南](docs/DEVELOPMENT.md)运行门禁。仅文档跑 `make structure`；代码改动跑 `make check`（含 iOS 核心测试与对齐检查，**不含 Android 构建与测试**）。iOS 界面改动另需构建 App；Android 改动另跑 `make android-test`、`make android-build` 和 `lintDebug`。
- [ ] UI 改动检查实际画面与交互（含中英文、深浅色），Android 查看 `ScreenRenderTest` 生成的 `android/app/build/ui-shots/` 深浅色图；iOS 按下方真机约束执行。推送改动分别核验有、无 Firebase 配置及无 Play 服务的降级路径。编译、离屏渲染和真机联调分开报告。
- [ ] 交付说明写清 **iOS 结果｜Android 结果｜保留差异及原因｜实际验证与未验证项**。缺少工具链、设备或真实宿主时明确标注，不能把静态检查当成双端验收。

## 开源与敏感证据约束（必须遵守）

- **README 双文件约定**：根 [README.md](README.md) 为英文主文件，[README.zh-CN.md](README.zh-CN.md) 为中文副文件；两者是「仓库文档保持中文」的明确例外，修改对外说明时两份须同步更新。内部文档（`docs/`）、决策记录（`.agents/notes/`）、CLI 报错与运维日志保持中文；`ios/README.md` 与 `android/README.md` 保持英文。
- **`docs/evidence/` 永不入库**：该目录只作本机验收证据留存，已在 `.gitignore` 中忽略；历史文件曾因包含配对/会话令牌而移出 Git 跟踪并本地脱敏，**禁止重新 `git add` 提交**。文档中引用证据位置时写反引号路径，不要写成 Markdown 链接（公开仓里没有这些文件）。
- **公开仓只能推 `public-main` 快照分支**：本地 `main` 与 `backup/pre-opensource` 仍保留含旧证据文件的完整提交链，**严禁将本地 `main` 或 `--all` 直接推到公开远端**。公开同步一律从 `main^{tree}` 生成不含旧历史的干净提交到 `public-main`：
  ```sh
  # 统一入口以公开快照链最新的 origin/main 为唯一父节点，绝不把本地 main 作为公开父节点。
  make release-snapshot
  # 当次取得宝宝明确授权、确认公开 origin 后才可执行；只推 public-main:main，成功后在本地接回快照。
  # make release-snapshot PUSH=1
  ```
- **密钥与凭据文件**：`.p8`、`.p12`、`.pem`、`.env`、配对 token、APNs/StoreKit 私钥一律不得入库（令牌只读环境变量或仓外配置）。

## 宿主连接（local1）

Whale 连接的 DSH 宿主在 `local1`（`/home/zcl/code/dsh-web`，回环 `127.0.0.1:8099`）：配对 token 走 `/remote-bridge/pair/token`，WebSocket 走 `/ios/v1`（origin 只写到端口，路径由客户端 append；`/ios/v1` 是协议 v1 冻结路径，Android 客户端同样使用该路径）。Mac 常驻 `com.zcl.dsh-tunnel` 已将 `8099` 映射至本机回环。另有一个随机端口 ingress gate 只供 relay 内部使用，不要做固定隧道。若 relay 侧出现 `cf-api-rate-limited` 限流状态，详情见对应 `.agents/notes/` 记录。

## iOS 调试与验收（仅物理真机 iPhone 17）

- **唯一设备**：真机 iPhone 17（UDID `00008150-001C225C3EBB401C`，402pt，全程无线调试）。
- **禁止新建模拟器或下载运行时**：本机已无任何 iPhone 模拟器（Duo 模拟器已于 2026-11-04 删除并决定不重建），不要打开 `DeviceHub.app`。折叠/大宽屏或 375pt 窄屏适配无法在 402pt 真机证明时，如实标「未证明」，不得为此建模拟器。
- **无线装、起、截图**（构建命令见 [ios/README.md](ios/README.md)）：
  ```sh
  xcrun devicectl device install app --device 00008150-001C225C3EBB401C.coredevice.local <Whale.app>
  xcrun devicectl device process launch --console --device 00008150-001C225C3EBB401C.coredevice.local dev.dsh.Whale
  xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C.coredevice.local --destination shot.png
  ```
- `devicectl list devices` 拔线后可能显示 `unavailable`，但 `.coredevice.local` 无线安装与截图照常可用，不要把 `unavailable` 当断线证据。
- 真机 `xcodebuild test` 受 DTX 通道间歇性 `code 74` 影响，作为可选证据而非每轮必过门禁（最多试一次，见 `~/.agents/harness/ios-device-and-signing.md`）。

## Discord 社区与反馈机器人

`discord/` 是零依赖 Node 运维子系统，服务 Whale DSH 社区（guild `1565894382421286972`）：按 `structure.json` 幂等维护频道/权限与三条英文置顶模板帖，并在 FEEDBACK 论坛自动回帖、打标签与升级 @ 人。

```sh
launchctl print gui/$(id -u)/dev.whale.discord-bot | grep state
launchctl bootout gui/$(id -u)/dev.whale.discord-bot
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.whale.discord-bot.plist   # 改代码后重启生效
tail -f discord/bot/state/bot.out.log
```

关键约束：
- 令牌仅存 `~/.config/whale-discord-bot/env`（chmod 600），不入库、不打印。
- 改频道结构/模板：`discord/structure.json` -> `node discord/provision.mjs --dry-run` -> `--apply`（须与 `DEFAULT_STRUCTURE` 逐字段一致，单测 `node --test discord/test/ discord/bot/test/` 校验）。
- Discord 用户可见内容一律英文（社区面向美国用户）；机器人运维日志与内部仓库文档保持中文。
- 模板帖按标题匹配，改标题须先删旧帖；`permission_overwrites` 为整表覆盖；机器人依赖本机 Magpie 网关（`127.0.0.1:3425`）。

## 发版流程

- 统一发版规格与执行顺序见 [docs/release-process.md](docs/release-process.md)，唯一命令入口为 `make help` 列出的 `make release-*`（包装 `scripts/release.mjs`），不另起零散命令。
- 分支与默认目标：`dev` 日常集成 → 合入本地 `main` 发版 → 发后用 `make release-sync-dev` 本地回合 `dev`（工作树须干净，不自动推 `origin/dev`）。默认双端同发：iOS 默认只升 build 号、到 TestFlight 内部组 `IN_BETA_TESTING` 才算完成；Android 默认 `patch`、到 GitHub pre-release 并核对签名指纹。
- 每次发版的版本变更、推送、上传与 Release 创建须在推送/上传前用一张汇总确认卡取得当次明确授权；公开 `origin/main` 只推 `public-main:main` 快照。出口合规不写死 `Info.plist`，需账号持有人网页作答时代理只读轮询，不擅自提外部组或商店审核。

## 决策记录与常用命令

- 非平凡变更先查 [.agents/notes/README.md](.agents/notes/README.md) 及活跃记录，并在同一次变更中新增或更新 Note（纯机械局部修改豁免）。
- 唯一任务入口：`make help`。
