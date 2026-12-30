package relay

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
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
	"time"
)

const (
	rendezvousSnapshotSchema             = "whale.relay.rendezvous"
	rendezvousSnapshotVersion            = 1
	maxRendezvousSnapshotBytes           = 64 << 20
	maxRendezvousSnapshotBucketKeyLength = 600
)

var errRendezvousStorageUnavailable = errors.New("rendezvous storage unavailable")

// rendezvousSnapshotStorage abstracts snapshot persistence. Save is called with
// the rendezvousStore mutex held, which serializes snapshots for a single store.
type rendezvousSnapshotStorage interface {
	Load() (*rendezvousSnapshot, error)
	Save(*rendezvousSnapshot) error
	Close() error
}

type memoryRendezvousSnapshotStorage struct{}

func (memoryRendezvousSnapshotStorage) Load() (*rendezvousSnapshot, error) { return nil, nil }
func (memoryRendezvousSnapshotStorage) Save(*rendezvousSnapshot) error     { return nil }
func (memoryRendezvousSnapshotStorage) Close() error                       { return nil }

type rendezvousWindowBucketSnapshot struct {
	Start int64 `json:"start"`
	Count int   `json:"count"`
}

type rendezvousRateSnapshot struct {
	PubIP   map[string]rendezvousWindowBucketSnapshot `json:"pubIp"`
	PubHost map[string]rendezvousWindowBucketSnapshot `json:"pubHost"`
	GetIP   map[string]rendezvousWindowBucketSnapshot `json:"getIp"`
	GetHost map[string]rendezvousWindowBucketSnapshot `json:"getHost"`
}

type rendezvousEntrySnapshot struct {
	LeaseID            string           `json:"leaseId"`
	RawBundle          json.RawMessage  `json:"rawBundle"`
	ContentHash        string           `json:"contentHash"`
	CatalogHash        string           `json:"catalogHash"`
	BootID             string           `json:"bootId"`
	Generation         int64            `json:"generation"`
	IssuedAt           int64            `json:"issuedAt"`
	ExpiresAt          int64            `json:"expiresAt"`
	ReadTokenSHA256    string           `json:"readTokenSha256"`
	ReadTokenExpiresAt int64            `json:"readTokenExpiresAt"`
	Nonces             map[string]int64 `json:"nonces"`
	ObservedIP         string           `json:"observedIp,omitempty"`
	ObservedPort       int              `json:"observedPort,omitempty"`
}

type rendezvousSnapshot struct {
	LastSweepMs int64                              `json:"lastSweepMs"`
	Entries     map[string]rendezvousEntrySnapshot `json:"entries"`
	Rate        rendezvousRateSnapshot             `json:"rate"`
}

type rendezvousSnapshotEnvelope struct {
	Schema   string          `json:"schema"`
	Version  int             `json:"version"`
	Checksum string          `json:"checksum"`
	State    json.RawMessage `json:"state"`
}

func decodeStrictSnapshotJSON(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	var extra any
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("trailing JSON value in snapshot")
		}
		return err
	}
	return nil
}

// Windows may deny a replace while a different storage instance is statting or reading the file.
// The writer lock file still guards against concurrent writers in other processes.
var snapshotReplace sync.RWMutex

type jsonFileRendezvousSnapshotStorage struct {
	mu       sync.Mutex
	path     string
	lockPath string
	closed   bool
}

// openJSONFileRendezvousStorage takes an exclusive local lock file so a second
// writer (or a leftover crash lock) fails closed instead of overwriting state.
func openJSONFileRendezvousStorage(path string) (*jsonFileRendezvousSnapshotStorage, error) {
	path = strings.TrimSpace(path)
	if path == "" {
		return nil, errors.New("rendezvous snapshot path is empty")
	}
	if !filepath.IsAbs(path) {
		return nil, fmt.Errorf("rendezvous snapshot path must be absolute: %q", path)
	}
	path = filepath.Clean(path)
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("create rendezvous snapshot directory: %w", err)
	}
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || info.IsDir() {
			return nil, fmt.Errorf("rendezvous snapshot path must be a regular non-symlink file: %s", path)
		}
		if err := os.Chmod(path, 0o600); err != nil {
			return nil, fmt.Errorf("restrict rendezvous snapshot permissions: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("stat rendezvous snapshot path: %w", err)
	}

	lockPath := path + ".lock"
	lk, err := os.OpenFile(lockPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		if errors.Is(err, os.ErrExist) {
			return nil, fmt.Errorf("rendezvous snapshot lock already exists (another writer or stale lock after crash): %s", lockPath)
		}
		return nil, fmt.Errorf("create rendezvous snapshot lock: %w", err)
	}
	lockOK := false
	defer func() {
		_ = lk.Close()
		if !lockOK {
			_ = os.Remove(lockPath)
		}
	}()
	if err := lk.Chmod(0o600); err != nil {
		return nil, fmt.Errorf("restrict rendezvous lock permissions: %w", err)
	}
	if _, err := fmt.Fprintf(lk, "pid=%d\n", os.Getpid()); err != nil {
		return nil, fmt.Errorf("write rendezvous lock: %w", err)
	}
	if err := lk.Sync(); err != nil {
		return nil, fmt.Errorf("sync rendezvous lock: %w", err)
	}
	if err := lk.Close(); err != nil {
		return nil, fmt.Errorf("close rendezvous lock: %w", err)
	}
	lockOK = true
	return &jsonFileRendezvousSnapshotStorage{path: path, lockPath: lockPath}, nil
}

