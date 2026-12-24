# Agent Note: 自定义服务器地址与 GitHub 登录调用方

Status: implemented

## Problem

App 只能连我们自己的一套服务：账号服务 origin 写死在 `AccountAPI.defaultBaseURL`，团队 hub 地址只存在 `UserDefaults` 的那一个键里，两个默认值互不知情，一个自建实例的用户没有任何入口把手机指向自己的服务器。与此同时，服务端的 `POST /v1/auth/github` 是一个**没有调用方**的端点（凭据被清空、回 503 `not_configured`，见 [账号服务不持有 GitHub OAuth 凭据](../architecture/2026-10-30-github-oauth-is-not-this-services.md)）——服务端已经把交换侧写好，手机上却连授权窗口都打不开。

两件事在同一个接缝上：服务器地址决定「令牌花到谁那里」，GitHub 登录决定「用谁的身份换令牌」。地址换了却留着旧会话，就是拿 A 服务签的 bearer 去打 B 服务；GitHub 登录做出来了却仍只认 Apple，就是订阅用户自建实例也只能走 Apple。

## Decision

- **两个 origin 只有一个家**：`Remote/Sources/RemoteKit/Account/ServiceAddress.swift` 的 `ServiceEndpoints`（账号服务 `https://account.chatwithai.icu`、团队 hub `https://hub.chatwithai.icu`）。`AccountAPI.defaultBaseURL` 读它，团队 tab 读它，设置页读它；任何视图都不再自己拼主机名。
- **规则是 https 裸 origin**：`ServiceOrigin` 拒绝非 https、带路径、带查询、带片段、带 user/password、带空格串的输入，并从自己的 `errorDescription` 给出可读原因；字段里的原样文本在保存失败时留在原处，不重排、不静默改写。团队面板里那个更老的 hub 字段改成调用同一条规则，于是「什么算一个 hub 地址」只有一处实现。
- **两个地址一起存 Keychain**：一条记录（account `service-addresses`），走与设备令牌、账号会话同一条 `SecretStore` 接缝，不写 `UserDefaults`。旧版本写在 `WhaleTeamHubURL` 的 hub 地址在第一次启动时迁一次并删掉那个键（http 的老值过不了新规则，退回本机默认）。
- **改地址等于换身份源**：保存账号服务地址后 `AccountStore.adopt(serviceOrigin:)` 重建客户端、清 keychain 里的会话、清 `entitlement` 与推送 ticket，登录墙带着「The account service changed. Sign in again.」回来；`AppModel` 同时重建 vault 传输与它的 bridge（它们各持一个带 origin 的客户端），并丢掉旧账号的缓存。界面在按钮附近先说清这件事，而不是事后解释。
- **GitHub 登录走系统浏览器**：`ASWebAuthenticationSession`（`WebAuthenticator`，与团队 hub 的登录共用一个实现），回调 scheme 是 `whale`，回调地址是 `whale://auth/github`。授权 URL 里的 `redirect_uri` 与 `POST /v1/auth/github` 的 `redirectUri` 是**同一个常量**（`GitHubOAuth.redirectURI`）——§3.1 要求逐字一致，两个看起来一样的字符串迟早会分叉。成功后的会话建立与 Apple 完全相同（同一个 `begin(_ bootstrap:)`）。
- **三种拒绝三种话**：用户关窗口（`.cancelled`，不弹横幅）、GitHub 拒绝（`.denied`，`access_denied` 或兑换被拒）、503 `not_configured`（`.notConfigured`，文案说明这台服务器没开 GitHub 登录）。另有 `.notSetUp`（本 build 没有 OAuth App）与 `.linkRequired`（409，需先在已有账号上绑定），各自有句子，不合并成一句「失败了」。

## Alternatives considered

- **地址继续放 `UserDefaults`（hub 原来的做法）**：否决。地址决定 bearer 花到哪里；偏好设置会进备份，而 Keychain 那条是 `ThisDeviceOnly`。两条凭据两种待遇，等于把「哪一条更要紧」交给运气。
- **每个部署发一个 build / 一个 TestFlight 变体**：否决。订阅用户自建实例的域名无法预先枚举，多一个变体只是把同一件事推到发版流程里。
- **改地址后保留旧令牌，等它 401 再下线**：否决。这正是「静默继续用旧令牌」：在 401 之前，每一次请求都是把 A 的 bearer 送到 B，且失败会伪装成网络问题。
- **让服务端下发 client id（新开一个 `GET` 端点）**：否决。这次边界不改服务端；而且 client id 是公开值，OAuth App 注册后写进常量即可，不需要一条新路由。
- **设置页与团队面板各写一份地址校验**：否决。同一规则两处实现，迟早一边允许 http 一边不允许；两个字段改成都调 `ServiceOrigin`，团队面板的写入也走同一个 store。

## Consequences

- 自建实例的用户第一次有了入口：两个字段、一句 https 裸 origin 的规则、一次说明清楚的登出。
- GitHub 登录的**真实往返仍未证明**：Whale 自己的 GitHub OAuth App 尚未注册，App 侧 `clientID` 是空值常量，点按钮只会得到「本 build 没有 OAuth App」；服务端凭据为空时走到端点的那一步回 503。因此线上既没有 GitHub 的授权跳转，也没有一次成功的 code 兑换。三个失败分支、授权 URL、回调解析与 `redirectUri` 的逐字一致都只有单测证据。
- 自建实例的 GitHub 登录还缺一个来源：对方服务的 client id 无处可查（服务端不暴露）。真要支持，需要服务端加一条只读配置路由，或让客户端把 client id 也当成一项设置——两者都不在本次范围内。
- `UserDefaults` 里旧的 hub 地址只迁一次；写的是 http 的老值过不了新规则，会退回本机默认，且没有提示（记录在此，不做通知）。
