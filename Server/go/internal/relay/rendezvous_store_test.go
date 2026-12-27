package relay

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"
)

const rvSnapshotTestNowMs = int64(1_798_185_600_000)

func newSnapshotTestHarness(t *testing.T, dbPath, snapPath string, nowMs int64) *harness {
	t.Helper()
	h := newHarnessWithDB(t, dbPath, nil)
	h.app.now = func() time.Time { return time.UnixMilli(nowMs) }
	if snapPath != "" {
		if err := h.app.ConfigureRendezvousSnapshot(snapPath); err != nil {
			t.Fatalf("configure rendezvous snapshot %s: %v", snapPath, err)
		}
	}
	t.Cleanup(func() { _ = h.app.Close() })
	return h
}

func loadSnapshotDirectly(t *testing.T, path string) *rendezvousSnapshot {
	t.Helper()
	r := &jsonFileRendezvousSnapshotStorage{path: path}
	snap, err := r.Load()
	if err != nil {
		t.Fatalf("load snapshot directly: %v", err)
	}
	return snap
}

func rawHTTPJSON(client *http.Client, method, url string, body []byte, header map[string]string) (int, map[string]any, error) {
	req, err := http.NewRequest(method, url, bytes.NewReader(body))
	if err != nil {
		return 0, nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := client.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		return 0, nil, err
	}
	out := map[string]any{}
	if len(raw) > 0 {
		_ = json.Unmarshal(raw, &out)
	}
	return resp.StatusCode, out, nil
}

