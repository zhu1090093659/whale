package api

import (
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"dsh/accountservice/internal/store"
)

const (
	adminTiers     = "free plus pro"
	adminRowsLimit = 100
)

type adminList struct {
	Rows          []store.AdminUserRow
	Query, Notice string
	Page, Total   int
}

func adminPageCount(total int) int {
	if total <= 0 {
		return 1
	}
	return (total + adminRowsLimit - 1) / adminRowsLimit
}

func adminPageNumber(raw string, total int) int {
	p, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil || p < 1 {
		p = 1
	}
	return min(p, adminPageCount(total))
}

const adminStyle = `:root { color-scheme: light dark; --font-body: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif; --font-mono: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace; --text-head: 1.375rem; --text-body: 1rem; --text-note: 0.8125rem; --weight-head: 700; --weight-strong: 600; --weight-body: 400; --leading-head: 1.25; --leading-tight: 1.4; --leading-body: 1.55; --space-1: 0.25rem; --space-2: 0.5rem; --space-3: 0.75rem; --space-4: 1.25rem; --space-5: 2rem; --radius-control: 0.5rem; --radius-card: 0.75rem; --radius-pill: 999px; --tap: 2.75rem; --measure: 72rem; --measure-narrow: 46rem; --measure-field: 40rem; --bg: #edf0f4; --surface: #fbfcfe; --surface-sunken: #e3e8ef; --line: #d3dae3; --edge: #7b8796; --control-rest: var(--surface); --control-hover: #eef2f7; --control-pressed: #dde3eb; --text: #101820; --text-soft: #4b5665; --accent: #1b56c4; --accent-soft: #e2eafa; --accent-line: #b6c8ea; --accent-text: #14408c; --danger: #9c2116; --danger-soft: #f9e6e3; --danger-line: #e8bdb6; --danger-text: #8c1c11; --danger-hover: #f4d8d3; --focus: var(--accent); }
@media (prefers-color-scheme: dark) { :root { --bg: #0e1116; --surface: #161a20; --surface-sunken: #1f252d; --line: #2b323b; --edge: #626d7b; --control-hover: #232a33; --control-pressed: #2a323c; --text: #e7ecf2; --text-soft: #9fabba; --accent: #8cb0ff; --accent-soft: #1a2434; --accent-line: #35496b; --accent-text: #c3d3ff; --danger: #ff9d92; --danger-soft: #2a1715; --danger-line: #5a2b25; --danger-text: #ffb0a7; --danger-hover: #3a1f1b; } }
*, *::before, *::after { box-sizing: border-box; } html { overflow-x: clip; } body { margin: 0; background: var(--bg); color: var(--text); font-family: var(--font-body); font-weight: var(--weight-body); font-size: var(--text-body); line-height: var(--leading-body); -webkit-text-size-adjust: 100%; }
.page { display: grid; align-content: start; gap: var(--space-5); max-width: var(--measure); margin: 0 auto; padding: var(--space-4); } .page--narrow { max-width: var(--measure-narrow); } h1, h2, h3, p, dl, dd, ul { margin: 0; } h1 { font-size: var(--text-head); font-weight: var(--weight-head); line-height: var(--leading-head); } h2, h3 { font-size: var(--text-body); font-weight: var(--weight-strong); line-height: var(--leading-tight); } code { font-family: var(--font-mono); font-size: var(--text-note); } a { color: var(--accent); } :focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }
.page-head { display: grid; gap: var(--space-2); } .page-meta { display: flex; flex-wrap: wrap; gap: var(--space-1) var(--space-4); padding: 0; list-style: none; color: var(--text-soft); font-size: var(--text-note); } .callout { padding: var(--space-3) var(--space-4); border: 1px solid var(--accent-line); border-radius: var(--radius-control); background: var(--accent-soft); color: var(--accent-text); } .callout--danger { border-color: var(--danger-line); background: var(--danger-soft); color: var(--danger-text); }
.search { display: grid; gap: var(--space-2); max-width: var(--measure-field); } .search-label { color: var(--text-soft); font-size: var(--text-note); } .search-row { display: flex; flex-wrap: wrap; gap: var(--space-2); } .field, .btn { min-height: var(--tap); padding: 0 var(--space-3); border: 1px solid var(--edge); border-radius: var(--radius-control); background: var(--control-rest); color: var(--text); font-family: var(--font-body); font-size: var(--text-body); } .field { flex: 1 1 12rem; min-width: 0; } .btn { display: inline-flex; align-items: center; justify-content: center; font-weight: var(--weight-strong); white-space: nowrap; text-decoration: none; cursor: pointer; } .btn:hover { background: var(--control-hover); } .btn:active { background: var(--control-pressed); } .btn--danger { border-color: var(--danger); background: var(--danger-soft); color: var(--danger-text); } .btn--danger:hover { background: var(--danger-hover); }
.users { display: grid; gap: var(--space-3); } .user-list { display: grid; gap: var(--space-3); padding: 0; list-style: none; grid-template-columns: repeat(auto-fill, minmax(min(100%, 20rem), 1fr)); } .card { display: grid; grid-template-rows: auto 1fr auto; gap: var(--space-3); padding: var(--space-4); border: 1px solid var(--line); border-radius: var(--radius-card); background: var(--surface); } .card-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: var(--space-2); } .card-title { flex: 1 1 10rem; min-width: 0; overflow-wrap: break-word; } .pills { display: flex; flex-wrap: wrap; gap: var(--space-1); } .pill { padding: var(--space-1) var(--space-2); border-radius: var(--radius-pill); background: var(--surface-sunken); color: var(--text-soft); font-size: var(--text-note); white-space: nowrap; } .pill--danger { background: var(--danger-soft); color: var(--danger-text); }
.facts { display: grid; grid-template-columns: max-content minmax(0, 1fr); align-items: baseline; column-gap: var(--space-3); row-gap: var(--space-2); } .facts dt { color: var(--text-soft); font-size: var(--text-note); } .facts dd { min-width: 0; overflow-wrap: anywhere; } .idents { display: grid; gap: var(--space-1); padding: 0; list-style: none; } .actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); padding-top: var(--space-3); border-top: 1px solid var(--line); } .tier-form { display: flex; flex: 1 1 14rem; gap: var(--space-2); min-width: 0; } .empty { justify-items: start; gap: var(--space-2); } .pager { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: var(--space-2); padding-top: var(--space-3); border-top: 1px solid var(--line); } .pager-status { margin: 0; color: var(--text-soft); font-size: var(--text-note); } .empty p { color: var(--text-soft); } .note { color: var(--text-soft); font-size: var(--text-note); overflow-wrap: anywhere; } .sr-only { position: absolute; width: 1px; height: 1px; margin: -1px; padding: 0; overflow: hidden; clip-path: inset(50%); white-space: nowrap; border: 0 }`

