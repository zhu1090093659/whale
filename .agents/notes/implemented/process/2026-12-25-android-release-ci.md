# Agent Note: Android 安装包由 CI 签名并发布

Status: implemented

## Problem

Android 安装包一直靠本机构建后手动传给手机，用的是每台机器各不相同的调试签名：换一台机器构建，手机就必须先卸载旧版，配对信息随之丢失。仓库也没有任何自动检查，合入的改动是否能编译、单测是否通过全凭提交者自述。

## Decision

新增 [android.yml](../../../../.github/workflows/android.yml)，只在 `android/` 或工作流自身变化时运行。

- 拉取请求与推送都跑单测和 Lint，并保留页面渲染图与报告 14 天。
- 推送到 `main` 且检查通过后，构建经 R8 压缩的 release 包，用仓库 secrets 里的固定密钥签名，发布到 GitHub Releases。缺少密钥时直接失败，不回退到调试签名。
- `versionCode` 取工作流运行序号，保证后一次发布总能覆盖安装前一次。
- `versionName` 不再靠人工改 `build.gradle.kts`，而由 [`tools/release-version.mjs`](../../../../android/tools/release-version.mjs) 从历史非草稿 `android-v` Release 中取出最大语义版本并默认递增补丁位（`0.1.0` → `0.1.1`），经 `WHALE_VERSION_NAME` 注入 Gradle 并在打包后用 `aapt2` 复核。手动触发工作流可选 `patch` / `minor` / `major`。
- 同一工作流运行重跑时复用该 `run_number` 对应的既有 tag 与版本，只覆盖刷新 APK、SHA-256 与说明，不重复抬版本号。
- 发布说明由 GitHub `generate-notes` 接口生成（失败退回两版之间的 `git log`），正文在前、SHA-256 与签名证书页脚在后，供应用内更新器剥离页脚后直接渲染变更内容。
- 一律标为预发布，说明里写明未经真机验收，与仓库的验收口径一致。应用内更新器因此读 `/releases` 列表并包含预发布版，而不读会跳过预发布的 `/releases/latest`。
- 单测门禁同时跑 `node --test tools/release-version.test.mjs`，锁定版本递增、数字段比较、重跑幂等与说明格式。
- 默认令牌只读，只有发布任务能写 Releases；拉取请求拿不到签名密钥。第三方 action 固定到提交哈希。

## Alternatives considered

- **发布调试包：** 与此前手机上装的一致，但它可被调试，连上 USB 就能读出应用数据，其中包含设备凭据；体积也是 release 包的三倍多。
- **只在打标签时发布：** 版本更少，但每次都要人工打标签，与「自动发布」的目的相反。
- **维护一个滚动更新的 latest 版本：** 列表更干净，但无法回退到上一个安装包，也说不清手机上装的是哪次构建。
- **缺密钥时现场生成一把：** 能让流程先跑通，但每次签名都不同，用户每次更新都要卸载重装。

## Consequences

- 密钥一旦丢失，已安装的用户只能卸载重装，必须在仓库外另存备份。
- 已装调试包的手机第一次换到发布包时需要卸载一次，并重新配对。
- 工作流文件改名会让运行序号从 1 重新开始，之后的包将无法覆盖安装；自动递增 `versionName` 不能单独挽救更低的 `versionCode`。
- 版本计划依赖 `gh api` 读取远端 releases，接口不可达时发布任务直接失败，宁可不发也不退回写死的 `0.1.0` 造成版本倒退。
- 公开仓由快照同步而来，下一次同步的源树必须包含 `.github/`，否则工作流会被删掉。
- **未证明：** release 包经过 R8 压缩，只验证了能构建、能签名，没有在真机上运行过。
- **2026-12-26 补充：** 双端迭代的统一发版顺序收进 [release-process.md](../../../../docs/release-process.md) 与 [统一发版流程记录](2026-12-26-unified-release-process.md)。因本工作流 `push` 带 `paths` 过滤，纯 `ios/` 或 `docs/` 变更推快照到 `origin/main` 不会自动发 Android；双端同发时须按变更路径分流（触及 `android/` 走 push 自动触发、不手动 dispatch 防双发；未触及则手动 `workflow_dispatch`）。公开快照的父提交与敏感文件检查由 `make release-snapshot` 机械执行。
