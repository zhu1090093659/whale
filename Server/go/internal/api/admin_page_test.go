package api

import (
	"net/http"
	"net/url"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

func adminString(v string) *string { return &v }
func adminInt64(v int64) *int64    { return &v }

func adminSampleRow() store.AdminUserRow {
	return store.AdminUserRow{
		User: store.User{
			ID: "3cca70fa-1111-2222-3333-444455556666", AppAccountToken: "000123-aaaa-bbbb-cccc-000000000001",
			Email: adminString("sam@example.test"), EmailIsPrivate: 1, CreatedAt: 1_700_000_000, LastSeenAt: 1_700_003_600,
		},
		Tier: adminString("pro"), Source: adminString("admin"),
		ExpiresAt: adminInt64(1_800_000_000), TrialConsumedAt: adminInt64(1_690_000_000),
		Identities: []store.Identity{{Provider: "apple", Subject: "000123.abcdef.0001"}},
	}
}

var adminKnownTags = map[string]bool{
	"!doctype": true, "html": true, "/html": true, "head": true, "/head": true, "meta": true,
	"title": true, "/title": true, "style": true, "/style": true, "body": true, "/body": true,
	"main": true, "/main": true, "header": true, "/header": true, "h1": true, "/h1": true,
	"h2": true, "/h2": true, "h3": true, "/h3": true, "p": true, "/p": true, "ul": true, "/ul": true,
	"li": true, "/li": true, "dl": true, "/dl": true, "dt": true, "/dt": true, "dd": true, "/dd": true,
	"div": true, "/div": true, "section": true, "/section": true, "form": true, "/form": true,
	"label": true, "/label": true, "input": true, "select": true, "/select": true, "option": true, "/option": true,
	"button": true, "/button": true, "a": true, "/a": true, "code": true, "/code": true, "span": true, "/span": true,
}

func assertAdminOnlyKnownTags(t *testing.T, page string) {
	t.Helper()
	for i := 0; i < len(page); i++ {
		if page[i] != '<' {
			continue
		}
		end := i + 1
		for end < len(page) {
			c := page[end]
			if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '!' || c == '/') {
				break
			}
			end++
		}
		if name := strings.ToLower(page[i+1 : end]); !adminKnownTags[name] {
			t.Fatalf("unknown tag %q at %d", name, i)
		}
	}
}

func TestAdminPageEscapesEveryField(t *testing.T) {
	row := adminSampleRow()
	row.ID = "</dd><script>alert('id')</script>"
	row.Email = adminString("\"><img src=x onerror=alert('mail')>")
	row.AppAccountToken = "''><svg onload=alert('token')>"
	row.Identities = []store.Identity{{Provider: "<b>apple</b>", Subject: "\"><i>subject</i>"}}
	row.Source = adminString("<em>admin</em>")

	page := adminPage(adminIdentity{Email: "<script>alert('actor')</script>", Via: "token"}, adminList{
		Rows: []store.AdminUserRow{row}, Query: "\"><script>alert('query')</script>", Notice: "<img src=x onerror=alert('notice')>", Page: 1, Total: 1,
	})
	for _, bad := range []string{"<script", "<img src=x", "<svg", "<em>", "<b>", "<i>", "</dd><script"} {
		if strings.Contains(page, bad) {
			t.Fatalf("unescaped %q", bad)
		}
	}
	for _, want := range []string{"&lt;script&gt;", "&lt;img src=x", "&lt;svg onload", "&lt;em&gt;", "&lt;b&gt;apple&lt;/b&gt;"} {
		if !strings.Contains(page, want) {
			t.Fatalf("missing escaped %q", want)
		}
	}
	assertAdminOnlyKnownTags(t, page)
}

func TestAdminPageEmptyStates(t *testing.T) {
	id := adminIdentity{Email: "admin-token", Via: "token"}
	blank := adminPage(id, adminList{Page: 1})
	if !strings.Contains(blank, "还没有账号") || strings.Contains(blank, "没有匹配的用户") || strings.Contains(blank, "`user-list`") {
		t.Fatal("bad blank empty state")
	}
	miss := adminPage(id, adminList{Query: "<b>nobody@example.test</b>", Page: 1})
	for _, want := range []string{"没有匹配的用户", "&lt;b&gt;nobody@example.test&lt;/b&gt;", `href="/admin"`, "共 0 个账号"} {
		if !strings.Contains(miss, want) {
			t.Fatalf("missing %q in empty search state", want)
		}
	}
}

func TestAdminNoticeSurvivesTheRedirect(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	_, user := h.signedInUser("admin-notice")
	uid := user["id"].(string)
	hdr := map[string]string{"x-admin-token": testAdminToken}

	changed := adminPost(t, h, "/admin/users/"+uid+"/tier", "tier=plus")
	if changed.StatusCode != http.StatusSeeOther {
		t.Fatalf("want 303, got %d", changed.StatusCode)
	}
	landed := h.call(http.MethodGet, changed.Header.Get("location"), callOptions{headers: hdr})
	h.expectStatus(landed, http.StatusOK, "redirect target")
	if !strings.Contains(string(landed.raw), `role="status"`) || !strings.Contains(string(landed.raw), "已把 "+uid+" 的档位改为 plus") {
		t.Fatal("missing notice after redirect")
	}
	inj := h.call(http.MethodGet, "/admin?notice="+url.QueryEscape("<script>alert('notice')</script>"), callOptions{headers: hdr})
	h.expectStatus(inj, http.StatusOK, "injected notice")
	if strings.Contains(string(inj.raw), "<script") || !strings.Contains(string(inj.raw), "&lt;script&gt;") {
		t.Fatal("notice not escaped")
	}
}