func adminDocument(title, mainClass, content string) string {
	return "<!doctype html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<meta name=\"color-scheme\" content=\"light dark\">\n<meta name=\"robots\" content=\"noindex, nofollow\">\n<title>" +
		escapeHTML(title) + "</title>\n<style>\n" + adminStyle + "\n</style>\n</head>\n<body>\n<main class=\"" + mainClass + "\">\n" + content + "</main>\n</body>\n</html>\n"
}

func adminPage(identity adminIdentity, list adminList) string {
	var b strings.Builder
	fmt.Fprintf(&b, "<header class=\"page-head\">\n<h1>Whale 账号管理</h1>\n<ul class=\"page-meta\">\n<li>身份 <code>%s</code>（ADMIN_TOKEN）</li>\n<li>共 %d 个账号</li>\n", escapeHTML(identity.Email), list.Total)
	if list.Total > adminRowsLimit && len(list.Rows) > 0 {
		first := (list.Page-1)*adminRowsLimit + 1
		fmt.Fprintf(&b, "<li>第 %d / %d 页 · 第 %d–%d 个</li>\n", list.Page, adminPageCount(list.Total), first, first+len(list.Rows)-1)
	}
	b.WriteString("</ul>\n</header>\n")
	if list.Notice != "" {
		b.WriteString("<p class=\"callout\" role=\"status\">" + escapeHTML(list.Notice) + "</p>\n")
	}
	fmt.Fprintf(&b, "<form class=\"search\" method=\"get\" action=\"/admin\" role=\"search\">\n<label class=\"search-label\" for=\"admin-q\">搜索账号</label>\n<div class=\"search-row\">\n<input class=\"field\" id=\"admin-q\" name=\"q\" type=\"search\" value=\"%s\" placeholder=\"邮箱、身份主体、app account token 或用户 id\" autocomplete=\"off\" spellcheck=\"false\" enterkeyhint=\"search\">\n<button class=\"btn\" type=\"submit\">搜索</button>\n</div>\n</form>\n<section class=\"users\" aria-labelledby=\"admin-users\">\n<h2 class=\"sr-only\" id=\"admin-users\">用户列表</h2>\n", escapeHTML(list.Query))
	if len(list.Rows) == 0 {
		if strings.TrimSpace(list.Query) == "" {
			b.WriteString("<div class=\"card empty\">\n<h3>还没有账号</h3>\n<p>这台服务上第一个用户登录之后，账号会出现在这里。</p>\n</div>\n")
		} else {
			fmt.Fprintf(&b, "<div class=\"card empty\">\n<h3>没有匹配的用户</h3>\n<p>「%s」没有命中任何账号。搜索会匹配邮箱、身份主体、app account token 与用户 id。</p>\n<a class=\"btn\" href=\"/admin\">清除搜索</a>\n</div>\n", escapeHTML(list.Query))
		}
	} else {
		b.WriteString("<ul class=\"user-list\">\n")
		for i, row := range list.Rows {
			b.WriteString(adminUserCard(i, row, identity.Email))
		}
		b.WriteString("</ul>\n")
	}
	b.WriteString("</section>\n")
	if list.Total > adminRowsLimit {
		total := adminPageCount(list.Total)
		b.WriteString("<nav class=\"pager\" aria-label=\"分页\">\n")
		if list.Page > 1 {
			b.WriteString("<a class=\"btn\" rel=\"prev\" href=\"" + adminPageHref(list.Query, list.Page-1) + "\">上一页</a>\n")
		}
		fmt.Fprintf(&b, "<p class=\"pager-status\">第 %d / %d 页</p>\n", list.Page, total)
		if list.Page < total {
			b.WriteString("<a class=\"btn\" rel=\"next\" href=\"" + adminPageHref(list.Query, list.Page+1) + "\">下一页</a>\n")
		}
		b.WriteString("</nav>\n")
	}
	return adminDocument("Whale 账号管理", "page", b.String())
}

