package relay

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

type httpResult struct {
	response *http.Response
	err      error
}

func requestAsync(ctx context.Context, h *harness, method string, body io.Reader) <-chan httpResult {
	ch := make(chan httpResult, 1)
	go func() {
		resp, err := h.httpStreamRequest(ctx, method, body, map[string]string{"x-phone": "1"})
		ch <- httpResult{resp, err}
	}()
	return ch
}

func awaitResponse(t *testing.T, ch <-chan httpResult) *http.Response {
	t.Helper()
	select {
	case r := <-ch:
		if r.err != nil {
			t.Fatalf("downstream req: %v", r.err)
		}
		return r.response
	case <-time.After(5 * time.Second):
		t.Fatal("downstream req timed out")
		return nil
	}
}

func readBody(resp *http.Response) string {
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return string(b)
}

func expectNoStreams(t *testing.T, h *harness, id string) {
	t.Helper()
	for deadline := time.Now().Add(3 * time.Second); time.Now().Before(deadline); time.Sleep(5 * time.Millisecond) {
		inst := h.app.bridge.lookup(id)
		if inst == nil {
			return
		}
		inst.mu.Lock()
		n := len(inst.streams)
		inst.mu.Unlock()
		if n == 0 {
			return
		}
	}
	t.Fatalf("streams remained on %s", id)
}

