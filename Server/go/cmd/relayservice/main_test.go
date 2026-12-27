package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"dsh/accountservice/internal/obs"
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

func TestLoadConnectivityOptionsRendezvousSnapshot(t *testing.T) {
	defOpts, err := loadConnectivityOptions(lookupFrom(map[string]string{}))
	if err != nil || defOpts.rendezvousSnapshotPath != "" {
		t.Fatalf("default must keep in-memory rendezvous (empty path), got %+v err=%v", defOpts, err)
	}
	absPath := filepath.Join(t.TempDir(), "rendezvous.json")
	withPath, err := loadConnectivityOptions(lookupFrom(map[string]string{"RELAY_RENDEZVOUS_SNAPSHOT_PATH": "  " + absPath + "  "}))
	if err != nil || withPath.rendezvousSnapshotPath != absPath {
		t.Fatalf("explicit absolute snapshot path not applied: %+v err=%v", withPath, err)
	}
	if _, err := loadConnectivityOptions(lookupFrom(map[string]string{"RELAY_RENDEZVOUS_SNAPSHOT_PATH": "relative/rendezvous.json"})); err == nil || !strings.Contains(err.Error(), "RELAY_RENDEZVOUS_SNAPSHOT_PATH") {
		t.Fatalf("relative snapshot path must fail config validation, err=%v", err)
	}
}

func TestServeFailsClosedWhenRendezvousSnapshotUnavailable(t *testing.T) {
	cfg, err := relay.Load(lookupFrom(map[string]string{"DATABASE_PATH": filepath.Join(t.TempDir(), "leases.db")}))
	if err != nil {
		t.Fatalf("load relay config: %v", err)
	}
	log := obs.New(io.Discard, io.Discard)
	if code := serve(cfg, log, connectivityOptions{rendezvousSnapshotPath: "relative-snap.json", observedHTTPMode: relay.ObservationHTTPDirect}); code != 1 {
		t.Fatalf("serve with relative snapshot path must exit 1, code=%d", code)
	}
	if _, err := os.Stat("relative-snap.json"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("serve must not create snapshot for rejected relative path: %v", err)
	}

	snapPath := filepath.Join(t.TempDir(), "snap.json")
	lockPath := snapPath + ".lock"
	if err := os.WriteFile(lockPath, []byte("pid=999999\n"), 0o600); err != nil {
		t.Fatalf("create conflicting lock file: %v", err)
	}
	defer func() { _ = os.Remove(lockPath) }()
	if code := serve(cfg, log, connectivityOptions{rendezvousSnapshotPath: snapPath, observedHTTPMode: relay.ObservationHTTPDirect}); code != 1 {
		t.Fatalf("serve with conflicting snapshot lock must exit 1, code=%d", code)
	}
}
