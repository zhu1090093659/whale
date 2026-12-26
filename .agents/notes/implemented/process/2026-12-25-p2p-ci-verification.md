# Agent Note: P2P 垂直交付的全面验证 CI

Status: implemented

## Problem

公开快照分支 `public-main` 上没有覆盖 Go、RemoteKit Swift 包、iOS App 编译、Linux NAT/UDP 集成实测、形式化模型与结构门禁的统一拉取验证：原有 [android.yml](../../../../.github/workflows/android.yml) 只在推送到 `main` 时触发检查，且同一工作流内含依赖仓库密钥的签名发布步骤，不能在个人 fork 的 `public-main` 上直接复用。P2P 与安全会话改动横跨宿主协议、中继服务、iOS 核心包与 App target、Android 与形式化模型，需要一条不读密钥、权限最小、超时可界定、能把所选子系统与未选子系统区分清楚的自动验证流水线，同时避免无关目录改动空跑重任务。

验证方式本身也暴露了两个本机工程问题。其一，早期 [scripts/check-structure.sh](../../../../scripts/check-structure.sh) 在循环里对每条 Note 逐文件派生外部 `find`/`grep`/`sed`/`head` 等进程，在 Windows Git Bash 下几百条记录与文档链接会产生大量原生进程创建（MSYS/Cygwin fork 成本远高于 Linux），形成进程风暴与弹窗卡顿。其二，本机定位形式化工具时出现过脱离受控任务生命周期、无目录范围限制的孤立 `find / -name tla2tools.jar` 全盘扫描：它既拖慢磁盘和 shell 会话，又不能替代版本与 SHA-256 固定的工具链验证。Wave 3A 明确要求不再用本地工具链补跑替代 CI。

## Decision

以 [p2p-verification.yml](../../../../.github/workflows/p2p-verification.yml) 作为本仓统一自动验证入口，推送监听 `main` 与 `public-main`，同时响应所有 `pull_request` 与手动 `workflow_dispatch`；全局 `permissions: contents: read`，不引用任何 secrets。所有第三方 action 均固定到已核验的提交 SHA。