func TestBridgeHTTPStreams(t *testing.T) {
	t.Parallel()
	t.Run("roundtrip strips hop-by-hop", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		c := h.attachOK(testID, testSecret)
		resCh := requestAsync(context.Background(), h, http.MethodGet, nil)
		f := c.expectControl("req")
		end := c.expectControl("end")
		h.check(end.ID == f.ID && f.Method == "GET" && f.URL == testHTTPStreamPath && f.Host == testID+testSuffix && headerMap(f.Headers)["x-phone"] == "1", "req/end: %+v %+v", f, end)
		c.sendControl(map[string]any{"t": "res", "id": f.ID, "status": 200, "statusText": "OK", "headers": [][]string{{"content-type", "text/plain"}, {"x-upstream", "yes"}, {"connection", "keep-alive"}, {"transfer-encoding", "chunked"}, {"content-length", "11"}}})
		c.sendChunk(chunkHTTPBody, f.ID, []byte("hello "))
		c.sendChunk(chunkHTTPBody, f.ID, []byte("world"))
		c.sendControl(map[string]any{"t": "fin", "id": f.ID})
		resp := awaitResponse(t, resCh)
		body := readBody(resp)
		h.check(resp.StatusCode == http.StatusOK && resp.Header.Get(transportHeader) == "bridge" && resp.Header.Get("content-type") == "text/plain" && resp.Header.Get("x-upstream") == "yes" && resp.Header.Get("content-length") == "" && body == "hello world", "resp: %d %q", resp.StatusCode, body)
	})
	t.Run("streams before fin", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		c := h.attachOK(testID, testSecret)
		resCh := requestAsync(context.Background(), h, http.MethodGet, nil)
		f := c.expectControl("req")
		_ = c.expectControl("end")
		c.sendControl(map[string]any{"t": "res", "id": f.ID, "status": 200, "headers": [][]string{{"content-type", "text/plain"}}})
		resp := awaitResponse(t, resCh)
		defer resp.Body.Close()
		c.sendChunk(chunkHTTPBody, f.ID, []byte("first"))
		first := make(chan []byte, 1)
		go func() {
			buf := make([]byte, 5)
			if _, err := io.ReadFull(resp.Body, buf); err == nil {
				first <- buf
			}
		}()
		select {
		case got := <-first:
			h.check(string(got) == "first", "first=%q", string(got))
		case <-time.After(3 * time.Second):
			t.Fatal("buffered until fin")
		}
		c.sendChunk(chunkHTTPBody, f.ID, []byte("-second"))
		c.sendControl(map[string]any{"t": "fin", "id": f.ID})
		rest, err := io.ReadAll(resp.Body)
		h.check(err == nil && string(rest) == "-second", "rest=%q err=%v", string(rest), err)
	})
	t.Run("uploads chunked body", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		c := h.attachOK(testID, testSecret)
		payload := strings.Repeat("x", 70000)
		resCh := requestAsync(context.Background(), h, http.MethodPost, strings.NewReader(payload))
		f := c.expectControl("req")
		h.check(f.Method == "POST", "method=%q", f.Method)
		var uploaded []byte
		for {
			ev := c.expect(5 * time.Second)
			if ev.control != nil {
				h.check(ev.control.T == "end" && ev.control.ID == f.ID, "ctrl: %+v", ev.control)
				break
			}
			h.check(ev.kind == chunkHTTPBody, "kind=%d", ev.kind)
			uploaded = append(uploaded, ev.payload...)
		}
		h.check(string(uploaded) == payload, "uploaded len=%d", len(uploaded))
		c.sendControl(map[string]any{"t": "res", "id": f.ID, "status": 200})
		c.sendControl(map[string]any{"t": "fin", "id": f.ID})
		resp := awaitResponse(t, resCh)
		_ = resp.Body.Close()
		h.check(resp.StatusCode == http.StatusOK, "status=%d", resp.StatusCode)
	})
	t.Run("head timeout fail and close release waiter", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, func(_ *Config, app *Server) { app.bridge.headTimeout = 150 * time.Millisecond })
		c := h.attachOK(testID, testSecret)
		r1 := requestAsync(context.Background(), h, http.MethodGet, nil)
		f1 := c.expectControl("req")
		_ = c.expectControl("end")
		resp1 := awaitResponse(t, r1)
		h.check(resp1.StatusCode == http.StatusGatewayTimeout && strings.Contains(readBody(resp1), errorCodeBridgeTimeout), "timeout")
		cf := c.expectControl("close")
		h.check(cf.ID == f1.ID && cf.Reason == "head-timeout", "close: %+v", cf)

		r2 := requestAsync(context.Background(), h, http.MethodGet, nil)
		f2 := c.expectControl("req")
		_ = c.expectControl("end")
		c.sendControl(map[string]any{"t": "fail", "id": f2.ID, "message": "connect ECONNREFUSED"})
		resp2 := awaitResponse(t, r2)
		h.check(resp2.StatusCode == http.StatusBadGateway && strings.Contains(readBody(resp2), errorCodeBridgeLost), "fail")

		r3 := requestAsync(context.Background(), h, http.MethodGet, nil)
		f3 := c.expectControl("req")
		_ = c.expectControl("end")
		c.sendControl(map[string]any{"t": "close", "id": f3.ID, "reason": "connector-cancelled"})
		resp3 := awaitResponse(t, r3)
		_ = resp3.Body.Close()
		h.check(resp3.StatusCode == http.StatusBadGateway, "close waiter")
	})
}