func (s *jsonFileRendezvousSnapshotStorage) Load() (*rendezvousSnapshot, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil, errors.New("rendezvous snapshot storage is closed")
	}
	if runtime.GOOS == "windows" {
		snapshotReplace.RLock()
		defer snapshotReplace.RUnlock()
	}
	info, err := os.Lstat(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("stat rendezvous snapshot: %w", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || info.IsDir() {
		return nil, errors.New("rendezvous snapshot is not a regular non-symlink file")
	}
	if info.Size() > maxRendezvousSnapshotBytes {
		return nil, errors.New("rendezvous snapshot exceeds size limit")
	}
	f, err := os.Open(s.path)
	if err != nil {
		return nil, fmt.Errorf("open rendezvous snapshot: %w", err)
	}
	raw, readErr := io.ReadAll(io.LimitReader(f, maxRendezvousSnapshotBytes+1))
	closeErr := f.Close()
	if readErr != nil {
		return nil, fmt.Errorf("read rendezvous snapshot: %w", readErr)
	}
	if closeErr != nil {
		return nil, fmt.Errorf("close rendezvous snapshot after read: %w", closeErr)
	}
	if len(raw) > maxRendezvousSnapshotBytes {
		return nil, errors.New("rendezvous snapshot exceeds size limit")
	}
	var env rendezvousSnapshotEnvelope
	if err := decodeStrictSnapshotJSON(raw, &env); err != nil {
		return nil, fmt.Errorf("decode rendezvous snapshot envelope: %w", err)
	}
	if env.Schema != rendezvousSnapshotSchema {
		return nil, fmt.Errorf("unsupported rendezvous snapshot schema %q", env.Schema)
	}
	if env.Version != rendezvousSnapshotVersion {
		return nil, fmt.Errorf("unsupported rendezvous snapshot version %d", env.Version)
	}
	sum := sha256.Sum256(env.State)
	wantSum, err := hex.DecodeString(env.Checksum)
	if err != nil || len(wantSum) != sha256.Size || hex.EncodeToString(wantSum) != env.Checksum {
		return nil, errors.New("invalid rendezvous snapshot checksum encoding")
	}
	if subtle.ConstantTimeCompare(sum[:], wantSum) != 1 {
		return nil, errors.New("rendezvous snapshot checksum mismatch")
	}
	var snap rendezvousSnapshot
	if err := decodeStrictSnapshotJSON(env.State, &snap); err != nil {
		return nil, fmt.Errorf("decode rendezvous snapshot state: %w", err)
	}
	return &snap, nil
}

func (s *jsonFileRendezvousSnapshotStorage) Save(snap *rendezvousSnapshot) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return errors.New("rendezvous snapshot storage is closed")
	}
	stateBytes, err := json.Marshal(snap)
	if err != nil {
		return fmt.Errorf("marshal rendezvous snapshot state: %w", err)
	}
	sum := sha256.Sum256(stateBytes)
	payload, err := json.Marshal(rendezvousSnapshotEnvelope{
		Schema:   rendezvousSnapshotSchema,
		Version:  rendezvousSnapshotVersion,
		Checksum: hex.EncodeToString(sum[:]),
		State:    stateBytes,
	})
	if err != nil {
		return fmt.Errorf("marshal rendezvous snapshot envelope: %w", err)
	}
	if len(payload) > maxRendezvousSnapshotBytes {
		return errors.New("rendezvous snapshot exceeds size limit")
	}

	dir := filepath.Dir(s.path)
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(s.path)+".tmp-*")
	if err != nil {
		return fmt.Errorf("create rendezvous temp snapshot: %w", err)
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("chmod rendezvous temp snapshot: %w", err)
	}
	if _, err := tmp.Write(payload); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write rendezvous temp snapshot: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("fsync rendezvous temp snapshot: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close rendezvous temp snapshot: %w", err)
	}
	if runtime.GOOS == "windows" {
		snapshotReplace.Lock()
		defer snapshotReplace.Unlock()
	}
	if err := os.Rename(tmpName, s.path); err != nil {
		return fmt.Errorf("rename rendezvous snapshot: %w", err)
	}
	if err := os.Chmod(s.path, 0o600); err != nil {
		return fmt.Errorf("chmod renamed rendezvous snapshot: %w", err)
	}
	if dirFile, err := os.Open(dir); err == nil {
		syncErr := dirFile.Sync()
		_ = dirFile.Close()
		if syncErr != nil && runtime.GOOS != "windows" {
			return fmt.Errorf("fsync rendezvous snapshot directory: %w", syncErr)
		}
	} else if runtime.GOOS != "windows" {
		return fmt.Errorf("open rendezvous snapshot directory for fsync: %w", err)
	}
	return nil
}

