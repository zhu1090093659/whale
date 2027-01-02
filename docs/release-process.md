# 发版流程（统一迭代标准）

状态：生效。本文是 Whale 后续迭代统一发版的唯一现行流程说明；执行入口为根 [Makefile](../Makefile) 的 `make release-*` 目标（包装 [scripts/release.mjs](../scripts/release.mjs)，离线单测为 [scripts/release.test.mjs](../scripts/release.test.mjs)）。

- **一个事实只写一处：** 本文写当前怎么发、发到什么程度算完成；为什么这样定见 [统一发版决策记录](../.agents/notes/implemented/process/2026-12-26-unified-release-process.md)。
- **细节归 owning 文档：** Android CI 内部规则见 [android/README.md 的 Releases 一节](../android/README.md#releases)，App Store Connect 人工配置与历史审核收口见 [asc-manual-checklist.md](asc-manual-checklist.md)，审核说明文案见 [app-review-notes.md](app-review-notes.md)，工具链与日常门禁见 [DEVELOPMENT.md](DEVELOPMENT.md)。
- **四档完成度分开说：** 「已上传」「处理完成（`VALID`）」「TestFlight 内部组可装（`IN_BETA_TESTING`）」「外部组/商店可装」是四个不同状态。任何汇报只声称实际核验达到的那一档。

## 1. 默认策略（未额外指定时按此执行）

| 项 | 统一默认 | 需要当次额外明确要求才做的事 |
| --- | --- | --- |
| 分支流 | `dev` 日常集成 → 发版时把待发的 `dev` 合入本地 `main` → 从本地 `main` 出包发版 → 发后把本地 `main` 回合到本地 `dev` | 绕过 `main` 直接从其他分支发版 |
| 发布范围 | iOS + Android 双端同发 | 只发其中一端 |
| iOS 版本号 | 沿用 `MARKETING_VERSION`，只把三端 `CURRENT_PROJECT_VERSION` 升到新值 | 改 marketing 版本号（如 `1.0.3`） |
| iOS 目标与完成判据 | 上传 App Store Connect，TestFlight 内部组可装：`processingState=VALID` 且出口合规已答且 `internalBuildState=IN_BETA_TESTING` | 挂外部组、提交 beta 审核、提交或重提 App Store 商店审核 |
| Android 版本号 | CI 用 [release-version.mjs](../android/tools/release-version.mjs) 默认 `patch` 递增 `versionName`，`versionCode` 取工作流 `run_number` | `minor` / `major` 递增 |
| Android 目标与完成判据 | 推 `origin/main` 经 CI 固定密钥签名并发布 GitHub **pre-release**；`check` 与 `release` 两 job 均 `success`，APK 与 `.sha256` 齐全且签名指纹匹配 | 非 pre-release 的正式 Release、本地非 CI 渠道发包、推送 `origin/dev` |

补充三条计算规则：

- **iOS build 号防撞：** 下一个 build 取 `max(ios/project.yml 当前 build, ASC 已见最大 build) + 1`。先用 `make release-ios-status` 看 ASC 已收录的最大 build，再决定 `BUILD=`。
- **不改 Android 工程内版本默认值：** 不手工改 `android/app/build.gradle.kts` 里的 `WHALE_VERSION_NAME` / `WHALE_VERSION_CODE` 兜底值，正式版本号只由 CI 注入并复核。
- **工作流文件名不改：** `android.yml` 一旦改名，`run_number` 会从 1 重新计数，后续 `versionCode` 倒退导致无法覆盖安装（见 [Android CI 决策记录](../.agents/notes/implemented/process/2026-12-25-android-release-ci.md)）。

## 2. 授权边界与不可逾越的红线

统一流程减少的是反复问答，不是取消授权。每次发版采用「**一张汇总确认卡**」：在合并与门禁通过、算好目标版本之后，首次推送或上传之前，向用户列出并一次确认以下事项：

1. 发版源分支与提交：合并后的本地 `main` 提交 SHA，以及是否已把 `origin/dev` 最新提交并入。
2. iOS 目标版本 `MARKETING_VERSION (CURRENT_PROJECT_VERSION)` 与上传目的地（App Store Connect App `6826096982`）。
3. Android `version_bump` 档位与预期递增方向、将要执行的 `git push origin public-main:main`（公开仓 `origin`）。
4. 本次是否包含非默认动作（例如推 `origin/dev`、挂外部组、提商店审核）。

用户对这张卡确认后，视为当次授权了卡内列明的推送、Release 创建和上传；未列明的远端动作仍需另行授权。脚本参数（如 `PUSH=1`）只是执行开关，不能替代先取得用户当次确认。

红线（可机械判定的已由脚本拦截）：

- **公开仓只推 `public-main:main`：** 严禁把本地 `main`（含完整历史链）直接推远端（禁止 `main:main`、`--all`、强推）。公开同步一律生成树等于 `main^{tree}`、父提交含最新 `origin/main` 的干净快照提交到 `public-main` 再快进推送，规则见 [AGENTS.md](../AGENTS.md)。
- **密钥与证据永不进快照：** `docs/evidence/`、`.p8` / `.p12` / `.pem` / `*.jks` / `*.keystore`、`.env`（`.example` / `.sample` / `.template` 除外）、`google-services.json`、配对 token 一律不得进 `public-main` 快照。`snapshot` 子命令在本地更新 `public-main` 后、推送前强制扫描文件清单，不合格直接报错退出。
- **保留 CI 关键文件：** 快照必须包含 `.github/workflows/android.yml` 与 `android/tools/release-version.mjs`（脚本强制检查），防止快照漏文件删掉公开 CI。
- **传输框架红线：** iOS 与 Android 均不得引入 Tailscale 或 VPN 传输框架；脚本检查 iOS Swift `import` 与归档二进制 `otool -L`。协议路径 `/ios/v1` 保持冻结。
- **分发地区不擅动：** 官方 App 排除欧盟及按既定配置排除中国大陆的销售范围设置不在常规发版里改动。
- **出口合规不写死 Info.plist：** 按既定策略不把 `ITSAppUsesNonExemptEncryption` 写进工程配置，由账号持有人把关法律声明（见 §3 第 5 步）。
- **共享工作树保护：** 脚本不执行 `git reset --hard`、`git checkout .`、`git clean`、`git stash` 或 `git add -A`；遇未提交改动默认拒绝或停下报告。提交一律用显式路径暂存与提交。

## 3. 每次迭代的固定执行顺序

### 第 1 步：收拢开发线到本地 `main` 并过离线门禁

```sh
git status --short --branch
git fetch origin
git rev-list --left-right --count main...origin/dev
git merge --no-ff --no-edit origin/dev   # 或合并本地 dev / 指定特性分支；已包含则 Already up to date
make check
```

- 合并前确认本地 `main` 工作树干净。出现冲突时按双方提交意图就地解，绝不盲选 ours/theirs；无法无损保留双方意图时执行 `git merge --abort` 停下汇报，不带冲突强发。
- `make check` 现包含全部离线门禁：`structure`（必需文件、Notes 格式、文档链接）、`test`（RemoteKit 测试）、`alignment`（对齐守卫）、`release-test`（发版脚本与 Android 版本脚本单测，见 [check-structure.sh](../scripts/check-structure.sh) 与 [release.test.mjs](../scripts/release.test.mjs)）。
- 本机装有 JDK 17 与 Android SDK 35 时可加跑 `make android-test`；本机无 Java 时 Android 单测与 Lint 由 GitHub Actions `check` job 把关（`release` job 声明了 `needs: check`，检查不过不会出包）。

### 第 2 步：只读体检并确定版本号

```sh
make release-preflight
make release-ios-status
```

`make release-preflight` 只读检查工作树、快照谱系与敏感文件、三端版本一致性、Xcode 登录条目、`xcodegen`、iOS 禁用 `import`、GitHub 与 ASC 只读连通。任一硬项 `FAIL` 先处理再发；离线环境可用 `OFFLINE=1` 只跑本地项。

### 第 3 步：升 iOS 构建号并提交

```sh
make release-bump-ios BUILD=<新build号>            # 可选加 VERSION=<x.y.z> 改 marketing 版本
git diff -- ios/project.yml ios/Whale.xcodeproj/project.pbxproj
git commit -m "chore(ios): bump build to <新build号> for release" -- ios/project.yml ios/Whale.xcodeproj/project.pbxproj
```

- 脚本只改 `ios/project.yml` 的三端版本行并执行 `xcodegen generate` 同步 `project.pbxproj`，随后交叉断言两文件版本完全一致，不直接手改 `pbxproj`。
- 默认要求 `project.yml` / `project.pbxproj` 事先无未提交改动，避免卷入共享工作树里别人的修改。
- 提交后再次跑 `make check`，保证即将构建与生成快照的 `main^{tree}` 是验证通过的干净树。

### 第 4 步：发出一张汇总确认卡

按 §2 的 4 项列出发版参数让用户一次确认。拿到确认前，停在本地提交，不推送、不上传。

### 第 5 步：Android 快照推送与 CI 发布验收

先在本地预生成快照检查（不推送）：

```sh
make release-snapshot
```

确认新快照的唯一父提交等于最新 `origin/main`（或提示远端已是同一文件树）、源树等于 `main^{tree}`、敏感扫描通过后，执行推送（已获当次授权）：

```sh
make release-snapshot PUSH=1 ANDROID_BUMP=patch
```

这条命令的防错与防双发规则：

- 推送前重新核对远端 `origin/main` 仍等于生成快照时的父提交；若被别人推进则拒绝推送，重新同步后再来，绝不强推。推送执行的是 `git push origin public-main:main`，不是 `main:main`。
- 同时更新本地 `public-main` 分支指针（若 `public-main` 被别的工作树占用则拒绝移动，保护那个工作树）。
- **避免同树分叉**：若本地只有一条直接基于公开基线的提交，脚本用原时间、当前 Git 身份和公开说明尝试重建，只有编号完全一致才复用。远端已是同一文件树时不创建空提交，也不重复推送。
- **自动回合仅限 `PUSH=1` 和本地 `main`**：推送成功或确认远端已同步后，快照若不在本地历史中，脚本在分支未移动、工作树干净、两端文件树一致时快进或生成仅本地的合并提交，保留全部本地历史。不再单独照着预览手动推送；若旧流程已推送同树快照，在确认远端与本地内容一致并获授权后，可用 `make release-snapshot PUSH=1` 补回合，不带 `ANDROID_BUMP`。核对 `git diff origin/main...main` 应为空；保留私有历史时本地仍可能领先。取舍见[快照同步记录](../.agents/notes/implemented/process/2026-12-27-public-snapshot-alignment.md)。
- **Android 触发分流（`planAndroidReleaseTrigger` 机械判定）：**
  - 变更包含 `android/**` 或 `.github/workflows/android.yml` 且 `ANDROID_BUMP=patch`：推送本身已触发 CI 的 `patch` 发布，脚本不再手动 dispatch，杜绝连发两版。
  - 变更不含上述路径（例如纯 iOS 修复但按默认双端同发）：推送不会触发 Android CI，传了 `ANDROID_BUMP` 时脚本才补跑一次 `gh workflow run android.yml --ref main -f version_bump=<bump>`。
  - 变更含 `android/` 但指定了 `minor` / `major`：push 会先自动发 `patch`。`snapshot --push` 遇到这种组合会在**推送前拒绝**（本地快照已生成但不推，避免触发意外 patch）。正确顺序：先推 `git push origin public-main:main` 后立即 `gh run cancel <push触发的run_id>` 取消那个 run，再 `gh workflow run android.yml --ref main -f version_bump=<minor或major>`。

验收 Android（只读）：

```sh
make release-android-status WATCH=1
gh release view <android-v版本-build.构建号> --repo zhu1090093659/whale
```

核对清单：CI `check` 与 `release` 都 `success`；Release `isPrerelease=true`、`isDraft=false`；tag 与 APK 指向本次推送的快照提交；含 `.apk` 与 `.apk.sha256` 资产；签名证书 SHA-256 等于 `88065d61bd941c64357426c6c4392724a1c48090f277b0326e52332e63a3950c`（与 [密钥保管记录](../.agents/notes/implemented/process/2026-12-26-android-release-signing-key-custody.md) 核对的固定密钥一致，不一致立即停止并告知用户）。

### 第 6 步：iOS 归档、上传与内部可装验收

用后台任务跑，不要套短超时的前台 shell 把 `xcodebuild` 中途杀掉：

- 代理执行：`bash` 工具设 `run_in_background: true` 运行 `make release-ios-upload`，再用 `job_output({ wait: true })` 分段等待完成（外层程序超时时后台 job 不会被连带杀死）。
- 人工终端直接执行 `make release-ios-upload` 等它跑完；只归档不上传用 `make release-ios-upload ARCHIVE_ONLY=1`。

脚本内固化的判据顺序：

1. 校验工作树干净（归档必须对应干净提交）且 `project.yml` 与 `pbxproj` 版本一致。
2. 用独立派生目录 `ios/build/dd-release` 做 Release archive（不与其他构建通道抢 `dd-foundation` / `dd-measure`），归档落在 `ios/build/Whale-<version>-b<build>.xcarchive`，日志落在同目录 `archive-*.log`（均在 gitignored 的 `ios/build/` 下，留作符号与证据）。
3. 核对主 App 与所有 `.appex` 扩展的 `CFBundleShortVersionString` / `CFBundleVersion` 一致，`otool -L` 无禁用库。
4. 若 `ios/build/ExportOptions-upload.plist` 不存在则自动生成标准模板（`destination=upload`、`method=app-store-connect`、`signingStyle=automatic`、`teamID=P7595YVTRB`、`uploadSymbols=true`）；已存在则校验 `destination` 必须是 `upload` 而不覆盖。
5. 执行 `xcodebuild -exportArchive ... -allowProvisioningUpdates`，以退出码 0 且日志含 `Upload succeeded`、`EXPORT SUCCEEDED` 为上传成功（导出目录可能被 Xcode 回收，属正常）。若报 Apple 账号会话失效（`Failed to Use Accounts` 等），按 [TestFlight 上传坑记录](../.agents/notes/implemented/process/2026-11-02-testflight-upload-and-asc-api-traps.md) 第 8 条请账号持有人在 Xcode → Settings → Accounts 重新登录后再传，不重试无意义参数。
6. 每 30 秒只读轮询 ASC（不依赖 `filter[version]`，按 marketing version 关系端点核对归属）：直到 `processingState=VALID` 且 `usesNonExemptEncryption` 非 `null` 且 `buildBetaDetail.internalBuildState=IN_BETA_TESTING` 才返回 0。
7. 若进入 `needs_compliance`（`MISSING_EXPORT_COMPLIANCE`）：内部测试组此时**也不能安装**。脚本打印 `https://appstoreconnect.apple.com/apps/6826096982/testflight/ios` 并继续只读轮询；请账号持有人在网页给该构建点「缺少合规信息」按实情作答保存。保存后脚本自动捕获状态迁移并报可装。默认不让代理调 `PATCH` 写合规（key 实测 403），确需试一次也必须当次明确授权且 403 即停。

若上传曾被外部中断或超时：先 `ps aux | grep [x]codebuild` 确认旧进程已退出，再跑 `make release-ios-status` 查 ASC 是否已收录该 build，确认没有传成功后再重跑，绝不盲目重复上传。

### 第 7 步：回合 `dev` 与交付汇报

```sh
make release-sync-dev
```

- 脚本从 `git worktree list --porcelain` 自动定位检出 `dev` 的工作树（不硬编码路径），要求该工作树无未提交改动且当前分支确为 `dev` 后执行 `git merge --no-edit main`。若工作树脏则报错退出，不碰里面任何文件；若合并出现冲突或失败，自动 `git merge --abort` 恢复干净现场、复核干净后报错并列出冲突文件，交人工按意图解冲突，不把半截合并留在共享工作树里。
- 脚本只回合**本地** `dev`，**不推送** `origin/dev`。需要把 `dev` 推回远端时，须先确认无其他会话并发修改并单独取得当次推送授权，再执行 `git push origin dev`（普通非强推，拒绝非快进说明远端有新提交，先合入再推）。

交付汇报必须包含：

- **代码与推送**：本地 `main` 提交（合并 + 版本号）与 `main` 回合 `dev` 的本地结果；远端 `origin/main` 收到的快照 SHA；`origin/dev` 是否推送（未推就明说未推）。
- **Android 证据**：CI run URL 与两 job 结论、Release tag/URL、APK 文件名与 SHA-256、签名证书指纹、是否 pre-release。
- **iOS 证据**：ASC build id、`version (build)`、`processingState`、`internalBuildState`、合规状态；说明内部测试组依据（`hasAccessToAllBuilds` 或显式挂载）。
- **未证明项**：Android 真机覆盖安装未实测就写「未经 Android 物理真机验收」；iOS 新功能未在 iPhone 17 真机安装验证就写「本次验证到 ASC 构建与内部可装，新功能真机回归未跑」；外部组与商店提审未做也如实列出。

## 4. 入口速查

| Make 目标 | 对应子命令 | 是否写远端 / 改文件 | 关键可选参数 |
| --- | --- | --- | --- |
| `make release-preflight` | `preflight` | 只读（含联网 GET 与 `git fetch origin main`） | `OFFLINE=1`、`ALLOW_DIRTY=1` |
| `make release-bump-ios` | `bump-ios` | 改 `ios/project.yml` 与 `pbxproj`，不提交 | `BUILD=<n>`（必填）、`VERSION=<x.y.z>` |
| `make release-snapshot` | `snapshot` | 默认只改本地 `public-main` ref；`PUSH=1` 才推 `origin/main` | `PUSH=1`、`ANDROID_BUMP=patch` |
| `make release-ios-upload` | `ios-upload` | 本地归档并上传 ASC；轮询只读 | `ARCHIVE_ONLY=1`、`NO_POLL=1`、`TIMEOUT_MIN=<分钟>` |
| `make release-ios-status` | `ios-status` | 只读 | `BUILD=`、`VERSION=`、`WATCH=1` |
| `make release-android-status` | `android-status` | 只读 | `RUN_ID=`、`WATCH=1` |
| `make release-sync-dev` | `sync-dev` | 合本地 `main` 到本地 `dev`（工作树须干净），不推送 | — |
| `make release-test` | `node --test` | 纯离线单测，不碰工作树文件 | — |
| `make release-relay` | `relay-package` | 本地测试 Go 中继，交叉构建 Linux、Windows、macOS 的 amd64/arm64 单文件和 SHA-256 清单 | 不改版本、不推送、不上传 |

## 5. 踩坑速查与归属记录

个人中继候选包的命令与配置见[独立中继手册](standalone-relay.md)。每次打包使用新的 `build/whale-relay-*` 目录。构建成功只证明能生成相应目标，不证明该平台实机启动或签名完成。Go 与配套宿主、iOS、Android 未完成联合验收前不公开分发，发布仍需当次确认。

| 坑 / 信号 | 正确做法 | 归属记录 |
| --- | --- | --- |
| ASC API 401 `NOT_AUTHORIZED` | JWT 必须用 `dsaEncoding: "ieee-p1363"`（脚本已内置）；用 `AuthKey_*.p8` 不是 `SubscriptionKey_*.p8` | [TestFlight 上传与 ASC API 的坑](../.agents/notes/implemented/process/2026-11-02-testflight-upload-and-asc-api-traps.md) |
| `POST /betaGroups/.../builds` 422（内部组） | 内部组 `hasAccessToAllBuilds=true` 自动覆盖构建，本来就不能显式挂；**但这不等于不用答出口合规** | 同上 |
| 外部组 422 不可分配 / 内部组 `MISSING_EXPORT_COMPLIANCE` | 都是出口合规未答；本 key `PATCH` 返回 403，走网页点，不反复重试 | 同上 |
| `-exportArchive` 后找不到导出目录 | `destination=upload` 成功后目录可被回收，看日志三行与退出码 | 同上 |
| 导出报 `Failed to Use Accounts` / 无本地分发证书 | Xcode 账号会话掉了；本机只有 Development 证书，靠 Xcode 登录账号云签名，登录后原归档重传即可 | 同上 |
| 推送公开仓把本地历史链带出去 | 只用 `public-main` 快照 `commit-tree` 链推 `public-main:main` | [AGENTS.md](../AGENTS.md) |
| 快照同步后 GitHub Actions 工作流消失 | 源树没带 `.github/`；脚本快照前强制校验必需 CI 文件在树内 | [Android CI 决策记录](../.agents/notes/implemented/process/2026-12-25-android-release-ci.md) |
| 想发 Android 但推了 `origin/main` 后 CI 没跑 | 检查是否改了 `android/**` 或 `android.yml`；没改则需手动 `workflow_dispatch`（防双发规则见第 5 步） | [android/README.md](../android/README.md#releases) |
