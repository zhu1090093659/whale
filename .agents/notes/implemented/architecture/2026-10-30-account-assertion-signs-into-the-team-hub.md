# Agent Note: 用 Whale 账号的断言进团队 hub

Status: implemented

## Problem

App 里进团队只有一条路：GitHub 登录（`ASWebAuthenticationSession`、PKCE、`POST /auth/token`）。
服务端这边已经换过方向：账号服务用 `POST /v1/auth/assertion` 签五分钟的 ES256 断言，hub 用
`POST /auth/account` 验签后按 `account_user_id` 认成员并发会话，未绑定回 `409 NOT_LINKED`、绝不自动
建成员（[Server/go/README.md](../../../../Server/go/README.md)）。可 App 侧 `grep 'auth/account'` 零命中——
整条链在服务端通了，手机上没有任何调用方。

于是已经用 Apple 登录 Whale 的人打开团队页，看到的唯一入口是 GitHub；而 GitHub 那条在部署里并不
总是开着（凭据为空时回 503 `not_configured`，见[账号服务不持有 GitHub OAuth 凭据](2026-10-30-github-oauth-is-not-this-services.md)）。
他没有任何一条能进团队的路。

## Decision

- **链路是 RemoteKit 的一个值**：`TeamHubAccountSignIn.signIn(accountSessionToken:addresses:)`。
  两段分别落在已有的两个客户端上——`AccountAPI.assertion()` 与
  `TeamHubClient.signInWithAccount(assertion:)`——链路本身只做编排与把失败分门别类。
- **两个地址按调用读取，链路上不留地址字段**：`addresses` 是调用那一刻 `ServiceAddressStore` 持有的
  那一对，也就是设置页写入、账号客户端重建所用的同一个值。换了账号服务地址，下一次点击就打到新
  地址；这是「地址决定 bearer 花到谁那里」在团队页的同一句话。
- **401 的预算是一次新断言**：hub 回 401 表示断言被拒（过了 300 秒，或不是它信任的那把钥匙签的），
  重新取一次断言再投一次；第二次 401 就是答案（`assertionRejected`）。`409 NOT_LINKED` 不重试，
  再取一次断言只会得到同一个 409。
- **会话落回原来的家**：`TeamHubAccount.completeAccountSignIn(_:)` 走与 GitHub 那条同一个 `adopt`——
  仍是 Keychain 里一条 `team-hub-session` 记录、仍由这个客户端打 `issuedAt`、随后照样 `GET /api/v1/me`
  认人。身份的来源换了，「一个会话是什么」没有换。
- **团队页的首选换成这条**：面板的主按钮是 `Connect with your Whale account`。GitHub 那条曾作为次级
  入口留下来（两个入口共用一个 `signInPhase`，各自记着自己是不是在飞），**后来整条删掉**：身份源已经
  统一到 Whale 账号，hub 的 GitHub 登录是过渡期入口且线上 `github_login=false`
  （[账号服务不持有 GitHub OAuth 凭据](2026-10-30-github-oauth-is-not-this-services.md)），而 App 的
  `GitHubOAuth.clientID` 又有值——那个按钮会画出来、点下去必然回 503，是一个坏按钮。
  GitHub 作为登录方式属于账号服务自己的屏（`Remote/App/Account/SignInView.swift`），那条链一个字没动。
  删掉的是 [TeamHubModel.swift](../../../../ios/App/Team/TeamHubModel.swift) 里那条路径（`signIn(using:)`、`beginSignIn`、
  `finishSignIn`、`SignInAttempt`、`SignInMethod`）与面板上的按钮；面板的进度只剩一个
  `isSigningIn`。
- **失败分门别类**：`TeamHubAccountSignInError` 把「本机没有账号会话 / 账号会话已结束 / 账号被停用 /
  账号服务没配签发钥匙 / hub 上没有绑定这个账号的成员 / 成员未激活 / 断言被拒两次 / 服务不可达 / 回复读不懂」
  分开，每种一句能照做的话；状态码与 hub 原文只进日志（`TeamHubModel.rawDescription`）。

## Alternatives considered

- **把账号服务的 bearer 直接发给 hub 复用**：否决。[hub 客户端那条记录](../feature/2026-10-29-whale-team-hub-client.md)
  当初就以「两个权威、两种令牌、两种寿命」否掉了共用会话。断言是那个决定之后出现的中间物：它只带一个人
  的身份、活 300 秒，hub 仍然自己发自己的会话，撤销一边不会牵动另一边。
- **让手机自己签 ES256，跳过账号服务**：否决。私钥只在账号服务的环境变量里（`ACCOUNT_ASSERTION_KEY_JWK`），
  手机持私钥就是把签发权发到每台设备上；而断言的整个价值就在于「只有账号服务能替这个账号说话」。