func adminPageHref(query string, page int) string {
	v := url.Values{}
	if query != "" {
		v.Set("q", query)
	}
	if page > 1 {
		v.Set("page", strconv.Itoa(page))
	}
	if encoded := v.Encode(); encoded != "" {
		return "/admin?" + escapeHTML(encoded)
	}
	return "/admin"
}

func adminUserCard(index int, row store.AdminUserRow, actor string) string {
	ent := entitlementForRow(row)
	tier, userPath, tierID := store.NormalizeTier(ent.Tier), url.PathEscape(row.ID), "admin-tier-"+strconv.Itoa(index)
	label := "（无邮箱）"
	if row.Email != nil && *row.Email != "" {
		label = *row.Email
	}
	account := escapeHTML(label)
	pills, lastSeen := "<span class=\"pill\">正常</span>", "未记录"
	if row.Suspended == 1 {
		pills = "<span class=\"pill pill--danger\">已停用</span>"
	}
	if row.EmailIsPrivate == 1 {
		pills = "<span class=\"pill\">私密转发</span>" + pills
	}
	if row.LastSeenAt > 0 {
		lastSeen = escapeHTML(formatStamp(row.LastSeenAt))
	}
	expStr := "未设置"
	if ent.ExpiresAt != nil {
		expStr = escapeHTML(formatStamp(*ent.ExpiresAt))
	}
	var c strings.Builder
	fmt.Fprintf(&c, "<li class=\"card\">\n<div class=\"card-head\">\n<h3 class=\"card-title\">%s</h3>\n<p class=\"pills\">%s</p>\n</div>\n<dl class=\"facts\">\n"+
		"<dt>档位</dt><dd><code>%s</code></dd>\n<dt>来源</dt><dd><code>%s</code></dd>\n<dt>到期</dt><dd>%s</dd>\n"+
		"<dt>试用</dt><dd>%s</dd>\n<dt>建号</dt><dd>%s</dd>\n<dt>最近活跃</dt><dd>%s</dd>\n"+
		"<dt>用户 id</dt><dd><code>%s</code></dd>\n<dt>身份</dt><dd>%s</dd>\n<dt>app token</dt><dd><code>%s</code></dd>\n",
		account, pills, escapeHTML(tier), escapeHTML(ent.Source), expStr, adminTrialText(row, ent),
		escapeHTML(formatStamp(row.CreatedAt)), lastSeen, escapeHTML(row.ID), adminIdentities(row), escapeHTML(row.AppAccountToken))
	if row.DisplayName != nil && *row.DisplayName != "" {
		c.WriteString("<dt>昵称</dt><dd>" + escapeHTML(*row.DisplayName) + "</dd>\n")
	}
	fmt.Fprintf(&c, "</dl>\n<div class=\"actions\">\n<form class=\"tier-form\" method=\"post\" action=\"/admin/users/%s/tier\">\n<label class=\"sr-only\" for=\"%s\">改 %s 的档位</label>\n<select class=\"field\" id=\"%s\" name=\"tier\">", userPath, tierID, account, tierID)
	for _, cand := range strings.Fields(adminTiers) {
		sel := ""
		if cand == tier {
			sel = " selected"
		}
		c.WriteString("<option" + sel + ">" + cand + "</option>")
	}
	fmt.Fprintf(&c, "</select>\n<input type=\"hidden\" name=\"actor\" value=\"%s\">\n<button class=\"btn\" type=\"submit\">改档</button>\n</form>\n", escapeHTML(actor))
	if row.Suspended == 1 {
		fmt.Fprintf(&c, "<form method=\"post\" action=\"/admin/users/%s/resume\">\n<button class=\"btn\" type=\"submit\">恢复</button>\n</form>\n", userPath)
	} else {
		fmt.Fprintf(&c, "<form method=\"post\" action=\"/admin/users/%s/suspend\">\n<button class=\"btn btn--danger\" type=\"submit\">停用</button>\n</form>\n", userPath)
	}
	c.WriteString("</div>\n</li>\n")
	return c.String()
}

