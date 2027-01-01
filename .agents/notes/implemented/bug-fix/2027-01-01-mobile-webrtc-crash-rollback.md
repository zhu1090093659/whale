# Agent Note: 手机端回退未完成真机验收的 WebRTC 与扩展 STUN 改动

Status: implemented

## Problem

Android 0.1.35（build 60）安装后，在连接旧版宿主时出现连接后闪退。用户确认宿主尚未更新到包含 WebRTC 的版本，且暂时无法提供系统崩溃日志。旧宿主不声明 `transport.webrtc.v1`，也不会返回 `webrtc: true`，因此手机端不会进入 WebRTC 初始化；旧宿主下实际新增的行为是自动直连默认 STUN 从 4 个扩到 12 个。

## Decision

- 在缺少崩溃堆栈、且 WebRTC 尚未在物理设备上验收的情况下，不继续猜测具体崩溃点，先把 Android 连接路径整体恢复到 build 59 的行为：移除 WebRTC 依赖与 Android 适配代码、从客户端能力中移除 `transport.webrtc.v1`、恢复 4 个默认 STUN 地址与 4 个解析上限。
- iOS 也恢复 4 个默认 STUN 与 4 个解析上限，保持与 Android 的发现行为一致。iOS 当前客户端能力列表本就没有声明 WebRTC，因此本次不删除其源码，仅关闭这次会实际改变网络行为的 STUN 扩展。
- 不改动宿主和协议规格；dsh-web 仍可在宿主侧支持 WebRTC。等有可用的 Android/iOS 物理设备和崩溃日志后，再单独恢复手机端接入并做真机互通验收。

## Verification

- Android `:app:testDebugUnitTest` 与 `:app:assembleDebug` 在本地通过。
- 对照 build 59 tag，Android 源码与依赖 diff 为空；iOS 自动直连文件与 build 59 一致。
- 本次没有真机设备，也没有崩溃日志；只能确认回退后连接路径不再包含 build 60 新增的 WebRTC 与 12 个 STUN 行为，不能宣称已经定位到原闪退根因。