- `changes` 任务用纯 `git diff --name-only`（手动触发或缺失有效基线时用 `git ls-files`）计算改动路径，输出 `go`、`ios`、`formal`、`android`、`network` 五个开关，不引入第三方路径过滤 action。共享契约/测试向量正则覆盖 `protocol-v1.md`、`transport-p2p-v1.md`、`transport-secure*.md`、`transport-connectivity*.md` 以及向量文件；纯新增 `docs/transport-implementation-status.md` 不在共享正则中，单独改该文件时由常驻 `structure` 检查链接与 Note 格式，手动 `workflow_dispatch` 会全选所有开关。
- `structure` 任务无路径条件，每次触发都在 Ubuntu 上执行 `bash scripts/check-structure.sh`。**结构脚本改为 Bash 内建 glob/正则的取舍**：开启 `shopt -s globstar nullglob` 后一次展开 `note_files=(.agents/notes/**/*.md)` 数组；路径格式与生命周期用 `[[ $note =~ $NOTE_PATH_RE ]]` 和 `case` 判定；前三行用内建 `mapfile -t -n 3 header < "$note"` 读入；正文关键字用 `content=$(<"$note")` 加 `[[ ... == *...* ]]` 判定；Markdown 链接用 `while [[ $line =~ \]\(([^)]+)\) ]]` 的 `BASH_REMATCH` 循环解析。这样消除了每条记录派生外部 `find`/`grep`/`sed`/`head` 的进程风暴，在 Windows Git Bash 与 Ubuntu 上都只依赖 Bash 内建能力；代价是脚本明确依赖 Bash 4+（脚本在版本不足时直接报错，不让 macOS 默认 Bash 3.2 静默漏扫），且 `$(<"$note")` 命令替换仍会 fork 一个 Bash 子 shell，并非完全零 fork——但子 shell 不执行外部原生程序，开销与外部工具链不可同日而语。`changes` 逐行读取变更路径后使用 Bash `[[ $path =~ $pattern ]]`，既不让 `printf | grep -q` 在 `pipefail` 下被 SIGPIPE 误判，也保留 `^`/`$` 的行锚语义；直接对整个多行变量做正则会把 `^` 解释为全串开头，运行 `51899174579` 曾因此漏选全部子系统，不能计为有效验收。
- `go` 任务在 Ubuntu 上按 [go.mod](../../../../Server/go/go.mod) 的 `go 1.23` 通过 `actions/setup-go` 安装 Go，工作目录 `Server/go` 内依次做 `gofmt -l .` 非空即失败、`go vet ./...`、`go test -race ./...`（包含 `secure_session_test.go` 跨语言向量与服务端测试），超时 20 分钟。
- `ios` 任务首选 `macos-26-intel`（避免原 `macos-latest` 指向的 `macos-26-arm64` 池频繁排队 ~15 分钟未获 runner 而被平台取消；两个镜像均为 macOS 26.7.3、默认 Xcode 26.6 与 iOS 26.0–26.5 SDK），第一步先在根目录记录 `started=true` 及 `uname -m`/`sw_vers`/`xcodebuild -version`/`xcrun swift --version`，随后在 `ios/` 执行 `xcrun swift test`（[Package.swift](../../../../ios/Package.swift) 支持 `.macOS(.v15)` 宿主测试，不启动模拟器）与 `xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug CODE_SIGNING_ALLOWED=NO build`，补齐 Swift 包测试之外的 **iOS App target 编译**证据，超时 20 分钟。新增按需回退任务 `ios-fallback`（`runs-on: macos-26`）：仅在整条 run 未被取消、且 `ios` 因未启动（`started != 'true'`）被平台标为 `cancelled` 时启动，避免并行双占 Mac runner，也不在代码编译/测试失败或手动取消时重试。
- `network-integration` 任务在 Ubuntu 安装 `iproute2` 与 `iptables`，先 `go test -c -o "$RUNNER_TEMP/relay-nat.test" ./internal/relay` 编译测试二进制，再以 `sudo env WHALE_NAT_TEST=1 ... -test.run '^TestNATNamespaceIntegration$' -test.timeout=90s` 运行 `nat_integration_test.go` 的 Linux 网络命名空间测试。它用真实 netns、veth、NAT/iptables 规则与 UDP socket 核对 STUN `XOR-MAPPED-ADDRESS`、映射端口与 NAT 拓扑连通行为，补上了纯 loopback 单测证明不了的内核 NAT/UDP 转发层证据；但它仍是受控 Linux 命名空间实验，不冒充运营商 CGNAT、对称 NAT 硬件网关或真机蜂窝网络实测。
- `formal` 任务在 Ubuntu 上安装 Temurin Java 21 与 Python 3.12，下载固定 `tla2tools` `v1.8.0` 的 `tla2tools.jar` 并用 SHA-256（`9b36e67cd0e1200c7c9cb7cb33ee3b23ace9df55d15e90a9a939f04a5a771ea1`）强校验，在独立 venv 中固定安装 `z3-solver==4.13.0.0`，显式传入 `JAVA`、`TLA_JAR`、`PYTHON`、`STATES_ROOT` 调用 [formal/run.sh](../../../../formal/run.sh)。`formal/run.sh` 已接入 `PeerRouteSelection` 的 `_current.cfg`、`_fixed.cfg` 与新增 `_fixed_live.cfg` 活性证明，以及扩展后的 `verify_peer_route_selection.py`；脚本静态预期汇总为 26 条 current 反例 + 6 个 fixed 穷尽证明 + 1 个 fixed_live 活性证明 + 75 条 Z3 检查（见 `formal/REPORT.md` 顶部声明）。
- `android` 任务只做验证不做发布：沿用 JDK 17 与 `gradle/actions/setup-gradle` 跑 `testDebugUnitTest lintDebug` 及 `node --test tools/release-version.test.mjs`，不含签名与 Release 步骤，超时 45 分钟。`--stacktrace` 保留 Gradle 异常，失败时再从 JUnit XML 输出每个断言的消息和完整测试帧，避免只凭测试名猜实现；Robolectric 运行时仓库通过 `tasks.withType<Test>().configureEach` 显式固定到 Maven Central 官方备用域名，规避 `repo1.maven.org` 的 429 限流。
- **汇总门禁 `verify`（job name 为 `Verification gate`）**：`needs` 覆盖 `changes`、`structure`、`go`、`ios`、`ios-fallback`、`formal`、`android`、`network-integration`，带 `if: ${{ always() }}` 在部分前置任务失败或被跳过时仍运行。脚本逐项断言：`changes` 与 `structure` 必须为 `success`；非 iOS 子系统在其 `changes` 输出为 `true` 时必须为 `success`、为 `false` 时必须为 `skipped`；iOS 在未选中时主备均须为 `skipped`，选中时只接受「`ios=success` 且 `ios-fallback=skipped`」或「`ios=cancelled` 且 `started != 'true'` 且 `ios-fallback=success`」；任一不符即非零退出。这消除了 GitHub Actions 默认把 `skipped` 当通过、`always()` 汇总漏检 `network-integration`、路径开关失配或主任务真失败被回退掩盖的盲区。
- 设置 `concurrency` 按 ref 分组，拉取请求有新推送时取消旧运行，`push` 运行不打断。
- **静态检查（`go vet` / `tsgo`）与动态机检分层**：`go vet ./...` 已进入本仓 `go` job，但单独跑一次 `go vet` 只算类型/静态规则证据。仓外宿主桥 `dsh-web/packages/dsh-remote-bridge` 的 `tsgo`（`package.json` 的 `typecheck`：`tsgo --noEmit && tsgo -p tsconfig.test.json --pretty false`）在 `dsh-web` 仓，**不在本工作流覆盖范围内**；不能把本仓 CI 全绿写成外部桥 `tsgo` 或 Vitest 已通过。
- **孤立全盘搜索终止与验证收口纪律**：本机那次孤立 `find / -name tla2tools.jar` 已经终止，后续不再重启同类全盘查找，也不再在本机为补齐结果去下载工具、启动脚本或跑长测试。本轮动态验证全部交给 GitHub CI；本机只保留只读源码/文档核对。这样同时避免无边界磁盘遍历、工具版本漂移和未固定环境的“本机过了”伪证据。

