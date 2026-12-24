# Agent Note: 系统入口共用一套 whale:// 词汇，落地只有一处

Status: implemented

## Problem

在接 iOS 生态之前，这个 App 只有一种进入方式：用户点图标，界面从名册开始。任何"从外面点名一个会话"的入口——小组件的一行、一条通知、一条快捷指令、别的 App 分享过来的东西——都不存在，因为**系统不知道这个 App 能被点名**：没有 URL scheme、没有 App Intent、没有扩展。

接进来之后问题不再是"能不能点名"，而是"点名的话由谁翻译"。四个来源（小组件、通知、快捷指令、分享扩展）都会说"打开这个会话"，如果每个来源自己拼一套导航，迟早会出现三种不一致：深链语法不同、某个来源在 release 构建下不推页、某个来源绕过了配对检查。

## Decision

**一套词汇，一个落地函数，零个例外。**

- 词汇在 [RemoteKit/DeepLink.swift](../../../../ios/Sources/RemoteKit/DeepLink.swift)：`whale://session/<id>`、`whale://new?workspace=&preset=`、`whale://answer?session=&key=<sessionId>/<callId>`、`whale://send?draft=<id>`，外加一条只负责开 App 的 root 形式 `whale://`。解析是纯值类型 + 单测（16 例），scheme 与 route 大小写不敏感，id 逐字保留，未知参数忽略、已知参数重复则拒绝。
- 落地在 [AppModel.land(_:)](../../../../ios/App/AppModel.swift)：一个 `onOpenURL` 收到所有来源，`land` 是唯一的 switch，四条路由各自只做一件事（推某会话 / 播种并开创建 sheet / 选中某张待答卡 / 消费一份分享草稿）。视图不认识 URL，URL 也不认识视图。
- **release 与 DEBUG 共用一条推页通道。** `pendingSessionPush` 原先关在 `#if DEBUG` 里（只给启动参数驱动的 UI 测试用），代价是 release 构建下深链只"选中会话"却不推页——一个点了没反应的图标。现在两种构建写同一个字段，shell 用同一种方式消费；DEBUG 的自动化驱动只是另一个写者。
- **意图跑在 App 进程里，且连接有界。** 六个 App Intent 定义在 App target 内（不是 app-intents 扩展），所以它们能用 shipped 的 `SessionStore` 连线，而不是在扩展里复制第二份传输。一次意图自己开一条连接、8 秒连接预算、跑完必断（[IntentRuntime](../../../../ios/App/Intents/IntentRuntime.swift)）。
- **失败要说人话，而且是不同的话。** 未配对、没连上宿主、手机从没解锁过（Keychain `errSecInteractionNotAllowed`）、名册没答过——四种都在 [Shortcuts.swift](../../../../ios/Sources/RemoteKit/Shortcuts.swift) 里有各自的句子。名册没答过时**不下"这个会话不存在"的判决**，退回推页让宿主自己说不。
- **提示语自带归属。** 导航之前就会失败的（过期、读不出、图挂不上、会话不在名册）写 `deepLinkNotice`，名册拥有；导航之后才失败的（附件没进 composer、发送被拒）写 `shareNotice`，会话页拥有。两个字段而不是一个字段加 owner 标记：后者只是把判断从类型挪回运行时。

## Alternatives considered

**每个入口一套自己的深链。** 落选：四个来源四种语法，最先坏的是"哪个来源在 release 下不推页"这类只在特定构建里出现的差异，而且没人会去查。

**在视图里解析 URL。** 落选：视图是最会变的一层，把它变成第二处解释入口会把"哪些参数合法"变成四份实现。反过来，让 URL 认识视图（在解析层直接 `append(path)`）也不行——导航状态是 shell 的，解析层拿到它就没有单测了。

**把意图放进 app-intents 扩展。** 落选：扩展要自己连线，而本仓的硬规矩是"扩展里不许有第二份传输实现、不许读凭据"。定义在 App target 里，系统会把进程拉起来跑意图，连接是 shipped 的那一份。

