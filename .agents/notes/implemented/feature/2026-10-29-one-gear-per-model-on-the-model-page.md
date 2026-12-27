# Agent Note: 档位滑块摆在模型页顶上，一个模型一份档

Status: implemented

## Problem

2026-10-29 用户提了两件事：模型选择页保持原样，但"推理等级"不该点进模型之后再选一页。

改前是两级形状：[ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 的 `ModelSheet` 里凡声明了 `reasoning.efforts` 的模型都是 `NavigationLink`，点进去是 `EffortSheet` 单独一页选档。于是每换一个模型、每调一次档，都要"点模型 → 进第二页 → 选档 → 退回来"；而档位本身只跟着"当下这一组"走——`session.models` 的 `current.reasoningEffort` 只有一个字段，宿主没有"这个模型该用多深"这件事。

第一版返工把滑块做成又一个二级页，用户看完截图直接否掉：下面明明已经能选模型，为什么还要从思考等级点进去再选一次模型。要点是思考等级不需要二级页。

## Decision

一页：`ModelSheet` 顶部一个 `Section` 是滑块，下面就是原来的 provider 分组列表。

- 滑块作用于**在跑的那个模型**：阶梯取 `catalog.currentChoice` 的 `reasoning.efforts`，没有阶梯时整段不画。滑完调 `SessionStore.setEffort`，只写这一档，不切模型。
- Android 的 [ModelSheet](../../../../android/app/src/main/java/dev/dsh/whale/ui/session/SessionSheets.kt) 在 2026-12-27 对齐同一规则：Material 滑条的离散档数由宿主返回的 `efforts.size` 推导，拖动只改当前档名预览，`onValueChangeFinished` 比较起点与落点后才调用 `setEffort`；起点同时记住 provider 与 model，目录切到别的模型就丢弃这次拖动，避免把档写错对象。
- 拇指位置与档名由同一个函数决定，优先级是：手指的预览 → `catalog.current.reasoningEffort` → 该模型的 `preferredEffort` → 它的 `defaultEffort` → 第 0 档。**四个来源都没有时只给位置、不给名字**：面板不替宿主编一个它没说的档（第一版截图里 Magpie 那行滑块写着 Low、同一模型在列表里却什么都没有，就是这条缺陷被截图抓住的样子）。
- 模型行点击只做一件事：`onPick(provider, model, nil)`，**不关 sheet**——勾选跟着换，滑块随之跳到新模型自己的档；关闭只归右上角 X。这是从"下面选哪个模型，滑块就对应哪个"推出来的唯一新增交互。
- 每模型一份档存在**宿主**上：[protocol-v1 §10.4](../../../../docs/protocol-v1.md) 的 `preferredEffort` 与 `session.setEffort`。宿主实现在 `dsh-web` 的 `packages/dsh-remote-bridge`（commit `b371a258e`）：表落 `$DSH_HOME/remote-bridge/model-efforts.json`，整个宿主一份、按 `provider + model` 键、跨会话共用；`session.setModel` 缺 `effort` 时按表回填——"换到那个模型就带上它自己的档"是宿主给的，不是客户端记的。
- 客户端只承担三件事：`ModelChoice.preferredEffort` 的解析、`setEffortRequest` 的请求形状，以及 `SessionStore.setEffort` 的乐观 / 宿主回显 / 失败重读。

旧的 `EffortSheet`、`opensEffortsForCurrent` 与面板里那份重复的模型列表整条删除；`-WhaleComposerSheet efforts` 与 `models` 现在等价。

## Alternatives considered

- **滑块占一个二级页（本仓 `e99c8bb` 的第一版，被用户否掉）**：它把模型列表在面板里又画了一遍，多一层中间步骤，而这一层不提供任何模型页没有的信息。
- **控制行加第四颗 chip 直接开滑块（本轮最初的推荐，被用户否掉）**：入口离"给这个模型定档"远了一层；而且这一行已经四颗 icon-only 控件，区别只能靠无障碍读出来。
- **每个模型一条滑块（一屏看全部）**：现在这个目录十来个模型，402pt 上十条滑块又长又密，滑到第三条就找不到自己在改谁。
- **档位存本机 `UserDefaults`**：改动最小，但换手机、重装即丢；用户裁定要宿主保存，代价是这次两仓一起改。
- **面板自己取一个档名兜底（实现里真的出现过）**：滑块总得有个位置，但名字不是位置；替宿主声称一个它没说的档，比空着更难被发现。

## Consequences

- 老 host 对 `session.setEffort` 回 `unknown-method` 时，滑块禁用并给一句原因；模型选择与模型内的其他能力不受影响（§10.5）。
- 桥的顺序是"先落盘偏好表，再（仅当那一对正是在跑的选择时）调一次 `session/selectModel`"，所以一次 `setEffort` 失败**不等于什么都没写**：客户端失败后重读 `session.models` 结算，不盲目整表回滚（§10.4）。
- **松手时才写，而且只写真的移动过的那一档**：拖动起点与落点相同就不写。这一条同时覆盖"四个来源都没有时轻点一下"与"拖走又拖回来"两种其实什么都没选的手势——没有它，界面会替用户把一个它没显示过的档写进宿主。VoiceOver 的逐档递增没有"松手"，它在每一步写。
- **面板里要能看见拒绝**：模型行点完不再关 sheet 之后，拒绝原因若只写在 composer 的横幅上，就被全高 sheet 挡在下面，读起来正是"点了没反应"。所以 `composerError` 进面板，画在滑块之上，清除走 `clearComposerError`。
- **写档失败的重读不判支持**（`loadModels(judgingSupport: false)`）：一次写失败不该连带把模型 chip 也说成不支持——写失败的是档，不是模型。
- **记住的档两端都对着该模型当前的 `reasoning.efforts` 校验**：不在阶梯里就当没有（宿主顺手删掉那一行）。档位阶梯会被 harness 改，一个旧名字发上去只会换来 `model-unavailable`，让**模型**切不过去。
- 拖动进行中宿主推来一次目录重读时预览不动（`guard dragOrigin == nil`）：手还在滑块上，拇指不该被弹开。
- 本条同步更新了 [选择行只留一份](../simplification/2026-10-23-composer-choice-row-two-copies.md) 里的事实：`EffortSheet` 与它的 `trailing` 槽已不存在，`ChoiceRow` 的调用点从五个降到三个（`PermissionSheet` 两处、`ModelSheet` 一处）。
- 未证明：两条 UI 用例只编译未跑（本机没有 fixture 宿主）；"拖动只改预览、松手才发一次"与"没移动就不写"都只有代码路径，命令行走不出手势、也没有协议抓包；这两条还压着一个未验证的时序假设——SwiftUI 的滑块在开始跟踪时先发 `onEditingChanged(true)` 再改值（底层是 `UISlider`，`touchDown` 早于数值更新，所以点轨道跳位也应当成立，但没有手势证据）。"点一行 → 勾选换、滑块跟着跳"没在真机上点过；`unknown-method` 的禁用态、VoiceOver 实读、深色外观、动态字号、375pt 窄屏均未验。
- Android 的 Robolectric 截图用例已跑通并检查了三档 `low/high/max` 的滑条语义、模型行和描述缺席；真实手指拖动、TalkBack 实读与真机视觉仍沿用上面的未证明边界，不以渲染测试代替。
