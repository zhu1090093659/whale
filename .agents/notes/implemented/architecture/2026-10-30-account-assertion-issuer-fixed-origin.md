# Agent Note: 账号断言 iss 必须取配置的固定 origin

Status: implemented

## Problem

账号服务（`Server/`，运行于 Cloudflare Worker）为已登录的 App 签发面向 team-hub 的短期身份断言（`POST /v1/auth/assertion`），断言载荷携带 `iss` 字段以表明签发者。

同一个账号服务 Worker 在 Cloudflare 部署上同时对外暴露两个访问入口：Route 上绑定的自定义域名（如 `https://account.dsh-market.com`），以及默认未关闭的 `whale-account.<子域>.workers.dev` 子域名。

断言的消费方 team-hub 配置了环境变量 `ACCOUNT_ISSUER`，在校验断言签名时对载荷中的 `iss` 字段进行逐字比对（exact match），且配置中只能指定单个固定的 issuer 字符串。

在此之前，断言的 `iss` 动态取自当前 HTTP 请求的地址（即 `new URL(request.url).origin`）。这意味着 App 使用哪个主机名向账号服务发起请求，断言中签发出的 `iss` 就是哪个主机名。一旦 App 通过 workers.dev 子域请求断言并携此前去访问配置了自定义域名的 team-hub，或反之经由自定义域名获取断言去访问配置了 workers.dev 的环境，就会因为 `iss` 与 `ACCOUNT_ISSUER` 无法逐字匹配而直接被判定为 401 Unauthorized。在此过程中 JWT 自身的 ES256 签名与公钥校验完全有效，因此这并非加密层面的安全漏洞，而是双入口部署架构下必然踩入的运行时可用性缺陷。

## Decision

在账号服务中引入固定签发源配置 `ACCOUNT_SERVICE_ORIGIN`（提交 `7a6a39f`，详见 [Server/README.md](../../../../Server/README.md#iss-为什么必须是固定值account_service_origin) 与测试 [Server/go/internal/api/assertion_test.go](../../../../Server/go/internal/api/assertion_test.go)），使断言签发与请求主机名解耦。具体规则如下：

- **明确声明公开配置**：`ACCOUNT_SERVICE_ORIGIN` 是一个公开的环境变量，不走密钥通道：它与服务的公开域名同值，写在环境文件里即可，声明与取值规则见 [Server/go/README.md](../../../../Server/go/README.md) 的环境变量一节。该 origin 与 team-hub 的 `ACCOUNT_ISSUER` 逐字相同；后续若更换域名，两处配置保持同步变更。
- **配置合法 origin 时锁定 iss 并归一化**：当配置了合法的 `ACCOUNT_SERVICE_ORIGIN` 时，断言中的 `iss` 恒等于该配置的 origin。无论客户端从自定义域名还是从 `workers.dev` 访问，签发出的 `iss` 完全相同。同时利用 `new URL(...)` 自动完成主机名大小写归一化与结尾斜杠裁剪（例如配置 `https://ACCOUNT.Example.Test/` 会归一为 `https://account.example.test`），避免因书写格式差异导致逐字比对失败。
- **未配置时平滑回退（undefined）**：当环境变量未配置（即 `raw === undefined`）时，系统安全回退至请求本身的 origin（`new URL(request.url).origin`），保持与该配置上线前的既有行为一致；对于仅部署在 `workers.dev` 下且未绑定独立自定义域名的单入口场景，配置可安全留空。
- **非法配置严格拒绝（503 not_configured）**：当 `ACCOUNT_SERVICE_ORIGIN` 被显式配置为空字符串、裸域名（如 `account.example.test`）、带有非根路径（如 `https://account.example.test/v1`）、带有查询参数或哈希片段、或协议不是 `http`/`https` 时，`POST /v1/auth/assertion` 端点直接抛出 503 错误并返回 `{"error":"not_configured"}`，绝不静默放行。
- **最小故障隔离**：配置非法时仅关闭依赖该 origin 的断言签发这一条链路；Apple 登录和 GitHub 登录等身份认证主干不依赖此配置，登录与会话发放维持正常可用（200）。

## Alternatives considered

- **非法配置时静默回退至请求 origin**：坚决否决。配置了空串或非法格式说明维护者明确希望锁定 origin，但误填了不合规内容；若此时静默降级回退到请求 origin，不仅掩盖了部署配置错误，更会让 `iss` 重新回到随请求主机名漂移的旧状态，导致在某一入口下必然遭遇 401 故障，这恰恰是本次决策要彻底根除的隐患。在配置损坏时立即返回 503 阻止坏断言流出，能够提供明确且立即可感知的排障信号。
- **修改 team-hub 允许多个允许的 issuer 列表或正则匹配**：否决。team-hub 的职责是严格基于配置单值进行身份比对，增加容错规则会破坏安全契约的简单性与一致性。断言的签发者本质上是唯一的权威账号服务，由账号服务自身确立唯一的标准 origin 并消除歧义，是架构职责划分最收敛的做法。
- **在 Cloudflare 配置中直接关闭 workers.dev 子域**：否决。关闭 workers.dev 会剥夺无自定义域名环境下的测试与临时调试能力，且无法解决未来可能存在的多域名共存或反向代理场景；在代码层明确 origin 权威源是更具通用性与鲁棒性的长效方案。

## Consequences

- 客户端无论经由自定义域名还是 workers.dev 访问账号服务，获取的断言 `iss` 始终固定为配置的权威 origin，与 team-hub 的 `ACCOUNT_ISSUER` 严格吻合，彻底消除了部署期间因入口差异导致的 401 偶发故障。
- 非法配置被限制在 503 快速失败闭环中，且故障半径严格限制在断言端点，不影响 Apple 与 GitHub 等底层登录通路。
- 架构决策已在 `Server/go/internal/api/server.go` 与 `Server/README.md` 中完全落地，并在 `Server/go/internal/api/assertion_test.go` 中通过了针对合法 origin、缺省回退、URL 归一化、空串/非法格式 503、以及登录隔离等全场景的单元测试保障。