func TestBridgeWebSocketAndFrameLimits(t *testing.T) {
	t.Parallel()
	t.Run("bidirectional text binary and close", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		c := h.attachOK(testID, testSecret)
		phone, open := h.openSocket(c, "/ios/v1?token=once")
		defer func() { _ = phone.Close() }()
		h.check(open.URL == "/ios/v1?token=once" && open.Host == testID+testSuffix, "ws-open: %+v", open)
		_ = phone.WriteMessage(websocket.TextMessage, []byte(`{"t":"ping"}`))
		k, p := c.expectChunk()
		h.check(k == chunkWSText && string(p) == `{"t":"ping"}`, "up text")
		_ = phone.WriteMessage(websocket.BinaryMessage, []byte{1, 2})
		k, p = c.expectChunk()
		h.check(k == chunkWSBinary && bytes.Equal(p, []byte{1, 2}), "up bin")
		c.sendChunk(chunkWSText, open.ID, []byte(`{"t":"pong"}`))
		mt, p, err := phone.ReadMessage()
		h.check(err == nil && mt == websocket.TextMessage && string(p) == `{"t":"pong"}`, "down text")
		c.sendChunk(chunkWSBinary, open.ID, []byte{10, 11, 12})
		mt, p, err = phone.ReadMessage()
		h.check(err == nil && mt == websocket.BinaryMessage && bytes.Equal(p, []byte{10, 11, 12}), "down bin")
		c.sendControl(map[string]any{"t": "ws-close", "id": open.ID, "code": 4001, "reason": "bye"})
		_, _, err = phone.ReadMessage()
		var ce *websocket.CloseError
		h.check(errors.As(err, &ce) && ce.Code == 4001 && ce.Text == "bye", "close: %v", err)

		p2, o2 := h.openSocket(c, "/ios/v1")
		_ = p2.Close()
		cf := c.expectControl("close")
		h.check(cf.ID == o2.ID && cf.Reason == "downstream-closed", "phone close: %+v", cf)

		p3, o3 := h.openSocket(c, "/ios/v1")
		defer func() { _ = p3.Close() }()
		c.sendControl(map[string]any{"t": "close", "id": o3.ID, "reason": "connector-cancelled"})
		_, _, err = p3.ReadMessage()
		h.check(errors.As(err, &ce) && ce.Code == websocket.CloseNormalClosure && ce.Text == "connector-cancelled", "conn close: %v", err)
	})
	t.Run("accept timeout and ws-fail answer 502", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, func(_ *Config, app *Server) { app.bridge.wsOpenTimeout = 150 * time.Millisecond })
		c := h.attachOK(testID, testSecret)
		done := make(chan struct{})
		go func() { h.dialRefused("/ios/v1", http.StatusBadGateway); close(done) }()
		o1 := c.expectControl("ws-open")
		<-done
		cf := c.expectControl("close")
		h.check(cf.ID == o1.ID && cf.Reason == "ws-open-timeout", "timeout close: %+v", cf)

		done2 := make(chan struct{})
		go func() { h.dialRefused("/ios/v1", http.StatusBadGateway); close(done2) }()
		o2 := c.expectControl("ws-open")
		c.sendControl(map[string]any{"t": "ws-fail", "id": o2.ID, "message": "404 not-found"})
		<-done2
	})
	t.Run("frame at 10 MiB limit and oversized rejected", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		c := h.attachOK(testID, testSecret)
		phone, _ := h.openSocket(c, "/ios/v1")
		payload := bytes.Repeat([]byte{'a'}, maxDownstreamFrameBytes)
		h.check(phone.WriteMessage(websocket.BinaryMessage, payload) == nil, "write 10MiB")
		k, chunk := c.expectChunk()
		h.check(k == chunkWSBinary && bytes.Equal(chunk, payload), "10MiB mismatch")
		_ = phone.Close()
		h.check(c.expectControl("close").Reason == "downstream-closed", "close")
		expectNoStreams(t, h, testID)

		p2, _ := h.openSocket(c, "/ios/v1")
		defer func() { _ = p2.Close() }()
		_ = p2.WriteMessage(websocket.BinaryMessage, bytes.Repeat([]byte{'a'}, maxDownstreamFrameBytes+1))
		h.check(c.expectControl("close").Reason == "downstream-closed", "oversized close")
		_, _, err := p2.ReadMessage()
		var ce *websocket.CloseError
		h.check(err != nil && (!errors.As(err, &ce) || ce.Code == websocket.CloseMessageTooBig), "oversized err: %v", err)
		expectNoStreams(t, h, testID)
	})
}

