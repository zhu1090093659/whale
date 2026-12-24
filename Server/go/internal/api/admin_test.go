package api

import (
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"strconv"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
)

const testAdminToken = "admin-token-for-tests"

func adminPost(t *testing.T, h *harness, path, body string) *http.Response {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, h.server.URL+path, strings.NewReader(body))
	if err != nil {
		t.Fatalf("new admin post: %v", err)
	}
	req.Header.Set("x-admin-token", testAdminToken)
	req.Header.Set("content-type", "application/x-www-form-urlencoded")
	client := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("admin post: %v", err)
	}
	t.Cleanup(func() { _ = resp.Body.Close() })
	return resp
}

func (r callResult) expectPage(t *testing.T, wantStatus int, needle string) {
	t.Helper()
	if r.status != wantStatus || !strings.Contains(string(r.raw), needle) {
		t.Fatalf("status=%d (want %d) missing %q in %s", r.status, wantStatus, needle, string(r.raw))
	}
}

func TestAdminRequiresToken(t *testing.T) {
	t.Parallel()
	newHarness(t, nil).call(http.MethodGet, "/admin", callOptions{}).expectPage(t, http.StatusForbidden, "需要授权")
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	h.call(http.MethodGet, "/admin", callOptions{headers: map[string]string{"x-admin-token": "wrong"}}).expectPage(t, http.StatusForbidden, "需要授权")
	missing := h.call(http.MethodGet, "/admin", callOptions{})
	missing.expectPage(t, http.StatusForbidden, "需要授权")
	if strings.Contains(string(missing.raw), "Whale 账号管理") {
		t.Fatal("403 leaked admin body")
	}
}

func TestAdminListsAndSearchesUsers(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	h.signInApple("admin-alpha", map[string]any{"email": "alpha@example.test"})
	h.signInApple("admin-beta", map[string]any{"email": "beta@example.test"})
	hdr := map[string]string{"x-admin-token": testAdminToken}

	listed := h.call(http.MethodGet, "/admin", callOptions{headers: hdr})
	listed.expectPage(t, http.StatusOK, "Whale 账号管理")
	for _, s := range []string{"alpha@example.test", "beta@example.test", "档位", "来源", "none", "到期"} {
		if !strings.Contains(string(listed.raw), s) {
			t.Fatalf("missing %s", s)
		}
	}
	h.call(http.MethodGet, "/admin?token="+testAdminToken, callOptions{}).expectPage(t, http.StatusOK, "alpha@example.test")
	hit := string(h.call(http.MethodGet, "/admin?q=alpha", callOptions{headers: hdr}).raw)
	if !strings.Contains(hit, "alpha@example.test") || strings.Contains(hit, "beta@example.test") {
		t.Fatal("search filter mismatch")
	}
	h.call(http.MethodGet, "/admin?q=nobody@example.test", callOptions{headers: hdr}).expectPage(t, http.StatusOK, "没有匹配的用户")
}

func TestAdminSetTier(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	_, user := h.signedInUser("admin-tier")
	uid := user["id"].(string)
	hdr := map[string]string{"x-admin-token": testAdminToken, "content-type": "application/x-www-form-urlencoded"}

	changed := adminPost(t, h, "/admin/users/"+uid+"/tier", "tier=pro")
	loc := changed.Header.Get("location")
	if changed.StatusCode != http.StatusSeeOther || !strings.HasPrefix(loc, "/admin?notice=") {
		t.Fatalf("expected 303 to /admin?notice=, got %d %q", changed.StatusCode, loc)
	}
	notice, err := url.QueryUnescape(strings.SplitN(loc, "notice=", 2)[1])
	if err != nil || !strings.Contains(notice, uid) {
		t.Fatalf("bad notice %q: %v", notice, err)
	}
	h.wantRows(1, "SELECT count(*) FROM entitlements WHERE user_id = ? AND tier = 'pro' AND source = 'admin'", uid)
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'admin.set_tier' AND subject = ?", uid)
	h.expectError(h.call(http.MethodPost, "/admin/users/"+uid+"/tier", callOptions{headers: hdr, raw: stringPointer("tier=gold")}), http.StatusBadRequest, "invalid_tier", "bad tier")
	h.expectError(h.call(http.MethodPost, "/admin/users/"+uid+"/nope", callOptions{headers: hdr, raw: stringPointer("")}), http.StatusNotFound, "not_found", "unknown action")
	h.expectError(h.call(http.MethodGet, "/admin/users/"+uid+"/tier", callOptions{headers: hdr}), http.StatusMethodNotAllowed, "method_not_allowed", "GET")
}