func (s *jsonFileRendezvousSnapshotStorage) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil
	}
	s.closed = true
	if err := os.Remove(s.lockPath); err != nil && !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("remove rendezvous snapshot lock: %w", err)
	}
	return nil
}

func (st *rendezvousStore) buildSnapshotLocked() *rendezvousSnapshot {
	nowMs := st.now().UnixMilli()
	snap := &rendezvousSnapshot{
		LastSweepMs: st.lastSweepMs,
		Entries:     make(map[string]rendezvousEntrySnapshot, len(st.entries)),
		Rate: rendezvousRateSnapshot{
			PubIP:   exportLimiterBuckets(st.pubIP),
			PubHost: exportLimiterBuckets(st.pubHost),
			GetIP:   exportLimiterBuckets(st.getIP),
			GetHost: exportLimiterBuckets(st.getHost),
		},
	}
	for id, e := range st.entries {
		if e.expired(nowMs) {
			continue
		}
		nonces := make(map[string]int64, len(e.nonces))
		for nonce, exp := range e.nonces {
			if exp > nowMs {
				nonces[nonce] = exp
			}
		}
		snap.Entries[id] = rendezvousEntrySnapshot{
			LeaseID:            e.leaseID,
			RawBundle:          append(json.RawMessage(nil), e.rawBundle...),
			ContentHash:        hex.EncodeToString(e.contentHash[:]),
			CatalogHash:        hex.EncodeToString(e.catalogHash[:]),
			BootID:             e.bootID,
			Generation:         e.generation,
			IssuedAt:           e.issuedAt,
			ExpiresAt:          e.expiresAt,
			ReadTokenSHA256:    hex.EncodeToString(e.readTokenSHA256[:]),
			ReadTokenExpiresAt: e.readTokenExpiresAt,
			Nonces:             nonces,
			ObservedIP:         e.observedIP,
			ObservedPort:       e.observedPort,
		}
	}
	return snap
}

func exportLimiterBuckets(l *windowLimiter) map[string]rendezvousWindowBucketSnapshot {
	l.mu.Lock()
	defer l.mu.Unlock()
	cur := l.now().Unix()
	start := cur / l.window * l.window
	out := make(map[string]rendezvousWindowBucketSnapshot, len(l.buckets))
	for k, c := range l.buckets {
		if c.start == start && c.count > 0 {
			out[k] = rendezvousWindowBucketSnapshot{Start: c.start, Count: c.count}
		}
	}
	return out
}

func restoreLimiterBuckets(l *windowLimiter, in map[string]rendezvousWindowBucketSnapshot) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	cur := l.now().Unix()
	start := cur / l.window * l.window
	buckets := make(map[string]windowCounter, len(in))
	for k, b := range in {
		if k == "" || len(k) > maxRendezvousSnapshotBucketKeyLength || b.Start < 0 || b.Count < 0 {
			return fmt.Errorf("invalid rate-limit bucket %q", k)
		}
		if b.Start == start && b.Count > 0 {
			buckets[k] = windowCounter{start: b.Start, count: b.Count}
		}
	}
	l.buckets = buckets
	return nil
}

func decodeSnapshotHash32(s string) ([32]byte, error) {
	var out [32]byte
	b, err := hex.DecodeString(s)
	if err != nil || len(b) != 32 || hex.EncodeToString(b) != s {
		return out, errors.New("invalid snapshot hash")
	}
	copy(out[:], b)
	return out, nil
}

