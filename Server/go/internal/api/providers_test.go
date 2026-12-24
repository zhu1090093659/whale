package api

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
	"dsh/accountservice/internal/obs"
)

func TestAuthProvidersBothConfigured(t *testing.T) {
	h := newHarness(t, nil)
	res := h.call(http.MethodGet, "/v1/auth/providers", callOptions{})
	h.expectStatus(res, http.StatusOK, "providers")
	if res.body["apple"] != true || res.body["github"] != true || strings.Join(keysOf(res.body), ",") != "apple,github" || strings.Contains(string(res.raw), h.cfg.Github.ClientSecret) {
		t.Fatalf("bad providers: %s", string(res.raw))
	}
	h.expectError(h.call(http.MethodPost, "/v1/auth/providers", callOptions{}), http.StatusMethodNotAllowed, "method_not_allowed", "POST")
}

func TestAuthProvidersAppleOnly(t *testing.T) {
	h := newHarness(t, func(cfg *config.Config) { cfg.Github = nil })
	res := h.call(http.MethodGet, "/v1/auth/providers", callOptions{})
	h.expectStatus(res, http.StatusOK, "apple only")
	if res.body["apple"] != true || res.body["github"] != false {
		t.Fatalf("bad providers: %s", string(res.raw))
	}
	h.expectError(h.call(http.MethodPost, "/v1/auth/github", callOptions{json: map[string]any{}}), http.StatusServiceUnavailable, "not_configured", "github 503")
}

func TestAuthProvidersGithubCredentialsIncomplete(t *testing.T) {
	for _, half := range []struct {
		name, k, v string
	}{{"only id", "GITHUB_CLIENT_ID", "id"}, {"only secret", "GITHUB_CLIENT_SECRET", "sec"}} {
		t.Run(half.name, func(t *testing.T) {
			env := map[string]string{"DATABASE_PATH": filepath.Join(t.TempDir(), "account.db"), "APPLE_BUNDLE_ID": testBundleID, half.k: half.v}
			cfg, err := config.Load(func(k string) (string, bool) { v, ok := env[k]; return v, ok })
			if err != nil || cfg.Github != nil {
				t.Fatalf("cfg=%v err=%v", cfg, err)
			}
			rec := httptest.NewRecorder()
			New(cfg, nil, obs.New(io.Discard, io.Discard)).ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/v1/auth/providers", nil))
			var body map[string]any
			_ = json.Unmarshal(rec.Body.Bytes(), &body)
			if rec.Code != http.StatusOK || body["apple"] != true || body["github"] != false {
				t.Fatalf("bad response: %d %v", rec.Code, body)
			}
		})
	}
}