func TestBridgeReplacementLimitsPathsAndConnectorAuth(t *testing.T) {
	t.Parallel()
	t.Run("replaces connector and aborts in-flight head/body", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, nil)
		first := h.attachOK(testID, testSecret)
		hung := requestAsync(context.Background(), h, http.MethodGet, nil)
		inFlight := first.expectControl("req")
		_ = first.expectControl("end")

		second := h.attachOK(testID, testSecret)
		first.expectClose(websocket.CloseNormalClosure, "replaced")
		rHung := awaitResponse(t, hung)
		h.check(rHung.StatusCode == http.StatusBadGateway && strings.Contains(readBody(rHung), errorCodeBridgeLost), "hung 502")

		fresh := requestAsync(context.Background(), h, http.MethodGet, nil)
		f := second.expectControl("req")
		h.check(f.ID == inFlight.ID+1, "id advance")
		_ = second.expectControl("end")
		second.sendControl(map[string]any{"t": "res", "id": f.ID, "status": 200})
		second.sendChunk(chunkHTTPBody, f.ID, []byte("part"))
		resp := awaitResponse(t, fresh)
		defer resp.Body.Close()
		head := make([]byte, 4)
		_, err := io.ReadFull(resp.Body, head)
		h.check(err == nil && string(head) == "part", "head=%q %v", string(head), err)
		_ = h.attachOK(testID, testSecret)
		second.expectClose(websocket.CloseNormalClosure, "replaced")
		_, err = io.ReadAll(resp.Body)
		h.check(err != nil, "mid-body replacement must abort stream")
	})
	t.Run("stream limit and non-whitelisted paths", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, func(_ *Config, app *Server) { app.bridge.maxStreams = 2; app.bridge.headTimeout = 5 * time.Second })
		c := h.attachOK(testID, testSecret)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		for i := 0; i < 2; i++ {
			requestAsync(ctx, h, http.MethodGet, nil)
			_ = c.expectControl("req")
			_ = c.expectControl("end")
		}
		h.expectError(h.call(http.MethodGet, testHTTPStreamPath, callOptions{}), http.StatusTooManyRequests, errorCodeStreamLimit, "3rd HTTP")
		h.dialRefused("/ios/v1", http.StatusTooManyRequests)
		for _, tc := range []struct{ m, p, host string }{
			{http.MethodGet, "/", testID + testSuffix}, {http.MethodGet, "/ios/v1", testID + testSuffix},
			{http.MethodPost, "/ios/v1", testID + testSuffix}, {http.MethodGet, "/ios/v1/", testID + testSuffix},
			{http.MethodGet, "/ios", testID + testSuffix}, {http.MethodGet, "/ios/v1?token=x", testID + testSuffix},
			{http.MethodGet, "/ios/v1", "relay.test"}, {http.MethodGet, "/ios/v1", "0123456789abcde" + testSuffix},
			{http.MethodGet, "/ios/v1", "0123456789ABCDEF" + testSuffix}, {http.MethodGet, "/ios/v1", secondID + ".relay.test.evil.test"},
		} {
			h.expectError(h.call(tc.m, tc.p, callOptions{host: tc.host}), http.StatusNotFound, "not-found", tc.p)
		}
		h.dialRefused("/nope", http.StatusNotFound)
		c.silent(100 * time.Millisecond)
	})
	t.Run("connector auth bearer-only and attach rate limits", func(t *testing.T) {
		t.Parallel()
		h := newHarness(t, func(_ *Config, app *Server) { freezeRateWindows(app) })
		c, st := h.attach(testID, testSecret)
		h.check(c == nil && st == http.StatusForbidden, "unknown id")
		h.claimOK(testID, testSecret)
		for _, bad := range []struct{ id, sec string }{{testID, otherSecret}, {testID, ""}, {"NOT-AN-ID", testSecret}} {
			bc, bst := h.attach(bad.id, bad.sec)
			h.check(bc == nil && bst == http.StatusForbidden, "bad cred %s", bad.id)
		}
		h.expectError(h.call(http.MethodGet, connectorPath+"?id="+testID, callOptions{header: map[string]string{"authorization": "Bearer " + testSecret}}), http.StatusNotFound, "not-found", "non-ws")
		for i := 0; i < rateIDLimit; i++ {
			ok, st := h.attachWith(testID, testSecret, http.Header{"X-Relay-Bridge-Attach": []string{"0"}})
			h.check(ok != nil, "attach %d: %d", i+1, st)
		}
		over, st := h.attach(testID, testSecret)
		h.check(over == nil && st == http.StatusTooManyRequests, "rate limit per id: %d", st)

		h2 := newHarness(t, func(_ *Config, app *Server) { freezeRateWindows(app) })
		ids := make([]string, rateIPLimit+1)
		for i := range ids {
			ids[i] = fmt.Sprintf("%016d", i)
			h2.expectStatus(h2.call(http.MethodPut, claimPath, callOptions{body: claimBody(ids[i], testSecret, testSecret), header: map[string]string{"x-real-ip": "10.1.0." + strconv.Itoa(i)}}), http.StatusOK, ids[i])
		}
		spoof := func(i int) http.Header {
			return http.Header{"X-Forwarded-For": []string{"10.2.0." + strconv.Itoa(i) + ", 198.51.100.88"}}
		}
		for i := 0; i < rateIPLimit; i++ {
			ok, st := h2.attachWith(ids[i], testSecret, spoof(i))
			h2.check(ok != nil, "spoof %d: %d", i+1, st)
		}
		over2, st2 := h2.attachWith(ids[rateIPLimit], testSecret, spoof(rateIPLimit))
		h2.check(over2 == nil && st2 == http.StatusTooManyRequests, "spoof over: %d", st2)
	})
	t.Run("downstream close code mapping", func(t *testing.T) {
		t.Parallel()
		for code, want := range map[int]int{
			1000: 1000, 1001: 1001, 1003: 1003, 1007: 1007, 1011: 1011, 1014: 1014, 3000: 3000, 4001: 4001, 4999: 4999,
			1004: 1011, 1005: 1011, 1006: 1011, 1015: 1011, 999: 1011, 5000: 1011,
		} {
			if got := downstreamCloseCode(code); got != want {
				t.Fatalf("code %d -> %d want %d", code, got, want)
			}
		}
	})
}