func (st *rendezvousStore) restoreSnapshot(snap *rendezvousSnapshot, nowMs int64) error {
	if snap == nil {
		return nil
	}
	if err := restoreLimiterBuckets(st.pubIP, snap.Rate.PubIP); err != nil {
		return fmt.Errorf("restore pubIp limiter: %w", err)
	}
	if err := restoreLimiterBuckets(st.pubHost, snap.Rate.PubHost); err != nil {
		return fmt.Errorf("restore pubHost limiter: %w", err)
	}
	if err := restoreLimiterBuckets(st.getIP, snap.Rate.GetIP); err != nil {
		return fmt.Errorf("restore getIp limiter: %w", err)
	}
	if err := restoreLimiterBuckets(st.getHost, snap.Rate.GetHost); err != nil {
		return fmt.Errorf("restore getHost limiter: %w", err)
	}
	restored := make(map[string]*rendezvousEntry, len(snap.Entries))
	for id, es := range snap.Entries {
		if !hostIdentityPattern.MatchString(id) || !idPattern.MatchString(es.LeaseID) {
			return errors.New("snapshot contains invalid host identity or lease id")
		}
		if es.Generation < 1 || es.Generation > maxJCSSafeInteger || es.ExpiresAt <= es.IssuedAt || es.IssuedAt <= 0 {
			return fmt.Errorf("snapshot entry %s has invalid generation/time fields", id)
		}
		if es.ReadTokenExpiresAt <= 0 || es.ObservedPort < 0 || es.ObservedPort > 65535 || es.Nonces == nil || len(es.Nonces) > maxRendezvousNoncesPerHost {
			return fmt.Errorf("snapshot entry %s has invalid token/nonce/observed fields", id)
		}
		contentHash, err := decodeSnapshotHash32(es.ContentHash)
		if err != nil {
			return fmt.Errorf("snapshot entry %s content hash: %w", id, err)
		}
		catalogHash, err := decodeSnapshotHash32(es.CatalogHash)
		if err != nil {
			return fmt.Errorf("snapshot entry %s catalog hash: %w", id, err)
		}
		readHash, err := decodeSnapshotHash32(es.ReadTokenSHA256)
		if err != nil {
			return fmt.Errorf("snapshot entry %s read token hash: %w", id, err)
		}
		if len(es.RawBundle) == 0 || len(es.RawBundle) > maxRendezvousBodyBytes {
			return fmt.Errorf("snapshot entry %s has invalid bundle size", id)
		}
		b, rvErr := parseAndVerifyBundle(es.RawBundle, id, es.IssuedAt)
		if rvErr != nil {
			return fmt.Errorf("snapshot entry %s failed bundle verification: %s", id, rvErr.code)
		}
		if b.contentHash != contentHash || b.catalogHash != catalogHash || b.bootID != es.BootID ||
			b.generation != es.Generation || b.issuedAt != es.IssuedAt || b.expiresAt != es.ExpiresAt {
			return fmt.Errorf("snapshot entry %s metadata does not match signed bundle", id)
		}
		bundleNonceExpiry, hasBundleNonce := es.Nonces[b.nonce]
		nonces := make(map[string]int64, len(es.Nonces))
		for nonce, exp := range es.Nonces {
			nb, err := decodeStrictB64URL(nonce)
			if err != nil || len(nb) != 16 || exp <= 0 {
				return fmt.Errorf("snapshot entry %s has invalid nonce record", id)
			}
			if exp > nowMs {
				nonces[nonce] = exp
			}
		}
		if len(es.Nonces) > maxRendezvousNoncesPerHost || len(nonces) > maxRendezvousNoncesPerHost {
			return fmt.Errorf("snapshot entry %s exceeds nonce limit", id)
		}
		if !hasBundleNonce {
			return fmt.Errorf("snapshot entry %s is missing bundle nonce", id)
		}
		if es.ExpiresAt <= nowMs {
			continue
		}
		if bundleNonceExpiry <= nowMs {
			return fmt.Errorf("snapshot entry %s is missing active nonce protection", id)
		}
		restored[id] = &rendezvousEntry{
			leaseID:            es.LeaseID,
			rawBundle:          append(json.RawMessage(nil), es.RawBundle...),
			contentHash:        contentHash,
			catalogHash:        catalogHash,
			bootID:             es.BootID,
			generation:         es.Generation,
			issuedAt:           es.IssuedAt,
			expiresAt:          es.ExpiresAt,
			readTokenSHA256:    readHash,
			readTokenExpiresAt: es.ReadTokenExpiresAt,
			nonces:             nonces,
			observedIP:         es.ObservedIP,
			observedPort:       es.ObservedPort,
		}
	}
	if len(restored) > st.maxEntries {
		return errors.New("snapshot entries exceed configured maxEntries")
	}
	st.entries = restored
	if snap.LastSweepMs > nowMs {
		st.lastSweepMs = nowMs
	} else {
		st.lastSweepMs = snap.LastSweepMs
	}
	return nil
}