func TestAdminDeniedPageExplainsTheMissingCredential(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	denied := h.call(http.MethodGet, "/admin", callOptions{})
	h.expectStatus(denied, http.StatusForbidden, "denied")
	page := string(denied.raw)
	for _, s := range []string{"需要授权才能访问管理页", "ADMIN_TOKEN", "x-admin-token", "?token=", adminCookieName, "补上令牌", `name="token"`, `action="/admin"`} {
		if !strings.Contains(page, s) {
			t.Fatalf("403 missing %q", s)
		}
	}
	listing := string(h.call(http.MethodGet, "/admin", callOptions{headers: map[string]string{"x-admin-token": testAdminToken}}).raw)
	for _, shared := range []string{"--surface:", "--edge:", "color-scheme: light dark", "prefers-color-scheme: dark"} {
		if !strings.Contains(page, shared) || !strings.Contains(listing, shared) {
			t.Fatalf("shared style missing %q", shared)
		}
	}
	if strings.Contains(deniedPage("<b onmouseover=alert(1)>"), "<b onmouseover") {
		t.Fatal("denied reason not escaped")
	}
}

func TestAdminPageShowsEveryFieldAndKeepsForms(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	hdr := map[string]string{"x-admin-token": testAdminToken}
	_, user := h.signedInUser("admin-fields")
	uid := user["id"].(string)

	page := string(h.call(http.MethodGet, "/admin", callOptions{headers: hdr}).raw)
	for _, s := range []string{uid, "admin-fields@example.test", "apple:", "档位", "来源", "到期", "试用", "建号", "最近活跃", "用户 id", "身份", "app token", "正常", "共 1 个账号",
		`action="/admin/users/` + uid + `/tier"`, `action="/admin/users/` + uid + `/suspend"`, `name="tier"`, "<option selected>free</option>"} {
		if !strings.Contains(page, s) {
			t.Fatalf("page missing %q", s)
		}
	}
	if strings.Count(page, "<option") != 3 {
		t.Fatalf("want 3 options, got %d", strings.Count(page, "<option"))
	}
	if adminPost(t, h, "/admin/users/"+uid+"/suspend", "").StatusCode != http.StatusSeeOther {
		t.Fatal("suspend want 303")
	}
	after := string(h.call(http.MethodGet, "/admin", callOptions{headers: hdr}).raw)
	if !strings.Contains(after, "已停用") || !strings.Contains(after, `action="/admin/users/`+uid+`/resume"`) {
		t.Fatal("suspended card mismatch")
	}
}

func TestAdminPagerAppearsOnlyPastOnePage(t *testing.T) {
	id := adminIdentity{Email: "admin-token", Via: "token"}
	rows := []store.AdminUserRow{adminSampleRow(), adminSampleRow()}
	if strings.Contains(adminPage(id, adminList{Rows: rows, Page: 1, Total: len(rows)}), `class="pager"`) {
		t.Fatal("unexpected pager on single page")
	}
	second := adminPage(id, adminList{Rows: rows, Query: "sam", Page: 2, Total: 250})
	for _, s := range []string{`class="pager"`, "第 2 / 3 页", `rel="prev"`, `rel="next"`, `href="/admin?q=sam"`, `href="/admin?page=3&amp;q=sam"`} {
		if !strings.Contains(second, s) {
			t.Fatalf("page 2 missing %q", s)
		}
	}
	if strings.Contains(adminPage(id, adminList{Rows: rows, Page: 3, Total: 250}), `rel="next"`) {
		t.Fatal("last page must not have next")
	}
}

func TestAdminPageIsSelfContainedAndSmall(t *testing.T) {
	rows := []store.AdminUserRow{adminSampleRow(), adminSampleRow(), adminSampleRow()}
	page := adminPage(adminIdentity{Email: "admin-token", Via: "token"}, adminList{Rows: rows, Page: 1, Total: len(rows)})
	for _, bad := range []string{"<script", "<link", "src=", "@import", "@font-face", "url("} {
		if strings.Contains(page, bad) {
			t.Fatalf("external resource/script %q found", bad)
		}
	}
	for _, guard := range []string{
		`name="viewport" content="width=device-width, initial-scale=1"`,
		`<meta name="color-scheme" content="light dark">`,
		"overflow-x: clip", "minmax(min(100%", "overflow-wrap: anywhere", "min-width: 0",
	} {
		if !strings.Contains(page, guard) {
			t.Fatalf("missing guard %q", guard)
		}
	}
	if len(adminStyle) >= 16*1024 || len(page) >= 60*1024 {
		t.Fatalf("page too large: css=%d page=%d", len(adminStyle), len(page))
	}
}

func BenchmarkEscapeHTML(b *testing.B) {
	sample := `<a href="https://example.test/a&b">sam's & "friends"</a>`
	b.ReportAllocs()
	for i := 0; i < b.N; i++ {
		_ = escapeHTML(sample)
	}
}

func TestEscapeHTMLOutputIsUnchanged(t *testing.T) {
	if got, want := escapeHTML(`<a href="a&b">'c'</a>`), "&lt;a href=&quot;a&amp;b&quot;&gt;&#39;c&#39;&lt;/a&gt;"; got != want {
		t.Fatalf("got %q want %q", got, want)
	}
}
