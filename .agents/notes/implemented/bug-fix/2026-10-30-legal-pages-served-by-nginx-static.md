# Agent Note: 两页法务文案改由 nginx 直出静态 HTML

Status: implemented

## Problem

App Store 提交要求 Privacy Policy URL 与 EULA 链接可访问，两者都指向
`https://account.chatwithai.icu/legal/privacy` 与 `/legal/terms`。2026-10-30 线上实测两条都返回
`500 {"error":"internal"}`，而根路径返回 `404 {"error":"not_found"}`——说明请求确实落到了账号服务，
只是这两条路由在渲染阶段失败。

这不是「没人接路由」。账号服务里早就有 `internal/api/legal.go`，它渲染 [docs/legal](../../../../docs/legal/README.md)
下的两份 md 并填充 `{{CONTACT_EMAIL}}`；[Server/go/README.md](../../../../Server/go/README.md) 第 94 行写明了失败条件：
`LEGAL_DIR` 自动探测不到 `docs/legal` 时法律页 500、其余端点照常。线上 `/healthz` 200、`/v1/me` 401，
正好是这个签名。实测确认：`/opt/whale-go/account/account.env` 与 `/opt/whale-account/.env` 都没有
`LEGAL_DIR` 一行（`grep -c` 结果为 0），宿主上也根本没有名为 `whale-account` 的容器可改挂载。

## Decision

两条法务页改由 nginx 直出静态 HTML，账号服务的代码与启动参数一行不动。

- 渲染脚本是 [scripts/legal/render.mjs](../../../../scripts/legal/render.mjs)，部署时跑一次，把
  `docs/legal/{privacy-policy,terms-of-service}.md` 渲染成 `privacy.html` / `terms.html`。
  它不绑第三方 markdown 库：标题、表格、列表、分隔线、粗体、行内代码与自动链接都是就地解析的，
  少一层依赖就少一次线上与仓库不一致的机会。中文段落按 CJK 相邻字符无空格拼接，英文按空格拼接，
  免得换行把「若你在欧洲」和「经济区或英国」拆成一个带空格的病句。
- 联系邮箱由脚本在部署时解析，优先级是 `CONTACT_EMAIL` 环境变量 > `CONTACT_EMAIL_FILE` > 内置候选文件
  （服务器 `account.env`、本机 `~/.config/dsh/asc/contact-email.txt`）。解析不到地址或地址里没有 `@`
  就直接非零退出，**不产出带占位符的页面**；仓库里任何文件都不含真实地址。
- 产物落在 `/var/www/whale-legal/legal/`，nginx 在 `account.chatwithai.icu` 的 443 server 块里加一段
  `location /legal/`（`root` + `charset utf-8` + `try_files $uri $uri.html =404`），排在既有的
  `location /` 之前。`/v1/*` 仍走 `proxy_pass http://127.0.0.1:18787`，前缀不重叠，行为不变。
- 线上实测：两条 URL 都是 `200`、`Content-Type: text/html; charset=utf-8`、`Server: nginx/1.24.0 (Ubuntu)`；
  正文里 grep 不到 `{{CONTACT_EMAIL}}`，邮箱位置是真实地址；`/v1/auth/providers` 200、`/healthz` 200、
  `/v1/me` 401，与改动前一致；`/legal/unknown` 回落 404，没有落到上游。
- 回滚点：`/etc/nginx/sites-available/whale-account.bak-20261030T134838Z`，`cp -a` 回来再 reload 即可。

## Alternatives considered

- **改 Go 服务、把 `docs/legal` 挂进运行环境并设 `LEGAL_DIR`**。这是 [Server/go/README.md](../../../../Server/go/README.md)
  设计的正路，也是唯一能让两页跟着服务端一起更新的做法。落选是因为这条变更只需要「页面能打开」，
  而碰容器启动参数就同时碰上了 `/v1/*` 的字节级兼容契约：多一个挂载点、多一个环境变量，
  都得重新证明十条端点的响应没变。静态方案把风险面收在 nginx 的一个 location 里，回滚是一次 `cp`。
  这不是说 `LEGAL_DIR` 不该修——它该修，但那是一次独立的、要带回归证据的服务端变更。
- **在 nginx 里起一个 sidecar 容器专供法务页**。多一个要守护的进程，换来的能力与静态文件相同，
  服务器上还得多一份镜像与重启策略。
- **继续用 Cloudflare Worker 渲染**。Worker 已经下架，域名也不归它了，重开等于把刚拆掉的一层请回来。

## Consequences

- 法务文案的正文源仍是 `docs/legal/*.md`，但**改了 md 不再自动上线**：必须重跑
  `node scripts/legal/render.mjs --out /tmp/legal-out`，再把产物 `install` 到 `/var/www/whale-legal/legal/`。
  这比 Worker 时代多一步手工，是这次用静态换来的代价；忘了重跑，页面停在上一版，不会报错。
- 渲染器是手写的，覆盖面就是这两份文件实际用到的语法。日后有人往 md 里加有序列表、引用块或嵌套列表，
  渲染器会静默吐成段落，不会失败。加语法时同步改脚本，并拿这两页当回归样本。
- 联系方式换了要重渲染，否则旧地址还留在页面上；脚本不缓存任何地址。
- 两页现在是 nginx 静态文件，与账号服务的数据、鉴权、限流完全解耦：账号服务挂了这两页仍然可访问，
  反过来改它们也碰不到 `/v1/*`。