func TestRendezvousSnapshotAtomicSaveLoadAndPermissions(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "leases.db")
	snapPath := filepath.Join(dir, "nested", "state", "rendezvous.json")

	h := newSnapshotTestHarness(t, dbPath, "", rvSnapshotTestNowMs)
	if h.app.rendezvous.durable {
		t.Fatal("default server without snapshot path must stay non-durable memory store")
	}
	h.claimOK(testID, testSecret)
	if err := h.app.ConfigureRendezvousSnapshot(snapPath); err != nil {
		t.Fatalf("configure snapshot: %v", err)
	}
	initialSnap := loadSnapshotDirectly(t, snapPath)
	if initialSnap == nil || len(initialSnap.Entries) != 0 {
		t.Fatalf("fresh snapshot open must persist an empty reconciled snapshot: %+v", initialSnap)
	}

	kp := newRVKey(t)
	readToken := rvRandB64(32)
	p := defaultPayload(kp, rvSnapshotTestNowMs, 1, rvRandB64(16))
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p), map[string]string{"X-Rendezvous-Read-Token": readToken})
	h.expectStatus(res, http.StatusOK, "publish durable")

	if info, err := os.Stat(snapPath); err != nil {
		t.Fatalf("stat snapshot: %v", err)
	} else {
		if !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 {
			t.Fatalf("snapshot must be a regular non-symlink file: %v", info.Mode())
		}
		if runtime.GOOS != "windows" && info.Mode().Perm() != 0o600 {
			t.Fatalf("snapshot permissions = %o, want 600", info.Mode().Perm())
		}
	}
	if runtime.GOOS != "windows" {
		if info, err := os.Stat(filepath.Dir(snapPath)); err != nil {
			t.Fatalf("stat snapshot dir: %v", err)
		} else if info.Mode().Perm() != 0o700 {
			t.Fatalf("created snapshot dir permissions = %o, want 700", info.Mode().Perm())
		}
	}
	lockInfo, err := os.Stat(snapPath + ".lock")
	if err != nil {
		t.Fatalf("lock file missing while storage open: %v", err)
	}
	if runtime.GOOS != "windows" && lockInfo.Mode().Perm() != 0o600 {
		t.Fatalf("lock permissions = %o, want 600", lockInfo.Mode().Perm())
	}
	if _, err := openJSONFileRendezvousStorage(snapPath); err == nil {
		t.Fatal("second writer must fail while lock file exists")
	}

	raw, err := os.ReadFile(snapPath)
	if err != nil {
		t.Fatalf("read snapshot file: %v", err)
	}
	if bytes.Contains(raw, []byte(readToken)) {
		t.Fatal("plaintext readToken must never be written to snapshot")
	}
	var env rendezvousSnapshotEnvelope
	if err := decodeStrictSnapshotJSON(raw, &env); err != nil {
		t.Fatalf("decode envelope: %v", err)
	}
	if env.Schema != rendezvousSnapshotSchema || env.Version != rendezvousSnapshotVersion {
		t.Fatalf("bad schema/version: %+v", env)
	}
	sum := sha256.Sum256(env.State)
	if env.Checksum != hex.EncodeToString(sum[:]) {
		t.Fatalf("checksum mismatch in saved envelope: %s", env.Checksum)
	}
	snap := loadSnapshotDirectly(t, snapPath)
	if snap == nil || len(snap.Entries) != 1 {
		t.Fatalf("expected one persisted entry, got %+v", snap)
	}
	es, ok := snap.Entries[kp.hostIdentity]
	if !ok || es.Generation != 1 || es.LeaseID != testID {
		t.Fatalf("unexpected persisted entry: %+v", es)
	}
	wantHash := sha256.Sum256([]byte(readToken))
	if es.ReadTokenSHA256 != hex.EncodeToString(wantHash[:]) {
		t.Fatalf("persisted read token hash mismatch: %s", es.ReadTokenSHA256)
	}
	if len(es.Nonces) != 1 || es.Nonces[p.Nonce] != p.ExpiresAt+rendezvousSkewMs {
		t.Fatalf("persisted nonces mismatch: %+v", es.Nonces)
	}

	if err := h.app.Close(); err != nil {
		t.Fatalf("close app: %v", err)
	}
	if _, err := os.Stat(snapPath + ".lock"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("Close must remove lock file: %v", err)
	}

	atomicPath := filepath.Join(t.TempDir(), "atomic.json")
	atomicStorage, err := openJSONFileRendezvousStorage(atomicPath)
	if err != nil {
		t.Fatalf("open atomic storage: %v", err)
	}
	defer func() { _ = atomicStorage.Close() }()
	const rounds = 60
	done := make(chan struct{})
	readerErrs := make(chan error, 4)
	var readers sync.WaitGroup
	for i := 0; i < 4; i++ {
		readers.Add(1)
		go func() {
			defer readers.Done()
			for {
				select {
				case <-done:
					return
				default:
				}
				r := &jsonFileRendezvousSnapshotStorage{path: atomicPath}
				snap, err := r.Load()
				if err != nil {
					readerErrs <- err
					return
				}
				if snap != nil {
					es, ok := snap.Entries["host"]
					if !ok || es.Generation != snap.LastSweepMs {
						readerErrs <- fmt.Errorf("observed torn snapshot at sweep %d", snap.LastSweepMs)
						return
					}
				}
			}
		}()
	}
	for n := 1; n <= rounds; n++ {
		s := &rendezvousSnapshot{
			LastSweepMs: int64(n),
			Entries: map[string]rendezvousEntrySnapshot{
				"host": {LeaseID: testID, Generation: int64(n), Nonces: map[string]int64{}},
			},
		}
		if err := atomicStorage.Save(s); err != nil {
			t.Fatalf("Save round %d: %v", n, err)
		}
	}
	close(done)
	readers.Wait()
	close(readerErrs)
	for err := range readerErrs {
		t.Errorf("concurrent Load during atomic Save: %v", err)
	}
	entries, err := os.ReadDir(filepath.Dir(atomicPath))
	if err != nil {
		t.Fatalf("ReadDir snapshot dir: %v", err)
	}
	for _, de := range entries {
		if strings.Contains(de.Name(), ".tmp-") {
			t.Fatalf("temporary snapshot file left behind after atomic rename: %s", de.Name())
		}
	}
	finalSnap := loadSnapshotDirectly(t, atomicPath)
	if finalSnap == nil || finalSnap.LastSweepMs != rounds {
		t.Fatalf("final atomic snapshot mismatch: %+v", finalSnap)
	}
}

func TestRendezvousSnapshotRejectsBadOpenPaths(t *testing.T) {
	if _, err := openJSONFileRendezvousStorage(""); err == nil {
		t.Fatal("empty snapshot path must be rejected")
	}
	if _, err := openJSONFileRendezvousStorage("relative/snap.json"); err == nil {
		t.Fatal("relative snapshot path must be rejected")
	}
	h := newHarness(t, nil)
	if err := h.app.ConfigureRendezvousSnapshot("   "); err == nil {
		t.Fatal("whitespace-only snapshot path must be rejected")
	}
}

