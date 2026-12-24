# Agent Note: 手机把推送地址登记到中心，桥只拿中继令牌

Status: implemented

## Problem

推送改由账号 Worker 代发之后（[服务端那一半](2026-10-30-push-relay-on-the-account-worker.md)，契约
[docs/account-and-subscription.md §10](../../../../docs/account-and-subscription.md)），桥侧只多了一个东西：
`push.register` 的载荷里可以带一枚 `relayToken`。也就是说这件事在手机上还剩三步没做——向中心登记本机的
APNs 地址、把这枚令牌交给桥、登出时把中心那一行删掉。

难点不在三个请求，而在三个都不能让步的约束：

- **匿名路径一个字节都不能变**。这个 App 的既有用法是「扫一次码就用」，登录是订阅与团队那两个面的事。未登录的
  手机不发任何中心请求，配对照常、`push.register` 照发（只是没有 relayToken 这个键）。
- **任何一步失败都不能影响既有功能**。登记失败只是「这次没有中继推送」：桥的注册照发、会话照用、协议跑完。
- **令牌不能进日志**。relayToken 是一枚能替这台手机请求投递的凭据，APNs 令牌是它的地址；两者都不许出现在
  EventLog 的明文里。

## Decision

**两个方法挂在既有的 `AccountAPI` 上。** `registerPushDevice(_:)` 与 `unregisterPushDevice(token:)` 沿用
`send(_:_:body:authenticated:)` / `expect(_:status:)`，因此 401、403 与其余状态码的映射跟 `/v1/me` 完全一致，
没有第二条传输层。请求体是 `PushRelay.Registration`，逐键 `deviceToken` / `environment` / `bundle` /
`platform` / `fingerprint` / `liveActivities`，与 §10.2 逐字一致；`platform` 是类型里写死的 `ios`，因为
这台手机没有别的可能。

**`expiresAt` 单独解码。** §10.2 是**毫秒**，而 `/v1` 此前每一处时间戳都是秒。共用解码器会把
1801100776000 解成四万年后——一枚永不续期的令牌。

**fingerprint 就是配对公钥的 sha256。** `PushRelay.fingerprint(spki:)` 与 `pair.finish` 送出的
`devicePubKey` 是同一把钥匙的同一段字节，只是这里取哈希：中心那一行与每台 Mac 的设备表因此指的是同一个身份，
「一台手机一行」才对多台 Mac 同时成立。

**令牌的唯一持有者是 `AccountStore`。** 它是唯一同时知道会话 bearer 与 `(userId, fingerprint)` 作用域的地方，
所以 `pushRelay`（`relayToken` 与 `expiresAt`）、`pushRelayRegistration`（这一枚是为哪份 body 登记的）都住在
那里，只在内存里。`AccountStore.registerPushRelay(_:)` 自己判三件事：未登录（或 DEBUG 夹具）直接答
`.noSession` 且**一个请求都不发**；同一份 body 且令牌未过期答 `.reused`，也是一条请求都不发；其余才真发。
失败答 `.failed`，什么也不清、什么也不撤销。

**登记是「登录 + 已配对 + 有 APNs 令牌」三件事的交点，判定在 App 层。** `PushRegistrar` 在
`register(token:)` 里先问中心要令牌（`relayToken(for:store:)`），再把 `PushRegistration.Request(… relayToken:)`
发给桥。三件事缺任一件就返回 `nil`：帧照发，只是没有 `relayToken` 键——那正是 §10 之前这台手机发的同一帧。
「已配对」用 `store.credential == .present`（这台手机有配对令牌，跨 socket 成立），不用 `store.paired`
（每次 `hello` 才成立、断线即假）。

**同一枚令牌交给每一台 Mac。** 令牌不在某个 `SessionStore` 里，而在账户层，所以换 origin 重建 store、或同时
配了多台 Mac，每一条连接的 `push.register` 都会带上它——这正是「每台 Mac 都要各自收到这一次登记」的实现方式。

**登出先删行、再撤销会话。** `AccountStore.signOut()` 在 `/v1/auth/signout` 之前调
`DELETE /v1/push/devices/<deviceToken>`：反过来的话就没有 bearer 可删了。删不到只写一行日志并继续——§7 要求
登出的本地那一半无条件执行。`clearSession()` 顺手丢掉本地令牌，于是登出、删账号（§10.3 由服务端连带删行）与
401 过期三条路径都落在同一处。

**失败只有一行日志。** 中心那一步的每一种结果都在既有 `EventLog` 里留一句 `PUSH` 行（状态码与条数，不含令牌）；
桥的注册、会话与其它协议方法一条都不受影响。

## Alternatives considered

- **登记逻辑写在 `App/PushRegistrar` 里**：那里已经有 APNs 令牌、链接与重试，看起来是最短的路。但 App 层
  进不了 `swift test`，而「未登录零请求」「令牌变化重新登记」「登出按设备令牌 DELETE」恰好都是要有证据的
  行为。放进 `AccountStore` 之后它们都能用既有的假 transport 证明，App 只剩接线。
- **relayToken 存 Keychain**：跨启动就不用重登记。但它是一份 90 天的投递凭据，作用域是「这个会话的这个用户」，
  写进磁盘之后登出清理失败就会留下一条能继续投递的凭据。内存持有 + 登出即丢 + 每次需要时再登记，代价是一次
  `POST`，换来的是「没有会话就没有令牌」这个不变量不靠清理来维持。
- **DELETE 用 relayToken 而不是设备令牌**：§10.3 两者都收。但登出的那一刻手里正攥着的是设备令牌（APNs 令牌），
  deviceToken 是这次登记自己写进请求体的东西；用 relayToken 会让「正在被忘掉的那枚凭据」成为删除它自己的钥匙。
- **在 App 层自己比较 deviceToken / 指纹要不要重登**：多一份状态、多一处可能与 `AccountStore` 不一致的判断。
  body 本身是 `Equatable` 的，把「这份 body 已经登记过」放回持有令牌的那一层，判断只有一个地方做。

## Consequences

- **多台 Mac 共用一枚令牌**：令牌的作用域是 `(userId, fingerprint)`，不区分 Mac。一台手机在一台 Mac 上换了
  APNs 令牌，其余 Mac 会在下一次 `push.register` 时收到新的 relayToken，但**中心那一行的 deviceToken 已经是新
  的**——旧 Mac 若在此时发投递请求，送到的是新地址。这是契约的形状，不是这一次改动引入的：一行一台手机。
- **实况卡集合是「有卡才发」**。`liveActivities` 为空时请求体里没有这个键，§10.2 因此保留中心上一次的集合。
  卡全部结束时中心那几枚令牌会留到下一次有卡的登记为止；这期间的投递会被 APNs 判死并按 §10.7 逐张清理。
- **DEBUG 夹具不登记**。`-WhaleSignedIn 1` 的占位令牌没有任何服务会接受，登记只会换来一次 401 与一行噪声日志。
- **配对身份重建即新行**：换机恢复后 `loadOrCreate` 会造一把新钥匙，指纹随之改变，中心多出一行而旧行留到
  过期为止（旧行的设备令牌已无效，APNs 会按 §10.7 清掉）。
