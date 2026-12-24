# Agent Note: 账号服务迁到自有服务器并改用 chatwithai.icu

Status: implemented

## Problem

账号服务（`Server/`）此前作为 Cloudflare Worker 部署，对外入口是自定义域名 `https://account.dsh-market.com`。

Whale 分发之后，Pro 用户被允许自托管：同一份 `Server/` 可以在用户自己的机器上跑起来，账号、订阅与身份不再只有一个官方实例。此时官方实例把入口放在第三方平台上就成了结构性障碍——它的可用性、证书与域名都由别人决定，而这一层恰恰是自托管用户唯一会回头依赖的公共锚点。官方实例需要一个可以自主掌控的入口。

同时，中继与 team-hub 仍在它们原有的父域上正常服务，与账号服务共用父域，但各走各的链路。

## Decision

账号服务已迁到自有服务器，域名从 `account.dsh-market.com` 换成 `https://account.chatwithai.icu`。HTTPS 证书已签发，`/healthz` 返回 200、`/v1/me` 返回 401、`/admin` 返回 403、`/legal/privacy` 返回 200，均已在线上验证。旧的 Cloudflare Worker 域名不再承担账号服务。

App 与文档里的旧地址一次性逐字换成新地址，共 15 个文件：`Remote/Sources/RemoteKit/Account/AccountAPI.swift` 是客户端里唯一出现账号地址的位置，服务端的 `Server/go/internal/config/config.go`、断言相关测试、`Server/README.md`，以及 `docs/` 下的账号、审核、协议与法务文本随之同步。断言的 `iss` 仍取配置的固定 origin，机制本身不变，见 [2026-10-30-account-assertion-issuer-fixed-origin.md](2026-10-30-account-assertion-issuer-fixed-origin.md)。

边界只有一条：**换域名的只有账号服务。** 中继、team-hub 与市集继续沿用它们原有的父域，那里的地址一个都不动——中继的常连接地址、按账号派生的 `<hash>.` 主机名、team-hub 与市集的主机名都保持原样。地址本体写在 [2026-10-25-relay-first-addresses-and-failover.md](2026-10-25-relay-first-addresses-and-failover.md) 里，本记录不复述；自托管部署侧见 [Server/go/README.md](../../../../Server/go/README.md)。

`docs/evidence/` 下的历史日志保留当时的旧地址，它们是证据快照，不改写。

## Alternatives considered

- **把中继与 team-hub 一起迁到 `chatwithai.icu`**：否决。中继与 team-hub 在旧域上正常服务，整域搬迁把一次可逆的账号侧切换扩大成全链路迁移，验证面从一条 HTTP 链路变成两条常连接链路加一套跨服务的 issuer 配置。
- **保留 Cloudflare Worker 继续托管官方实例，只对 Pro 用户开放自托管**：否决。这正是需要被解掉的那个依赖——官方实例的可用性仍由第三方平台决定，而自托管用户与官方用户会长期走在两套域名、两套运维路径上，账号数据与法务地址也要按实例各写一份。
- **只改服务端，App 与文档保留旧地址**：否决。手机上的客户端是旧地址的硬编码常量，不改就连不到服务；文档是用户与审核侧唯一能找到入口的地方，留着旧地址等于把用户指向一台不再服务的机器。

## Consequences

- 官方实例的入口、证书与进程都落在自有服务器上，可控范围内可以自行变更。
- 断言 `iss` 的逐字匹配规则没有变，因此新 origin 必须与 team-hub 的 `ACCOUNT_ISSUER` 保持一致。后者的配置在本仓之外，本次变更没有触及它；在那边同步之前，经由新域名签发的断言去访问 team-hub 会因 `iss` 不匹配被拒。
- 账号服务的域名与中继/team-hub 的父域从此分开，两边的变更不再互相牵动，代价是一次性的双域心智成本：看到那个父域时不能再假定它属于账号服务。
- `docs/evidence/` 里的旧地址成为历史快照，与线上现状不一致，读证据时需要先确认它记录的是哪一天的部署。
