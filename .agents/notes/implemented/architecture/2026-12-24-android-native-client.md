# Agent Note: Android native client architecture

Status: implemented

## Problem

Whale 已有完整 iOS 遥控器，但仓库没有 Android 源码。需要复用冻结协议而不共享 Swift UI/存储代码，同时避免把移动端变成第二套宿主运行时。

## Decision

采用 Kotlin + Jetpack Compose / Material 3、minSdk 31，按 core/session/orchestration/account/team/platform/ui 分域，共享一个 DSH BridgeClient。安全密钥、通知、分享、小组件和微前端使用 Android 原生能力；详细边界见 [Android 架构](../../../../docs/android-architecture.md)。

多 Host 的 Session Room 与 KV 以规范化 origin 的摘要分仓；切换、Relay 公告迁移和解绑都停止旧 Store 及其加载任务后重建，不在同一状态机上清表复用。五个主 Route 保留组合、未选中项使用零尺寸布局，避免 Tab 切换销毁 OAuth pending state 或取消兑换 Job。

## Alternatives considered

- **Kotlin Multiplatform 共享 Swift 逻辑：** Swift RemoteKit 不能直接成为 KMP 共享层，重写协议核心仍不可避免，同时会增加构建与状态模型映射成本。
- **Flutter / React Native：** 能减少部分视图代码，但 Keystore、Room、通知操作、Glance、WebView 沙箱与 Play Billing 仍需原生桥；本仓也没有对应技术栈先例。
- **逐行复制 iOS Liquid Glass：** 否决。保留 Whale 信息架构与品牌，采用 Android 原生导航和控件。
- **单 Session 仓库跨 Host 复用：** 否决。只清内存仍可能让旧 outbox、审批或转录写入新 Host；分仓并重建投影可以隔离持久状态和异步任务。

## Consequences

源码与测试源文件已交付；当前仅通过 tree-sitter AST、Android XML/资源一致性与文档结构静态检查，Android SDK 未安装，Gradle/JUnit 和真机未证明，发布前必须补门禁。外部 dsh-web 桥与 Firebase/Play/Apple 部署不因本仓代码完成而视为已联调。
