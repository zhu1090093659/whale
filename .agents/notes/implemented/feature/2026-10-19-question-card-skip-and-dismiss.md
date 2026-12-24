# Agent Note: 手机端问题卡可跳过单题，收起后从工具行重开

Status: implemented

## Problem

手机上那张提问卡只有一条出口：**答**。批次里每道题都要有答案才能提交（门禁的来源见 [提问卡一次一题、单题可滚并带渐隐](../bug-fix/2026-10-18-question-card-scrolls-and-one-control-size.md)），于是遇到一道「不重要」或「答不上来」的题，操作者只剩两种做法——随便选一个自己不认的选项，或者干脆离开，让卡片一直挂在输入条上方。

另一面同样缺：卡片没有「先放到一边」的动作。宿主在等，卡就一直占着屏幕；操作者想先去转录里看两眼再回来答，做不到。

两条线路事实决定了这件事怎么做，都不是猜的：

- **协议已经允许跳过**：[protocol-v1](../../../../docs/protocol-v1.md) §11.2 写明「跳过的问题按 `{ id, selected: [] }` 送」。所以「跳过」不需要新帧、新方法、新能力名。
- **转录行认不出阻塞式提问的卡**：阻塞式 ask（手机实际看到的那个 `ask_user_question`）的 `question.request.callId` 由桥自己铸造，前缀 `bridge:`（`dsh-web/packages/dsh-remote-bridge/src/core/questions.ts` 的 `MINTED_CALL_ID_PREFIX` 与同文件的铸造处），永不等于宿主的 `toolCallId`；而转录行记的正是宿主 `toolCallId`（[Transcript.swift](../../../../ios/Sources/RemoteKit/Transcript.swift) 的 `TranscriptRow.callID`，从 `toolCallId` 取值）。两侧 id 不对称，因此「让某一行精确认领某一张卡」对真实提问根本不成立。

## Decision

- **跳过 = 协议的空作答，不是第二种线路形状**。跳过一道题就把它按 §11.2 的 `{ id, selected: [] }` 送出，并算作该题**已完成**、不再挡住提交。非最后一道跳过时自动翻到下一道，最后一道跳过即整批提交——与桌面的 `skipQuestion` → `submitDrafts` 是同一套做法。勾选选项或输入答案会撤回跳过，因为那才是操作者在作答；跳过页上会写明这一点，否则改了主意的人会去找一个不存在的控件。
- **收起 = 卡片离开屏幕，仅此而已**。不发任何帧、不取消问题、不释放桥的认领：宿主仍在等，问题仍是 `open`。所以这份状态不能是 `QuestionRequest`（那是线路自己的值）的字段，它落在 [SessionStore](../../../../ios/Sources/RemoteKit/SessionStore.swift) 的 `hiddenQuestionKeys` 里，**只活在当前进程、不落盘**：宿主从未同意过这次收起，重启后卡片照旧重现。已结算、已作答、被 `question-unknown` 移除三条路径统一走 `retireQuestion`，卡片、隐藏状态与磁盘上的行一起清掉，不留「问题已不存在却还被记着隐藏」的残影。
- **重开入口只有一个，挂在转录里该会话的 `ask_user_question` 行上**。行里的 callID 命中一张隐藏卡时只展开那一张，否则展开该会话的全部隐藏卡——理由就是上面那条线路事实：只有声明了 `timeout` 的 timed ask 才可能被行精确认领，所以**按会话聚合是唯一诚实的做法**，控件标签也如实报出一次会展开几张。
- **卡片内草稿不跨收起保留**。重开的卡按请求重新画：收起既然承诺「什么都没发生」，就不该让 store 替一个已经消失的视图攥着半个答案。
- **文档落点**：手机端这几条语义写进 [protocol-v1 §11.4 已知限制](../../../../docs/protocol-v1.md) 的一条带日期条目，就地追加而不新开小节——同节 `expiresAt` 那条就是原地补齐的先例，且它记录的是协议读者必须知道的客户端行为，不是这里的「为什么」。

