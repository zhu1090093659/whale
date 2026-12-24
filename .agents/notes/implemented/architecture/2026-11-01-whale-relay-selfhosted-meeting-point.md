# Agent Note: 自建中继会合点服务 whale-relay 落地

Status: implemented

## Problem

Whale 协议 v1 的远程遥控链路连接手机与宿主本地 DSH 实例（经由 `/ios/v1` WebSocket 管道）。此前的会合点完全依赖部署在 Cloudflare Worker 与 Durable Object 上的市集服务（`dsh-market.com`）。

这种部署形态存在两处结构性阻碍：
1. **Cloudflare 平台管理面（API）频繁触发 HTTP 429 限流**：构建与部署流水线在更新 Worker 期间经常被拒，导致紧急排障与版本交付受阻；
2. **数据面长连接 100% 受制于第三方边缘平台**：实时会话流、并发以及长连接稳定性受第三方运行时的配额、冷启动、运维窗口和计费策略约束。

上游架构设计（dsh-web 仓的 Agent Note: Self-Hosted Relay Meeting Point on relay.chatwithai.icu）确立了将会合点迁移至自有 VPS（`relay.chatwithai.icu`）的方案。本记录是该决策在服务端（`Server/`）的实际交付事实与工程细节落地。

## Decision

自建中继会合点服务 `whale-relay` 已在服务端工程落地并交付，具备独立进程、独立数据存储、严密控制面/数据面契约与多路复用帧转发能力。

### 1. 进程拓扑与部署隔离

- **独立命令与二进制**：在 `Server/go/cmd/relayservice` 新增服务的可执行入口，编译产物为独立二进制 `whale-relay`。
- **服务单元与监听地址**：线上由独立 systemd 单元 `whale-relay-go.service` 托管，仅监听本地回环 `127.0.0.1:18789`（HTTP 服务器仅配置 `ReadHeaderTimeout: 10s`，坚决不设整体读写超时，防止中断长连接会话）。外网由 VPS 前置 Nginx 进行泛域名 TLS 终止（`*.relay.chatwithai.icu` 与 `relay.chatwithai.icu`）并反向代理到该端口。
- **存储与进程完全解耦**：中继维护独立的 SQLite 数据库文件（生产环境为 `/var/lib/whale-go/relay.db`），单写者 WAL 模式（`busy_timeout(5000)`）。中继不使用 `Server/migrations/`，避免污染账号服务的数据库迁移序列。中继与现有账号服务（`whale-account-go.service`，监听 `127.0.0.1:18787`，数据库 `/var/lib/whale-go/account.db`）完全解耦，两者的重启、发布与维护互不干扰。
- **后台周期清理**：启动时及每隔 24 小时执行周期清理（`pruneLoop`），自动回收超过 90 天未认领的过期租约（`claimed_at < now - 90d`）。

### 2. 控制面契约

控制面端点挂载于 apex 域名（`relay.chatwithai.icu`）：
- `PUT /v1/relay/claim`：宿主认领或刷新租约。请求体携带 `id`（16 位小写字母数字）、`secret`（43 位 base64url）、可选的 `new_secret`、`origin.port` 与 `plugin.version`。
  - 应答直接为租约对象本身（`{"mode":"bridge","hostname":"...","bridge":{...}}`），不额外包裹外层信封，避免客户端维护多余解包逻辑。
  - 严格错误码：遵循连字符词表，包括 `400 invalid-params`、`403 auth-failed`、`404 unknown-id`、`429 rate-limited`。
- `POST /v1/relay/release`：宿主主动释放租约，调用具有幂等性。
  - **无存在性预言机**：若请求的 `id` 不存在或密钥不匹配，端点统一返回 `403 auth-failed`，决不返回 `404`，防止外界通过该端点探测他人实例 ID 的存在性。

### 3. 数据面契约与路由防护

- **连接器上行接入**：宿主通过 `wss://relay.chatwithai.icu/__relay/connector?id=<id>` 发起出站 WebSocket 连接。连接头必须携带 `Authorization: Bearer <secret>`。服务端仅在密钥哈希上执行常量时间比较，并经连接限流器校验后完成升级。
- **下游手机严格过滤**：服务端仅认符合 `<id><RELAY_PUBLIC_SUFFIX>` 主机名且路径精确为 `/ios/v1` 的 WebSocket 升级请求。任何非子域名请求、路径不匹配或非 WebSocket 升级的请求直接拦截并返回 404，决不向宿主连接器发起转发或分配流。
- **HTTP 帧契约实现现状说明**：服务端在内部（`Server/go/internal/relay/stream.go`）完整实现了 HTTP 这一半的帧契约（`req`、`res`、`fin`、`fail`，支持请求与响应分块流式转发和背压队列）。但生产环境公开路由上**并未开放该入口**（`ServeHTTP` 仅挂载了 `/ios/v1` 的升级入口）。HTTP 转发逻辑仅由单元测试通过真实 socket 驱动验证，用于确保契约逐帧同形等价；生产环境下没有 HTTP 直通路径。

### 4. 多路复用帧契约与顶替机制

- **帧格式沿用市集 Worker 规范**：
  - 控制帧（JSON 文本）：`req`、`res`、`fin`、`fail`、`ws-open`、`ws-accept`、`ws-fail`、`ws-close`、`close`、`end`。
  - 载荷帧（二进制）：5 字节紧凑头 `[kind:u8][streamId:u32be][payload]`，其中 `kind = 1` 为 HTTP 请求/响应分块，`kind = 2` 为 WebSocket 二进制帧，`kind = 3` 为 WebSocket UTF-8 文本帧。