func TestRendezvousSnapshotRestartRecoveryAndReplayProtection(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "leases.db")
	snapPath := filepath.Join(dir, "rendezvous.json")
	nowMs := rvSnapshotTestNowMs

	h1 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h1.claimOK(testID, testSecret)
	h1.claimOK(secondID, otherSecret)
	kp1 := newRVKey(t)
	kp2 := newRVKey(t)
	boot1 := rvRandB64(16)
	firstToken := rvRandB64(32)
	rotatedToken := rvRandB64(32)

	p1 := defaultPayload(kp1, nowMs, 10, boot1)
	res := putRV(h1, kp1.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp1, p1), map[string]string{"X-Rendezvous-Read-Token": firstToken})
	h1.expectStatus(res, http.StatusOK, "publish kp1 gen 10")
	p2 := defaultPayload(kp1, nowMs, 11, boot1)
	res = putRV(h1, kp1.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp1, p2), map[string]string{"X-Rendezvous-Read-Token": rotatedToken})
	h1.expectStatus(res, http.StatusOK, "rotate publish kp1 gen 11")
	if res.body["readToken"] != rotatedToken {
		t.Fatalf("rotation did not return rotated token: %s", res.raw)
	}

	kp2Boot := rvRandB64(16)
	pOther := defaultPayload(kp2, nowMs, 3, kp2Boot)
	resOther := putRV(h1, kp2.hostIdentity, secondID, otherSecret, signedPayloadBytes(t, kp2, pOther), nil)
	h1.expectStatus(resOther, http.StatusOK, "publish kp2 gen 3")
	token2, ok := resOther.body["readToken"].(string)
	if !ok || token2 == "" {
		t.Fatalf("missing generated token for kp2: %s", resOther.raw)
	}

	if err := h1.app.Close(); err != nil {
		t.Fatalf("close h1 storage: %v", err)
	}
	h1.server.Close()

	h2 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h2.app.rendezvous.mu.Lock()
	lenEntries := len(h2.app.rendezvous.entries)
	e1 := h2.app.rendezvous.entries[kp1.hostIdentity]
	e2 := h2.app.rendezvous.entries[kp2.hostIdentity]
	h2.app.rendezvous.mu.Unlock()
	if lenEntries != 2 || e1 == nil || e2 == nil {
		t.Fatalf("restored entries mismatch: len=%d e1=%v e2=%v", lenEntries, e1 != nil, e2 != nil)
	}
	wantRotatedHash := sha256.Sum256([]byte(rotatedToken))
	if e1.leaseID != testID || e1.generation != 11 || e1.bootID != boot1 || e1.readTokenSHA256 != wantRotatedHash {
		t.Fatalf("restored e1 fields mismatch: lease=%s gen=%d boot=%s", e1.leaseID, e1.generation, e1.bootID)
	}
	if _, ok := e1.nonces[p1.Nonce]; !ok {
		t.Fatal("historical nonce from generation 10 was not restored")
	}
	if exp, ok := e1.nonces[p2.Nonce]; !ok || exp != p2.ExpiresAt+rendezvousSkewMs {
		t.Fatalf("current nonce from generation 11 missing or wrong expiry: %v %v", exp, ok)
	}

	get1 := getRV(h2, rendezvousBundlePrefix+kp1.hostIdentity, bearer(rotatedToken))
	h2.expectStatus(get1, http.StatusOK, "fetch with restored rotated token")
	if get1.body["bundle"].(map[string]any)["generation"].(float64) != 11 {
		t.Fatalf("expected generation 11 after restart: %s", get1.raw)
	}
	h2.expectError(getRV(h2, rendezvousBundlePrefix+kp1.hostIdentity, bearer(firstToken)), http.StatusUnauthorized, errorCodeAuthFailed, "old pre-rotation token after restart")
	h2.expectError(getRV(h2, rendezvousBundlePrefix+kp1.hostIdentity, bearer(rvRandB64(32))), http.StatusUnauthorized, errorCodeAuthFailed, "wrong token after restart")
	h2.expectStatus(getRV(h2, rendezvousBundlePrefix+kp2.hostIdentity, bearer(token2)), http.StatusOK, "fetch kp2 with original token after restart")

	replayP := defaultPayload(kp1, nowMs, 12, boot1)
	replayP.Nonce = p2.Nonce
	h2.expectError(putRV(h2, kp1.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp1, replayP), nil), http.StatusConflict, "nonce-replayed", "nonce replay after restart")
	oldGen := defaultPayload(kp1, nowMs, 10, boot1)
	h2.expectError(putRV(h2, kp1.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp1, oldGen), nil), http.StatusConflict, "generation-rollback", "generation rollback after restart")

	nextP := defaultPayload(kp1, nowMs, 12, boot1)
	nextRes := putRV(h2, kp1.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp1, nextP), nil)
	h2.expectStatus(nextRes, http.StatusOK, "publish gen 12 after restart")
	if _, hasToken := nextRes.body["readToken"]; hasToken {
		t.Fatalf("refresh with unexpired token must not re-emit plaintext readToken: %s", nextRes.raw)
	}
	h2.expectStatus(getRV(h2, rendezvousBundlePrefix+kp1.hostIdentity, bearer(rotatedToken)), http.StatusOK, "rotated token still valid after gen 12")
}