## Alternatives considered

- **把 callID 加进 `ToolCard` 模型**：卡片自己带着行号，重开控件就地取用，调用点不用改。落选：`ToolCard` 是「一次调用呈现成什么样」的模型，不该为一条 UI 线索长字段；改由 `TranscriptRow` 把 callID 与 sessionID 传给 `ToolCardView`，模型保住线路形状，代价只是两个默认参数。
- **再开第二个重开入口（输入条上方常驻 chip）**：永远看得见，不用去找行。落选：同一个东西两个家，两处状态得同步；而且第二个入口仍要回答「展开哪张卡」，那条线路事实让这个问题同样无解，只能退化成「该会话全部」——多一个入口不多一分精度。
- **把收起状态写本地库**：重启后卡片不重现，看起来更「记得住」。落选：宿主从未同意这次收起，落盘等于单方面替宿主做了一个它不知道的决定——问题在宿主那儿还开着，手机侧却把它藏进了只有客户端知道的地方，重启后想找回来连入口都不会有。
- **让卡片内草稿跨收起保留**：重开时能接着写，体验更顺。落选：等于 store 替一个已消失的视图持有半个答案，而那半个答案在线路里并不存在；收起之所以能说「什么都没发生」，正因为它什么都没留下。

## Consequences

- 宿主侧一行没改，线路上没有新帧、新方法、新能力名：§11.2 的空作答本来就是合法输入，收起本来就不需要任何线路消息。
- 门禁没有放开：未作答的题依旧挡住提交；跳过是把一道题**由操作者宣布为已完成**，不是把它读成「还没答」。
- 收起的卡与「已被别处结算」的卡在客户端是两件事：前者仍在 `questions` 里（宿主在等，可重开），后者由 `question-unknown` 从账本移除并写明是移除而非答上（见 [把宿主的提问接到手机上作答](../architecture/2026-10-17-questions-over-the-phone.md)）。收起不得被读成结算，重开也不得被读成一次新请求。
- 重开的粒度是会话：一次点击可能展开该会话所有隐藏卡；只有 timed ask 存在精确到一张的可能。这个不对称是线路给的，不是 UI 偷懒。
- 重启即重现是不落盘的代价：「刚收起、杀进程就回来了」。这是用户明确选的行为，不是遗漏。
- 既有 §11.4 文字里没有把「跳过」和「取消」混为一谈的表述，所以这次只追加，不纠正旧文，也不构成对任何旧裁定的取代。
- 验证（2026-10-19，协调代理独立复跑）：`cd Remote && xcrun swift test` 为 504 tests / 71 suites 通过；把 `9de74ad` 导出成干净副本再跑为 443 / 59 通过，证明交付提交自身自洽（共享工作树里那几条红来自另一并发会话半落地的 `session.snapshot.since.v1`）。本轮新增的 13 条单测（`Remote/Tests/RemoteKitTests/QuestionCardStateTests.swift`）与 3 条模拟器 UI 用例（`Remote/UITests/ComposerUITests.swift`）随 `cc05df7` 落地。
- 验证缺口（同日，未闭环）：UI 三例中 `testClosingAQuestionCardLeavesTheRowAsTheWayBack` 与 `testOnlyTheWaitingAskRowOffersTheWayBack` 有可读的 `xcresult` 通过证据；`testSkippingAQuestionTurnsThePageAndAPickWithdrawsIt` 在修掉 `Back` 歧义之后的通过**尚未成立**——唯一可读结果是修复前的失败（`Test-Whale-2026.10.19_09-23-39`），声称三例全过的那份 bundle 缺 `Info.plist`。补跑被唯一允许的模拟器上另一并发会话的 `RealHostE2ETests` 循环占用，等独占窗口出现后重跑；真机端到端仍未做。