func TestAdminTokenFromURLBecomesASessionCookie(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	_, user := h.signedInUser("admin-cookie")
	uid := user["id"].(string)

	newClient := func() (*http.Client, *cookiejar.Jar) {
		jar, _ := cookiejar.New(nil)
		return &http.Client{Jar: jar, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}, jar
	}
	client, jar := newClient()
	opened, err := client.Get(h.server.URL + "/admin?token=" + testAdminToken)
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	_ = opened.Body.Close()
	if opened.StatusCode != http.StatusOK || len(jar.Cookies(opened.Request.URL)) != 1 || jar.Cookies(opened.Request.URL)[0].Name != adminCookieName {
		t.Fatalf("cookie not set: status=%d cookies=%v", opened.StatusCode, jar.Cookies(opened.Request.URL))
	}
	if issued := opened.Cookies(); len(issued) != 1 || !issued[0].HttpOnly {
		t.Fatal("cookie must be HttpOnly")
	}
	listing, err := client.Get(h.server.URL + "/admin")
	if err != nil || listing.StatusCode != http.StatusOK {
		t.Fatalf("cookie GET failed: %v", err)
	}
	_ = listing.Body.Close()

	postForm := func(c *http.Client, body string) int {
		req, _ := http.NewRequest(http.MethodPost, h.server.URL+"/admin/users/"+uid+"/tier", strings.NewReader(body))
		req.Header.Set("content-type", "application/x-www-form-urlencoded")
		resp, err := c.Do(req)
		if err != nil {
			t.Fatalf("post: %v", err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	if st := postForm(client, "tier=pro"); st != http.StatusSeeOther {
		t.Fatalf("cookie POST want 303, got %d", st)
	}
	h.wantRows(1, "SELECT count(*) FROM entitlements WHERE user_id = ? AND tier = 'pro' AND source = 'admin'", uid)
	bare, _ := newClient()
	if st := postForm(bare, "tier=free"); st != http.StatusForbidden {
		t.Fatalf("bare POST want 403, got %d", st)
	}
}

func TestAdminPagesBeyondTheFirstHundred(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	hdr := map[string]string{"x-admin-token": testAdminToken}
	for i := 0; i < 105; i++ {
		id := "user-" + strconv.Itoa(100+i)
		h.execSQL("INSERT INTO users (id, app_account_token, email, email_is_private, display_name, created_at, last_seen_at, suspended, deleted_at) VALUES (?, ?, ?, 0, ?, ?, ?, 0, NULL)",
			id, "tok-"+id, id+"@example.test", id, 1_700_000_000+i, 1_700_000_000+i)
	}
	first := string(h.call(http.MethodGet, "/admin", callOptions{headers: hdr}).raw)
	if strings.Count(first, `<li class="card">`) != adminRowsLimit || !strings.Contains(first, "共 105 个账号") || !strings.Contains(first, `rel="next"`) {
		t.Fatal("page 1 mismatch")
	}
	second := string(h.call(http.MethodGet, "/admin?page=2", callOptions{headers: hdr}).raw)
	if strings.Count(second, `<li class="card">`) != 5 || strings.Contains(second, `rel="next"`) {
		t.Fatal("page 2 mismatch")
	}
	beyond := string(h.call(http.MethodGet, "/admin?page=99", callOptions{headers: hdr}).raw)
	if strings.Count(beyond, `<li class="card">`) != 5 {
		t.Fatal("clamped page mismatch")
	}
}

func TestAdminSuspendAndResume(t *testing.T) {
	t.Parallel()
	h := newHarness(t, func(cfg *config.Config) { cfg.AdminToken = testAdminToken })
	tok, user := h.signedInUser("admin-suspend")
	uid := user["id"].(string)

	if adminPost(t, h, "/admin/users/"+uid+"/suspend", "").StatusCode != http.StatusSeeOther {
		t.Fatal("suspend want 303")
	}
	h.wantRows(1, "SELECT count(*) FROM users WHERE id = ? AND suspended = 1", uid)
	h.expectError(h.call(http.MethodGet, "/v1/me", callOptions{token: tok}), http.StatusUnauthorized, "unauthorized", "revoked session")
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'admin.suspend' AND subject = ?", uid)

	if adminPost(t, h, "/admin/users/"+uid+"/resume", "").StatusCode != http.StatusSeeOther {
		t.Fatal("resume want 303")
	}
	h.wantRows(1, "SELECT count(*) FROM users WHERE id = ? AND suspended = 0", uid)
	h.wantRows(1, "SELECT count(*) FROM audit_log WHERE action = 'admin.resume' AND subject = ?", uid)
	h.expectStatus(h.signInApple("admin-suspend", nil), http.StatusOK, "re-login after resume")
}