func TestRendezvousSnapshotRevocationAndLeaseReconciliation(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "leases.db")
	snapPath := filepath.Join(dir, "rendezvous.json")
	nowMs := rvSnapshotTestNowMs

	h1 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h1.claimOK(testID, testSecret)
	h1.claimOK(secondID, otherSecret)
	kpA := newRVKey(t)
	kpB := newRVKey(t)
	resA := putRV(h1, kpA.hostIdentity, testID, testSecret, signedPayloadBytes(t, kpA, defaultPayload(kpA, nowMs, 1, rvRandB64(16))), nil)
	h1.expectStatus(resA, http.StatusOK, "publish host A")
	tokenA := resA.body["readToken"].(string)
	resB := putRV(h1, kpB.hostIdentity, secondID, otherSecret, signedPayloadBytes(t, kpB, defaultPayload(kpB, nowMs, 1, rvRandB64(16))), nil)
	h1.expectStatus(resB, http.StatusOK, "publish host B")
	tokenB := resB.body["readToken"].(string)

	rel := h1.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}})
	h1.expectStatus(rel, http.StatusOK, "release lease A")
	diskSnap := loadSnapshotDirectly(t, snapPath)
	if _, ok := diskSnap.Entries[kpA.hostIdentity]; ok {
		t.Fatal("released lease A snapshot entry must be evicted from disk snapshot")
	}
	if _, ok := diskSnap.Entries[kpB.hostIdentity]; !ok {
		t.Fatal("lease B snapshot entry must survive release of lease A")
	}
	h1.expectError(getRV(h1, rendezvousBundlePrefix+kpA.hostIdentity, bearer(tokenA)), http.StatusNotFound, "bundle-unavailable", "released lease A fetch")
	h1.expectError(putRV(h1, kpA.hostIdentity, testID, testSecret, signedPayloadBytes(t, kpA, defaultPayload(kpA, nowMs, 2, rvRandB64(16))), nil), http.StatusForbidden, errorCodeLeaseStale, "released lease A publish")

	if err := h1.app.Close(); err != nil {
		t.Fatalf("close h1 storage: %v", err)
	}
	if err := h1.leases.Release(context.Background(), secondID, nowMs/1000); err != nil {
		t.Fatalf("offline release lease B in SQLite: %v", err)
	}

	h2 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h2.app.rendezvous.mu.Lock()
	remaining := len(h2.app.rendezvous.entries)
	h2.app.rendezvous.mu.Unlock()
	if remaining != 0 {
		t.Fatalf("entries bound to released leases must be reconciled away on startup, got %d", remaining)
	}
	h2.expectError(getRV(h2, rendezvousBundlePrefix+kpB.hostIdentity, bearer(tokenB)), http.StatusNotFound, "bundle-unavailable", "offline released lease B fetch after restart")
	snapAfterRestart := loadSnapshotDirectly(t, snapPath)
	if len(snapAfterRestart.Entries) != 0 {
		t.Fatalf("persisted snapshot after lease reconciliation should be empty: %+v", snapAfterRestart.Entries)
	}
}

