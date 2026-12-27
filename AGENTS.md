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

## 开源与敏感证据约束（必须遵守）

- **README 双文件约定**：根 [README.md](README.md) 为英文主文件，[README.zh-CN.md](README.zh-CN.md) 为中文副文件；两者是「仓库文档保持中文」的明确例外，修改对外说明时两份须同步更新。内部文档（`docs/`）、决策记录（`.agents/notes/`）、CLI 报错与运维日志保持中文；`ios/README.md` 与 `android/README.md` 保持英文。
- **`docs/evidence/` 永不入库**：该目录只作本机验收证据留存，已在 `.gitignore` 中忽略；历史文件曾因包含配对/会话令牌而移出 Git 跟踪并本地脱敏，**禁止重新 `git add` 提交**。文档中引用证据位置时写反引号路径，不要写成 Markdown 链接（公开仓里没有这些文件）。
- **公开仓只能推 `public-main` 快照分支**：本地 `main` 与 `backup/pre-opensource` 仍保留含旧证据文件的完整提交链，**严禁将本地 `main` 或 `--all` 直接推到公开远端**。公开同步一律从 `main^{tree}` 生成不含旧历史的干净提交到 `public-main`：
  ```sh
  # 首次（public-main 尚不存在时）已生成根提交；后续同步用带父提交的快照链（父提交只取 public-main，绝不取 main）：
  TREE=$(git rev-parse 'main^{tree}')
  COMMIT=$(git commit-tree "$TREE" -p public-main -m "chore: sync open-source snapshot")
  git branch -f public-main "$COMMIT"
  # 推送前必须当次获得宝宝明确授权；确认公开 origin 后只推这一条 ref：
  # git push origin public-main:main
  ```
- **密钥与凭据文件**：`.p8`、`.p12`、`.pem`、`.env`、配对 token、APNs/StoreKit 私钥一律不得入库（令牌只读环境变量或仓外配置）。

## 宿主连接（local1）

Whale 连接的 DSH 宿主在 `local1`（`/home/zcl/code/dsh-web`，回环 `127.0.0.1:8099`）：配对 token 走 `/remote-bridge/pair/token`，WebSocket 走 `/ios/v1`（origin 只写到端口，路径由客户端 append；`/ios/v1` 是协议 v1 冻结路径，Android 客户端同样使用该路径）。Mac 常驻 `com.zcl.dsh-tunnel` 已将 `8099` 映射至本机回环。另有一个随机端口 ingress gate 只供 relay 内部使用，不要做固定隧道。若 relay 侧出现 `cf-api-rate-limited` 限流状态，详情见对应 `.agents/notes/` 记录。

## 调试与验收（仅物理真机 iPhone 17）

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