# Agent Note: 邀请成员做进团队面板，角色决定是否给按钮，hub 仍是唯一裁决者

Status: implemented

## Problem

hub 从 `go/internal/hub/routes.go` 起就有一个邀请路由，但整条链路上没有任何一处能发出这次调用：

- 手机端没有入口。团队页 People 一节只画成员行，创建工单是唯一的写入口；
- hub 没有网页。部署面只有 `/auth/*` 与 `/api/v1/*`，根路径 404，所以「在团队里邀请别人」只能手工拼三跳
  令牌（账号会话 → `POST /v1/auth/assertion` → `POST /auth/account`）再 `curl` 一次邀请。

结果是这个能力事实上不存在：一条只能靠读源码拼出来的路由，不是产品的一部分。

## Decision

### 1. 一个路由，三层各自的形状

- [TeamHubClient.inviteMember](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubClient.swift) 只负责 §2 的字节：
  `POST /api/v1/teams/:teamId/members/invite`、body `{email, role}`、成功是 **201**，回答里就是那个成员行。
- [TeamHubStore.invite](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubStore.swift) 走既有的 `write(_:_:)` 通道，
  失败落 `errorMessage`，成功**重读整份名单**而不是把返回的那一行并进去。名单是 People 一节的唯一来源，
  一份名单与一行邀请各说各话时，屏幕上会出现"刚邀请的人没有 handle、其他人有"的错位。
- [TeamInviteSheet](../../../../ios/App/Team/TeamInviteSheet.swift) 是既有 `DSSheetScaffold` + `DSListHeader` +
  `DSActionButton` 的同一种表单，与创建工单那张同一套组件（KFL L2：同一语义角色复用同一契约）。

### 2. 按钮按角色给，不按"试一次看看"

入口画在 People 一节的 header 尾部，只有 `team.account.member?.role == "admin"` 时出现。§11 的矩阵由 hub 执行，
客户端这一行只是决定"要不要把一个按下去必然 403 的控件摆出来"。放弃的备选是"人人都画、失败再说"：
那会让每个普通成员都撞一次 `FORBIDDEN`，并把一条权限事实变成一条错误提示。

### 3. 邀请不是待接受请求，文案要说这件事

hub 的做法是拿邮箱去账号服务换 `account_user_id`、写入即 `active`。所以表单脚注直说前提：
**这个地址必须已经有一个 Whale 账号**；没有的人先登录一次 App 再来。放弃的备选是把它做成"发送邀请邮件、等对方接受"，
那需要 hub 侧新增待接受状态与邮件通道，而 §2 的现状不需要它——一行成员就是一行成员。

## Alternatives considered

- **在 hub 上补一个网页管理台**：hub 的路由面只有 `/auth/*` 与 `/api/v1/*`，补前端等于再造一份客户端；
  邀请是团队面板里的一次写操作，放在人手边比放在浏览器里更短。
- **人人都画邀请按钮、失败了再报错**：见「决定 2」，它把一条权限事实变成一条错误提示，而且每次都要先撞一次 `FORBIDDEN`。
- **发出邀请邮件、等对方接受**：hub 现在没有待接受状态，加它要同时加邮件通道与超时清理，而 §2 写入即 `active`，
  多出来的那一步不解决任何现有问题。

## Consequences

- 邀请只解决"人怎么进来"，不解决"谁该进来"：hub 不校验档位，权益表里 Pro 的"多席位"至今没有实现强制，
  面板上也不会因为团队超过某个规模而拒绝邀请。
- 非 admin 看不到按钮，也就看不到"你没有权限"这句话；这是刻意的，权限事实属于 hub，界面不该先替它发言。
- 邀请后不弹成功提示，名单里多出来的那一行就是结果。