**意图复用 App 正在用的那条 socket。** 落选（暂时）：AppModel 的 store 生命周期归界面，意图没有它的句柄；强行共享要先把连接的生命周期从界面里拆出来，那是比"入口能用"更大的改动。当前代价是 App 活着时跑意图会短暂出现第二条连接——桥按设备记连接、没有"同设备只允许一条"的拒绝分支（读代码得出，真机未证）。

**给失败提示加一个 owner 枚举。** 落选：判断并没有消失，只是从"字段是谁的"挪进了类型；两个字段让"一个屏清掉另一个屏的句子"在编译期就不可能。

**图标快捷方式直接开界面。** 落选：三条快捷方式（新建会话 / 在跑的会话 / 待答提问）里后两条要靠 App Group 快照决定打开哪个链接，属于"读一份快照 + 拼一条深链"，不该在 delegate 里再实现一遍；它们走 `WhaleQuickActionRouter`，delegate 只转交。

## Consequences

- 四类系统入口现在共享一条落地路径，新增第五类（例如未来某个第三方 App 调 URL）不需要碰任何视图。
- `AppModel` 长了：四条路由 + 两个提示字段 + 分享消费。**它正在变成一个什么都装的对象**，如果再加第五、第六个入口，该把"落地"拆成一个独立类型，而不是继续往里塞。
- **冷启动有界等**：深链到达时链路可能还没活，`landOnSession` 最多等 10 秒再判名册存在性；10 秒内没通就照常推页，让宿主自己的失败说话。用户能感到的代价是一次 10 秒等待，换来的是"链接指向的会话不会显示成空会话"。
- **回答待答提问是文本参数不是下拉**：`AppEntity` 的选项 query 看不到同一个 intent 的另一个参数（SDK 无此能力），所以是"选提问 + 说选项"，答错由宿主拒绝并给句子。这是本轮唯一偏离"给出选项枚举"的地方，写在这里而不是埋在代码里。
- 真机证据仍是零：设备锁屏 + App Group 未注册，所有落地行为只有代码与产物二进制证据（Release 产物里能 grep 到只有 `landOnSession` 才有的字符串）。

## 补记（2026-10-21，独立验收之后）：中文短语要自己有一份语言桶

12 条 Siri 短语一开始全写在 Swift 字面量里（中文），工程 `developmentRegion = en`、仓库里没有任何 `.lproj`。构建日志逐条 `Training '…在跑什么…' for en`、`archived 1 locales`——**中文短语被装进了英文语言桶**，而 P0 的第一条真机判据就是"锁屏喊一次「Whale 在跑什么」"。Siri 用中文听写时能不能命中，没有保证。

根因不是缺 `knownRegions`，是**缺资源**：target 里没有本地化的 `AppShortcuts.strings` 时，`appintentsmetadataprocessor` 一律带 `--no-app-shortcuts-localization`（xcspec 里 `LM_NO_APP_SHORTCUT_LOCALIZATION` 默认 YES），只归档开发语言那一份。补 `Remote/App/zh-Hans.lproj/AppShortcuts.strings`（键 = 抽取器给出的短语键 12 条）与一个 `InfoPlist.strings` 让 lproj 真实存在之后，同一台机器同一条命令变成 `archived 2 locales`，日志里六组短语各有 `for zh-Hans` 与 `for en`，产物 `root.ssu.yaml` 里 6 个意图各两份 corpus，且 zh-Hans 那份没有 en 的 `+prefix` 包壳。

两条附带事实，免得下一个人重走：

- **XcodeGen 2.45.3 没有 `knownRegions` 旋钮**：写 `[en, ja]` 被静默忽略（仍输出它扫到的 zh-Hans、没有 ja）。语言来自 `sources` 里扫到的 `.lproj` 目录；`developmentLanguage` 是唯一能落到 `developmentRegion` 的真旋钮，钉在 `en` 是为了不让未来的默认值悄悄改掉回退语言。
- **en 桶里仍然是中文短语**：这次是"新增中文桶"，不是"清掉英文桶里的中文"。要英文 utterance 得新建 `en.lproj/AppShortcuts.strings` 写英文值，属于另一件事。