func rewriteSnapshotState(t *testing.T, raw []byte, edit func(*rendezvousSnapshot)) []byte {
	t.Helper()
	var env rendezvousSnapshotEnvelope
	if err := json.Unmarshal(raw, &env); err != nil {
		t.Fatalf("unmarshal valid envelope: %v", err)
	}
	var state rendezvousSnapshot
	if err := json.Unmarshal(env.State, &state); err != nil {
		t.Fatalf("unmarshal valid state: %v", err)
	}
	if edit != nil {
		edit(&state)
	}
	b, err := json.Marshal(&state)
	if err != nil {
		t.Fatalf("marshal mutated state: %v", err)
	}
	sum := sha256.Sum256(b)
	env.State = b
	env.Checksum = hex.EncodeToString(sum[:])
	out, err := json.Marshal(&env)
	if err != nil {
		t.Fatalf("marshal mutated envelope: %v", err)
	}
	return out
}

func TestRendezvousSnapshotCorruptFailClosed(t *testing.T) {
	dir := t.TempDir()
	snapPath := filepath.Join(dir, "valid.json")
	dbPath := filepath.Join(dir, "leases.db")
	h := newSnapshotTestHarness(t, dbPath, snapPath, rvSnapshotTestNowMs)
	h.claimOK(testID, testSecret)
	kp := newRVKey(t)
	pub := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, rvSnapshotTestNowMs, 1, rvRandB64(16))), nil)
	h.expectStatus(pub, http.StatusOK, "publish valid snapshot seed")
	if err := h.app.Close(); err != nil {
		t.Fatalf("close seed storage: %v", err)
	}
	validRaw, err := os.ReadFile(snapPath)
	if err != nil {
		t.Fatalf("read valid snapshot: %v", err)
	}
	h.server.Close()

	checksumMismatch := bytes.Replace(validRaw, []byte(`"checksum":"`), []byte(`"checksum":"0`), 1)
	withEnvelope := func(edit func(env *rendezvousSnapshotEnvelope)) []byte {
		var env rendezvousSnapshotEnvelope
		if err := json.Unmarshal(validRaw, &env); err != nil {
			t.Fatalf("unmarshal envelope: %v", err)
		}
		edit(&env)
		out, err := json.Marshal(&env)
		if err != nil {
			t.Fatalf("marshal envelope: %v", err)
		}
		return out
	}

	cases := []struct {
		name string
		raw  []byte
	}{
		{name: "truncated-json", raw: validRaw[:len(validRaw)/2]},
		{name: "trailing-json", raw: append(append([]byte(nil), validRaw...), []byte("{}")...)},
		{name: "checksum-mismatch", raw: checksumMismatch},
		{name: "unknown-envelope-field", raw: func() []byte {
			m := map[string]any{}
			if err := json.Unmarshal(validRaw, &m); err != nil {
				t.Fatalf("unmarshal map: %v", err)
			}
			m["unexpected"] = true
			out, err := json.Marshal(m)
			if err != nil {
				t.Fatalf("marshal map: %v", err)
			}
			return out
		}()},
		{name: "wrong-schema", raw: withEnvelope(func(env *rendezvousSnapshotEnvelope) { env.Schema = "evil.schema" })},
		{name: "wrong-version", raw: withEnvelope(func(env *rendezvousSnapshotEnvelope) { env.Version = 2 })},
		{name: "zero-generation", raw: rewriteSnapshotState(t, validRaw, func(state *rendezvousSnapshot) {
			for id, es := range state.Entries {
				es.Generation = 0
				state.Entries[id] = es
			}
		})},
		{name: "forged-metadata-mismatch", raw: rewriteSnapshotState(t, validRaw, func(state *rendezvousSnapshot) {
			for id, es := range state.Entries {
				es.Generation = 99
				state.Entries[id] = es
			}
		})},
		{name: "missing-bundle-nonce", raw: rewriteSnapshotState(t, validRaw, func(state *rendezvousSnapshot) {
			for id, es := range state.Entries {
				es.Nonces = map[string]int64{}
				state.Entries[id] = es
			}
		})},
		{name: "corrupt-read-token-hash", raw: rewriteSnapshotState(t, validRaw, func(state *rendezvousSnapshot) {
			for id, es := range state.Entries {
				es.ReadTokenSHA256 = "deadbeef"
				state.Entries[id] = es
			}
		})},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			subDir := t.TempDir()
			p := filepath.Join(subDir, "snap.json")
			if err := os.WriteFile(p, tc.raw, 0o600); err != nil {
				t.Fatalf("write corrupt snapshot: %v", err)
			}
			appHarness := newHarnessWithDB(t, filepath.Join(subDir, "leases.db"), nil)
			origStore := appHarness.app.rendezvous
			err := appHarness.app.ConfigureRendezvousSnapshot(p)
			if err == nil {
				_ = appHarness.app.Close()
				t.Fatalf("corrupt snapshot %s must fail closed on open", tc.name)
			}
			if appHarness.app.rendezvous != origStore {
				t.Fatal("failed ConfigureRendezvousSnapshot must leave previous store untouched")
			}
			if _, lerr := os.Stat(p + ".lock"); !errors.Is(lerr, os.ErrNotExist) {
				t.Fatalf("failed startup must release lock file: %v", lerr)
			}
			after, rerr := os.ReadFile(p)
			if rerr != nil || !bytes.Equal(after, tc.raw) {
				t.Fatalf("failed startup must not overwrite corrupt file: err=%v", rerr)
			}
		})
	}

	lockedDir := t.TempDir()
	lockedPath := filepath.Join(lockedDir, "locked.json")
	if err := os.WriteFile(lockedPath+".lock", []byte("pid=999999\n"), 0o600); err != nil {
		t.Fatalf("write stale lock: %v", err)
	}
	if _, err := openJSONFileRendezvousStorage(lockedPath); err == nil {
		t.Fatal("stale lock file must cause fail-closed refusal")
	}
	if _, err := os.Stat(lockedPath + ".lock"); err != nil {
		t.Fatalf("refused second writer must not delete existing lock file: %v", err)
	}
}

