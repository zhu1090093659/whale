# Agent Note: 登录入口按服务端能力开关

Status: implemented

## Problem

账号服务的登录方式本来就是**每个实例各自配的**：自建实例没配 GitHub 凭据，`POST /v1/auth/github` 就回 503
`not_configured`；而 App 的登录墙只要本 build 有 OAuth App client id 就画 GitHub 按钮
（`GitHubOAuth.isConfigured()`）。于是一台没配 GitHub 的服务器上，墙上仍然有两个按钮，其中一个是点下去
必然失败的。一个"看起来能用、其实不能"的入口，比少一个入口更糟：它把服务器配置的问题伪装成用户的失败。

服务端已经把这件事公开出来：`GET /v1/auth/providers` 回答本实例真正可用的两种登录方式（两个布尔，
不含 client id 与 client secret，不需要鉴权）。App 之前没有读它。

## Decision

- **能力只从服务端读**：`AccountAPI.providers()` 走 `GET /v1/auth/providers`（不带 bearer），解码成
  `AuthProviders`。缺字段、字段类型不对、整体解析失败一律读成 `false`；整次请求拿不到答案时按
  `AuthProviders.appleOnly` 处理——**拿不到就是只有 Apple**（fail closed），绝不画一个点下去必然失败的按钮。
- **内存缓存按地址**：`AccountStore.loadProviders()` 对同一个账号服务地址最多问一次，成功才记住；失败不记，
  下次进页面再问。`adopt(serviceOrigin:)` 换地址时把答案与地址一并清掉：旧服务的答案不能替新服务作答。
  不落盘——它描述的是"某个地址在某一刻"的配置。
- **一处读答案**：`AccountStore.signInMethods`（`SignInMethods`）把"服务端有没有 GitHub"与"本 build 有没有
  OAuth App"合成一对布尔。登录墙（`SignInView`）和设置账号一节（`AccountSection`）都只读它，
  两个屏幕不再各写一遍规则，也没有任何视图再自己调 `GitHubOAuth.isConfigured()` 做门禁。
- **失败不出横幅**：读能力失败不写 `AccountStore.failure`、不打错误条。此刻用户能做的事是用 Apple 登录，
  不是读一句他改不了的技术错误。
- **时机**：两个界面出现时各调一次 `.task { await account.loadProviders() }`，缓存让两者共用同一次请求。

## Alternatives considered

- **继续只认 `GitHubOAuth.isConfigured()`**：否决。它回答的是"这个 build 有没有 client id"，不是"这台服务器
  有没有 GitHub"。自建实例上两个答案不一致，而按钮跟着前者画，画出来的就是那个必失败的入口。
- **让服务端下发 client id**（上一条记录否决过的备选，见
  [自定义服务器地址与 GitHub 登录调用方](2026-10-30-custom-server-address-and-github-signin.md)）：这一轮服务端
  只公开**能力**，不公开 client id，那条备选仍然不成立。本次只让入口跟着能力走，没有解决自建实例拿不到
  client id 的问题。
- **拿不到答案时按"GitHub 可用"处理（fail open）**：否决。服务器不可达的那一刻恰恰是最不该多画一个按钮的
  时刻——它点下去只会得到一次网络失败，而 Apple 那条路是通的。
- **把能力答案持久化**：否决。它活过地址的变更，就等于替一台新服务器回答一个它从没被问过的问题。
- **失败时弹一条横幅说明服务器没有回答**：否决。登录墙是用户此刻唯一能进门的地方，把一次读失败写成错误条，
  等于让他先处理一个改不了的问题。

## Consequences

- 没配 GitHub 的自建实例上，登录墙与设置账号一节都不再出现 GitHub 入口；本实例（`{"apple":true,"github":true}`）
  行为不变。
- 能力是**进入页面时**才拉的，所以地址刚改完、页面还没进的那一瞬 `signInMethods` 是 `appleOnly`：这是有意的
  fail closed，代价是 GitHub 入口在答案到达后才出现，最多差一次往返。
- 读失败不被记住，所以断网进登录页、恢复网络后再进一次，GitHub 入口会回来；代价是断网时每进一次页面各问一次。
- 能力接口只回答"有没有"，回答不了"用哪个 client id"：自建实例的 GitHub 登录仍缺 client id 来源，
  上一条记录 Consequences 里的那条缺口仍然成立。
- 设置里"绑定 Apple"那一行没有跟着能力开关走：它服务的场景是账号只有一种登录方式时先绑定再解绑
  （`last_identity`），而 Apple 是每个实例都有的那一种。能力为 `apple=false` 时这一行仍会画，
  本次没有处理——服务端不会出现这种答案，真出现时该由绑定侧的规则一起回答。
