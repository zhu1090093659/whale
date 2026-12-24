package main

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"

	"dsh/accountservice/internal/relay"
)

func lookupFrom(env map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) { v, ok := env[k]; return v, ok }
}

func TestRunExitsNonZeroWhenDatabasePathMissing(t *testing.T) {
	var stdout, stderr bytes.Buffer
	if code := run(lookupFrom(map[string]string{}), &stdout, &stderr); code == 0 || stdout.Len() != 0 {
		t.Fatalf("code=%d stdout=%q", code, stdout.String())
	}
	lines := strings.Split(strings.TrimSpace(stderr.String()), "\n")
	var entry map[string]any
	if len(lines) != 1 || json.Unmarshal([]byte(lines[0]), &entry) != nil || entry["level"] != "error" || entry["message"] != "configuration invalid" || !strings.Contains(entry["detail"].(string), "DATABASE_PATH") {
		t.Fatalf("bad log: %q", stderr.String())
	}
}

func TestRunPrintsEveryProblemOnItsOwnLine(t *testing.T) {
	var stdout, stderr bytes.Buffer
	code := run(lookupFrom(map[string]string{
		"DATABASE_PATH": "/tmp/relayservice-unused.db", "PORT": "not-a-port",
		"RELAY_PUBLIC_SUFFIX": "relay.test", "RELAY_CONNECTOR_URL": "https://relay.test/__relay/connector",
	}), &stdout, &stderr)
	lines := strings.Split(strings.TrimSpace(stderr.String()), "\n")
	if code != 1 || len(lines) != 3 {
		t.Fatalf("code=%d lines=%d stderr=%s", code, len(lines), stderr.String())
	}
	joined := ""
	for _, line := range lines {
		var e map[string]any
		if err := json.Unmarshal([]byte(line), &e); err != nil {
			t.Fatalf("invalid json: %v %s", err, line)
		}
		joined += e["detail"].(string) + "\n"
	}
	for _, name := range []string{"PORT", "RELAY_PUBLIC_SUFFIX", "RELAY_CONNECTOR_URL"} {
		if !strings.Contains(joined, name) {
			t.Fatalf("missing %s in %s", name, joined)
		}
	}
}

func TestConfigDefaults(t *testing.T) {
	cfg, err := relay.Load(lookupFrom(map[string]string{"DATABASE_PATH": "/tmp/relay.db"}))
	if err != nil || cfg.Host != "127.0.0.1" || cfg.Port != 18789 || cfg.PublicSuffix != ".relay.chatwithai.icu" || cfg.ConnectorURL != "wss://relay.chatwithai.icu/__relay/connector" || cfg.BuildRev != nil {
		t.Fatalf("bad defaults: %+v %v", cfg, err)
	}
	withRev, err := relay.Load(lookupFrom(map[string]string{"DATABASE_PATH": "/tmp/relay.db", "BUILD_REV": "relay-rev-7"}))
	if err != nil || withRev.BuildRev == nil || *withRev.BuildRev != "relay-rev-7" {
		t.Fatalf("bad build_rev: %+v %v", withRev, err)
	}
}
