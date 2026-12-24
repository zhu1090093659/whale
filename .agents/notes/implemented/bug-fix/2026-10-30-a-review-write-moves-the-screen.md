# Agent Note: 审核写成功之后，界面跟着 hub 走

Status: implemented

## Problem

真机上点 Approve，服务端已经把 issue 置为 `done` 并写了 `issue.approved` 活动，屏幕却没有变化。
三处各自成立、合起来就是"点了没反应"：

1. [TeamHubStore](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubStore.swift) 的 `write` 只负责把请求发出去，成功就 `return true`；
   `approve` / `reject` 的响应体（`{ ok: true, status: "done" }`）连读都没读，本地 issue 仍是 `in_review`，
   收件箱的 review 列表也仍是那一行。
2. 详情页的审核门（`canReview`）先看收件箱的 review 行，再看 issue 自身状态。收件箱是惰性数据：
   issue 已经 `done` 了，陈旧的那一行仍让门开着，于是 `done` 的卡上还挂着 Approve；再点一次，
   hub 正确地回 `422 INVALID_STATE_TRANSITION`，屏幕把它当错误画成红条。
3. 同一个 hub 的两条路径里，WebSocket 的 `issue.status_changed` 只把页面推去重读、从不落地状态；
   另一台设备审核时，这台设备要等到下一次读才改口。

## Decision

- **写完之后由 store 收尾，而不是由调用方补一句 `read()`。** §8 的两条审核路由只回一个状态词、不回整行
  （team-hub 的 PROTOCOL 路由表：`review/approve` → `{ ok: true, status: "done" }`，`review/reject` →
  `{ ok: true, status: "assigned" }`）。所以走"响应用 + 再读"两条都用的路：先把响应里的状态就地落到本行
  （卡片芯片、review 列表立刻变），随后读该 issue、它最新一页活动与收件箱，把其余字段补齐。
- **`isWriting` 覆盖"写 + 它后面那次读"。** 按钮的进行中状态在写成功后才刚起步就结束，等于让人看着旧状态等；
  一次审核是一次事务，状态在最后一个请求落地时才结束。
- **`422 INVALID_STATE_TRANSITION` 是答案，不是错误。** 它说的是"这张卡已经不在 review 了"，
  处理方式是同一次重读、不发横幅；401 / 403 / 传输失败才是要让屏幕说话的那种失败。为此审核的两个入口
  返回 `TeamHubReviewOutcome`（accepted / alreadyMoved / failed），而不是一个分不清"成功"和"别人先动了"的 `Bool`。
- **issue 自身状态先答，收件箱的行不能推翻它。** `allowsReview` 先过 `statusKind == .inReview`，再让 A1.2 的
  review 行说话；同时审核成功后把该 issue 移出 review 列表——一行 review 行断言的是"in_review 且审核人是我"，
  状态与它矛盾时这一行就是陈旧的。
- **socket 事件也落地状态。** `issue.status_changed` 带 `new_status`，直接 settle 到本行；一个本 build
  没有 case 的名字（`issue.approved` / `issue.rejected`）按同一个词落地，再把页面推去重读。

## Alternatives considered

- **让详情页在 `approve` 返回后 `await read()`。** 也就是改前的雏形：调用方补一次读。这既是"每个调用点都要记得补"的
  约定（收件箱页、推送打开的页面各补一次就会漂），也不解决 `isWriting` 已经结束、页面还在读的空窗。
- **在 store 里只重读、不读响应体。** 状态要多等三个来回才出现，且一次网络抖动就让人以为没点上；响应里那个
  状态词是 hub 亲口说的，白扔。
- **只在 socket 上补状态、写后仍重读。** 两台设备一致了，自己点的那一下仍要等重读——真机缺陷正是自己点的那一下。
- **把 422 画成"这张卡已被别人处理"的提示。** 用户没有需要做的事，多一句话只是噪音；静默重读让界面跟着真相走。
- **在 store 里维护 status 覆盖表（`[String: String]`），`issue(id:)` 再叠一层。** 一条事实两个家，读的人要时刻记得叠加顺序。
