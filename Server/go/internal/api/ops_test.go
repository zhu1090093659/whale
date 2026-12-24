package api

import (
	"context"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/store"
)

func TestHealthzDoesNotTouchTheDatabase(t *testing.T) {
	rev := "test-rev-1"
	h := newHarness(t, func(cfg *config.Config) { cfg.BuildRev = &rev })
	open := h.call(http.MethodGet, "/healthz", callOptions{})
	h.expectStatus(open, http.StatusOK, "healthz")
	if open.body["ok"] != true || open.body["rev"] != rev {
		t.Fatalf("bad healthz: %v", open.body)
	}
	_ = h.store.Close()
	h.expectStatus(h.call(http.MethodGet, "/healthz", callOptions{}), http.StatusOK, "closed healthz")

	bare := newHarness(t, nil)
	nullRev := bare.call(http.MethodGet, "/healthz", callOptions{})
	bare.expectStatus(nullRev, http.StatusOK, "null rev")
	if nullRev.body["rev"] != nil {
		t.Fatalf("expected nil rev: %v", nullRev.body["rev"])
	}
}

func TestReadyzChecksTheDatabase(t *testing.T) {
	h := newHarness(t, nil)
	r := h.call(http.MethodGet, "/readyz", callOptions{})
	h.expectStatus(r, http.StatusOK, "readyz")
	if r.body["ok"] != true || r.body["db"] != true {
		t.Fatalf("bad readyz: %v", r.body)
	}
	_ = h.store.Close()
	nr := h.call(http.MethodGet, "/readyz", callOptions{})
	h.expectStatus(nr, http.StatusServiceUnavailable, "closed readyz")
	if nr.body["ok"] != false || nr.body["db"] != false {
		t.Fatalf("bad unready: %v", nr.body)
	}
}

func TestMethodNotAllowedOnPublicRoutes(t *testing.T) {
	h := newHarness(t, nil)
	for _, c := range []struct{ p, m string }{
		{"/healthz", http.MethodPost}, {"/readyz", http.MethodPut}, {jwksPath, http.MethodDelete},
		{"/v1/auth/apple", http.MethodGet}, {"/v1/auth/github", http.MethodGet},
	} {
		h.expectError(h.call(c.m, c.p, callOptions{}), http.StatusMethodNotAllowed, "method_not_allowed", c.m+" "+c.p)
	}
}

func TestMigrationsApplyEveryFileOnce(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.DatabasePath = filepath.Join(t.TempDir(), "account.db") })
	entries, err := os.ReadDir(testMigrationsDir)
	if err != nil {
		t.Fatalf("readdir: %v", err)
	}
	var expected []string
	for _, e := range entries {
		if !e.IsDir() && strings.HasSuffix(e.Name(), ".sql") {
			expected = append(expected, e.Name())
		}
	}
	sort.Strings(expected)
	if strings.Join(h.applied, ",") != strings.Join(expected, ",") {
		t.Fatalf("applied=%v want=%v", h.applied, expected)
	}
	tables := map[string]bool{}
	rows, _ := h.store.DB().Query("SELECT name FROM sqlite_master WHERE type = 'table'")
	for rows.Next() {
		var name string
		_ = rows.Scan(&name)
		tables[name] = true
	}
	rows.Close()
	for _, name := range []string{"users", "identities", "sessions", "entitlements", "pairing_vaults", "subscriptions", "appstore_events", "audit_log", "rate_limits", "push_devices", "push_marks", "schema_migrations"} {
		if !tables[name] {
			t.Fatalf("missing table %s", name)
		}
	}
	if again, err := store.Migrate(context.Background(), h.store.DB(), testMigrationsDir); err != nil || len(again) != 0 {
		t.Fatalf("re-migrate: %v %v", again, err)
	}
	h.wantRows(len(expected), "SELECT count(*) FROM schema_migrations")
}

func TestNoEndpointAnswersNotImplemented(t *testing.T) {
	h := newHarness(t, nil)
	for _, c := range []struct {
		p, m string
		want int
	}{
		{"/admin", http.MethodGet, http.StatusForbidden},
		{"/admin/users/some-user/tier", http.MethodGet, http.StatusForbidden},
		{"/v1/billing/appstore/notification", http.MethodGet, http.StatusMethodNotAllowed},
		{"/v1/push/devices", http.MethodGet, http.StatusMethodNotAllowed},
		{"/v1/push/relay", http.MethodGet, http.StatusMethodNotAllowed},
		{"/v1/push/status", http.MethodGet, http.StatusServiceUnavailable},
		{"/v1/pairing/vault", http.MethodGet, http.StatusUnauthorized},
	} {
		res := h.call(c.m, c.p, callOptions{})
		if res.status == http.StatusNotImplemented {
			t.Fatalf("%s returned 501", c.p)
		}
		h.expectStatus(res, c.want, c.p)
	}
}

func TestMigrationsIgnoreHiddenFiles(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "0001_probe.sql"), []byte("CREATE TABLE probe (id TEXT PRIMARY KEY);"), 0o644)
	_ = os.WriteFile(filepath.Join(dir, "._0001_probe.sql"), []byte("this is not sql"), 0o644)
	st, err := store.Open(filepath.Join(t.TempDir(), "probe.db"))
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer func() { _ = st.Close() }()
	applied, err := store.Migrate(context.Background(), st.DB(), dir)
	if err != nil || strings.Join(applied, ",") != "0001_probe.sql" {
		t.Fatalf("applied=%v err=%v", applied, err)
	}
	if countRows(t, st, "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'probe'") != 1 {
		t.Fatal("probe table missing")
	}
}
