# Agent Note: 推送改由账号服务代发

Status: implemented

## Problem

推送今天由桥自己直连 APNs：每台机器上放一份 Apple 的 `.p8`，自己签 ES256、自己投递（[协议 §28](../../../../docs/protocol-v1.md)、[§29](../../../../docs/protocol-v1.md)）。这在「自己用」的年代没问题：密钥在自己手里，出问题也只影响自己。

App 要上架分发给所有用户之后，这条路断了两次。第一次是凭据：分发意味着每个用户机器上都要有一把能代表这个 App 向 APNs 签名的私钥，而这把私钥一旦流出，任何人都能给任意一台装了 Whale 的手机推送。第二次是能力：普通用户不会去 Apple Developer 后台申请 Key、也不会把 `.p8` 贴进配置文件，而「不配就没推送」恰好是这个功能最容易被放弃的那一半。

结论只有一条：私钥只能有一份，放在一个所有人都不持有的地方——中心的 `whale-account` Worker（[Server/README.md](../../../../Server/README.md)）。桥此后只发「请把这件事推给这台手机」的请求，投递由中心做。

## Decision

在既有的 `Server/` 里加第四个业务面：推送中继，契约冻结在 [docs/account-and-subscription.md §10](../../../../docs/account-and-subscription.md)。

- **四个端点、两个调用面。** App 用会话 bearer 登记本机（`POST /v1/push/devices`）与撤销（`DELETE /v1/push/devices/:token`）；桥用 relayToken 请求投递（`POST /v1/push/relay`）与查状态（`GET /v1/push/status`）。同一个资源（一台手机一行）上挂两套鉴权，因为一行既是投递地址又是投递凭据的作用域。
- **一行一台手机。** `push_devices` 主键 `(user_id, fingerprint)`，fingerprint 是这台手机配对公钥的 sha256。重复登记覆盖本行、保留 `created_at` 与已登记的实况卡；同一枚 APNs 令牌落在别的账号名下时删掉那行——换账号的手机不该继续收到上一个账号的通知。
- **relayToken 是 HS256 JWT，靠重算复用。** claims `{sub, fp, iat, exp}`，90 天。库里的只有 `relay_issued_at` / `relay_expires_at` 两个时间戳：未过期就以同一 `iat` 重算出同一枚，过期才换。签名密钥是独立的 `RELAY_TOKEN_SECRET`，不复用 APNs 的那把。
- **APNs 发送器在中心。** ES256 provider token（header `kid` = `APNS_KEY_ID`，claims `{iss, iat}`）进程内缓存 45 分钟，域名按登记的 environment 选，通知与实况卡两套头（后者 `apns-topic` 带 `.push-type.liveactivity`、`apns-expiration: 0`）。私钥只从 secret 读，不进日志、不进错误响应。
- **实况卡的 aps 信封由服务端补。** 桥送来的是 `contentState`，服务端加 `timestamp` / `event` / `stale-date`（+90 秒）/ `relevance-score`（按相位 100/90/60/10）；`asOf` 缺席时补苹果参考日期的秒数，给了就原样带上。
- **三档去重与限流落在 D1。** 事件 30 秒、会话 10 秒、每 (userId, fingerprint) 每分钟 30 条，超出的丢弃、不排队、不补发。先判后写：被挡下的请求不落标记，免得它替一条从未发出的通知挡住下一次。
- **失效令牌即清理。** 410 或 reason 是 `BadDeviceToken` / `Unregistered`：通知删整行，实况卡只删那一张卡的令牌（设备行还在）。
- **失败即吞，配置缺失不算失败。** APNs 的任何失败都是 200 + `delivered`/`dead` 计数；只有「这个 Worker 根本没配 APNs」回 `503 NOT_CONFIGURED`，因为那不是投递结果，是部署事实。这一条要求四个 APNs 凭据在环境里齐备（`APNS_KEY_ID`、`APNS_TEAM_ID`、`APNS_BUNDLE_ID`、`APNS_PRIVATE_KEY_P8`，值仍在密钥里），声明与取值规则见 [Server/go/README.md](../../../../Server/go/README.md) 的环境变量一节。