func TestBridgeSlowDownstreamDoesNotBlockConnectorOrHealthyStream(t *testing.T) {
	t.Parallel()
	h := newHarness(t, nil)

	// Verify queue-depth overflow aborts immediately without blocking push.
	isolated := newWSStream(99, nil)
	for i := 0; i < streamQueueDepth; i++ {
		isolated.push(chunkWSText, []byte("x"))
	}
	isolated.push(chunkWSText, []byte("overflow"))
	select {
	case ev := <-isolated.abort:
		h.check(ev.reason == "downstream-slow", "isolated abort: %+v", ev)
	default:
		t.Fatal("expected downstream-slow abort when queue depth exceeded")
	}

	c := h.attachOK(testID, testSecret)
	slowPhone, slowOpen := h.openSocket(c, "/ios/v1")
	defer func() { _ = slowPhone.Close() }()
	healthyPhone, healthyOpen := h.openSocket(c, "/ios/v1")
	defer func() { _ = healthyPhone.Close() }()

	// Deterministically exceed the slow stream's queued byte cap without relying on OS TCP buffer sizing.
	inst := h.app.bridge.lookup(testID)
	slowStream := inst.get(slowOpen.ID, inst.current()).(*wsStream)
	slowStream.queuedBytes.Store(maxStreamQueuedBytes)
	c.sendChunk(chunkWSText, slowOpen.ID, []byte(`{"t":"ev","seq":1}`))

	// A healthy sibling stream must still deliver immediately.
	c.sendChunk(chunkWSText, healthyOpen.ID, []byte(`{"t":"pong","ts":1}`))
	_ = healthyPhone.SetReadDeadline(time.Now().Add(3 * time.Second))
	mt, got, err := healthyPhone.ReadMessage()
	h.check(err == nil && mt == websocket.TextMessage && string(got) == `{"t":"pong","ts":1}`, "healthy stream blocked: %v %q", err, string(got))

	// Slow stream should be closed with downstream-slow reason.
	_ = slowPhone.SetReadDeadline(time.Now().Add(3 * time.Second))
	for {
		if _, _, err := slowPhone.ReadMessage(); err != nil {
			var ce *websocket.CloseError
			h.check(errors.As(err, &ce) && ce.Text == "downstream-slow", "slow close err: %v", err)
			break
		}
	}
}
