# Agent Note: 管理页的令牌只在第一跳，改档表单提交必然 403——种一枚 /admin 的会话 cookie

Status: implemented

## Problem

线上真机点「改档」得到的是 403 页面，地址栏还停在 `/admin/users/3cca70fa-…/tier`。三件事叠在一起：

1. 管理页的访问控制只认 `x-admin-token` 请求头与 `?token=` 查询参数，没有第三种来源。
2. 每个控件都是普通表单，`action` 是 `/admin/users/:id/:action`，**不带查询参数**；浏览器提交时也不会自己加请求头。
3. 就算提交成功了，成功路径是 `303 → /admin?notice=…`，目标地址同样不带令牌。

于是令牌只活在打开页面那一跳的地址栏里，人一旦点任何按钮就落到一个没有凭据的请求上。用 `curl -H x-admin-token:` 测永远测不出来：脚本每一跳都会自己带令牌，只有浏览器不会。

## Decision

认证通过、且这次令牌是从查询参数带来的，就把令牌种成一枚 cookie：

- 名字 `whale_admin`，`Path=/admin`（覆盖 `/admin/users/…` 整棵子树），`HttpOnly`，`SameSite=Lax`。
- `Secure` 按请求判定：`r.TLS != nil` 或 `X-Forwarded-Proto: https`。线上 nginx 传的就是 `$scheme`，所以生产是 Secure；本机 http 调试不会因为 Secure 而存不下。
- `adminIdentity` 的取值顺序是请求头 → 查询参数 → cookie。前两个原样保留，脚本与书签都不受影响。

请求头场景不种 cookie：脚本不共享浏览器那套状态，把它写进 cookie 只是多一处泄漏面。

## Alternatives considered

- **把令牌拼进每个表单的 action 与 303 的 Location**：每一跳都要维护一遍，漏一处就回到今天这个 403；而且令牌会散落在 HTML 与每一次跳转里，比 cookie 更容易被截图与日志带走。
- **加一个真正的登录页（用户名口令或一次性链接）**：正确但重——这一页本来就只有一个人用，令牌已经在环境文件里，缺的只是它在多次跳转之间的存活方式。
- **让 nginx 注入 `x-admin-token`**：把凭据写进反向代理配置，等于把「谁能改档」从应用挪到一台机器的配置文件里，改令牌要动两处。

## Consequences

- 令牌轮换之后必须重新用带 `?token=` 的地址打开一次；旧 cookie 立刻失效（比较的是环境里的当前值）。
- cookie 的生命周期是浏览器会话：关掉浏览器就没了，不会在机器上留下一个长期有效的管理凭据。
- `?token=` 仍然会进浏览器历史，这一点没有改变；文档里那句「用完关掉标签页」照旧成立。
