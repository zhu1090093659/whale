# Agent Note: 统一双端发版流程、分支回合与脚本化验收判据

Status: implemented

## Problem

2026-12-26 双端发 `1.0.2 (6)`（iOS）与 `0.1.2 (build 10)`（Android）前，仓库没有一份统一的迭代发版流程：

- iOS 发 TestFlight 的步骤散在一条坑记录里，Android 发布散在工作流与英文 README，公开仓快照推送规则又单独写在 [AGENTS.md](../../../../AGENTS.md)。每次发版靠代理临时拼命令，顺序与完成判据不一致（例如把「上传成功」当成「内部测试可装」）。
- 分支已经分叉：远端有 `main` 与 `dev`，`dev` 在独立工作树持续开发，本次 `origin/dev` 上的中继 AEAD 与分片配对共 8 个提交未进 `main`；发版后本地 `dev` 又落后于 `main` 的合并与 build 6 提交，下次从 `main` 直接发就会漏掉 `dev` 上的新修复。
- 本次实测发现：不写 `ITSAppUsesNonExemptEncryption` 时，上传完成后 `usesNonExemptEncryption=null`、`internalBuildState=MISSING_EXPORT_COMPLIANCE`，**内部测试组同样装不上**（旧记录只说内部组不用显式挂构建，未写清这一层）；出口合规声明又是法律事实，`PATCH` 对该 key 仍返回 403。
- Android CI 的 `push` 带 `paths` 过滤：只改 iOS 时推 `origin/main` 根本不会触发 Android 发布；反过来若改了 `android/` 还手动 `workflow_dispatch`，会连发两版。外层脚本 120 秒超时还会把正在上传的 `xcodebuild` 连带杀掉。

## Decision

把双端发版收敛为「单一文档规格 + `make release-*` 入口 + 纯逻辑单测入门禁」，规则如下（现行步骤全文见 [docs/release-process.md](../../../../docs/release-process.md)，不在此复述）：

1. **分支流：** `dev` 日常集成 → 发版前把待发的开发线合入本地 `main` → 门禁与版本号提交都在本地 `main` → 从本地 `main` 发版 → 发后把本地 `main` 回合到本地 `dev`。回合用 `release-sync-dev` 自动定位检出 `dev` 的工作树，工作树脏就拒绝执行，合并冲突自动 `merge --abort` 恢复干净现场并报告；脚本不推 `origin/dev`。
2. **默认发布范围与完成判据：** 默认双端同发。iOS 默认沿用 `MARKETING_VERSION` 只升 build 号（`xcodegen` 同步三端），完成判据固定为 `processingState=VALID` 且出口合规已答且 `internalBuildState=IN_BETA_TESTING`；Android 默认 `patch` 由 CI 发 GitHub pre-release。外部组、beta 提审、App Store 商店审核、非 pre-release Release 都要当次明确要求。
3. **出口合规策略：** 不把 `ITSAppUsesNonExemptEncryption` 写死进 `project.yml` / `Info.plist`。上传后由脚本只读轮询 `buildBetaDetail`：遇 `MISSING_EXPORT_COMPLIANCE` 打印网页入口等账号持有人点完，状态变 `IN_BETA_TESTING` 才判完成；默认禁止代理 `PATCH` 写合规（确需试一次须当次授权且 403 即停）。
4. **一次汇总确认代替零散追问：** 合并、离线门禁、版本号 bump 都在本地完成后，把源提交、iOS 版本/build、Android bump、推送目的地（`public-main:main`）与上传目的地列成一张确认卡，取得当次一次授权后再推送或上传。脚本默认不推任何东西（`snapshot` 不带 `PUSH=1` 只写本地 ref），写远端的开关不能替代用户确认。
5. **入口与门禁：**
   - 新增零依赖 [scripts/release.mjs](../../../../scripts/release.mjs)，子命令为 `preflight`、`bump-ios`、`snapshot`、`ios-upload`、`ios-status`、`android-status`、`sync-dev`，全部经严格参数白名单解析、以参数数组调用子进程（不拼 shell 字符串）。
   - 根 [Makefile](../../../../Makefile) 增加对应 `release-*` 目标；[scripts/release.test.mjs](../../../../scripts/release.test.mjs) 与既有 `android/tools/release-version.test.mjs` 合成 `make release-test` 并入 `make check`（仍全部离线、不联网）。
   - `snapshot` 以 `origin/main` 为父提交生成 `main^{tree}` 快照，推送前校验树一致、父提交等于远端最新 `origin/main`（防非快进）、敏感文件与 `.github/workflows/android.yml` 等必需文件，并按变更路径自动判定 push 自动触发还是补一次 `workflow_dispatch`（防双发）。
   - `ios-upload` 使用独立派生目录 `ios/build/dd-release`，缺失时自动生成标准 `ExportOptions-upload.plist`，以日志成功行和 ASC 只读轮询结果判定。
   - 新增与更新文件已登记进 [scripts/check-structure.sh](../../../../scripts/check-structure.sh) 的必需文件清单，并同步 [AGENTS.md](../../../../AGENTS.md)、[docs/README.md](../../../../docs/README.md)、[docs/DEVELOPMENT.md](../../../../docs/DEVELOPMENT.md)。