## Alternatives considered

- **在工作流顶层配置 `paths` 过滤：** 写法最简，但一旦只改文档或 `formal/`，`structure` 与未匹配任务会整体跳过，后续若把任务设为必需检查也难以区分「通过」与「未触发」，因此改为任务级 `if` 加独立常驻 `structure` 与显式 `verify` 汇总门禁。
- **只依赖 GitHub 对 `skipped` 的默认分支保护语义，不设 `verify` 汇总门禁：** 落选。路径开关表达式、job 名或 `needs` 条件一旦写错，可能出现未预期的 `skipped` 而分支保护仍视为非失败；`verify` 显式核对 `selected=true → success`、`selected=false → skipped`，把开关与实际结果绑定。
- **引入 `dorny/paths-filter` 等第三方过滤 action：** 规则声明直观，但增加一个外部供应链依赖；纯 `git diff` 在 `fetch-depth: 0` 下即可完成，行为完全可控。
- **直接给 `android.yml` 的 `push.branches` 加上 `public-main`：** 会让其 `release` 分支逻辑与签名密钥路径在 fork 上被触发或造成配置混淆，且超出本次只新增独立验证工作流的范围，故保留原文件不动，把无密钥的 Android 检查复制进新工作流。
- **正式验证使用 runner 自带 Go/Java/Python 或浮动最新版 Z3：** runner 镜像预装版本随镜像滚动，`tla2tools` 与 Z3 求解结果对版本敏感；固定 jar 版本加哈希校验、固定 `z3-solver` 版本能把环境漂移排除在验证结论之外。
- **在本机继续跑孤立 `find / -name tla2tools.jar` 或下载临时 `tla2tools.jar` 补跑形式化：** 落选。`/` 全盘搜索无范围上限、易产生孤立后台进程和磁盘 IO 风暴；临时下载版本/哈希未经过 CI 固定校验，也违反本轮“验证全部交给 GitHub CI”的收口约束。正确做法是在 CI 用固定 URL、固定 SHA-256 下载到 `$RUNNER_TEMP/formal-tools` 并复跑。
- **结构脚本保留逐文件外部 `grep`/`sed`/`find` 管道，或改用 Python/Node 重写：** 外部进程循环在 Windows Git Bash 下进程创建开销极大，是进程风暴的直接来源；另引 Python/Node 又增加结构门禁的运行时依赖。选 Bash 内建 glob/`[[ =~ ]]`/`mapfile` 读取，接受少量命令替换子 shell 与 Bash 专属语法的限制，因为脚本本来就以 `#!/usr/bin/env bash` 运行。
- **始终绑定 `macos-latest`（`macos-26-arm64`）单池，或改为并行 matrix 同时跑 Intel 与 arm64：** 单池持续受 GitHub `macOS arm64` 容量公告影响，主仓运行 `51979074614` 与 fork 运行 `51899387748`、`51902391790`、`51974344426`、`51976229839` 均在排队 ~15 分钟后因 `The job was not acquired by Runner of type hosted even after multiple attempts` 被平台取消（`steps` 为空）；并行 matrix 则会在 macOS 资源本就紧张时双倍占用 runner。改为 Intel 首选加未启动才触发的 arm64 串行回退（显式固定 `macos-26-intel` 与 `macos-26`，防止 `macos-latest` 后续漂移），既避开拥塞主池，也保持 Xcode 26.6 工具链一致且不双占配额。
- **使用 `macos-15-intel` 并切换 `Xcode_26.3.app` 作为首选：** `macos-15-intel` 默认 Xcode 为 16.4、最高仅预装 Xcode 26.3（缺 iOS 26.4/26.5 SDK），相比与原镜像同代的 `macos-26-intel` 存在工具链降级差异，暂留作后续若 Intel 26 池亦拥塞时的再评估选项。
- **只用 loopback STUN 单测代替 Linux NAT namespace CI：** loopback 不会经过真实 netns 路由、SNAT/DNAT 与 iptables conntrack，不能证明 NAT 映射端口和 UDP 回程。Linux namespace 测试覆盖受控 NAT 数据路径，同时诚实保留它不是运营商/硬件网关证据的边界。