type flakyRendezvousStorage struct {
	mu       sync.Mutex
	snap     *rendezvousSnapshot
	failSave bool
	saves    int
}

func (s *flakyRendezvousStorage) Load() (*rendezvousSnapshot, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.snap, nil
}

func (s *flakyRendezvousStorage) Save(snap *rendezvousSnapshot) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failSave {
		return errors.New("injected snapshot save failure")
	}
	b, err := json.Marshal(snap)
	if err != nil {
		return err
	}
	var cp rendezvousSnapshot
	if err := json.Unmarshal(b, &cp); err != nil {
		return err
	}
	s.snap = &cp
	s.saves++
	return nil
}

func (s *flakyRendezvousStorage) Close() error { return nil }

func (s *flakyRendezvousStorage) setFail(fail bool) {
	s.mu.Lock()
	s.failSave = fail
	s.mu.Unlock()
}

func (s *flakyRendezvousStorage) saveCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.saves
}

func TestRendezvousSnapshotWriteFailureLatchesFailClosed(t *testing.T) {
	h := newHarness(t, nil)
	h.app.now = func() time.Time { return time.UnixMilli(rvSnapshotTestNowMs) }
	h.claimOK(testID, testSecret)
	storage := &flakyRendezvousStorage{}
	st, err := newRendezvousStoreWithStorage(h.app.now, storage, h.leases)
	if err != nil {
		t.Fatalf("new store with storage: %v", err)
	}
	h.app.rendezvous = st

	kp := newRVKey(t)
	p1 := defaultPayload(kp, rvSnapshotTestNowMs, 1, rvRandB64(16))
	res := putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, p1), nil)
	h.expectStatus(res, http.StatusOK, "initial durable publish")
	readToken := res.body["readToken"].(string)
	savesBefore := storage.saveCount()
	if savesBefore == 0 {
		t.Fatal("durable store must persist on publish and rate spend")
	}

	storage.setFail(true)
	failP := defaultPayload(kp, rvSnapshotTestNowMs, 2, p1.BootID)
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, failP), nil), http.StatusServiceUnavailable, "unavailable", "publish during storage outage")

	storage.setFail(false)
	savesAfterFailure := storage.saveCount()
	h.expectError(putRV(h, kp.hostIdentity, testID, testSecret, signedPayloadBytes(t, kp, defaultPayload(kp, rvSnapshotTestNowMs, 3, p1.BootID)), nil), http.StatusServiceUnavailable, "unavailable", "latched publish after storage recovery")
	h.expectError(getRV(h, rendezvousBundlePrefix+kp.hostIdentity, bearer(readToken)), http.StatusServiceUnavailable, "unavailable", "latched fetch after storage recovery")
	if storage.saveCount() != savesAfterFailure {
		t.Fatal("latched fail-closed store must not attempt further snapshot writes")
	}
}