## Alternatives considered

- **只写一份文档固化流程、不加脚本：** 文档仍要靠执行者手敲多段命令，本次实际暴露的坑（`project.yml` 与 `pbxproj` 漂移、把 `VALID` 当可装、手动重试 403、外层超时杀 `xcodebuild`、快照误推完整 `main`、Android push 与 dispatch 双发）都挡不住。脚本把能机械判定的部分变成硬断言，成本远低于下一次发错版。
- **Info.plist 写死 `ITSAppUsesNonExemptEncryption=false`：** 虽能让上传自带豁免声明、省去网页点击，但出口合规是法律事实声明，写死等于永久由代码替账号持有人预先作答；以后若引入非豁免加密还容易忘改。故保持不在工程里写死，用脚本只读轮询把「网页点一下」收进统一完成判据里。
- **`main` 作为唯一集成分支、废掉 `dev`：** 与当前远端已有 `dev` 且开发会话正在 `whale-dev` 工作树上向 `dev` 推代码的现实冲突，强推单分支会造成协作者分支无家可归。选 `dev → main → 回合 dev` 既保留现有开发习惯，又保证发版只从唯一源 `main` 出、发后两分支收敛。
- **做一个一键无人值守全自动发版脚本（自动 merge、自动 commit、自动 push、自动 dispatch、自动传 ASC）：** 违反本机「推送/版本变更/Release 须当次明确授权」边界，也会在共享工作树里替别人做合并决策。拆成带显式开关的步骤命令，由主会话在汇总确认后按序调用，既统一又不越权。
- **连 GitHub 工作流一起改出新的发版 workflow：** 工作流改名会重置 `run_number`（破坏 `versionCode` 覆盖安装），且公开仓快照必须同步改 `.github/`，本次不需要动既有工作流即可闭环。

## Consequences

- 后续每次发版先读 [docs/release-process.md](../../../../docs/release-process.md)，不再需要靠回忆拼命令；`make check` 从三项离线门禁变为四项（新增 `release-test`），任何机器跑测试稍多约 0.1 秒。
- iOS 默认完成线比「上传成功」更长：若出口合规未在网页作答，命令会一直只读等待直到超时（默认 30 分钟，`TIMEOUT_MIN` 可调），超时退出码非 0。这是刻意设计——宁可报「卡在 `MISSING_EXPORT_COMPLIANCE`」也不谎报「已发好」。
- 本机 `ios/build/` 不入库，换机器时 `ExportOptions-upload.plist` 由脚本自动生成标准模板；`xcodegen` 生成结果可能顺带修正历史 folder 显示名，`bump-ios` 后仍要求执行者看一眼 `git diff` 再按显式路径提交。
- 非 patch 档位且 `android/` 有变更时的「先取消 push run 再手动 dispatch」保留为半自动：脚本给出判定并在 `--push` 前拒绝直接代推（防止先触发一版非预期 patch 再去收拾），由执行者按文档显式步骤取消与 dispatch，避免脚本误取消或误发 CI。
