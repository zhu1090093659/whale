# Agent Note: 账号服务不持有 GitHub OAuth 凭据

Status: implemented

## Problem

账号服务有 `POST /v1/auth/github`（收 `{code, redirectUri}` 换 token），但线上 `GITHUB_CLIENT_ID` 与 `GITHUB_CLIENT_SECRET` 两个值一度被填成了 **team-hub 那个 OAuth App 的凭据**。

那个 App 叫「DSH Team Hub」，Redirect URI 是：

```
https://dsh-team-hub.1090093659.workers.dev/auth/github/callback
```

它回调到 team-hub 的 Worker 域名，与 Whale 账号服务无关。更要紧的是：当时 **App 侧根本没有 GitHub 登录的调用方**——`Remote/Sources/RemoteKit/Account/` 下搜不到任何 `redirectUri` 或 github 相关代码。服务端这个端点当时是个没有调用方的孤儿。

一个配错的凭据比留空更糟：它让 `/v1/auth/github` 返回 400（参数缺失）而不是 503（未配置），看起来「只是参数没给对」，实际点下去会跳到 team-hub 的回调，错误报告会把排查引向完全错误的方向。

## Decision

把 `GITHUB_CLIENT_ID` 与 `GITHUB_CLIENT_SECRET` 在服务器 `.env` 里清成空值，重启后 `POST /v1/auth/github` 回到 `503 not_configured`。凭据保持关闭，直到 Whale 自己的 OAuth App 注册出来。

接线要一次性做对三件事：

1. 在 GitHub 新建一个**属于 Whale 的 OAuth App**，不要复用 team-hub 那个（一个 App 只有一个回调地址，复用会让两条登录线互斥）。**尚未完成**：App 侧 `GitHubOAuth.clientID` 因此仍是空值常量。
2. 回调地址用 App 的自定义 scheme，形如 `whale://auth/github`，并在 App 的 Info.plist 里注册这个 scheme。**已完成**：scheme `whale` 本来就在 URL Types 里，回调地址由 `GitHubOAuth.redirectURI` 给出。
3. 客户端发起的授权 URL 与上送服务端的 `redirectUri` 必须逐字一致——服务端不构造地址、不补默认值（`Server/go/internal/api/github.go` 的 `exchangeCode` 明确写了这条）。**已完成**：两侧读同一个常量，单测把授权 URL 里的 `redirect_uri` 与请求体里的 `redirectUri` 对读。

调用方本身已经交付（`ASWebAuthenticationSession` + `POST /v1/auth/github` + 与 Apple 相同的会话建立路径），取舍与被否掉的备选见 [自定义服务器地址与 GitHub 登录调用方](../feature/2026-10-30-custom-server-address-and-github-signin.md)。

## Alternatives considered

- **保留凭据，当作两条线共用的 App。** 否决：GitHub 的 OAuth App 只有一个回调地址，Whale 用就意味着 team-hub 的登录断掉，反之亦然。把两个产品的登录耦合在一个注册项上，任何一边改回调都会打另一边。
- **保留凭据但只改回调地址指向 Whale。** 否决：那样 team-hub 现有的 GitHub 登录立刻失效，而且 App 侧仍然没有实现，改完依然是个没有调用方的配置。
- **保留凭据，在文档里写清它指向 team-hub。** 否决：文档纠正不了运行时表现。一个会让端点回 400 而不是 503 的配置，就是会让下一个人多查半小时的配置。

## Consequences

- `POST /v1/auth/github` 现在诚实回 `503 not_configured`；Apple 登录不受影响，`/healthz` 的 `contactEmailConfigured` 与 `appStoreServerApiConfigured` 仍是 true。
- App 侧现在有调用方：授权窗口、回调解析、三种拒绝的文案与逐字一致的 `redirectUri` 都已实现并有单测。**仍未证明的是真实的 GitHub 往返**——OAuth App 还没注册，`clientID` 仍为空，点按钮只会得到「本 build 没有 OAuth App」；线上也没有一次成功的 code 兑换。
- 三件事里第 1 件仍然打开着；它落地时只需把 client id 写进 `GitHubOAuth.clientID`，并把服务端两条 secret 配成同一个 App 的值。