- **把失败合并成一句「进不去团队」**：否决。四种原因的下一步各不相同（去登录 Whale / 找管理员绑定 /
  等一会再试 / 检查网络），一句话会把它们全变成同一次重试。
- **本地先判 `expiresAt`，过期就不发**：否决。时钟判断已经在 hub 那边，「断言是否还活着」由验证方说了算；
  客户端先判只会造出第二个时钟（iss 归服务端的那条教训的另一半，见
  [断言 iss 必须取配置的固定 origin](2026-10-30-account-assertion-issuer-fixed-origin.md)）。

## Consequences

- 一个已经登录 Whale 的人，团队页现在有一条一步到位的路；GitHub 那条不再是唯一入口，也不再是默认入口。
- **这条链路没有一次真实往返。** 账号服务的签名私钥、hub 的 `ACCOUNT_ISSUER` 与 `ACCOUNT_JWKS_URL` 都只在
  部署里，本轮全部证据是注入的假服务：`Remote/Tests/RemoteKitTests/TeamHubAccountSignInTests.swift` 的九个
  用例断言的是线上的字节（断言请求带账号 bearer、hub 请求不带、body 只有 `assertion`、第二次 401 之后不再
  发请求、改地址后打到新主机）。真机上「点一下就连上团队」仍未证明。
- 未绑定的账号（`409 NOT_LINKED`）在 App 里没有修复入口：`POST /auth/account/link` 需要一个已有 hub 会话，
  也就是仍要先用 GitHub 登录一次再绑定。这一句话术指向管理员，指向的是对的；只是管理员也得走那条路。
- 团队页的 GitHub 入口已经不在了（见上）；`GitHubOAuth.isConfigured()` 这条规则只剩账号服务的登录墙还在用。
  删除留下的两个空壳是刻意保留的：`TeamHubAccount.completeSignIn(code:pkce:)` 与
  `TeamHubClient.authorizeURL(...)` 现在只有测试在读——它们是 hub 协议 A1.6 的那条路，删它们等于删掉
  覆盖它们的用例（`TeamHubAuthTests`、`TeamHubClientTests`），等 hub 真的退役那条路由时一起删。
- 顺手修掉了一个在本次改动之前就红着的用例：`aBuildWithoutAnOAuthAppDoesNotOpenABrowser` 断言
  `GitHubOAuth.clientID.isEmpty`，而 `2e90f2a` 已经把真实 OAuth App 的 id 填了进去。它改为走参数驱动的
  分支——「没有 App 就没有授权请求」是规则，「这个 build 的常量是空」只是某一时刻的事实，不该由测试来钉。

## Follow-up

三件收口，都是这条链路的下游（2026-10-30，与上面的决定同一天落地）：

- **`TeamHubStore.currentMemberID` 删掉了。** 它唯一的读者在 People 一行改用 `account_user_id` 之后就不
  存在了，[People 行那条记录](../bug-fix/2026-10-30-team-people-row-names-the-account.md) 把它留给了「下一次」；
  这一次是那下一次。它只是一行便利访问器，删掉不动任何语义：`currentMember` 还在（hub 会话指向的成员），
  「我是谁」仍只由 `account_user_id` 回答。
- **「没人绑给你」这句话有了一个常驻的家。** 规则与文案仍是 `TeamPeopleRow.unboundAccountNotice`
  （[TeamPeopleRow.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamPeopleRow.swift)），两处读同一份：
  团队页 People 节脚（就地，列表就在眼前）与设置页 Team 那一行下方
  （[SettingsView.swift](../../../../ios/App/SettingsView.swift)，常驻）。设置页那一处在 hub 会话不存在、
  或 hub 还没报过成员时不画——一句关于没人登录的账号的话是没有依据的断言；团队页那一处保持原样。
  常驻放在设置页的理由：那一行印的是「这个会话属于哪个成员」，恰恰不是「这台手机上是谁」，而修法
  （找管理员绑定）是一条 hub 账号配置，不是刷新。
- **团队面板只剩一个入口**：账号服务那条。面板不再需要区分「哪颗按钮在飞」，`TeamHubModel.SignInMethod`
  随按钮一起删掉，改成一个 `isSigningIn`。
- 测试：[TeamBindingNoticeTests.swift](../../../../ios/Tests/RemoteKitTests/TeamBindingNoticeTests.swift)
  七条——未绑定给句子、已绑定不给、没有账号会话两处都不给、hub 还没报成员时不给、两处读同一份规则，
  以及团队面板没有 GitHub 入口、模型没有那条路径的两条源码断言（这三屏在本包的编译范围之外，
  这个仓的既有做法即 `#filePath` 读源码）。既有用例一条未删未改。
