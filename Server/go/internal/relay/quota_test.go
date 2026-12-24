package relay

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"dsh/accountservice/internal/obs"
)

type testClock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *testClock) Now() time.Time          { c.mu.Lock(); defer c.mu.Unlock(); return c.now }
func (c *testClock) Advance(d time.Duration) { c.mu.Lock(); c.now = c.now.Add(d); c.mu.Unlock() }

func newTestInstance(t *testing.T, id string, now func() time.Time) (*bridge, *instance) {
	t.Helper()
	b := newBridge(obs.New(io.Discard, io.Discard), now)
	inst := b.instanceFor(id)
	inst.connector = &connectorSocket{id: id}
	return b, inst
}

func TestQuotaForTier(t *testing.T) {
	if q, ok := quotaForTier(tierPlus); !ok || q.StreamLimit != 64 || q.DailyBytes != 2<<30 {
		t.Fatalf("plus: %+v %v", q, ok)
	}
	if q, ok := quotaForTier(tierPro); !ok || q.StreamLimit != 128 || q.DailyBytes != 8<<30 {
		t.Fatalf("pro: %+v %v", q, ok)
	}
	if q, ok := quotaForTier(tierFree); ok || q != (LeaseQuota{}) {
		t.Fatalf("free: %+v %v", q, ok)
	}
	if _, ok := quotaForTier("enterprise"); ok {
		t.Fatal("unknown tier should not be paid")
	}
}

func TestQuotaStreamCeilingsPerTier(t *testing.T) {
	plusB, plus := newTestInstance(t, testID, time.Now)
	plusB.setQuota(testID, LeaseQuota{StreamLimit: plusStreamLimit, DailyBytes: plusDailyBytes})
	for i := 0; i < int(plusStreamLimit); i++ {
		if _, err := plus.begin(streamSocket); err != nil {
			t.Fatalf("plus %d: %v", i, err)
		}
	}
	if _, err := plus.begin(streamSocket); !errors.Is(err, errQuotaExceeded) {
		t.Fatalf("plus over: %v", err)
	}
	proB, pro := newTestInstance(t, secondID, time.Now)
	proB.setQuota(secondID, LeaseQuota{StreamLimit: proStreamLimit, DailyBytes: proDailyBytes})
	for i := 0; i < int(proStreamLimit); i++ {
		if _, err := pro.begin(streamSocket); err != nil {
			t.Fatalf("pro %d: %v", i, err)
		}
	}
	if _, err := pro.begin(streamSocket); !errors.Is(err, errQuotaExceeded) {
		t.Fatalf("pro over: %v", err)
	}
	if s, _, _ := plusB.quotas.snapshot(testID); s != plusStreamLimit {
		t.Fatalf("plus quota corrupted: %d", s)
	}
}

func TestQuotaLegacyLimitKeepsStreamLimitCode(t *testing.T) {
	b, legacy := newTestInstance(t, testID, time.Now)
	for i := 0; i < b.maxStreams; i++ {
		if _, err := legacy.begin(streamSocket); err != nil {
			t.Fatalf("legacy %d: %v", i, err)
		}
	}
	if _, err := legacy.begin(streamSocket); !errors.Is(err, errStreamLimit) {
		t.Fatalf("want errStreamLimit, got %v", err)
	}
}

func TestStreamRefusalCodes(t *testing.T) {
	for _, tc := range []struct {
		err    error
		status int
		code   string
	}{
		{errStreamLimit, http.StatusTooManyRequests, errorCodeStreamLimit},
		{errQuotaExceeded, http.StatusTooManyRequests, errorCodeQuotaExceeded},
		{errNoConnector, http.StatusBadGateway, errorCodeConnectorOffline},
	} {
		rec := httptest.NewRecorder()
		writeStreamRefusal(rec, tc.err)
		var body map[string]any
		_ = json.Unmarshal(rec.Body.Bytes(), &body)
		if rec.Code != tc.status || body["error"] != tc.code {
			t.Fatalf("%v -> %d %v", tc.err, rec.Code, body)
		}
	}
}

func TestDailyQuotaResetsAtUTCMidnight(t *testing.T) {
	clock := &testClock{now: time.Date(2026, 11, 2, 23, 59, 0, 0, time.UTC)}
	l := newQuotaLedger(clock.Now)
	l.set(testID, LeaseQuota{StreamLimit: 4, DailyBytes: 100})
	l.record(testID, 60)
	if err := l.admit(testID, 0, 64); err != nil {
		t.Fatalf("under limit: %v", err)
	}
	l.record(testID, 40)
	if err := l.admit(testID, 0, 64); !errors.Is(err, errQuotaExceeded) {
		t.Fatalf("at limit: %v", err)
	}
	l.record(testID, 10)
	if _, _, used := l.snapshot(testID); used != 110 {
		t.Fatalf("used=%d want 110", used)
	}
	clock.Advance(time.Minute)
	if err := l.admit(testID, 0, 64); err != nil {
		t.Fatalf("after midnight: %v", err)
	}
	if _, _, used := l.snapshot(testID); used != 0 {
		t.Fatalf("used=%d want 0", used)
	}
}

func TestQuotaRefreshKeepsDailyUsage(t *testing.T) {
	l := newQuotaLedger(time.Now)
	l.set(testID, LeaseQuota{StreamLimit: plusStreamLimit, DailyBytes: plusDailyBytes})
	l.record(testID, 512)
	l.set(testID, LeaseQuota{StreamLimit: proStreamLimit, DailyBytes: proDailyBytes})
	if s, d, u := l.snapshot(testID); s != proStreamLimit || d != proDailyBytes || u != 512 {
		t.Fatalf("got (%d,%d,%d)", s, d, u)
	}
}

func TestQuotaUnknownInstanceKeepsNoEntry(t *testing.T) {
	l := newQuotaLedger(time.Now)
	if err := l.admit("0000000000000000", 0, 64); err != nil {
		t.Fatalf("unknown: %v", err)
	}
	l.record("0000000000000000", 10)
	if len(l.entries) != 0 {
		t.Fatalf("entries=%d", len(l.entries))
	}
}
