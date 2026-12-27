# Agent Note: 公开 origin/main 外部 PR 回合本地 dev 与 main

Status: implemented

## Problem

公开仓 `origin/main` 自快照 `92d85e5`（其 tree 与本地发版提交 `f2b2d9c` 完全一致，且本地 `dev` 顶点 `8fb6d3e` 是 `f2b2d9c` 的祖先）之后，在 GitHub 上直接合入了外部 PR #2（`bin-bash-dev` 的 direct-first 安全连接传输层）以及多轮 CI、配对与 Android 修复，共 33 个提交。本地 `dev`（`8fb6d3e`）与本地 `main`（`ba93929`）都停在快照之前，不包含 direct-first 传输层、`SecureSession`/`RendezvousClient` 及后续修复。

直接把 `origin/main` 合入本地 `dev` 会产生 8 个冲突文件（iOS/Android `BridgeClient`、Android `BridgeAead` 与两组测试、`SessionWire` outbox 判定、`ConnectionScreen`、同名 AEAD note），但双方并非各自独立实现同一功能：本地 `dev` 的公网 AEAD、fragment 配对与错误透传改动（`7c8c221`、`1e20018`、`b635a25`、`0a8fd3a`、`8fb6d3e`）已全部包含在 `92d85e5` 的快照树里。

## Decision

1. **先合 `dev` 验证，再回合本地 `main`，全程不推送。** 在 `dev` 工作树 `/Users/zcl/code/whale-dev` 合并 `origin/main`（`9fb3869`），验证通过并提交后再在 `/Users/zcl/code/whale` 把 `dev` 合入本地 `main`；不推 `origin/dev`、`origin/main` 或 `public-main`。
2. **冲突按快照包含关系与后续修复逐文件核对后取 `origin/main` 侧，用树等价做闭环证明。** 8 个冲突文件中 ours 与 `origin/main` 的差异均为远端快照后的有意修复：外层密封帧不再按 10 MiB 内层上限拦截（`8943d16` 及 `BridgeAeadTest` 8 MiB 回归）、`isNotSentOutboxFailure` 对齐 `BridgeRequestFailure.NotSent`、配对票据生命周期统一走 `runPairingAttempt`/`PairingAttemptHooks`（`9f94c70`）、关闭原因测试改在 `onMessage` 触发以消 MockWebServer 升级竞态（`b582d7e`）、以及 PR #2 direct-first 安全会话与 `BridgeClient.swift` 接力/升级修复。因此这 8 个文件全部取 `origin/main` 版本；解完冲突后 `git write-tree` 与 `MERGE_HEAD^{tree}` 均为 `36febf878faf50efa404b46a439339b0a3fef03d`（diff 为空），证明没有丢失任何 `dev` 独有内容，也没有引入未验证的混合实现。
3. **公开 `public-main` 指针不手工前推，下次发版走统一快照命令。** `scripts/release.mjs` 的 `snapshot` 子命令每次先 `git fetch origin main` 并以最新 `origin/main` 为父提交生成快照（强制校验父提交与快进推送），因此本地 `public-main` 停留在 `92d85e5`（`origin/main` 祖先）不影响后续 `make release-snapshot` 与 `public-main:main` 快进推送。
4. **每次公开仓直接合入外部 PR 后、下次发版前，必须先把 `origin/main` 回合到本地 `dev`/`main`。** 因为快照树取自本地 `main^{tree}`，若本地 `main` 未吸收远端直接合入的提交，下次快照会把这些文件从新快照树中删掉并在 `origin/main` 上形成删除提交。
5. **Android 构建与 APK/单测不在宝宝 Mac 上跑，由合作者验证。** 本次同步只做 git 提交树层面的 Android 文件合并（对齐远端已提交版本），不在本机执行 Gradle 或生成 APK；验证范围限 iOS、仓库结构/对齐门禁、Go 服务与 formal。

## Alternatives considered

- **把 `origin/main` 重置到本地 `main` 或把本地 `main` 强推到公开 `origin/main`**：前者丢弃外部 PR #2 与全部后续修复；后者把本地私有完整历史（含历史证据与旧 token 字符串）暴露到公开仓，违反 [公开快照与历史隔离](2026-12-24-open-source-apache-whale-rename.md)，均否决。
- **保留 `dev`（ours）冲突块再手工补 `NotSent` 等符号**：ours 的 `MAX_FRAME_BYTES` 外层检查会误断 8 MiB 级密封看板帧，ours 的 `onOpen` 关闭测试正是 CI 竞态来源；保留 ours 会回退远端已修复缺陷，否决。
- **只合 `dev` 不回合 `main`**：本地发版只从 `main` 出包（`docs/release-process.md`），`main` 不吸收远端改动会让下次双端发版丢失 direct-first 与修复，并触发快照删文件回退，否决。

## Consequences

- `dev` 与本地 `main` 获得 `origin/main` 上的 direct-first 传输与安全会话、配对票据生命周期修复、Android 会话加载竞态修复、工具卡片/输入栏打磨以及 `.github/workflows/p2p-verification.yml` CI。
- 本地 `main` 原有 `ba93929` 发版工具（`scripts/release.mjs`、`Makefile` `release-*` 目标）与 `AGENTS.md` 发版流程段保留。
- 合并结果验证（在合入 `origin/main` 的结果树上实际执行）：`make structure`、`make alignment` 通过；`ios/` 下 `xcrun swift test --no-parallel` 983 个测试（178 个套件）通过，`xcodebuild`（`-sdk iphoneos -destination generic/platform=iOS -configuration Debug CODE_SIGNING_ALLOWED=NO build`）BUILD SUCCEEDED；`Server/go` 的 `gofmt`、`go vet ./...`、`go test -race ./...` 通过；`bash formal/run.sh` 全部检查通过（26 项 TLA+ current 反例、7 项 fixed 证明、75 项 Z3 检查）。
- 未验证边界：Android 单测/lint/构建未在 Mac 完成（按要求不跑本机 APK，留合作者与远端 CI）；未推远端、未做真机安装或 TestFlight 上传。
