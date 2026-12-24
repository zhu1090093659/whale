# Agent Note: 服务器地址探测与登录墙自救入口

Status: implemented

## Problem

在多实例部署与自建服务器场景中，客户端需要支持配置账号服务地址。此前设置页允许输入任意 HTTPS Origin，但在保存前未作协议与连通性验证。这引发了两个严重的可用性问题：

1. **配错即死锁（登录墙卡死）**：按照 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md#1-范围与硬约束) 的初始契约，登录墙为全 App 强制且未登录时进不了主界面（`TabView`）。设置页在主界面内（未登录进不去 `TabView`），填地址的人是已登录的；改账号服务地址会按设计丢掉会话（`AccountStore.adopt`，[AccountStore.swift](../../../../ios/Sources/RemoteKit/Account/AccountStore.swift):264-284 的 `serviceChangedNotice`），人这才被送到墙上。若新地址填错（或当前生效的服务器不可达、证书过期），随后的登录请求全部失败；未登录时根视图只挂 `SignInView`（[WhaleApp.swift](../../../../ios/App/WhaleApp.swift):79-85），而 `SignInView` 的控件只有 Apple / GitHub / Try again / 条款（[SignInView.swift](../../../../ios/App/Account/SignInView.swift) 的 body），墙内没有任何更正地址的入口，导致用户被永久卡死在登录墙上。
2. **无效地址保存与静默错误**：用户若在设置页误填了一个无关的 HTTPS 网站（例如普通博客或返回 200 的其他 API），由于未经验证即存入 Keychain 并清空当前会话，用户会被立即登出并推到登录墙，随后面对完全无法解码的接口报错。
3. **服务端兼容与演进负担**：账号服务服务端（Go 实现）已在线上与多处部署稳定运行，不能为了客户端探测能力而强行要求服务端新增专用路由或协同升级。

## Decision

- **保存账号服务前主动探测**：在 [ServiceAddress.swift](../../../../ios/Sources/RemoteKit/Account/ServiceAddress.swift) 引入 `ServiceProbe` 与 `ServiceProbeVerdict`。通过既有的 `AccountHTTPTransport` 网络接缝发起探测，单次超时 15s，内部上限重试 1 次（最多发起 2 次请求）。
- **仅在账号服务地址确实变更时探测**：通过 `ServiceSaveGate` 比较新旧地址（`candidate.accountService != before.accountService`）。账号服务地址未变（包括仅修改团队 hub 地址，或原样点击保存）一律不探测，避免正在正常使用的服务器因瞬时网络抖动被自身拒绝。
- **以 `GET /v1/auth/providers` 为唯一判据，`GET /healthz` 仅作失败证据**：
  - 判据：`GET /v1/auth/providers` 必须返回 HTTP 200，且 body 是合法 JSON 对象，且 `apple` 或 `github` 至少有一个为布尔值（使用 `JSONValue` 强类型解码，防止将数字 `1` 宽松解析为布尔）。只有满足此条件才判定为合法的账号服务（`isAccountService == true`）。
  - 证据：`GET /healthz` 仅在 providers 失败后作为补充调查发起。若其返回 200，在错误原因后追加说明主机在线但在运行其他服务；若不通或 404 则不影响原错误，绝不参与放行判定。
- **探测拒绝与强制保存审计**：
  - 探测未通过产生 `ServiceProbeRefusal`（包含可读原因与 `canForce = true`），阻断常规保存并在 `ACCOUNT` 通道记录日志：`account service refused at <host>: <reason>`。
  - 界面提供一次「仍然使用（Use this address anyway?）」的二次确认（`serviceProbeRefusalAlert` ViewModifier，设置页 [ServiceAddressSection.swift](../../../../ios/App/Account/ServiceAddressSection.swift) 与登录墙共用）。
  - 用户确认强制保存时，[AppModel.swift](../../../../ios/App/AppModel.swift) 必须在 `ACCOUNT` 通道写入带 `forced` 标记与主机名的审计日志：`forced: account service set to <host>, which the probe refused`。
  - 地址写入生效后，在 `APP` 通道写入日志：`account service moved to <origin>; the session it minted was dropped`（若此前无会话则无分号后半句）。