## Alternatives considered

- **另起一个 `whale-push` Worker**：多一份部署、多一个 D1、多一套限流与 route，换来的是与账号服务隔离。但登记必须认用户（没有会话就说不出 `userId`），投递凭据的作用域又是 `(userId, fingerprint)`——两者本来就该在同一个库里，隔离只换来一次跨服务鉴权。
- **relayToken 用 ES256，拿 APNs 那把私钥签**：省一个 secret，但把「推送凭据」与「Apple 签名凭据」绑成一把钥匙：轮换 APNs 密钥会连带吊销所有中继令牌，泄漏任一者等于两者都泄漏。何况 ECDSA 每次签名不同，"未过期复用同一枚"就得把令牌明文存库。
- **relayToken 做成不透明随机串、库里存哈希（像会话令牌）**：这是本仓既有做法，最简单也最不担心伪造。但契约冻结的是 JWT，而"未过期就复用"要么回读明文、要么另记一个「已发出去的那枚」状态。HS256 + 固定 `iat` 让复用变成重算，库里只剩时间戳。
- **去重与限流放 Durable Object 或 KV**：DO 要多一套绑定、路由和迁移，为一个 30 秒窗口不值；KV 是最终一致，跨 PoP 会漏，而这条链路本来就每次请求都读 D1。
- **通知与实况卡各自计数（照协议 §29.4 的桥侧口径）**：契约只冻结了三档，再加一套计数就是加一层没被要求的状态。接受后果：同一会话的一条通知与一张卡更新会互相挤占。
- **APNs 私钥加密后存 D1**：任何一次「D1 备份 + 密钥」同时泄漏就是全量伪造推送的能力，而 secret 机制本来就是为这一件事存在的。
- **live-activity 的 `asOf` 一律由服务端覆盖**：桥已经算好它，覆盖只会把两个时钟混在一起；只在缺席时补。
- **让 App 把 relayToken 存进配对 vault 再交给桥**：vault 是端到端加密的，服务端读不到，这个方向与「中心代发」不冲突——本记录不改变它的做法，桥侧怎么拿到令牌归 §10 之外的实现。

## Consequences

- 私钥只有一份，且只在一个 Worker 的 secret 里。用户机器上不再有能代表这个 App 签名的东西。
- 中继面多了一个「不是投递失败」的错误码 `NOT_CONFIGURED`：桥必须能把它与「APNs 拒了这一条」分开，否则一次配置疏漏会被读成一串投递失败。
- 同一账号换手机登记会删掉旧行；同一枚设备令牌在别的账号名下也会被删。这是刻意的一条：宁可让上一个账号少收一条通知，也不让它的通知落到别人的锁屏上。
- 三档共用一份计数，通知与实况卡互相挤占是接受了的代价（§10.5 写明了）。
- 请求体里的 `workspace`（工作区短名）收下就丢：冻结载荷只有 `aps` / `s` / `st` / `url` 四个键，协议 §28.4 的 `w` 在 v1 里没有位置。
- **本地 dev 需要一份环境**：凭据只从进程环境读，本地由启动时的环境供给，生产由 systemd 的 `EnvironmentFile` 供给。这次实测踩到过：凭据没进进程环境时，端点一路 `NOT_CONFIGURED`。
- 未证明的部分写在交付报告里：真实 APNs 投递（本机到 APNs 的出口不通，且没有真令牌）、真实 410 的现场清理（只有测试夹具证据）。桥与 App 两侧在别的仓，契约冻结在 §10，本记录不复述它们的实现。
- 本文与既有的两条推送记录不冲突、也不取代：[推送只送有事发生](../architecture/2026-10-21-push-channel-notification-not-state.md) 管的是「通知不是状态」，[一条通知只投一次](../bug-fix/2026-10-26-one-notification-per-push-token.md) 管的是桥侧按令牌收敛——都是桥侧规则，投递面换了主人不等于它们作废。
