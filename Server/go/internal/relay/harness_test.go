package relay

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/obs"
)

const (
	testSuffix         = ".relay.test"
	testID             = "0123456789abcdef"
	secondID           = "fedcba9876543210"
	testSecret         = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFG"
	otherSecret        = "AAAABBBBCCCCDDDDEEEEFFFFGGGGHHHHIIIIJJJJKKK"
	testHTTPStreamPath = "/__test/http-stream"
)

type harness struct {
	t      *testing.T
	cfg    *Config
	app    *Server
	leases *LeaseStore
	server *httptest.Server
}

func newHarness(t *testing.T, tune func(*Config, *Server)) *harness {
	t.Helper()
	return newHarnessWithDB(t, ":memory:", tune)
}

func newHarnessWithDB(t *testing.T, databasePath string, tune func(*Config, *Server)) *harness {
	t.Helper()
	cfg := &Config{
		DatabasePath: databasePath, Host: "127.0.0.1", Port: 0,
		PublicSuffix: testSuffix, ConnectorURL: "wss://relay.test/__relay/connector",
	}
	leases, err := OpenLeases(databasePath)
	if err != nil {
		t.Fatalf("open leases: %v", err)
	}
	app := New(cfg, leases, obs.New(io.Discard, io.Discard))
	if tune != nil {
		tune(cfg, app)
	}
	mux := http.NewServeMux()
	mux.Handle("/", app)
	mux.HandleFunc(testHTTPStreamPath, func(w http.ResponseWriter, r *http.Request) {
		id, ok := cfg.instanceOfHost(r.Host)
		if !ok {
			writeJSON(w, http.StatusNotFound, errorBody("not-found"))
			return
		}
		inst := app.bridge.lookup(id)
		if inst == nil {
			writeJSON(w, http.StatusBadGateway, errorBody(errorCodeConnectorOffline))
			return
		}
		app.serveDownstreamHTTP(w, r, inst)
	})
	srv := httptest.NewServer(mux)
	h := &harness{t: t, cfg: cfg, app: app, leases: leases, server: srv}
	t.Cleanup(func() { srv.Close(); _ = leases.Close() })
	return h
}

type callOptions struct {
	host   string
	body   any
	header map[string]string
}
type callResult struct {
	status int
	header http.Header
	raw    []byte
	body   map[string]any
}