## Consequences

- 推送到个人 fork 的 `public-main`、向上游发起的 `pull_request` 以及手动触发都会运行验证；fork 上推送 `public-main` 不会触发 Android 签名发布，也不暴露任何凭据。
- `verify` 汇总门禁让分支保护只需要盯 `Verification gate` 一个结果即可区分“选中且通过”“未选中跳过”“失败/意外跳过”。但如果某个 PR 只改了未命中共享正则的状态文档或仓外不相关文件，`go`/`ios`/`formal`/`android`/`network-integration` 会按设计为 `skipped`——`verify` 绿只证明路径规则与已选检查成立，不能宣称所有子系统在本次运行都重跑过。手动 `workflow_dispatch` 或修改任一共享契约文档会全量选中。
- iOS CI 从只测 RemoteKit Swift 包扩展到 `Whale.xcodeproj` generic iOS 设备无签名编译，能抓 App target / plist / 模块接线级编译错误，但仍不证明签名安装、Widget 真机运行或物理 iPhone 17 网络行为。
- Linux NAT 测试在 GitHub runner 上需要 `sudo` 与 apt 安装 `iproute2`/`iptables`；若 Ubuntu 镜像或内核缺 iptables/nft 兼容能力会显式失败而不会静默跳过（因为脚本与 `verify` 都要求选中 job `success`）。它证明受控 Linux NAT 拓扑下的 STUN/UDP 行为，不替代真实运营商与家庭网关矩阵。
- 结构脚本使用 `shopt`、数组、`[[ =~ ]]` 与 `mapfile`，必须由 Bash 执行；在 Windows 本地手工用 `sh scripts/check-structure.sh` 调用会失败，应通过 CI 或显式 `bash scripts/check-structure.sh`。本轮按收口纪律未在本地运行，格式与链接结论以 CI `structure` job 为准。
- `formal` 与 `network-integration` 任务依赖 GitHub Releases、PyPI、Ubuntu apt 等外部网络构件；`tla2tools.jar` 下载失败或哈希不符会立即报错退出，不会静默换源或跳过。Wave 2A 形式化扩展在本地未重跑 TLC/Z3，本轮也不补跑本地结果，机器判定完全以 CI `formal` job 日志为准。
- 本工作流只证明本仓可自动机检的编译、静态 `go vet`、单测、race、Lint、Linux namespace NAT/UDP 集成与形式化模型；仓外 `dsh-web` 桥的 `tsgo`/Vitest、生产公网部署与配置、跨仓加密 RPC + `readToken` + GET 互操作以及物理真机切换仍需各自证据，不能由本仓 CI 通过替代。分层矩阵见 [transport-implementation-status.md](../../../../docs/transport-implementation-status.md)。
- 当前有效证据：Whale 运行 `51905850264` 的 Android、结构与汇总门禁全绿，运行 `51899387748` 的 Go、形式化、NAT 与结构检查全绿；dsh-web 运行 `51898885184` 全绿。iOS 在 `51899387748` 与 `51902391790` 均在 macOS 队列中取消、没有实际编译或测试结论，因此仍不得宣称全栈验收或真机验收。
- 终审续验：运行 `51899174579` 因多行变量直接正则导致全部子系统漏选，不计验收；逐行匹配修复后，运行 `51899387748` 的 Go、形式化、NAT 与结构通过。Android 新目录撤销用例进一步定位到 force 唤醒后仍被 `nextDueAtMs` 重新催眠的问题，已改为 force 时绕过等待；撤销只使用 tracker 已接受的当前目录，iOS 同样只发布 `tracker.current`。测试核对旧 LAN 关闭、Relay 接管与旧 LAN 写计数不增长，最终由运行 `51905850264` 全部通过；临时诊断日志已移除。
- iOS CI 切换为 `macos-26-intel` 首选 + `macos-26` 未启动回退后，预期可缓解 GitHub `macOS arm64` 池容量紧张导致的 15 分钟排队取消；但 GitHub 托管 macOS 池整体仍受平台容量波动影响，且若首选池也出现 15 分钟未获 runner，串行回退仍会引入额外等待。本机为 Windows，本轮改动尚未在远端 GitHub Actions 触发实跑前，不得宣称 `macos-26-intel` 排队速度、`ios-fallback` 触发路径或提交 `961c244` 的 iOS 测试与 App 编译已通过。
- 决策边界与架构侧的进程风暴取舍已与 [P2P 架构决策记录](../architecture/2026-12-25-p2p-transport-foundation.md)互链；结构规则本身仍归 [Agent Notes README](../../README.md) 与 `scripts/check-structure.sh`。
