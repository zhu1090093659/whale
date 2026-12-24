package relay

import (
	"strings"
	"testing"
)

func envOf(env map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) { v, ok := env[k]; return v, ok }
}

func TestLoadGrantGateDefaults(t *testing.T) {
	cfg, err := Load(envOf(map[string]string{"DATABASE_PATH": "/tmp/relay.db"}))
	if err != nil || cfg.InternalSecret != "" || cfg.GrantURL != DefaultGrantURL {
		t.Fatalf("bad defaults: %+v %v", cfg, err)
	}
}

func TestLoadGrantGateConfigured(t *testing.T) {
	cfg, err := Load(envOf(map[string]string{
		"DATABASE_PATH": "/tmp/relay.db", "RELAY_INTERNAL_SECRET": " shared-secret ", "RELAY_GRANT_URL": "http://[::1]:18787/internal/relay/grant",
	}))
	if err != nil || cfg.InternalSecret != "shared-secret" || cfg.GrantURL != "http://[::1]:18787/internal/relay/grant" {
		t.Fatalf("bad configured: %+v %v", cfg, err)
	}
}

func TestLoadGrantURLRejections(t *testing.T) {
	for _, tc := range []struct{ val, want string }{
		{"http://relay.chatwithai.icu/internal/relay/grant", "loopback"},
		{"https://43.153.135.11/internal/relay/grant", "loopback"},
		{"ftp://127.0.0.1:18787/internal/relay/grant", "absolute http:// or https://"},
		{"127.0.0.1:18787/internal/relay/grant", "absolute http:// or https://"},
	} {
		if _, err := Load(envOf(map[string]string{"DATABASE_PATH": "/tmp/relay.db", "RELAY_GRANT_URL": tc.val})); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Fatalf("%q: err=%v want %q", tc.val, err, tc.want)
		}
	}
}
