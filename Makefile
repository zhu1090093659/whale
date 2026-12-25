# 唯一任务入口。每条命令都只包装仓库里已有的工具，不引入第二套构建系统。
#
# 命令细节与前置条件归 README（根 README.md 讲项目总览与客户端，ios/README.md
# 讲 iOS 工程细节，Server/README.md 讲服务端）；这里只给可执行的入口。
#
# 决策记录：.agents/notes/implemented/process/2026-10-16-make-and-structure-gate.md

SHELL := /bin/bash
.DEFAULT_GOAL := help

.PHONY: help test android-test android-build structure alignment check probe probe-relay bench measure-device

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

check: structure test alignment  ## 聚合门禁：结构校验 + 测试 + 对齐守卫，三者都离线可跑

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
