# Agent Note: Android 发布签名密钥本机保管在仓外 ~/.config/whale-android

Status: implemented

## Problem

合作者经 QQ 发来 Whale Android 的发布签名凭证（`credentials.zip`：`whale-release.p12` + 说明），需要在本机配置好，让本地能出签名的 release 包。同时有三个约束：

- 仓库红线规定 `.p12` 等私钥类文件一律不得入库（见 [AGENTS.md](../../../../AGENTS.md)）；
- 宝宝明确不为这事安装 Java，验证只能用系统自带工具完成；
- 必须确认密钥身份：它是否就是 [CI 发布流程](2026-12-25-android-release-ci.md)在用的那把固定密钥，而不是另一把。

## Decision

- keystore 安置在仓外 `~/.config/whale-android/`（目录 700、文件 600）：`whale-release.p12` 为本体；`release.env` 提供 `WHALE_KEYSTORE_FILE` / `WHALE_KEYSTORE_PASSWORD` / `WHALE_KEY_ALIAS`，变量名与 [android/app/build.gradle.kts](../../../../android/app/build.gradle.kts) 的既有环境变量契约一一对应（`WHALE_KEY_PASSWORD` 缺省时复用 storePassword，不单独落盘）；`credentials-backup.zip` 为原始压缩包整包备份（按合作者要求留底，内含明文密码说明）。
- 本机发版本时显式加载：`set -a; . ~/.config/whale-android/release.env; set +a` 后 `./gradlew bundleRelease`。不加载时构建脚本维持原有行为，出未签名包。
- 验证全部用 openssl 完成（无 Java）：keystore 可正常解开，别名 `whale`，自签证书 CN=Whale Android Release，有效期至 2059-11-02。
- 身份核对：下载最新发布 `android-v0.1.1-build.3.apk`，从 APK Signing Block 的 v2 签名对（id 0x7109871a）中扫出唯一一张 X.509 证书，其 SHA-256 指纹 `88:06:5D:61:BD:94:1C:64:35:74:26:C6:C4:39:27:24:A1:C4:80:90:F2:77:B0:32:6E:52:33:2E:63:A3:95:0C` 与 keystore 内证书完全一致——本机这把就是 CI secrets 里的固定签名密钥。

## Alternatives considered

- **keystore 放进仓库（如 `android/keystore/`）**：直接违反「密钥与凭据文件一律不得入库」红线，公开仓快照同步会把私钥带出去，否掉。
- **放在 `~/.android/`（Android 惯例位置）**：可用，但本机已有 `~/.config/whale-discord-bot/env` 的仓外配置先例，统一收在 `~/.config/whale-android/` 一处管理。
- **写进 `~/.gradle/gradle.properties` 或 shell rc 常驻环境**：密码会随每次构建、每个 shell 常驻内存，暴露面大于「发版本时才 source」；rc/dotfiles 又常被同步或分享，否掉。
- **导入 macOS Keychain**：Gradle 无法直接从 Keychain 读 p12，需额外桥接脚本，复杂度不值，否掉。
- **安装 JDK 用 keytool 验证**：宝宝明确不装；openssl 核对别名、证书与密码一致性已经足够，否掉。

## Consequences

- 本机副本与 CI 侧为同一把密钥（指纹已核对），两边签名结果完全等价；CI 的环境变量注入路径不受影响。
- keystore 与明文密码同目录存放：单点失守即两者皆失，这是接受合作者「整包备份」要求时的取舍；该目录下任何文件不得入库、不得同步进 dotfiles 仓库。
- 密钥丢失无法恢复（已安装用户只能卸载重装，见 [CI 记录](2026-12-25-android-release-ci.md) 的 Consequences），备份文件与 keystore 须同等保护。
- 该 APK 只有 v2 签名块（META-INF 下无 v1 证书条目），对只认 v1 的旧侧载工具不兼容；这不影响 Android 7+ 设备安装。