- **连接器顶替语义**：同一 `id` 的新连接器上线时立即接管为当前连接器，并向旧连接器发送 WebSocket 关闭帧 `1000 replaced` 并断开。属于旧连接器的在途流立即以 `connector-replaced` 失败，已在新连接器建立的流完全不受影响。每个连接器限制最多 64 条并发流。

### 5. 环境变量配置白名单

所有配置严格从环境变量白名单读取，配置错误时逐条报错并以状态码 1 退出，不带半份配置启动：
- `DATABASE_PATH`（必需）：SQLite 数据库绝对路径（如 `/var/lib/whale-go/relay.db`）。
- `HOST`（可选）：监听 IP，默认 `127.0.0.1`。
- `PORT`（可选）：监听端口，默认 `18789`。
- `BUILD_REV`（可选）：构建版本字符串，用于 `/healthz` 响应。
- `RELAY_PUBLIC_SUFFIX`（可选）：实例公共后缀，默认 `.relay.chatwithai.icu`。
- `RELAY_CONNECTOR_URL`（可选）：连接器回连地址，默认 `wss://relay.chatwithai.icu/__relay/connector`。

### 6. 核心依赖选择

项目引入 `github.com/gorilla/websocket v1.5.3`。核心理由是顶替路径需要确定性的控制帧写入语义：gorilla 的 `WriteControl` 允许与普通的帧写操作并发调用，因此在顶替发生时，服务端能够立即向被顶替的旧 socket 发送 `1000 replaced` 并彻底关闭，而不会被某个流上正在阻塞发送的大载荷帧卡死。

### 7. 与参考实现的三处有意差异

相比市集 Cloudflare Worker 参考实现，本 Go 实现针对生产稳定性作出了三处修正与强化：
1. **超时与取消时主动向连接器发 close**：下游请求头超时（`head-timeout`）、握手超时（`ws-open-timeout`）、客户端中断（`client-cancelled`）、下游关闭（`downstream-closed`）或下游升级失败时，服务端均主动向宿主连接器发送 `{"t":"close","id":streamId,"reason":"..."}`，及时清理宿主上游会话与内存，避免连接器残留挂起请求。
2. **修复响应头等待期收到 close 不释放等待方的缺陷**：在参考实现中，若连接器在等待响应头阶段发出 `close` 帧，没有主动唤醒头等待逻辑，导致下游请求只能死等 60 秒头超时。本实现中收到 `close` 时立即通过 `target.resolveHead` 与 `target.finish` 唤醒等待协程并回退 502，彻底修复了该缺陷。
3. **发往手机的关闭帧状态码归一化**：根据 RFC 6455 规范，1004、1005、1006、1015 禁止出现在线路关闭帧中（1005/1006/1015 属本地保留状态），且越界码非法。服务端在写关闭帧给手机时，通过 `downstreamCloseCode` 将上述状态码统一收拢为 1011（`websocket.CloseInternalServerErr`），同时保留原始原因描述，防止非法关闭帧导致 iOS 客户端协议解码崩溃。

## Alternatives considered

- **将中继逻辑合并进现有账号服务进程（accountservice）**：否决。中继属于高频、长连接的数据面，而账号服务属于低频、短请求的控制面。合并进程会导致账号服务的例行发布与维护直接掀翻全网所有用户的长连接会话；独立进程与端口是最小爆炸半径的必然要求。
- **保留 Cloudflare Worker，仅通过购买平台高级配额缓解 429**：否决。这无法解决第三方平台管理面限制对代码发布与紧急热更的硬阻塞，且数据面流量仍 100% 依赖外部平台网络，无法自主掌控延迟与服务稳定性。
- **要求宿主开放公网端口或采用反向代理直接穿透内网**：否决。绝大多数宿主处于复杂的家庭或办公内网环境，缺乏公网 IP 与端口映射能力。宿主主动发起出站长连接并由公网中继会合是唯一可靠的拓扑方案。
- **在生产路由直接开放 HTTP 直连代理入口**：否决。当前 iOS 客户端（RemoteKit）仅使用 `/ios/v1` WebSocket 管道，开放未经充分隔离验证的公网 HTTP 直通代理会无端扩大攻击面。保持路由最小暴露面，将 HTTP 契约保留在测试驱动状态是当前的最优解。

## Consequences

- **自主可控**：中继数据面与控制面完全收拢至自有服务器，彻底摆脱第三方无服务器平台的管理面限流与运行时约束。
- **架构解耦**：账号服务与中继服务分别作为独立二进制运行在不同端口与数据库上，故障边界完全隔离。
- **运维职责转移**：中继的可用性、负载、SQLite 数据备份以及 `*.relay.chatwithai.icu` 泛域名证书续期成为自有基础设施的运维责任。
- **已知风险（重连限流与宿主退避的节奏差）**：服务端对连接器接入配置了每个实例 ID 每 60 秒最多 6 次（`rateIDLimit = 6`）的硬限流。而宿主连接器在网络波动时采用 1 秒起步的指数退避重连（1s、2s、4s、8s、16s...）。在极端的恶劣网络抖动分钟内，宿主的第 7 次重连会命中服务端的 429 `rate-limited`。虽然宿主具备退避自愈能力，但会使异常恶劣网络下的重连恢复拖慢数十秒。这一限流是防止恶意攻击与 socket 资源耗尽所必须承担的预期代价。
