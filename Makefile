# 唯一任务入口。每条命令都只包装仓库里已有的工具，不引入第二套构建系统。
#
# 命令细节与前置条件归 README（根 README.md 讲项目总览与客户端，ios/README.md
# 讲 iOS 工程细节，Server/README.md 讲服务端）；这里只给可执行的入口。
#
# 决策记录：.agents/notes/implemented/process/2026-10-16-make-and-structure-gate.md

SHELL := /bin/bash
.DEFAULT_GOAL := help

.PHONY: help test android-test android-build structure alignment check release-test release-relay release-preflight release-bump-ios release-snapshot release-ios-upload release-ios-status release-android-status release-sync-dev probe probe-relay bench measure-device


help:  ## 列出所有目标
	@echo "whale — 任务入口"
	@grep -E '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
		| awk 'BEGIN {FS = ":.*?## "}; {printf "  make %-10s %s\n", $$1, $$2}'

test:  ## 跑 ios/RemoteKitTests：协议核心的唯一回归测试，不联网、不需要设备
	cd ios && xcrun swift test

android-test:  ## 跑 Android JVM 单元测试（需要 JDK 17 与 Android SDK 35）
	cd android && ./gradlew testDebugUnitTest

android-build:  ## 构建 Android Debug APK（需要 JDK 17 与 Android SDK 35）
	cd android && ./gradlew assembleDebug

structure:  ## 结构校验：必需文件、Agent Notes 的路径与格式、文档相对链接
	bash scripts/check-structure.sh

alignment:  ## 对齐守卫：.firstTextBaseline 行里的非文本图形必须挂 dsOpticalMark
	bash scripts/check-alignment.sh

check: structure test alignment release-test  ## 聚合门禁：结构校验 + 测试 + 对齐守卫 + 发版脚本单测，全部离线可跑

release-test:  ## 发版工具离线单测：统一脚本纯逻辑 + Android 版本脚本
	node --test scripts/release.test.mjs android/tools/release-version.test.mjs

# 统一发版入口（完整步骤与授权边界见 docs/release-process.md）。推送与上传仍须当次明确授权。
release-relay:  ## 测试并本地交叉构建个人中继候选包和 SHA-256 清单（不上传）
	node scripts/release.mjs relay-package

release-preflight:  ## 发版前只读体检：分支/版本一致性/Xcode 账号/禁链/快照安全/ASC 与 gh 连通（OFFLINE=1 跳过联网）
	node scripts/release.mjs preflight $(if $(OFFLINE),--offline,) $(if $(ALLOW_DIRTY),--allow-dirty,)

release-bump-ios:  ## 同步 iOS 三端构建号并跑 xcodegen（BUILD=<n> 必填，VERSION=<x.y.z> 可选）
	@test -n "$(BUILD)" || { echo "用法：make release-bump-ios BUILD=<正整数> [VERSION=<x.y.z>]"; exit 2; }
	node scripts/release.mjs bump-ios --build=$(BUILD) $(if $(VERSION),--version=$(VERSION),)

release-snapshot:  ## 从本地 main 生成 public-main 快照（默认不推；PUSH=1 推送 origin/main，ANDROID_BUMP=patch 兜底触发）
	node scripts/release.mjs snapshot $(if $(PUSH),--push,) $(if $(ANDROID_BUMP),--android-bump=$(ANDROID_BUMP),)

release-ios-upload:  ## 归档并上传 iOS 到 ASC 并轮询到内部组可装（ARCHIVE_ONLY=1 只归档，NO_POLL=1 不轮询）
	node scripts/release.mjs ios-upload $(if $(ARCHIVE_ONLY),--archive-only,) $(if $(NO_POLL),--no-poll,) $(if $(TIMEOUT_MIN),--timeout-min=$(TIMEOUT_MIN),)

release-ios-status:  ## 只读查 ASC 构建状态（BUILD=<n> VERSION=<x.y.z> 可选；加 WATCH=1 轮询到 IN_BETA_TESTING）
	node scripts/release.mjs ios-status $(if $(BUILD),--build=$(BUILD),) $(if $(VERSION),--version=$(VERSION),) $(if $(WATCH),--watch,)

release-android-status:  ## 只读查 Android CI 与最近 Releases（RUN_ID=<id> 可选；加 WATCH=1 等待完成）
	node scripts/release.mjs android-status $(if $(RUN_ID),--run-id=$(RUN_ID),) $(if $(WATCH),--watch,)

release-sync-dev:  ## 发版后把本地 main 回合到本地 dev（dev 工作树须干净；不推送 origin/dev）
	node scripts/release.mjs sync-dev

probe:  ## 对运行中的宿主做协议探针：loopback 配对后调 session.list / session.titles
	node scripts/ios-probe.mjs

# 协议测量通道：origin 可配（默认中继），每次跑固定样本数，出带全部原始样本的卡片。
# 环境变量：PROBE_ORIGIN（被测 origin）、PROBE_TOKEN_ORIGIN（mint 令牌的 loopback）、PROBE_N。
probe-relay:  ## 协议测量：对 origin（默认中继）采样协议面，出全部原始样本、中位数与 p90
	node scripts/probe-relay.mjs

# 只跑 release 产物：debug/-Onone 的数字不代表用户路径。只出诊断数字，不做门禁判断。
bench:  ## 性能基准：release 产物跑四条用户路径 × 两种规模，出全部原始样本与中位数
	cd ios && BENCH_SWIFT_VERSION="$$(xcrun swift --version 2>&1 | head -1)" \
		xcrun swift run -c release RemoteKitBench


# 真机通道：构建、安装、带 DEBUG 驱动启动并抓控制台，最后由解析器出卡片。
# 原始日志与卡片落在 docs/evidence/raw/，路径由命令自己打印。
measure-device:  ## 真机测量：构建并安装 Debug App，带 DEBUG 驱动抓控制台日志，解析成测量卡
	bash scripts/measure-device.sh
