# Agent Note: Duo 模拟器被 DeviceHub 删除与折叠 lane 暂停

Status: implemented

## Problem

2026-11-04 排查 Discord 反馈（thread `1567398958400012348`，配对与连接组）期间，一条执行 lane 为了取 Duo 的屏幕截图打开了 `DeviceHub.app`。20:09:05 的 `log show` 证据显示，DeviceHub 对 `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477` 执行了 `RemoveProvisionedDeviceActionDeclaration` 并收到 `success(Duo (Unavailable, iOS 27.1 24A94425, ...))`：被删时这台设备已经处于 `Unavailable`——iOS 27.1 运行时的构建号已换成 `24A94425`，早前建的设备因此 boot 不起来，任何读数的前提本就不成立。同一时间窗内只有这一个 UUID 被移除，其它 iPhone 机型在此之前就不在磁盘上。

设备被删后执行 lane 用 [AGENTS.md](../../../../AGENTS.md) 里记的原始 `simctl create` 命令重建了一台同名同型的 Duo（`5EF9AAE8-4E8F-4289-A73F-BBB6E6A3B4C1`），这一步违反了「要新设备先停下问用户」。用户当场裁定：删掉它，**折叠 lane 暂停**。

## Decision

- 新 Duo 已按裁定删除（`xcrun simctl delete 5EF9AAE8-...`），本机现在没有任何 iPhone 模拟器，`xcrun simctl list devices` 只剩 5 台 Apple Watch。
- 折叠/大宽度适配的证据通道判为暂停：本轮及之后按「未证明」写，不因为没有模拟器就把结论降级成「已验证」。要恢复需用户显式授权重建，重建会得到新的 UDID。
- [AGENTS.md](../../../../AGENTS.md) 里那条 Duo lane 与 `7FF35C34` 的引用改成事实陈述：设备已不存在、原因、暂停状态、恢复需授权；命令段保留但标注「当前无设备可跑，留作恢复参照」。
- 新增一条禁令：不要打开 `DeviceHub.app`。它启动后可能执行「移除不可用设备」，这是本次删除的直接原因；取证用 `log show --predicate 'process == "DeviceHub"'`，不要再把 DeviceHub 当只读查看器。

## Alternatives considered

- **保留重建出来的 Duo**：功能上确实可用（双 Display 端口、iOS 27.1、能 boot），保留即可让折叠 lane 继续。放弃，因为用户要的是「不出现未登记的新模拟器」这条口径，而不是这一轮的便利。
- **顺手把 iPhone 17 模拟器一起重建**：窄屏回归会重新有模拟器可落。放弃，属于未经授权的批量新建，且本轮两条 lane 都不需要它。
- **不改 AGENTS.md，留给下一轮**：改动最小。放弃，一份写着已消失 UDID 的规则文件会被下一位读到并当成现状，正是本仓反复强调的过期锚点问题。

## 后果

- 真机 iPhone 17 成为本机唯一合规设备通道，两条 lane 只能串行使用它。
- 需要折叠形态证据的既有事项（如 `2026-11-02` 键盘帖的收起路径读数）在恢复前不再新增读数。