- **登录墙自救入口与一键恢复默认**：
  - 作为对 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md#1-范围与硬约束)「只有一个入口」的非静默扩展，在 [SignInView.swift](../../../../ios/App/Account/SignInView.swift) 中增加自救入口判定：通过 `SignInServerRow(accountFailure: account.failure).isOffered` 仅在存储层失败横幅在场时（`account.failure != nil`），在重试按钮下方、条款上方展示一行次级链接入口 `signin-server`（链接墨色 + 当前账号服务主机名）。无失败横幅时登录墙与原视觉保持逐字一致。
  - 点击弹出 [ServerSheet.swift](../../../../ios/App/Account/ServerSheet.swift)，提供账号服务与团队 hub 输入框，以及「Restore the default addresses」按钮，支持一键写入 `ServiceAddresses.deployment` 默认地址并就地清除失败态（`model.account.clearFailure()`）后关闭。保存同样经过 `saveServiceAddresses`（探测、拒绝与强制规则完全一致）。
- **零服务端修改，仅依赖客户端两条公开路由**：探测完全基于服务端已有的 `GET /v1/auth/providers` 与 `GET /healthz`，服务端不发版、不出新路由。

## Alternatives considered

- **判据选择：以 `GET /healthz` 为判据，或要求 `healthz` 与 `providers` 均通过**：否决。`GET /healthz` 只是通用存活探针，任何反代、普通网页或无关微服务都可能返回 `{"ok":true}`；若以此为判据，用户配错到无关站点也能通过探测，随后在登录时触发难以解释的解析失败。而若要求两者均通过，由于部分反代配置或私有网关可能未放行 `/healthz` 但完整开放了 `/v1/auth/*`，强依赖 `healthz` 会误杀可用实例。因此只有能返回登录方式布尔字典的 `/v1/auth/providers` 才能证明实例契约。
- **探测时机：每次点击保存均无条件探测**：否决。若账号服务地址并未更改（例如用户仅调整团队 hub 地址，或者误触保存），如果无条件探测，一旦当前正在使用的服务器遭遇临时网络波动、弱网或隧道重连，客户端就会拒绝保存原本正在正常使用的服务器，甚至导致用户无法保存团队 hub。地址未变意味着该服务器本就是当前运行基础，不应被动态探测阻断。
- **强制使用策略：硬性禁止保存失败地址，或允许强制但不留日志**：否决。若完全禁止强制保存，则内网离线开发、自签证书、模拟网关或特定代理环境下的合法自建实例将被完全阻绝，剥夺了高级用户的自主权；若允许强制但不留日志，一旦后续出现登录异常或数据同步失败，排障时将无法区分是服务端故障还是用户绕过探测配错了地址。因此必须允许二次确认强制使用，且必须在 `ACCOUNT` 日志中留下包含 `forced` 与主机名的不可抵赖记录。
- **自救入口展示策略：在登录墙上常驻设置/服务器入口**：否决。登录墙在 §1 的核心原则是极简、无干扰（仅展示 Sign in with Apple、GitHub 及必要条款）。在正常情况下，绝大部分普通用户无需关心服务器地址，常驻入口会破坏登录墙的干净质感，增加认知负荷并引发误触。而只在出现错误横幅时动态展示自救入口，既在正常流程下保持了与原规格逐字一致的极简体验，又在故障发生时精准暴露了自救路径。
- **服务端方案：在服务端新增专用探测端点（如 `/v1/probe`）**：否决。为探测功能在 Go 服务端新增端点会引入客户端与服务端的协同发布依赖，破坏对存量自建实例的兼容性。客户端复用已有公开路由已能完整校验契约，无需服务端配合。

## Consequences

- 破坏性地址修改在保存阶段即可被拦截，大幅减少了误配导致的无意义登录失败。
- 即使因不可抗力或强制保存错误地址导致登录墙卡死，用户也能通过失败横幅下的自救入口修正地址或一键恢复默认，解除了未登录状态下的系统死锁。
- 强制使用操作在本地日志中有清晰的 `forced` 痕迹，保障了自建场景的灵活性与排障可追溯性。
- 契约文档 [docs/account-and-subscription.md](../../../../docs/account-and-subscription.md) 扩写了登录墙与地址保存契约，并与本记录建立双向链接。
