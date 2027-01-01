# Agent Note: 修复 Android release 的 WebRTC JNI 被 R8 破坏导致连接闪退

Status: implemented

## Problem

Android 0.1.35（build 60）在 release 构建中开启 R8（`isMinifyEnabled = true`），但 `io.github.webrtc-sdk:android:137.7151.05` 的 AAR 不包含 consumer ProGuard 规则。R8 会把 WebRTC 的 Java/JNI 类改名或内联移除；原生库在初始化、创建 PeerConnection 或回调时按原类名/方法名查找，因而可能抛出 `UnsatisfiedLinkError`、`NoSuchMethodError` 等 `LinkageError`，最终在连接触发 WebRTC 时闪退。

`WebRtcDirect` 还在构造函数里同步调用 `prepare(appContext)`（加载 native library 并创建 `PeerConnectionFactory`），而 `BridgeClient` 外层只捕获 `Exception`，无法接住上述 `Error`，使可选辅路失败升级为进程崩溃。

进一步核对 release APK 的 DEX 发现，WebRTC 通过 JniZero 加载原生库时还需要按类名反射 `org.jni_zero.JniInit`；之前的 keep 规则只覆盖了 `org.webrtc.**`，DEX 中完全没有 `org.jni_zero.JniInit`。这会在 `PeerConnectionFactory.initialize` 时稳定失败，和先前的 `org.webrtc` 改名共同构成 release 专属闪退。

## Decision

- 在 `android/app/proguard-rules.pro` 保留整个 `org.webrtc.**`，并保留实现 `PeerConnection.Observer`、`DataChannel.Observer`、`SdpObserver` 的回调类；不删除 WebRTC 功能，也不改动宿主协议。
- 同时保留整个 `org.jni_zero.**`，确保 JniZero 的初始化类和注解在 release R8 后仍可按原名找到。
- 把 `WebRtcDirect.prepare` 从构造函数移到 `start` 的后台协程，并在边界捕获 `Throwable`（先透传 `CancellationException`），初始化/协商失败只关闭可选 lane，保持主中继和其他直连路径可用。

## Verification

- 修复前 `assembleRelease` 的 R8 mapping 显示 `org.webrtc.NativeLibrary -> I4.a`、`PeerConnection$AdapterType -> I4.b`、`PeerConnection$IceServer -> I4.c` 等改名，且 Builder/RTCConfiguration 等被移除。
- 修复后重新 `assembleRelease`：413 个 `org.webrtc.*` mapping 条目全部保留原名和原名成员，回调实现类也未被改名；`testDebugUnitTest` 通过。
- 追加 `org.jni_zero` 规则后的 release DEX 中包含 `Lorg/jni_zero/JniInit;`；随后本地与签名 CI 的 release 构建均通过。
- 本机仍没有物理设备，无真机 WebRTC 互通验收；但已修复可复现的 release/JNI 配置缺陷和未捕获初始化错误边界。

## Follow-up: 在线状态建立后的回调崩溃面

用户进一步反馈只要连接状态变为在线就崩溃，仍无法提供日志。继续审计连接建立后立即运行的边界：Android `WebRtcDirect` 的 ICE、PeerConnection、DataChannel 回调直接在 WebRTC native signaling 线程中调用 `close()`，进而同步 `PeerConnection.dispose()`/`DataChannel.dispose()`；在回调内释放原生对象可能重入 native thread 并 abort 进程。iOS delegate 回调也有同样的同步 `close()` 路径。

- 回调触发的关闭改为投递到独立的 IO scope（Android）或 `queue.async`（iOS）执行；意外 DataChannel 的关闭也移出回调线程。
- `AutomaticDirect.run` 与 `tryBond` 的最外层增加 `Throwable` 边界（继续透传取消），任何可选直连/WebRTC 的未捕获异常都只禁用该辅路，不杀死进程或中继连接。
- 本地 Android `testDebugUnitTest` 与 `assembleRelease` 再次通过。iOS 改动由跨平台 CI 检查；仍无物理设备。

## Alternatives considered

- **回退并移除 WebRTC/扩展 STUN**：已否决。用户要求保留功能并修复；移除会把问题留给下一位启用者，也失去现有传输辅路。
- **只在 release 关闭 R8 压缩**：否决。会掩盖 JNI 类名被改写的问题并显著增大包体；保留 WebRTC 所需的包级 keep 规则是对症修复。
- **忽略初始化 `Throwable` 只依靠 R8 规则**：否决。原生库加载失败、设备 ABI 或厂商 ROM 差异仍可能抛出 `LinkageError`；可选辅路必须自降级而不能崩溃进程。
