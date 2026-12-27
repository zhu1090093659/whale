# Agent Note: 根 Makefile 是唯一任务入口，结构约束交给脚本

Status: implemented

## Problem

新人 clone 下来之后要读四个地方才知道怎么把仓库跑起来：

- 根 `README.md`：`xcrun swift package resolve`、`xcrun swift build`、一条 `xcodebuild ... TailscaleMeasure`。
- `Remote/README.md`：`cd Remote && xcrun swift test`（本仓唯一的回归测试，39 个用例 3 秒，不联网、不需要设备），以及模拟器与真机两条 `xcodebuild`。
- [scripts/](../../../../scripts) 6 个脚本：真机安装、真机测量、网络探针、一次性体检、中继缓存对照、链接证明。其中 4 个需要真机或网络，**跑测试的路径不在其中**。
  - 2026-10-26 复算：上面这一行记的是当时的样子。其中「一次性体检」`preflight.sh` 与「中继缓存对照」`relay-cache-check.sh` 已随两条简化记录删掉，见 [真机探测 App 的两个脚本没有入口](../simplification/2026-10-26-probe-app-scripts-without-entry.md) 与 [两把没有入口的一次性量具](../simplification/2026-10-26-one-off-gauges-without-entry.md)。今天剩下真机安装、真机测量、网络探针、链接证明四条。
- 没有任何一处说明「哪些文件必须存在」：占位文件缺席、必需文件被删、文档里的相对链接写错，都不会有人发现。

于是「依赖能装、测试能跑」只有散文描述，没有可执行入口；结构约束只存在于人的记忆里。

## Decision

- 根 [Makefile](../../../../Makefile) 是唯一任务入口，`make help` 自解释，覆盖 `deps`（解析依赖）、`build`（macOS 侧构建）、`test`（`Remote/` 的协议核心测试）、`smoke`（macOS 链接冒烟）、`structure`（结构校验）、`check`（结构与测试的聚合门禁）。
- 它只包装既有工具：`xcrun swift` 与既有 `scripts/*.sh`。不引入第二套构建系统，不新装 lint/format 工具——本仓没有，也不为了目录好看引入用不到的依赖。
- [scripts/check-structure.sh](../../../../scripts/check-structure.sh) 把可机械检查的稳定约束收进脚本：必需文件与目录存在；Agent Notes 的路径与头部格式；手写文档（`README.md`、`AGENTS.md`、`Remote/README.md`、`docs/*.md` 与记录本身）里的相对链接真实存在。只读、幂等、有问题非 0 退出。
- `make check` 只跑**离线可跑**的部分：结构校验 + `Remote/` 测试。根包的构建要下载 79 MB 的 `CTailscale.xcframework`，不进聚合门禁。

## Alternatives considered

**不加 Makefile，把 `scripts/` 当入口，README 里补一节命令清单。** 文件更少，但入口仍是散文：`scripts/` 里的脚本面向真机与网络，每天该跑的测试不在其中；命令清单还会和两个 README 的构建小节形成第二份定义，两边必然漂移。2026-10-16 用户选择加 Makefile。

**把结构校验做成 CI job（GitHub Actions）。** 本仓 `git remote -v` 为空：没有远端、没有 CI 配置。为一次结构搭建引入 CI 是给未来加负担，也不会让本地新检出更可靠。等真的有远端与协作者时再议。

**顺手给根包补测试目标。** 根 `Package.swift` 的注释说纯函数部分可测，但根包目前没有 `testTarget`，在根目录跑 `swift test` 会直接报 no tests found。补测试是写新测试，不是搭结构；本记录只登记这个缺口，不假装它已解决。

## Consequences

- 新增一个必需文件或一个新脚本，就要在 `scripts/check-structure.sh` 里登记，否则校验存在却形同虚设。
- `make check` 通过不等于根包能构建：根包的构建依赖 79 MB 框架下载与真机，属 `make deps`/`make build`/`make smoke` 的范围，其中 `make smoke` 需要网络。
- 门禁与 README 都可能过时；好在文档里写下的路径会被链接检查读到，写错能机械地暴露出来。
- **2026-12-26 事实同步：** `make check` 现为 `structure` + `test`（`ios/` 的 RemoteKit 测试）+ `alignment` + `release-test`（`scripts/release.test.mjs` 与 `android/tools/release-version.test.mjs`），仍全部离线可跑；新增发版脚本与文档已登记进 `check-structure.sh` 必需文件。入口见 [统一双端发版流程记录](2026-12-26-unified-release-process.md)。
