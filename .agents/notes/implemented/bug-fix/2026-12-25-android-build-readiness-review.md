# Agent Note: Android 构建前置审查与修复

Status: implemented

## Problem

Android 快照此前没有构建或真机验收证据。首次用 JDK 21、Android SDK 35 和 Gradle Wrapper 8.9 实跑时，主程序有 40 条 Kotlin 编译错误，测试源码也无法编译，后续 Lint 另有 13 条错误。若直接开始真机实测，会把工具链失败、源码不可编译和若干可复现的运行缺陷混在一起。

## Decision

先用真实构建链路修掉阻塞，再进入真机验收。保持现有模型和协议契约不变：按 Billing 7.1.1 的 list 回调和 `Purchase.PurchaseState` 常量修计费接口；补回构造器属性、接口参数、导入和错误的状态写入；为答复深链在打开会话后恢复聚焦问题；让已以中继为 origin 的配对记录也能匹配同主机的候选中继；相机的实验 API 只在已知可用的扫码入口声明和抑制 Lint 误报；密钥导入摘要的中英文资源统一使用整数格式符。

对测试只修自相矛盾或与参考语义相反的部分：例如 DER 测试样本长度、错误转义的 JSON、遗漏的 USAGE 能力和 `setTeam`、未消费的 MockWebServer 请求，以及错误的期望值。中继候选顺序与 iOS 参考实现保持一致，不为了旧断言增加未发布的备用中继。Java 虚拟机测试中的 `backgroundScope` 调度显式用 `runCurrent()` 收尾，避免把测试调度不足误判为广播丢失。

## Alternatives considered

- 只报告编译错误、不修改源码：能让审查保持只读，但用户仍无法从当前快照得到可安装包，也无法区分后续失败来自哪里。
- 为让测试变绿而放宽断言或跳过失败用例：会掩盖计费接口版本不匹配、深链焦点和域名匹配等实际缺陷，因此没有采用。
- 新增备用中继候选来满足旧测试的候选数量断言：与 iOS 的 `OriginFailover.standard` 不一致，会改变连接故障转移行为，已撤回该方向并修正测试。

## Consequences

`testDebugUnitTest` 的 165 项 JVM 测试通过，`assembleDebug` 成功，`lintDebug` 通过并留下 92 条非阻断警告。构建只在 Windows 上使用 `gradlew.bat` 实测；Android SDK 组件安装在审查机的用户目录，不在仓库内。JVM 测试使用测试替身，不能替代真机上的 Keystore、CameraX/ML Kit、WebView、通知、FCM、Google Play Billing、Room 或 Compose 布局验证。FCM 配置未提供时保持可选、未启用。此次未提交代码，也未生成真机验收证据。

