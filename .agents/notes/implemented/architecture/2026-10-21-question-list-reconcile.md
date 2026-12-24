# Agent Note: 待答提问按宿主的一张全集退休，而不是按会话是否在跑来猜

Status: implemented

## Problem

宿主在最后一个配对连接断开时撤回它持有的全部提问，电话端收不到这条撤回；客户端唯一的退休信号是 `question.request` 的 `state=settled`。于是盘上的 `pending_card` 行会在每次启动时被 `restorePendingCards` 原样折回活体，"早已没人等"的提问以可作答的姿态重上屏幕，作答只会换回 `question-unknown`。

真机取证（2026-10-21）：会话 `…b8b7789b`（10-20 14:53 落盘、宿主当天已结束该 run）在 10-21 07:52 打开时仍显示 "Waiting on you / Question 1 of 2"，启动日志写 `CACHE pending cards restored: 1 question(s)`。同一条会话的缓存 transcript（108 行、lastSeq 440）里 `ask` 行 0 条，所以卡片被结算之后，这条提问在电话上任何地方都不再留痕。

## Decision

**向宿主问一次"你现在还持有哪些"：协议新增只读方法 `question.list` 与能力名 `questions.list.v1`（[protocol-v1.md §24](../../../../docs/protocol-v1.md)）。** 客户端在每条新连接上花掉这一次读，并按四条规则决定能不能退休：

- 能力、`ok:true`、`complete == true`、**每一行都能解析**——四条同时成立才允许退休；缺一条就只记日志，一张卡都不动。解析失败不是"宿主不再持有"，把两者混为一谈会让一次畸形应答清空整屏活卡。
- 退休走**既有**的 `retireQuestion(key)`（删卡 + 删盘）。这给卡片增加一个结束理由，不新增一条离开账本的路径。
- 只碰 `questions` 与 `hiddenQuestionKeys` 的并集；过滤、隐藏集合的增删、卡片栈计数与顺序一律不动，`settled` 那条在线路径也不动。
- 宿主没公告 `questions.list.v1` 时**一帧都不发**，行为与今天逐字节相同。
- 请求体是 `{}` 且**只有** `{}`：宿主对任何键（包括 `sessionId`）回 `invalid-args`，不会静默忽略，所以作用域参数在这里不是"多带一个"，是"这次读根本不会发生"。这个形状在 `Questions.listRequest` 里冻结，并用一条契约用例断言帧里就是 `"p":{}`。
- `question-list-unavailable` 读作"这次读失败"，不是"宿主没有这条通道"（后者是 `unknown-method`）；连同 `invalid-args`、`unknown-method` 一起，三种拒绝都只记日志、不退休任何卡。

## Alternatives considered

- **按"会话是否在跑"判断过期**（roster 的 `agentRunning`、卡龄、transcript 是否结束）。全部被否：这些信号都会滞后，错判的代价是把一张真活卡变成只读；而且它把一次读变成一套客户端启发式，谁也说不清哪些卡是真的结束了。
- **"从盘上恢复的卡一律只读"**。被否：`ComposerUITests.testAPendingCardOutlivesTheProcessThatHeldIt` 守护的正是"恢复的卡仍可答"——宿主还在等的时候，重启不该让卡失效。
- **只在启动时清空盘上的卡**。被否：那是把"离线期间发生过什么"当成"全部结束了"，比今天的缺陷更坏。

## Consequences

- 老宿主（不公告能力）保持今天的 `settled`-only 行为，包括那条已知的幽灵卡缺陷；只有新宿主上线后这个洞才真正合上。
- 读的时机是每条新连接一次，外加每次 `whale://` 链接落地一次；成本与一次 `session.list` 同量级。手上没有卡时过去连这一帧都不发，现在照发——那一帧正是唯一能补上一张手机从没收到过的卡的东西（补记里记了原因）。
- `complete` 是给将来分页留的位置：今天桥只回全集，回 `false` 时客户端不退休任何东西。
- 宿主那一半在 `dsh-web` 的 `packages/dsh-remote-bridge`（本记录只覆盖 iOS 仓这半边）。

## 补记（2026-10-23）：读的那一半补上"采用"，并多一个触发时机

真机取证（2026-10-23 10:18，iPhone 17）：点开一条通知后，日志依次是 `PUSH notification opened whale://session/session-f05359c9-…`、`DEEP … -> session(id:)`、`CACHE question.list: no card held; not asked`——最需要问"你现在还持有哪些"的那一刻，客户端因为手上没卡而一帧都没发。同一次观察里宿主那张卡已经在 Mac 上显示出来，手机上只剩一个空页面，连一句解释都没有。

- **采用（adopt）**：`question.list` 每一行能解析的记录，本地没有该 `key` 就按 `payload` 折成一张卡并落盘，与在线 `question.request` 用同一个 fold、同一个盘写。逐行生效，**不要求** `complete`、**不要求** `unreadable == 0`：加一张宿主真持有的卡不可能是错的，拿走一张仍按 §24.3 的四条。
- **被收起的卡不被揭开**：`hiddenQuestionKeys` 命中就跳过——宿主再列一次不是新闻，收起是这块屏幕自己的决定。
- **第二个触发时机**：`whale://` 链接落到会话时（`session` 与 `answer` 两条路由）读一次 `question.list`，这就是 §28.6 第 2 条"进屏之后按既有方法读事实"里一直缺的那一步。它不占"每条新连接一次"的额度。
- **先采用后退休**，且退休用的持有集在采用之后重算：否则同一次应答会把自己刚加进去的卡退掉。
- **落地要说一句话**：这次读退掉一张卡时，会话页用已有的 `DSBanner` 说"那道提问已经不在宿主手上了"——卡不会自己消失而无人解释。它属于会话页（与 `shareNotice` 同一归属规则），名册不碰。
- **被否的备选**：只在落地时读、仍只用来退休（读了却只拿来看自己已知的东西，补不上任何一张缺卡）；采用时跳过 `hiddenQuestionKeys` 检查（会把用户收起过的卡重新弹出来）。

规格落在 [protocol-v1.md §24.6](../../../../docs/protocol-v1.md)：不改任何帧、能力名与 `hello.r.minor`（仍 13）。

**仍然做不到的（2026-10-23 补了一半）**：桥过去在最后一部手机离开时立刻放掉认领（§11.4），放掉之后列表里也没有它，采用无从发生。桥侧现在有 60 秒宽限窗口（[protocol-v1.md §11.5](../../../../docs/protocol-v1.md)，`dsh-web` 的 `dsh-remote-bridge`，合在 `dev` 上的提交 `627d21424`）：窗口内手机连回来时认领还在，重放把卡送到，采用只是第二道保险；窗口之外依旧救不回来——那是"通知可能活得比提问更久"的剩余部分，靠窗口长度调节，客户端规则补不了。
