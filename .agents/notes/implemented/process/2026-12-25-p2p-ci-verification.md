# Agent Note: P2P 垂直交付的全面验证 CI

Status: implemented

## Problem

公开快照分支 `public-main` 上没有覆盖 Go、RemoteKit Swift 包、形式化模型与结构门禁的统一拉取验证：原有 [android.yml](../../../../.github/workflows/android.yml) 只在推送到 `main` 时触发检查，且同一工作流内含依赖仓库密钥的签名发布步骤，不能在个人 fork 的 `public-main` 上直接复用。P2P 改动横跨宿主协议、中继服务、iOS 核心包、Android 与形式化模型，需要一条不读密钥、权限最小、超时可界定的自动验证流水线，同时避免无关目录改动空跑重任务。

## Decision

新增 [p2p-verification.yml](../../../../.github/workflows/p2p-verification.yml)，推送只监听 `public-main`，同时响应所有 `pull_request` 与手动 `workflow_dispatch`；全局 `permissions: contents: read`，不引用任何 secrets。所有第三方 action 均固定到已核验的提交 SHA（沿用 [android.yml](../../../../.github/workflows/android.yml) 中的固定版本，或对应官方 tag 解析出的提交）。

- `changes` 任务用纯 `git diff --name-only` 判定改动路径（`workflow_dispatch`、无父提交基线或基线缺失时回退为全量），输出 `go`、`ios`、`formal`、`android` 四个开关，不引入第三方路径过滤 action。
- `structure` 任务无路径条件，每次触发都在 Ubuntu 上执行 `bash scripts/check-structure.sh`，保证文档相对链接与 Agent Note 格式门禁不被路径跳过。
- `go` 任务在 Ubuntu 上按 [go.mod](../../../../Server/go/go.mod) 的 `go 1.23` 通过 `actions/setup-go` 的 `go-version-file` 安装 Go，工作目录 `Server/go` 内依次做 `gofmt -l .` 非空即失败、`go vet ./...`、`go test -race ./...`，超时 20 分钟。
- `ios` 任务在 `macos-latest` 宿主上的 `ios/` 目录直接执行 `xcrun swift test`（[Package.swift](../../../../ios/Package.swift) 声明支持 `.macOS(.v15)` 宿主测试），不启动、不依赖任何模拟器，超时 20 分钟。
- `formal` 任务在 Ubuntu 上安装 Temurin Java 21 与 Python 3.12，下载固定 `tla2tools` `v1.8.0` 的 `tla2tools.jar` 并用 SHA-256（`9b36e67cd0e1200c7c9cb7cb33ee3b23ace9df55d15e90a9a939f04a5a771ea1`）强校验，另在独立 venv 中固定安装 `z3-solver==4.13.0.0`；随后显式传入 `JAVA=$JAVA_HOME/bin/java`、`TLA_JAR`、`PYTHON`、`STATES_ROOT` 调用 [formal/run.sh](../../../../formal/run.sh)，超时 20 分钟。
- `android` 任务只做验证不做发布：沿用 JDK 17 与 `gradle/actions/setup-gradle` 跑 `testDebugUnitTest lintDebug` 及发布版本脚本单测，不含签名与 Release 步骤，超时 45 分钟，用于在 fork 的 `public-main` 上补齐 Android 覆盖。
- 设置 `concurrency` 按 ref 分组，拉取请求有新推送时取消旧运行，`push` 运行不打断。

## Alternatives considered

- **在工作流顶层配置 `paths` 过滤：** 写法最简，但一旦只改文档或 `formal/`，`structure` 与未匹配任务会整体跳过，后续若把任务设为必需检查也难以区分「通过」与「未触发」，因此改为任务级 `if` 加独立常驻 `structure`。
- **引入 `dorny/paths-filter` 等第三方过滤 action：** 规则声明直观，但增加一个外部供应链依赖；纯 `git diff` 在 `fetch-depth: 0` 下即可完成，行为完全可控。
- **直接给 `android.yml` 的 `push.branches` 加上 `public-main`：** 会让其 `release` 分支逻辑与签名密钥路径在 fork 上被触发或造成配置混淆，且超出本次只新增独立验证工作流的范围，故保留原文件不动，把无密钥的 Android 检查复制进新工作流。
- **正式验证使用 runner 自带 Go/Java/Python 或浮动最新版 Z3：** runner 镜像预装版本随镜像滚动，`tla2tools` 与 Z3 求解结果对版本敏感；固定 jar 版本加哈希校验、固定 `z3-solver` 版本能把环境漂移排除在验证结论之外。

## Consequences

- 推送到个人 fork 的 `public-main`、向上游发起的 `pull_request` 以及手动触发都会运行验证；fork 上推送 `public-main` 不会触发 Android 签名发布，也不暴露任何凭据。
- 未命中路径的子系统任务显示为 `skipped`，GitHub 将跳过视为不阻塞合并；若后续在分支保护中设为必需检查，需要知悉跳过语义，不能把「全绿」等同于所有子系统本次都重跑过。
- `formal` 任务依赖 GitHub Releases 与 PyPI 下载外部构件；`tla2tools.jar` 下载失败或哈希不符会立即报错退出，不会静默换源或跳过。
- 本工作流只证明可自动机检的编译、单测、Lint、协议/服务测试与形式化模型；真机交互、无线签名安装及实际 P2P 网络连通性仍需按仓库真机验收口径单独取证，不能由 CI 通过替代。