func adminIdentities(row store.AdminUserRow) string {
	if len(row.Identities) == 0 {
		return "（无绑定）"
	}
	var b strings.Builder
	b.WriteString("<ul class=\"idents\">")
	for _, e := range row.Identities {
		b.WriteString("<li><code>" + escapeHTML(e.Provider) + ":" + escapeHTML(e.Subject) + "</code></li>")
	}
	return b.String() + "</ul>"
}

func adminTrialText(row store.AdminUserRow, ent publicEntitlement) string {
	switch {
	case row.TrialConsumedAt == nil:
		return "未使用"
	case ent.TrialEndsAt != nil:
		return "试用中，至 " + escapeHTML(formatStamp(*ent.TrialEndsAt))
	default:
		return "已用完（" + escapeHTML(formatStamp(*row.TrialConsumedAt)) + "）"
	}
}

func deniedPage(reason string) string {
	return adminDocument("需要授权", "page page--narrow",
		"<header class=\"page-head\">\n<h1>需要授权才能访问管理页</h1>\n</header>\n<p class=\"callout callout--danger\">"+escapeHTML(reason)+"</p>\n"+
			"<section class=\"card\">\n<h2>这一页认三种凭据</h2>\n<dl class=\"facts\">\n<dt>请求头</dt><dd><code>x-admin-token</code></dd>\n<dt>查询参数</dt><dd><code>?token=</code></dd>\n<dt>Cookie</dt><dd><code>"+adminCookieName+"</code></dd>\n</dl>\n"+
			"<p class=\"note\">带 <code>?token=</code> 打开一次之后，服务把这枚令牌种成 <code>Path=/admin</code> 的 <code>HttpOnly</code> cookie：之后搜索、改档、停用与 303 回列表都靠它，关掉浏览器即失效。</p>\n</section>\n"+
			"<section class=\"card\">\n<h2>补上令牌</h2>\n<form class=\"search\" method=\"get\" action=\"/admin\">\n<label class=\"search-label\" for=\"admin-token\">ADMIN_TOKEN</label>\n<div class=\"search-row\">\n"+
			"<input class=\"field\" id=\"admin-token\" name=\"token\" type=\"password\" autocomplete=\"off\" spellcheck=\"false\" placeholder=\"粘贴服务端配置的令牌\">\n<button class=\"btn\" type=\"submit\">进入</button>\n</div>\n</form>\n"+
			"<p class=\"note\">脚本里用请求头：<code>curl -H \"x-admin-token: $ADMIN_TOKEN\" https://你的域名/admin</code>。服务端没有配置 <code>ADMIN_TOKEN</code> 时，这一页恒回 403。</p>\n</section>\n")
}

func entitlementForRow(row store.AdminUserRow) publicEntitlement {
	if row.Tier == nil {
		return publicEntitlementFrom(store.Entitlement{}, false)
	}
	src, upd := "none", int64(0)
	if row.Source != nil {
		src = *row.Source
	}
	if row.UpdatedAt != nil {
		upd = *row.UpdatedAt
	}
	return publicEntitlementFrom(store.Entitlement{
		UserID: row.ID, Tier: *row.Tier, Source: src, ExpiresAt: row.ExpiresAt, TrialConsumedAt: row.TrialConsumedAt, UpdatedAt: upd,
	}, true)
}

func formatStamp(s int64) string { return time.Unix(s, 0).UTC().Format("2006-01-02 15:04:05") + "Z" }

func writeHTML(w http.ResponseWriter, status int, body string) {
	h := w.Header()
	h.Set("content-type", "text/html; charset=utf-8")
	h.Set("cache-control", "no-store")
	h.Set("x-content-type-options", "nosniff")
	h.Set("referrer-policy", "same-origin")
	w.WriteHeader(status)
	_, _ = io.WriteString(w, body)
}

var htmlEscaper = strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", "\"", "&quot;", "'", "&#39;")

func escapeHTML(v string) string { return htmlEscaper.Replace(v) }
