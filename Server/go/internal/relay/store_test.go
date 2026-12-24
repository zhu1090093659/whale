package relay

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
)

func TestClaimGuardRefusesAnotherSecret(t *testing.T) {
	leases, err := OpenLeases(filepath.Join(t.TempDir(), "relay.db"))
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer func() { _ = leases.Close() }()
	ctx := context.Background()
	if owned, err := leases.Claim(ctx, testID, sha256Hex(testSecret), testID+testSuffix, 1000, nil, LeaseQuota{}); err != nil || !owned {
		t.Fatalf("first claim: owned=%v err=%v", owned, err)
	}
	if owned, err := leases.Claim(ctx, testID, sha256Hex(otherSecret), testID+testSuffix, 2000, nil, LeaseQuota{}); err != nil || owned {
		t.Fatalf("hijack claim: owned=%v err=%v", owned, err)
	}
	lease, found, err := leases.Lookup(ctx, testID)
	if err != nil || !found || lease.SecretSHA256 != sha256Hex(testSecret) || lease.ClaimedAt != 1000 {
		t.Fatalf("row mutated: %+v %v", lease, err)
	}
}

func TestOpenLeasesAddsQuotaColumnsToExistingDatabase(t *testing.T) {
	path := filepath.Join(t.TempDir(), "relay.db")
	legacy, err := sql.Open("sqlite", "file:"+path+"?_pragma=busy_timeout(5000)")
	if err != nil {
		t.Fatalf("open legacy: %v", err)
	}
	_, _ = legacy.Exec(`CREATE TABLE relay_leases (id TEXT PRIMARY KEY, secret_sha256 TEXT NOT NULL, hostname TEXT NOT NULL, mode TEXT NOT NULL DEFAULT 'bridge', created_at INTEGER NOT NULL, claimed_at INTEGER NOT NULL, released_at INTEGER, plugin_version TEXT)`)
	_, _ = legacy.Exec("INSERT INTO relay_leases (id, secret_sha256, hostname, mode, created_at, claimed_at) VALUES (?, ?, ?, 'bridge', 900, 1000)", testID, sha256Hex(testSecret), testID+testSuffix)
	_ = legacy.Close()

	leases, err := OpenLeases(path)
	if err != nil {
		t.Fatalf("reopen: %v", err)
	}
	defer func() { _ = leases.Close() }()
	ctx := context.Background()
	up, found, err := leases.Lookup(ctx, testID)
	if err != nil || !found || up.StreamLimit != 0 || up.DailyBytes != 0 || up.ClaimedAt != 1000 || up.SecretSHA256 != sha256Hex(testSecret) {
		t.Fatalf("bad upgraded row: %+v %v", up, err)
	}
	if owned, err := leases.Claim(ctx, testID, sha256Hex(testSecret), testID+testSuffix, 2000, nil, LeaseQuota{StreamLimit: plusStreamLimit, DailyBytes: plusDailyBytes}); err != nil || !owned {
		t.Fatalf("refresh: owned=%v err=%v", owned, err)
	}
	ref, _, _ := leases.Lookup(ctx, testID)
	if ref.StreamLimit != plusStreamLimit || ref.DailyBytes != plusDailyBytes || ref.ClaimedAt != 2000 {
		t.Fatalf("bad refreshed row: %+v", ref)
	}
}
