# Agent Note: 真机测量通道改用打开链接的入口进入会话

Status: implemented

## Problem

`scripts/measure-device.sh` 启动 App 时传入 `-WhaleSession` 与 `-WhalePrompt`，但 iOS 源码里已经没有读取它们的代码。App 停在会话列表，日志里没有对齐与基线抓取两族令牌，解析器因此拒绝出卡。脚本自己不报错，看起来像是测量失败，而不是参数失效。

## Decision

- 填了 `SESSION` 时，脚本传 `-WhaleOpenURL whale://session/<id>`。这是 App 现有的 DEBUG 入口，会先等链路连上再进入会话。id 做百分号编码，合法性判断与 `DeepLink.identifier` 一致。
- 不填 `SESSION` 时照常运行，并提示在抓取期间手动打开一场会话。出不了卡时再提示一次原因。
- 去掉 `PROMPT`。它和 `SESSION=first` 一旦被设置，脚本在构建之前就退出并说明原因，不静默忽略。
- 解析器的报错改为说明「打开会话」也能产生对齐样本，原文只提到重连。

## Alternatives considered

- **在 App 里恢复两个启动参数：** 能保留原来的用法，但要为一个脚本重新维护一套入口，而打开会话的入口已经存在。
- **继续支持 `SESSION=first`：** 脚本要先向宿主查询名册才能知道第一场是哪个，而设备令牌只在手机上，脚本没有权限查询。
- **没有 `SESSION` 就直接退出：** 更严格，但手动点开一场会话同样能得到有效的测量卡。

## Consequences

- 测量通道不再自动发送提示词，需要流式输出的样本时要在手机上手动发送。
- `PAIR=1` 与 `SESSION` 同时使用时，会话可能在配对完成前打开。脚本会提示，稳妥的做法是先配对，再单独测量一次。
- **未证明：** 只用替身 `xcrun` 跑通了参数拼装、出卡与各条报错，没有在 iPhone 17 上运行过。
