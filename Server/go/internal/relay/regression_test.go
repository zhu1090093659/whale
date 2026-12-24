package relay

import (
	"bytes"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/netutil"
)

// CE-01 (GO-01): serveDownstreamSocket closes stream.ended on exit so blocked push unblocks.
func TestRegressionCE01_FullQueuePushUnblocksWhenDownstreamExits(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	c := h.attachOK(testID, testSecret)
	wsDown, open := h.openSocket(c, downstreamPath)
	inst := h.app.bridge.lookup(testID)
	ws := inst.get(open.ID, inst.current()).(*wsStream)
	done := make(chan struct{})
	go func() {
		for i := 0; i < streamQueueDepth+8; i++ {
			ws.push(chunkWSBinary, []byte("burst"))
		}
		close(done)
	}()
	_ = wsDown.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("CE-01 deadlock: wsStream.push blocked after downstream exit")
	}
}

// CE-04 (GO-02) + PF-14: 10 MiB+5 frame limit, random encodeChunk/decodeChunk roundtrip, RFC 6455 UTF-8 close truncation.
func TestRegressionCE04_AndPF14_MaxFrame10MiBAndCloseReasonUTF8Truncation(t *testing.T) {
	t.Parallel()
	if maxFrameBytes != (10<<20)+5 {
		t.Fatalf("maxFrameBytes=%d", maxFrameBytes)
	}
	rng := rand.New(rand.NewPCG(1403, 1404))
	kinds := []byte{chunkHTTPBody, chunkWSBinary, chunkWSText}
	for _, sz := range []int{0, 1, 5, 17, 4096, 65536, maxDownstreamFrameBytes} {
		kind, id, payload := kinds[rng.IntN(len(kinds))], rng.Uint32(), make([]byte, sz)
		if sz > 0 {
			payload[0], payload[sz-1] = byte(rng.IntN(256)), byte(rng.IntN(256))
		}
		frame := encodeChunk(kind, id, payload)
		gk, gid, gp, ok := decodeChunk(frame)
		if len(frame) > maxFrameBytes || !ok || gk != kind || gid != id || !bytes.Equal(gp, payload) {
			t.Fatalf("roundtrip failed for size=%d", sz)
		}
	}
	for _, r := range []string{strings.Repeat("a", 200), strings.Repeat("中", 60), strings.Repeat("😀", 40), "prefix-" + strings.Repeat("汉😀", 40), "valid\xff\xfe" + strings.Repeat("x", 150)} {
		tr := truncateUTF8(r, maxCloseReasonBytes)
		if len(tr) > maxCloseReasonBytes || !utf8.ValidString(tr) || len(websocket.FormatCloseMessage(websocket.CloseNormalClosure, tr)) > 125 {
			t.Fatalf("bad truncation: %q", tr)
		}
	}
}

// CE-07 (GO-03): release evicts active connector and blocks re-attach (403) until re-claimed.
func TestRegressionCE07_ReleaseEvictsConnectorAndBlocksReattach(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)
	c := h.attachOK(testID, testSecret)
	if inst := h.app.bridge.lookup(testID); inst == nil || inst.current() == nil {
		t.Fatal("expected attached connector")
	}
	h.expectStatus(h.call(http.MethodPost, releasePath, callOptions{body: map[string]any{"id": testID, "secret": testSecret}}), http.StatusOK, "release")
	c.expectClose(websocket.CloseNormalClosure, "lease-released")
	if _, st := h.attach(testID, testSecret); st != http.StatusForbidden {
		t.Fatalf("reattach after release want 403, got %d", st)
	}
	_ = h.attachOK(testID, testSecret).conn.Close()
}

// CE-20 (GO-04) + PF-15: quota monotonic day, stale pruning, idle bridge.instances cleanup, clientIP parity.
func TestRegressionCE20_AndPF15_QuotaMonotonicIdleCleanupAndClientIPParity(t *testing.T) {
	t.Parallel()
	clock := &testClock{now: time.Date(2026, 11, 5, 12, 0, 0, 0, time.UTC)}
	l := newQuotaLedger(clock.Now)
	l.set(testID, LeaseQuota{StreamLimit: 4, DailyBytes: 100})
	l.record(testID, 100)
	if l.admit(testID, 0, 64) != errQuotaExceeded {
		t.Fatal("expected exceeded")
	}
	clock.Advance(-48 * time.Hour)
	if l.admit(testID, 0, 64) != errQuotaExceeded {
		t.Fatal("backward jump reset quota")
	}
	clock.Advance(72 * time.Hour)
	if l.admit(testID, 0, 64) != nil {
		t.Fatal("next UTC day did not reset")
	}
	for i := 0; i < quotaSweepThreshold+50; i++ {
		l.set("old-"+string(rune('a'+i%26))+"-"+string(rune('0'+i%10))+string(rune('0'+(i/10)%10))+string(rune('0'+(i/100)%10)), LeaseQuota{StreamLimit: 1, DailyBytes: 10})
	}
	clock.Advance(72 * time.Hour)
	l.set("fresh-instance", LeaseQuota{StreamLimit: 1, DailyBytes: 10})
	l.mu.Lock()
	rem := len(l.entries)
	l.mu.Unlock()
	if rem > 5 {
		t.Fatalf("stale entries remaining=%d", rem)
	}

	h := newHarness(t, nil)
	conn := h.attachOK(testID, testSecret)
	_ = conn.conn.Close()
	for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline) && h.app.bridge.lookup(testID) != nil; time.Sleep(5 * time.Millisecond) {
	}
	if h.app.bridge.lookup(testID) != nil {
		t.Fatal("idle instance not cleaned up")
	}
	for _, remote := range []string{"127.0.0.1:4000", "[::1]:4000", "[::ffff:127.0.0.1]:4000", "203.0.113.1:4000", ""} {
		req := httptest.NewRequest(http.MethodPut, claimPath, nil)
		req.RemoteAddr = remote
		req.Header.Set("X-Forwarded-For", "10.0.0.1, 198.51.100.77")
		req.Header.Set("CF-Connecting-IP", "192.0.2.9")
		if got, want := clientIP(req), netutil.ClientIP(req); got != want {
			t.Fatalf("clientIP(%q)=%q != %q", remote, got, want)
		}
	}
}