func newRendezvousStoreWithStorage(now func() time.Time, storage rendezvousSnapshotStorage, leases *LeaseStore) (*rendezvousStore, error) {
	st := newRendezvousStore(now)
	st.storage = storage
	st.durable = true
	nowMs := now().UnixMilli()
	snap, err := storage.Load()
	if err != nil {
		_ = storage.Close()
		return nil, err
	}
	if err := st.restoreSnapshot(snap, nowMs); err != nil {
		_ = storage.Close()
		return nil, err
	}
	st.sweepExpiredLocked(nowMs)
	if leases != nil {
		leaseOK := make(map[string]bool)
		for id, e := range st.entries {
			ok, seen := leaseOK[e.leaseID]
			if !seen {
				lease, found, lookupErr := leases.Lookup(context.Background(), e.leaseID)
				if lookupErr != nil {
					_ = storage.Close()
					return nil, fmt.Errorf("reconcile rendezvous lease %s: %w", e.leaseID, lookupErr)
				}
				ok = found && lease.ReleasedAt == nil && nowMs/1000-lease.ClaimedAt <= int64(ClaimTTL/time.Second)
				leaseOK[e.leaseID] = ok
			}
			if !ok {
				delete(st.entries, id)
			}
		}
	}
	st.lastSweepMs = nowMs
	if err := st.persistLocked(); err != nil {
		_ = storage.Close()
		return nil, err
	}
	return st, nil
}

func (st *rendezvousStore) persistLocked() error {
	if !st.durable || st.storage == nil {
		return nil
	}
	if err := st.storage.Save(st.buildSnapshotLocked()); err != nil {
		return fmt.Errorf("persist rendezvous snapshot: %w", err)
	}
	return nil
}

// transact serializes entry and rate-limit mutations and commits the durable
// snapshot before releasing the store lock. A failed write latches fail-closed.
func (st *rendezvousStore) transact(fn func() (int, any)) (int, any) {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.storageErr != nil {
		return http.StatusServiceUnavailable, errorBody("unavailable")
	}
	status, body := fn()
	if err := st.persistLocked(); err != nil {
		st.storageErr = err
		return http.StatusServiceUnavailable, errorBody("unavailable")
	}
	return status, body
}

func (st *rendezvousStore) spendIPRate(ctx context.Context, publish bool, key string) (bool, time.Duration, error) {
	if st.shared != nil {
		limit := st.getIPLimit
		if publish {
			limit = st.pubIPLimit
		}
		return st.shared.spendIP(ctx, publish, key, limit)
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.storageErr != nil {
		return false, 0, errRendezvousStorageUnavailable
	}
	l, limit := st.getIP, st.getIPLimit
	if publish {
		l, limit = st.pubIP, st.pubIPLimit
	}
	if cnt, retry := l.peek(key); cnt >= limit {
		return true, retry, nil
	}
	l.spend(key)
	if err := st.persistLocked(); err != nil {
		st.storageErr = err
		return false, 0, err
	}
	return false, 0, nil
}

func (st *rendezvousStore) close() error {
	if st.storage == nil {
		return nil
	}
	return st.storage.Close()
}

// ConfigureRendezvousSnapshot switches the server to an explicitly configured
// single-writer JSON snapshot file. An empty path is rejected; New defaults to memory.
func (s *Server) ConfigureRendezvousSnapshot(path string) error {
	if s.leases != nil && s.leases.shared != nil {
		return errors.New("共享目录与本地快照不能同时启用")
	}
	if strings.TrimSpace(path) == "" {
		return errors.New("rendezvous snapshot path must not be empty")
	}
	storage, err := openJSONFileRendezvousStorage(path)
	if err != nil {
		return err
	}
	st, err := newRendezvousStoreWithStorage(func() time.Time { return s.now() }, storage, s.leases)
	if err != nil {
		return err
	}
	old := s.rendezvous
	s.rendezvous = st
	if old != nil {
		_ = old.close()
	}
	return nil
}

// Close releases the Rendezvous snapshot lock file and storage resources.
func (s *Server) Close() error {
	if s.rendezvous == nil {
		return nil
	}
	return s.rendezvous.close()
}