func TestRendezvousSnapshotConcurrentWrites(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "leases.db")
	snapPath := filepath.Join(dir, "rendezvous.json")
	nowMs := rvSnapshotTestNowMs
	h1 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h1.claimOK(testID, testSecret)

	const workers = 8
	const gens = 12
	kps := make([]*rvKeyPair, workers)
	boots := make([]string, workers)
	payloads := make([][][]byte, workers)
	for i := 0; i < workers; i++ {
		kps[i] = newRVKey(t)
		boots[i] = rvRandB64(16)
		payloads[i] = make([][]byte, gens+1)
		for g := 1; g <= gens; g++ {
			payloads[i][g] = signedPayloadBytes(t, kps[i], defaultPayload(kps[i], nowMs, int64(g), boots[i]))
		}
	}

	done := make(chan struct{})
	readerErrs := make(chan error, 3)
	var readers sync.WaitGroup
	for i := 0; i < 3; i++ {
		readers.Add(1)
		go func() {
			defer readers.Done()
			for {
				select {
				case <-done:
					return
				default:
				}
				r := &jsonFileRendezvousSnapshotStorage{path: snapPath}
				if _, err := r.Load(); err != nil {
					readerErrs <- err
					return
				}
			}
		}()
	}

	type workerResult struct {
		idx   int
		first string
		err   error
	}
	results := make(chan workerResult, workers)
	client := h1.server.Client()
	baseURL := h1.server.URL
	var wg sync.WaitGroup
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			out := workerResult{idx: idx}
			for g := 1; g <= gens; g++ {
				hdr := map[string]string{
					"X-Relay-Lease-Id": testID,
					"Authorization":    "Bearer " + testSecret,
					"X-Real-IP":        fmt.Sprintf("10.77.0.%d", idx+1),
				}
				hdr["X-Forwarded-Proto"] = "https"
				stCode, bodyMap, err := rawHTTPJSON(client, http.MethodPut, baseURL+rendezvousBundlePrefix+kps[idx].hostIdentity, payloads[idx][g], hdr)
				if err != nil {
					out.err = err
					results <- out
					return
				}
				if stCode != http.StatusOK {
					out.err = fmt.Errorf("worker %d gen %d status=%d body=%v", idx, g, stCode, bodyMap)
					results <- out
					return
				}
				if g == 1 {
					out.first, _ = bodyMap["readToken"].(string)
				}
			}
			results <- out
		}(i)
	}
	wg.Wait()
	close(results)
	close(done)
	readers.Wait()
	close(readerErrs)
	for err := range readerErrs {
		t.Errorf("Load observed non-atomic snapshot during concurrent writes: %v", err)
	}
	tokens := make([]string, workers)
	for res := range results {
		if res.err != nil {
			t.Error(res.err)
		}
		tokens[res.idx] = res.first
	}
	if t.Failed() {
		return
	}

	if err := h1.app.Close(); err != nil {
		t.Fatalf("close h1 storage: %v", err)
	}
	h1.server.Close()
	h2 := newSnapshotTestHarness(t, dbPath, snapPath, nowMs)
	h2.app.rendezvous.mu.Lock()
	for i := 0; i < workers; i++ {
		entry := h2.app.rendezvous.entries[kps[i].hostIdentity]
		if entry == nil || entry.generation != gens {
			h2.app.rendezvous.mu.Unlock()
			t.Fatalf("host %d did not recover final generation %d", i, gens)
		}
		if tokens[i] == "" || entry.readTokenSHA256 != sha256.Sum256([]byte(tokens[i])) {
			h2.app.rendezvous.mu.Unlock()
			t.Fatalf("host %d recovered read token hash mismatch", i)
		}
	}
	h2.app.rendezvous.mu.Unlock()
	for i := 0; i < workers; i++ {
		get := getRV(h2, rendezvousBundlePrefix+kps[i].hostIdentity, bearer(tokens[i]))
		h2.expectStatus(get, http.StatusOK, fmt.Sprintf("fetch host %d after concurrent writes", i))
		if got := get.body["bundle"].(map[string]any)["generation"].(float64); got != float64(gens) {
			t.Fatalf("host %d got generation %v, want %d", i, got, gens)
		}
	}
}
