package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"strings"
	"testing"

	"dsh/accountservice/internal/config"
)

func lookupFrom(env map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) { v, ok := env[k]; return v, ok }
}

func TestRunExitsNonZeroWhenRequiredConfigMissing(t *testing.T) {
	var stdout, stderr bytes.Buffer
	if code := run(lookupFrom(map[string]string{}), &stdout, &stderr); code != 1 || stdout.Len() != 0 {
		t.Fatalf("code=%d stdout=%q", code, stdout.String())
	}
	lines := strings.Split(strings.TrimSpace(stderr.String()), "\n")
	var entry map[string]any
	if len(lines) != 1 || json.Unmarshal([]byte(lines[0]), &entry) != nil || entry["level"] != "error" || entry["message"] != "configuration invalid" {
		t.Fatalf("bad log: %q", stderr.String())
	}
	problems, _ := entry["problems"].([]any)
	joined := ""
	for _, p := range problems {
		joined += p.(string) + "\n"
	}
	if len(problems) != 2 || !strings.Contains(joined, "DATABASE_PATH") || !strings.Contains(joined, "APPLE_BUNDLE_ID") {
		t.Fatalf("bad problems: %v", problems)
	}
}

func TestRunExitsNonZeroOnInvalidPort(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(lookupFrom(map[string]string{"DATABASE_PATH": "/tmp/accountservice-unused.db", "APPLE_BUNDLE_ID": "test.whale.app", "PORT": "70000"}), &stdout, &stderr)
	if code != 1 || !strings.Contains(stderr.String(), "PORT") {
		t.Fatalf("code=%d stderr=%s", code, stderr.String())
	}
}

func TestConfigDefaults(t *testing.T) {
	cfg, err := config.Load(lookupFrom(map[string]string{"DATABASE_PATH": "/tmp/account.db", "APPLE_BUNDLE_ID": "test.whale.app"}))
	if err != nil || cfg.Port != 8787 || cfg.Host != "127.0.0.1" || cfg.Github != nil || cfg.AccountServiceOrigin != nil {
		t.Fatalf("bad defaults: %+v %v", cfg, err)
	}
	withGH, err := config.Load(lookupFrom(map[string]string{
		"DATABASE_PATH": "/tmp/account.db", "APPLE_BUNDLE_ID": "test.whale.app",
		"GITHUB_CLIENT_ID": "id", "GITHUB_CLIENT_SECRET": "secret", "ACCOUNT_SERVICE_ORIGIN": "",
	}))
	if err != nil || withGH.Github == nil || withGH.Github.ClientID != "id" || withGH.Github.ClientSecret != "secret" || withGH.AccountServiceOrigin == nil || *withGH.AccountServiceOrigin != "" {
		t.Fatalf("bad github/origin config: %+v %v", withGH, err)
	}
}

func TestWarningsNameAnUnreadableAPNsKey(t *testing.T) {
	broken := &config.Config{APNs: &config.APNs{KeyID: "KEY", TeamID: "TEAM", BundleID: "test.whale.app", PrivateKeyP8: "not a key at all"}}
	if joined := strings.Join(warnings(broken, "configured", ""), "\n"); !strings.Contains(joined, "APNS_PRIVATE_KEY_P8") {
		t.Fatalf("unreadable p8 not named: %q", joined)
	}
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	der, _ := x509.MarshalPKCS8PrivateKey(key)
	usable := &config.Config{APNs: &config.APNs{KeyID: "KEY", TeamID: "TEAM", BundleID: "test.whale.app", PrivateKeyP8: string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))}}
	if joined := strings.Join(warnings(usable, "configured", ""), "\n"); strings.Contains(joined, "APNS_PRIVATE_KEY_P8") {
		t.Fatalf("valid p8 flagged: %q", joined)
	}
}
