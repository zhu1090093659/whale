package relay

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"io"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/obs"
)

func TestSharedDSN(t *testing.T) {
	const env = "RELAY_RENDEZVOUS_POSTGRES_URL"
	load := func(values map[string]string) (*Config, error) {
		return Load(func(k string) (string, bool) { v, ok := values[k]; return v, ok })
	}
	valid := "postgresql://relay:sensitive@pg.example.org/relay?sslmode=verify-full"
	cfg, err := load(map[string]string{env: valid})
	if err != nil || cfg.DatabasePath != "" || cfg.RendezvousPostgresURL != valid {
		t.Fatal("unusable PG configuration")
	}
	for _, v := range []map[string]string{
		{env: valid, "DATABASE_PATH": "a.db"}, {env: valid, "RELAY_RENDEZVOUS_SNAPSHOT_PATH": "snapshot"},
		{env: "postgres://relay:sensitive@remote/db?sslmode=disable"}, {env: "postgres://relay:sensitive@127.0.0.1/db?sslmode=disable&host=remote"}, {env: "postgres://relay:sensitive@pg/db?sslmode=require"},
	} {
		if _, err := load(v); err == nil || strings.Contains(err.Error(), "sensitive") {
			t.Fatal("insecure or ambiguous DSN accepted or disclosed")
		}
	}
}

func pgReplica(t *testing.T, dsn string) *harness {
	t.Helper()
	leases, err := OpenPostgresLeases(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg := &Config{PublicSuffix: testSuffix, ConnectorURL: "wss://relay.test/__relay/connector"}
	app := New(cfg, leases, obs.New(io.Discard, io.Discard))
	srv := httptest.NewServer(app)
	t.Cleanup(func() { srv.Close(); _ = app.Close(); _ = leases.Close() })
	return &harness{t: t, cfg: cfg, app: app, leases: leases, server: srv}
}

func TestSharedRendezvousReplicas(t *testing.T) {
	dsn := os.Getenv("WHALE_TEST_POSTGRES_URL")
	if dsn == "" {
		t.Skip("set WHALE_TEST_POSTGRES_URL to an isolated PostgreSQL test database")
	}
	a, b := pgReplica(t, dsn), pgReplica(t, dsn)
	if a.app.ConfigureRendezvousSnapshot(t.TempDir()+"/state") == nil {
		t.Fatal("mixed stores")
	}
	var tag [8]byte
	_, _ = rand.Read(tag[:])
	id := hex.EncodeToString(tag[:])
	secret := rvRandB64(32)
	a.claimOK(id, secret)
	kp := newRVKey(t)
	boot := rvRandB64(16)
	now := time.Now().UnixMilli()
	path := rendezvousBundlePrefix + kp.hostIdentity
	p := defaultPayload(kp, now, 1, boot)
	wire := signedPayloadBytes(t, kp, p)
	pub := func(h *harness, raw []byte, token string) callResult {
		return putRV(h, kp.hostIdentity, id, secret, raw, map[string]string{"X-Rendezvous-Read-Token": token})
	}
	want := func(res callResult, status int) {
		t.Helper()
		if res.status != status {
			t.Fatalf("status %d not %d, code %v", res.status, status, res.body["error"])
		}
	}
	initial := pub(b, wire, "")
	want(initial, 200)
	tok := initial.body["readToken"].(string)
	want(getRV(a, path, bearer(tok)), 200)
	var saved []byte
	if err := a.leases.db.QueryRow("SELECT payload FROM whale_rv_entries WHERE host_id=$1", kp.hostIdentity).Scan(&saved); err != nil || bytes.Contains(saved, []byte(tok)) || bytes.Contains(saved, []byte(secret)) {
		t.Fatal("unprotected credentials or missing row")
	}
	duplicate := pub(a, wire, rvRandB64(32))
	want(duplicate, 200)
	if duplicate.body["readToken"] != nil {
		t.Fatal("idempotent request changed token")
	}
	p.Generation++
	want(pub(b, signedPayloadBytes(t, kp, p), ""), 409)
	// Simultaneous conflicting writes on the two replicas must have just one winner.
	var wg sync.WaitGroup
	var answers [2]callResult
	var tokens [2]string
	for i, h := range []*harness{a, b} {
		raw := signedPayloadBytes(t, kp, defaultPayload(kp, now, 2, boot))
		tokens[i] = rvRandB64(32)
		wg.Add(1)
		go func() { defer wg.Done(); answers[i] = pub(h, raw, tokens[i]) }()
	}
	wg.Wait()
	winner := 0
	if answers[1].status == 200 {
		winner = 1
	}
	want(answers[winner], 200)
	want(answers[1-winner], 409)
	want(pub(b, wire, ""), 409)
	want(getRV(a, path, bearer(tok)), 401)
	want(getRV(b, path, bearer(tokens[1-winner])), 401)
	active := tokens[winner]
	want(getRV(a, path, bearer(active)), 200)
	// Closed pool returns unavailable, not an old process-local view. A fresh process sees the committed state.
	_ = a.leases.Close()
	want(getRV(a, path, bearer(active)), 503)
	c := pgReplica(t, dsn)
	want(getRV(c, path, bearer(active)), 200)
	// A publication prepared before another replica releases the lease must not recreate it.
	stale := signedPayloadBytes(t, kp, defaultPayload(kp, now, 3, boot))
	want(b.call("POST", releasePath, callOptions{body: map[string]any{"id": id, "secret": secret}}), 200)
	want(pub(c, stale, ""), 403)
	// Verify the transaction itself re-checks the lease even after HTTP authentication.
	status, _ := c.app.rendezvous.withEntry(context.Background(), kp.hostIdentity, id, secret, func(*rendezvousStore) (int, any) { t.Fatal("released lease admitted"); return 0, nil })
	if status != 403 {
		t.Fatal("stale publisher was not rejected")
	}
	want(getRV(c, path, bearer(active)), 404)
	want(pub(c, wire, ""), 403)
	c.claimOK(id, secret)
	want(getRV(b, path, bearer(active)), 404)
	newToken := rvRandB64(32)
	want(pub(c, wire, newToken), 200)
	// One verified host budget is consumed across processes; rejected reader credentials never spend it.
	var reads int
	query := `SELECT used FROM whale_rv_rates WHERE bucket=$1`
	if err := b.leases.db.QueryRow(query, "get:host:"+kp.hostIdentity).Scan(&reads); err != nil || reads < 1 {
		t.Fatal("missing shared host budget", err)
	}
	want(getRV(c, path, bearer(rvRandB64(32))), 401)
	var after int
	if err := c.leases.db.QueryRow(query, "get:host:"+kp.hostIdentity).Scan(&after); err != nil || reads != after {
		t.Fatal("bad token spent host budget")
	}
	if _, err := c.leases.db.Exec("UPDATE relay_leases SET claimed_at=claimed_at-90000 WHERE id=$1", id); err != nil {
		t.Fatal(err)
	}
	want(getRV(b, path, bearer(newToken)), 404)
	c.claimOK(id, secret)
	if _, err := c.leases.db.Exec("UPDATE whale_rv_entries SET payload=$2 WHERE host_id=$1", kp.hostIdentity, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	want(getRV(b, path, bearer(newToken)), 503)
	// Different connections spend one shared budget, not a budget per process.
	bucket := "test:" + id
	for i, replica := range []*harness{b, c, b} {
		limited, _, err := sharedRate(context.Background(), replica.leases.db, bucket, 2)
		if err != nil || limited != (i == 2) {
			t.Fatal("rate window split", err)
		}
	}
}
