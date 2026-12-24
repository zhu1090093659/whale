# Agent Note: 把宿主的提问接到手机上作答

Status: implemented

## Problem

真机上看到的 `ask_user_question` 卡片是残缺的：标题写着「1 question」，正文只有问题，选项一个都没有，状态是字面 `no answer`。

两件事叠在一起：

- **presenter 把选项算出来又丢掉**（`ToolPresenters.swift` 的 `askUser`）：`options` 只被当作「要不要打印 no answer」的条件，从未进入卡片。既有测试只断言了 `summary`，所以一直没被发现。
- **手机上没有回答的通道**。协议 v1 的方法表里只有 `approval.resolve`，那是单次工具审批，不是答题。`ask_user_question` 的答案在 v1 里没有对应帧，因此转录里那张卡注定只是一条记录。

## Decision

- 协议追加能力 `questions.v1`：新事件 `question.request`（问题批次，按 `callId` 就地更新，`open`/`continued` 两态）、新方法 `question.answer`。形状与 `session.snapshot.page.v1` 一致，公告即生效，未声明者行为不变。写在 [protocol-v1 §11](../../../../docs/protocol-v1.md)。
- 桥侧认领宿主的 `user-questions/request` waterfall，与既有的 `approval/request` 同构；没有已配对客户端就让位 `next()`，广播送达 0 个声明者就撤回认领。
- `callId` 对客户端是 opaque 句柄：timed 提问用宿主真实 ToolCallId，**阻塞式提问由 bridge 铸造** `bridge:` 前缀 id。后者是关键——正在使用的 `ask_user_question` 没有 `timeout` 参数，属于阻塞式 ask，宿主不填 `wait.callId`，若按「没有 callId 就让位」处理，手机对真实提问一律收不到。
- 两条落地路径分开：`open` 由 bridge 结算自己持有的 promise；`continued` 转调宿主 `answer` RPC，**因为宿主那个方法只接受 continued 问题**。
- 客户端把 `question-unknown` 当作「问题已被别处结算」的唯一证据：命中即移除卡片并写明是移除而非答上；其他错误（`invalid-args`、未知码、传输失败）一律保留可重试。
- 桥把**宿主自己的**等待时长送过线（[protocol-v1 §11.1](../../../../docs/protocol-v1.md)）：只有 timed 提问带 `expiresAt`（epoch 毫秒），值来自宿主 `attachWait` 首帧的 `remainingMs`；宿主之后改动 deadline 时用同一 `callId` 重发，最多每秒一次。阻塞式提问没有 deadline，因此永不携带，客户端也不得替它推断一个。

## Alternatives considered

- **只修 presenter，不接通道**。那只能让历史卡片显示出选项，手机仍然答不了；用户要的是「在手机上作答」，所以不够。落选。
- **复用 `approval.resolve`**。它是单次工具审批，语义是有两分钟沉默视为拒绝的决策；把答题塞进去会让「沉默不等于同意」这条规则被误用到提问上，且宿主侧根本不认这个 id。落选。
- **在客户端复制宿主的 `userQuestionProjection` fold**，从 session 事件自己推问题。等于让桥拥有第二份属于宿主的事实源，与既有记录里拒绝复制宿主格式的理由相同。落选。
- **bridge 只认领带 `wait.callId` 的提问**（第一版实现）。被宿主类型与工具 schema 证伪：真实提问没有 `timeout`，永远拿不到那个 id，通道对用户实际场景完全失效。落选。
- **open 态也转调宿主 `answer` RPC**（我最初写进任务书的做法）。宿主实现是 `continued(agent).find(...)`，找不到就 `false`，open 态恒失败。已由桥侧实现纠正。

## Consequences

- 手机上能回答正在等待的提问，包括已经 `continued` 的（迟到答案按宿主约定作为新一轮 steer 回去，卡片上写明这一点）。
- 阻塞式提问没有 deadline：不答就一直 `open`。bridge 不发明超时，客户端也不显示假的倒计时；`expiresAt` 只在宿主真的报了自己的 deadline 时出现（timed 提问），它是宿主的绝对时刻，不是桥算出来的剩余秒数。
- 卡片目前**不显示**剩余时间：`RemoteKit` 已解析该字段（`QuestionRequest.expiresAt`），但 `QuestionCardView` 的头行只按 `state` 显示 `Waiting on you` / `The host moved on`。桥已经把值发出来了，要显示秒数只需改那张卡，属于后续客户端改动，不在本次桥侧变更内。
- 历史卡片现在渲染全部选项，已回答的在列表里标出（`[x] ` 前缀，沿用 `todo_write` 的标记），不再用字面 `no answer` 冒充答案。
- 验证：bridge 侧 `pnpm test` 247 用例 / 22 个文件 + `typecheck` 绿；客户端 `make check` 220 tests / 32 suites 绿；模拟器 UI 测试 `testALiveQuestionOffersItsOptionsOnThePhone` 断言卡片渲染、两个选项存在、未作答时 Answer 禁用、选中后可用（跑一次 20.97 s 通过），并留有一张实机模拟器截图作为渲染证据。
- 未验证：真宿主进程端到端。bridge 侧用 waterfall 形状的替身，客户端用 fixture 宿主；两半各自绿，但「真宿主 → 真手机」这条往返需要人工确认一次（桥上要重新构建并重启宿主才会生效）。
- 已修的一处相关缺陷不在此记录：快照渲染里同一行重复建卡（见 [快照渲染只为一行建一次卡片](../bug-fix/2026-10-17-single-card-build-in-snapshot-render.md)）。
- 2026-10-18 修订：当时实现的"卡只属于当前开着的会话"被推翻——离开会话页不再丢弃待答提问，审批从单一槽位改为按 id 键控的列表并在到达后 120 秒失效，hello 追加 `approvals.v1` 让桥能对重连的连接重放未结算的审批。见 [待答卡不再随会话页消失](../bug-fix/2026-10-18-pending-cards-outlive-the-session-page.md)。
