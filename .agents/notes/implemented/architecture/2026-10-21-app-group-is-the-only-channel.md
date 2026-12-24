# Agent Note: 扩展只读一个文件，App Group 是唯一通道

Status: implemented

## Problem

小组件、分享扩展、灵动岛都要显示会话，而它们跑在**没有 socket 的进程**里。可选的做法三种：扩展自己连一次线、把数据放进 Keychain、或者让 App 写一个共享文件。第一种违反本仓的硬规矩（`Remote/` 不许出现第二套传输，扩展不许读凭据），第二种把 4 KB 的钥匙串当数据库用。

同一批还要回答一个更隐蔽的问题：**扩展显示的数据能有多旧？** 小组件在锁屏上挂一整天，如果它写"正在跑"，用户会以为 agent 在干活；而事实可能是 App 二十分钟前就没再更新过。

## Decision

**一个文件、一个写者、一条只读通道。**

- App Group `group.dev.dsh.Whale` 下的 `shared-snapshot.json`（[RemoteKit/SharedSnapshot.swift](../../../../ios/Sources/RemoteKit/SharedSnapshot.swift)）是三个扩展唯一的输入。schema 只有状态：写出时刻、每会话 {id, 名称, 工作区短名, agentRunning, updatedAt}、待答提问 {key, sessionID, header, 问题数}、连接状态。**正文永不进入**——不是纪律，是类型的性质：只有一个构造入口。
- **主 App 是唯一写者**（[AppModel](../../../../ios/App/AppModel.swift)）：观察 `sessions` / `questions` / `link` 三个事实，750 ms 合并节流，内容没变不重写（所以 `writtenAt` 的含义是"事实改变的时刻"，刷新它会让旧名册显得更新鲜），写=临时文件 + rename 原子替换，容器不可用时**显式失败**、不退到 Documents。场景切换时强制 flush。
- **扩展只读**：App Group 是扩展唯一的输入，运行期这条可复核——这个进程从不构造、也从不使用传输与凭据：Widgets target 里唯一那个动作是 [InterruptSessionIntent](../../../../ios/Widgets/InterruptSessionIntent.swift) 的 `perform()`，一行 `LiveInterruptStore().write(sessionID:)`，写的是请求文件而不是帧（[WhaleWidgets.swift](../../../../ios/Widgets/WhaleWidgets.swift) 里同一口径）。**链接层面则分不开**：`Remote/project.yml` 让 WhaleWidgets 依赖 RemoteKit 这个包，包库整块静态链进扩展二进制，`BridgeClient`（`URLSessionWebSocketTask`）与 `SecretStore`（Keychain）都在里面——能守的不是"符号不在"，是"没有一行调用它"。依据与展开见 [external-channel-decisions](../feature/2026-10-31-external-channel-decisions.md) 的 `## 实况卡上的打断入口：已交付` 一节。控制中心那一格连"干活"的能力都没有——它用系统的 `OpenURLIntent`，configuration intent 没有 `perform()`。
- **诚实的时间**：每张小组件都写 "As of …"，a11y 用另一套更口语的格式（"3 minutes ago" 读得出来，"3 min. ago" 读不出来）。三种空态分开：从没写过、读不出、来自更新的版本；再单独一种"有快照但名册空"。**没有一种被"暂无数据"糊过去。**
- **App 写完之后主动重绘**：`WidgetCenter.shared.reloadTimelines(ofKind:)` 两次 + `ControlCenter.shared.reloadControls(ofKind:)`，因为 WidgetKit 自己的时间线刷新是分钟级的，刚学到的东西不该等到下次。

## Alternatives considered

**扩展自己连线。** 落选：本仓的立场是"连接只活在用户看得见的那一次会话里"。扩展自己连线意味着凭据进扩展进程、多一条随时可能被系统掐掉的连接，以及两处重连策略要同步。

**把快照放进 Keychain。** 落选：4 KB 量级、访问语义是密钥而不是数据；用它存名册是把工具当仓库。

**让扩展读 App 的 Documents（UIFileSharingEnabled 已经开着）。** 落选：扩展的沙箱读不到主 App 的 Documents；能读到的只有 App Group。

**每张小组件自己决定"多久算旧"。** 落选：那样"3 分钟前"和"正在跑"会在不同尺寸上说不同的话。时间只有一个来源（`writtenAt`），呈现方式按尺寸变。

**分享扩展自己发送。** 落选：发送要走配对、认领、附件编码与既有的 composer 状态机，在扩展里复制一遍就是第二份传输。它只写草稿 + 交棒 `whale://send?draft=<id>`，App 读完删除、失败保留。

## Consequences

- 三个扩展共享一个 8 KB 量级的文件；文件是唯一的耦合点，改 schema 要同时改三处读者（Widgets、ShareExtension、App 的写者）。
- **没有推送时，所有入口的上限是"我上次看它的时候"**，这一点写进了每张卡的文案里，也写进了 [plan §4](../../../../docs/plan-ios-platform.md)。
- 派生后果：**App 不打开，小组件就是旧的**。接受这个代价，因为另一条路（后台保活）已经在本仓被否过。
- 分享草稿在容器里最多躺一小时（App 侧判过期），图片靠 `prune()` 24 小时清理且只在下次分享时执行——设备长期不分享会留下残留，属于已知小账。
- 扩展没有测试 target：`Remote/Package.swift` 不含 `Widgets/` 与 `ShareExtension/`，所以那边的逻辑只能靠构建产物与探针证明，没进 CI。要改得把纯逻辑抽进 RemoteKit。