func (h *harness) call(method, path string, opts callOptions) callResult {
	h.t.Helper()
	var body io.Reader
	ct := ""
	switch v := opts.body.(type) {
	case nil:
	case string:
		body, ct = strings.NewReader(v), "application/json"
	default:
		p, err := json.Marshal(v)
		if err != nil {
			h.t.Fatalf("marshal: %v", err)
		}
		body, ct = bytes.NewReader(p), "application/json"
	}
	req, err := http.NewRequest(method, h.server.URL+path, body)
	if err != nil {
		h.t.Fatalf("new req: %v", err)
	}
	req.Host = opts.host
	if req.Host == "" {
		req.Host = testID + testSuffix
	}
	if ct != "" {
		req.Header.Set("content-type", ct)
	}
	for k, v := range opts.header {
		req.Header.Set(k, v)
	}
	resp, err := h.server.Client().Do(req)
	if err != nil {
		h.t.Fatalf("%s %s: %v", method, path, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	res := callResult{status: resp.StatusCode, header: resp.Header, raw: raw, body: map[string]any{}}
	if len(raw) > 0 {
		var dec map[string]any
		if json.Unmarshal(raw, &dec) == nil {
			res.body = dec
		}
	}
	return res
}

func (h *harness) expectStatus(res callResult, want int, label string) {
	h.t.Helper()
	if res.status != want {
		h.t.Fatalf("%s: status=%d want=%d body=%s", label, res.status, want, string(res.raw))
	}
}

func (h *harness) check(cond bool, format string, args ...any) {
	h.t.Helper()
	if !cond {
		h.t.Fatalf(format, args...)
	}
}

func (h *harness) dialRefused(path string, wantStatus int) {
	h.t.Helper()
	conn, st, err := h.dialDownstream(path)
	if conn != nil {
		_ = conn.Close()
	}
	h.check(err != nil && st == wantStatus, "dial %s: st=%d err=%v want %d", path, st, err, wantStatus)
}

func (h *harness) expectError(res callResult, wantStatus int, wantCode, label string) {
	h.t.Helper()
	h.expectStatus(res, wantStatus, label)
	if code, _ := res.body["error"].(string); code != wantCode {
		h.t.Fatalf("%s: error=%q want=%q body=%s", label, code, wantCode, string(res.raw))
	}
}

func claimBody(id, secret, newSecret string) map[string]any {
	b := map[string]any{"id": id, "secret": secret, "origin": map[string]any{"port": 47821}}
	if newSecret != "" {
		b["new_secret"] = newSecret
	}
	return b
}

func (h *harness) claimOK(id, secret string) callResult {
	h.t.Helper()
	res := h.call(http.MethodPut, claimPath, callOptions{body: claimBody(id, secret, secret)})
	h.expectStatus(res, http.StatusOK, "claim "+id)
	return res
}

func (h *harness) attach(id, secret string) (*fakeConnector, int) {
	h.t.Helper()
	return h.attachWith(id, secret, nil)
}

func (h *harness) attachWith(id, secret string, extra http.Header) (*fakeConnector, int) {
	h.t.Helper()
	hdr := extra.Clone()
	if hdr == nil {
		hdr = http.Header{}
	}
	if secret != "" {
		hdr.Set("authorization", "Bearer "+secret)
	}
	var prev *connectorSocket
	if inst := h.app.bridge.lookup(id); inst != nil {
		prev = inst.current()
	}
	conn, resp, err := websocket.DefaultDialer.Dial(wsURL(h.server.URL)+connectorPath+"?id="+url.QueryEscape(id), hdr)
	status := 0
	if resp != nil {
		status = resp.StatusCode
		_ = resp.Body.Close()
	}
	if err != nil {
		return nil, status
	}
	c := &fakeConnector{t: h.t, conn: conn, events: make(chan bridgeEvent, 256), closed: make(chan struct{}), closeAt: make(chan *websocket.CloseError, 1)}
	h.t.Cleanup(func() { _ = conn.Close() })
	go c.read()
	for deadline := time.Now().Add(2 * time.Second); time.Now().Before(deadline); time.Sleep(time.Millisecond) {
		if inst := h.app.bridge.lookup(id); inst != nil && inst.current() != nil && inst.current() != prev {
			break
		}
	}
	return c, status
}

func (h *harness) attachOK(id, secret string) *fakeConnector {
	h.t.Helper()
	h.claimOK(id, secret)
	c, status := h.attach(id, secret)
	if c == nil {
		h.t.Fatalf("attach failed: %d", status)
	}
	return c
}

func (h *harness) dialDownstream(path string) (*websocket.Conn, int, error) {
	h.t.Helper()
	conn, resp, err := websocket.DefaultDialer.Dial(wsURL(h.server.URL)+path, http.Header{"Host": []string{testID + testSuffix}})
	status := 0
	if resp != nil {
		status = resp.StatusCode
		_ = resp.Body.Close()
	}
	return conn, status, err
}

func (h *harness) openSocket(c *fakeConnector, path string) (*websocket.Conn, controlFrame) {
	h.t.Helper()
	type res struct {
		conn   *websocket.Conn
		status int
		err    error
	}
	ch := make(chan res, 1)
	go func() { conn, st, err := h.dialDownstream(path); ch <- res{conn, st, err} }()
	open := c.expectControl("ws-open")
	c.sendControl(map[string]any{"t": "ws-accept", "id": open.ID})
	select {
	case r := <-ch:
		if r.err != nil {
			h.t.Fatalf("downstream dial failed: %v (status %d)", r.err, r.status)
		}
		return r.conn, open
	case <-time.After(5 * time.Second):
		h.t.Fatal("downstream dial timed out")
		return nil, controlFrame{}
	}
}

func (h *harness) httpStreamRequest(ctx context.Context, method string, body io.Reader, header map[string]string) (*http.Response, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	req, err := http.NewRequestWithContext(ctx, method, h.server.URL+testHTTPStreamPath, body)
	if err != nil {
		return nil, err
	}
	req.Host = testID + testSuffix
	for k, v := range header {
		req.Header.Set(k, v)
	}
	return h.server.Client().Do(req)
}

func wsURL(u string) string { return "ws" + strings.TrimPrefix(u, "http") }

func freezeRateWindows(app *Server) {
	fixed := func() time.Time { return time.Unix(1_700_000_010, 0) }
	app.claimLimits.ip.now, app.claimLimits.id.now = fixed, fixed
	app.attachLimits.ip.now, app.attachLimits.id.now = fixed, fixed
}

type bridgeEvent struct {
	control *controlFrame
	kind    byte
	payload []byte
}

type fakeConnector struct {
	t       *testing.T
	conn    *websocket.Conn
	events  chan bridgeEvent
	closed  chan struct{}
	closeAt chan *websocket.CloseError
	writeMu sync.Mutex
}

func (c *fakeConnector) read() {
	defer close(c.closed)
	for {
		mt, payload, err := c.conn.ReadMessage()
		if err != nil {
			var ce *websocket.CloseError
			if errors.As(err, &ce) {
				select {
				case c.closeAt <- ce:
				default:
				}
			}
			return
		}
		if mt == websocket.TextMessage {
			var f controlFrame
			if json.Unmarshal(payload, &f) == nil {
				c.events <- bridgeEvent{control: &f}
			}
		} else if mt == websocket.BinaryMessage {
			if kind, _, chunk, ok := decodeChunk(payload); ok {
				c.events <- bridgeEvent{kind: kind, payload: chunk}
			}
		}
	}
}

func (c *fakeConnector) send(mt int, payload []byte) {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	_ = c.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if err := c.conn.WriteMessage(mt, payload); err != nil {
		c.t.Logf("connector write: %v", err)
	}
}

func (c *fakeConnector) sendControl(frame map[string]any) {
	c.t.Helper()
	p, err := json.Marshal(frame)
	if err != nil {
		c.t.Fatalf("marshal control: %v", err)
	}
	c.send(websocket.TextMessage, p)
}

func (c *fakeConnector) sendChunk(kind byte, id uint32, payload []byte) {
	c.send(websocket.BinaryMessage, encodeChunk(kind, id, payload))
}

func (c *fakeConnector) expect(timeout time.Duration) bridgeEvent {
	c.t.Helper()
	select {
	case ev := <-c.events:
		return ev
	case <-time.After(timeout):
		c.t.Fatalf("connector event timeout (%s)", timeout)
		return bridgeEvent{}
	}
}

func (c *fakeConnector) expectControl(verb string) controlFrame {
	c.t.Helper()
	ev := c.expect(3 * time.Second)
	if ev.control == nil || ev.control.T != verb {
		c.t.Fatalf("want control %q, got %+v", verb, ev)
	}
	return *ev.control
}

func (c *fakeConnector) expectChunk() (byte, []byte) {
	c.t.Helper()
	ev := c.expect(3 * time.Second)
	if ev.control != nil {
		c.t.Fatalf("want chunk, got control %q", ev.control.T)
	}
	return ev.kind, ev.payload
}

func (c *fakeConnector) expectClose(code int, reason string) {
	c.t.Helper()
	select {
	case ce := <-c.closeAt:
		if ce.Code != code || ce.Text != reason {
			c.t.Fatalf("close=%d %q want=%d %q", ce.Code, ce.Text, code, reason)
		}
	case <-time.After(3 * time.Second):
		c.t.Fatal("close frame timed out")
	}
}

func (c *fakeConnector) silent(window time.Duration) {
	c.t.Helper()
	select {
	case ev := <-c.events:
		c.t.Fatalf("unexpected frame: %+v", ev)
	case <-time.After(window):
	}
}

func headerMap(pairs [][]string) map[string]string {
	out := map[string]string{}
	for _, p := range pairs {
		if len(p) == 2 {
			out[strings.ToLower(p[0])] = p[1]
		}
	}
	return out
}

func keysOf(body map[string]any) []string {
	out := make([]string, 0, len(body))
	for k := range body {
		out = append(out, k)
	}
	return out
}

func sameKeys(keys []string, want ...string) bool {
	if len(keys) != len(want) {
		return false
	}
	seen := map[string]bool{}
	for _, k := range keys {
		seen[k] = true
	}
	for _, k := range want {
		if !seen[k] {
			return false
		}
	}
	return true
}
