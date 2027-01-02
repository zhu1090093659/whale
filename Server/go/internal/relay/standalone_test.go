package relay

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"dsh/accountservice/internal/obs"
)

var privateID = PrivateIdentity{InstanceID: "12345678abcdef0012345678abcdef00", PublicOrigin: "wss://relay.example.org:8848"}

const authority = "relay.example.org:8848"

func TestStandaloneOrigin(t *testing.T) {
	for raw, want := range map[string]string{"wss://Relay.Example.ORG:443": "wss://relay.example.org", "wss://203.0.113.10:8848": "wss://203.0.113.10:8848", "wss://[2001:0db8::1]:443": "wss://[2001:db8::1]"} {
		if got, err := PublicOrigin(raw); err != nil || got != want {
			t.Errorf("normalize %s: %s %v", raw, got, err)
		}
	}
	for _, raw := range []string{
		"", "ws://example.org", "wss://example.org/", "wss://example.org/ios/v1",
		"wss://example.org?", "wss://example.org#", "wss://user@example.org", "wss://127.1",
		"wss://127.0.0.1", "wss://[::ffff:127.0.0.1]", "wss://[::]", "wss://localhost",
		"wss://test.localhost", "wss://relay.chatwithai.icu", "wss://a.RELAY.chatwithai.icu:4321", "wss://a.dsh-market.com",
		"wss://a.dsh-market.com.", "wss://0.0.0.0", "wss://[fe80::1%25foo]", "wss://a..test",
		"wss://bad_.name", "wss://example.org:0", "wss://example.org:65536", "wss://example.org:",
		"wss://0.1.2.3", "wss://250.1.2.3", "wss://[::2]",
	} {
		if _, err := PublicOrigin(raw); err == nil {
			t.Errorf("accepted %q", raw)
		}
	}
}

func newPrivate(t *testing.T, max int) (*Standalone, *harness) {
	t.Helper()
	app, err := OpenStandalone(filepath.Join(t.TempDir(), "test.sqlite"), privateID, max, true, obs.New(io.Discard, io.Discard))
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewTLSServer(app)
	t.Cleanup(func() { srv.Close(); _ = app.Close() })
	return app, &harness{t: t, app: app.core, server: srv}
}

func TestStandaloneConcurrentInvitationPersistenceAndCapacity(t *testing.T) {
	path := filepath.Join(t.TempDir(), "private.sqlite")
	logger := obs.New(io.Discard, io.Discard)
	app, err := OpenStandalone(path, privateID, 1, true, logger)
	if err != nil {
		t.Fatal(err)
	}
	clock := &testClock{now: time.Now()}
	app.core.now = clock.Now
	ctx := context.Background()
	invite, err := app.Invite()
	if err != nil {
		t.Fatal(err)
	}
	results := make(chan Binding, 2)
	for _, id := range []string{testID, secondID} {
		go func() {
			b, e := app.claim(ctx, id, testSecret, invite.Invite)
			if e != nil && !errors.Is(e, errInvitation) {
				t.Errorf("claim: %v", e)
			}
			results <- b
		}()
	}
	a, b := <-results, <-results
	if (a.ID == "") == (b.ID == "") {
		t.Fatal("expected exactly one winner")
	}
	if a.ID == "" {
		a = b
	}
	if !routeRE.MatchString(a.Route) {
		t.Fatal("incorrect route format")
	}
	another := "aaaaaaaabbbbbbbb"
	second, _ := app.Invite()
	if _, err := app.claim(ctx, another, otherSecret, second.Invite); err != errCapacity {
		t.Fatalf("capacity: %v", err)
	}
	if _, err := app.claim(ctx, a.ID, otherSecret, second.Invite); err != errAuth {
		t.Fatal("secret replaced")
	}
	if err := app.Close(); err != nil {
		t.Fatal(err)
	}
	disk, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range []string{testSecret, invite.Invite, second.Invite} {
		if bytes.Contains(disk, []byte(s)) {
			t.Fatal("plaintext in DB")
		}
	}
	if wrong, e := OpenLeases(path); e == nil {
		_ = wrong.Close()
		t.Fatal("opened private DB as managed")
	}
	wrongID := privateID
	wrongID.InstanceID = strings.Repeat("a", 32)
	if wrong, e := OpenStandalone(path, wrongID, 1, false, logger); e == nil {
		_ = wrong.Close()
		t.Fatal("accepted foreign instance")
	}
	app, err = OpenStandalone(path, privateID, 1, false, logger)
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	renewed, err := app.claim(ctx, a.ID, testSecret, "")
	if err != nil || renewed.Route != a.Route {
		t.Fatal("lost retry identity")
	}
	if err := app.release(a.ID, testSecret); err != nil {
		t.Fatal(err)
	}
	if _, err := app.claim(ctx, a.ID, testSecret, second.Invite); err != errAuth {
		t.Fatal("released ID reused")
	}
	replacement, err := app.claim(ctx, another, otherSecret, second.Invite)
	if err != nil || replacement.Route == a.Route {
		t.Fatalf("capacity rollback or route isolation: %v", err)
	}
}

func TestStandalonePrivateSurfaceAndFailures(t *testing.T) {
	app, h := newPrivate(t, 2)
	clock := &testClock{now: time.Now()}
	app.core.now = clock.Now
	get := func(path string) callResult { return h.call("GET", path, callOptions{host: authority}) }
	health := get(healthPath)
	h.expectStatus(health, 200, "health")
	if health.body["publicOrigin"] != privateID.PublicOrigin || health.body["instanceId"] != privateID.InstanceID || len(health.body) != 4 {
		t.Fatal("health leaked or missing fields")
	}
	for _, p := range []string{"/", "/admin", "/v1/relay/observed", "/v1/rendezvous/abc", "/account", "/ios/v1"} {
		h.expectStatus(get(p), 404, p)
	}
	h.expectStatus(h.call("GET", healthPath, callOptions{host: "relay.example.org"}), 421, "wrong port")
	h.expectStatus(get(healthPath+"?token=x"), 400, "query")
	inv, _ := app.Invite()
	body := map[string]string{"id": testID, "instanceId": privateID.InstanceID, "secret": testSecret}
	send := func() callResult { return h.call("PUT", claimPath, callOptions{body: body, host: authority}) }
	h.expectError(send(), 404, "unknown-id", "no invitation")
	body["invite"] = inv.Invite
	body["grant"] = ""
	h.expectError(send(), 400, "invalid-params", "grant present")
	delete(body, "grant")
	body["instanceId"] = strings.Repeat("c", 32)
	h.expectError(send(), 409, "instance-mismatch", "wrong instance")
	body["instanceId"] = privateID.InstanceID
	clock.Advance(600 * time.Second)
	h.expectError(send(), 403, "invite-invalid", "expired invitation")
	inv, _ = app.Invite()
	body["invite"] = inv.Invite
	if err := app.CancelInvites(); err != nil {
		t.Fatal(err)
	}
	h.expectError(send(), 403, "invite-invalid", "cancelled invitation")
	inv, _ = app.Invite()
	body["invite"] = inv.Invite
	res := send()
	h.expectStatus(res, 200, "claim")
	delete(body, "invite")
	renewed := send()
	h.expectStatus(renewed, 200, "renew")
	if renewed.body["routeId"] != res.body["routeId"] || renewed.body["publicOrigin"] != privateID.PublicOrigin || renewed.body["bridge"].(map[string]any)["endpoint"] != privateID.PublicOrigin+connectorPath {
		t.Fatal("unexpected claim fields")
	}
	body["secret"] = otherSecret
	h.expectError(h.call("POST", releasePath, callOptions{body: body, host: authority}), 403, "auth-failed", "wrong owner")
	clock.Advance(24 * time.Hour)
	if app.authorized(context.Background(), testID, testSecret) != errorCodeLeaseStale {
		t.Fatal("unrenewed connector allowed")
	}
}

func privateDial(h *harness, path string, header http.Header) (*websocket.Conn, int, string) {
	dialer := websocket.Dialer{TLSClientConfig: h.server.Client().Transport.(*http.Transport).TLSClientConfig.Clone(), HandshakeTimeout: 3 * time.Second}
	if header.Get("Host") == "" {
		header.Set("Host", authority)
	}
	c, r, err := dialer.Dial("wss"+strings.TrimPrefix(h.server.URL, "https")+path, header)
	if r == nil {
		return nil, 0, err.Error()
	}
	defer r.Body.Close()
	if err == nil {
		return c, r.StatusCode, ""
	}
	var e map[string]string
	_ = json.NewDecoder(r.Body).Decode(&e)
	return nil, r.StatusCode, e["error"]
}

func TestStandaloneTLSRoutesNoFallbackOrCrosstalk(t *testing.T) {
	app, h := newPrivate(t, 2)
	clock := &testClock{now: time.Now()}
	app.core.now = clock.Now
	bind := func(id, secret string) Binding {
		inv, err := app.Invite()
		if err != nil {
			t.Fatal(err)
		}
		b, err := app.claim(context.Background(), id, secret, inv.Invite)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	a, b := bind(testID, testSecret), bind(secondID, otherSecret)
	reject := func(routes []string, status int, code string) {
		t.Helper()
		c, got, why := privateDial(h, downstreamPath, http.Header{"X-Whale-Route": routes})
		if c != nil || got != status || why != code {
			t.Fatalf("got %d %q; want %d %q", got, why, status, code)
		}
	}
	reject(nil, 400, "route-required")
	reject([]string{a.Route, a.Route}, 400, "route-required")
	reject([]string{"!"}, 400, "route-required")
	reject([]string{strings.Repeat("a", 22)}, 404, "unknown-route")
	reject([]string{a.Route}, 502, "connector-offline")
	if _, st, _ := privateDial(h, downstreamPath, http.Header{"Host": {"wrong.example.org:8848"}, "X-Whale-Route": {a.Route}}); st != 421 {
		t.Fatal("authority not enforced")
	}
	attach := func(id, secret string) *websocket.Conn {
		c, st, why := privateDial(h, connectorPath+"?id="+id, http.Header{"Authorization": {"Bearer " + secret}})
		if st != 101 {
			t.Fatalf("attach: %d %s", st, why)
		}
		t.Cleanup(func() { _ = c.Close() })
		_ = c.SetReadDeadline(time.Now().Add(4 * time.Second))
		return c
	}
	ca, cb := attach(testID, testSecret), attach(secondID, otherSecret)
	dial := func(bound Binding, connector *websocket.Conn) (*websocket.Conn, uint32) {
		ready := make(chan *websocket.Conn, 1)
		go func() {
			c, st, why := privateDial(h, downstreamPath, http.Header{"X-Whale-Route": {bound.Route}, "Authorization": {"Bearer unusable"}, "Cookie": {"private=1"}})
			if st != 101 {
				t.Errorf("upgrade: %d %s", st, why)
			}
			ready <- c
		}()
		var open controlFrame
		if err := connector.ReadJSON(&open); err != nil {
			t.Fatal(err)
		}
		if open.T != "ws-open" || open.URL != downstreamPath || open.Host != authority {
			t.Fatal("wrong connector envelope")
		}
		for _, field := range open.Headers {
			switch strings.ToLower(field[0]) {
			case "x-whale-route", "authorization", "cookie":
				t.Fatal("header leaked")
			}
		}
		if err := connector.WriteJSON(controlFrame{T: "ws-accept", ID: open.ID}); err != nil {
			t.Fatal(err)
		}
		c := <-ready
		if c == nil {
			t.Fatal("no client")
		}
		t.Cleanup(func() { _ = c.Close() })
		_ = c.SetReadDeadline(time.Now().Add(4 * time.Second))
		return c, open.ID
	}
	pa, ia := dial(a, ca)
	pb, ib := dial(b, cb)
	if err := pa.WriteMessage(websocket.BinaryMessage, []byte("only-a")); err != nil {
		t.Fatal(err)
	}
	_, p, err := ca.ReadMessage()
	if err != nil {
		t.Fatal(err)
	}
	if _, id, data, ok := decodeChunk(p); !ok || id != ia || string(data) != "only-a" {
		t.Fatal("A did not reach A")
	}
	if err := app.Revoke(a.Route); err != nil {
		t.Fatal(err)
	}
	if _, _, err := pa.ReadMessage(); err == nil {
		t.Fatal("A still alive")
	}
	if _, _, err := ca.ReadMessage(); err == nil {
		t.Fatal("connector A still alive")
	}
	reject([]string{a.Route}, 404, "unknown-route")
	if _, st, _ := privateDial(h, connectorPath+"?id="+testID, http.Header{"Authorization": {"Bearer " + testSecret}}); st != 403 {
		t.Fatal("revoked connector attached")
	}
	if err := cb.WriteMessage(websocket.BinaryMessage, encodeChunk(chunkWSText, ib, []byte("only-b"))); err != nil {
		t.Fatal(err)
	}
	_, p, err = pb.ReadMessage()
	if err != nil || string(p) != "only-b" {
		t.Fatalf("B affected by A: %v", err)
	}
	clock.Advance(ClaimTTL)
	if err := app.Expire(); err != nil {
		t.Fatal(err)
	}
	if _, _, err := pb.ReadMessage(); err == nil {
		t.Fatal("expired B still alive")
	}
	reject([]string{b.Route}, 403, "lease-stale")
}

func TestManagedIgnoresStandaloneRouteOverride(t *testing.T) {
	h := newHarness(t, nil)
	a := h.attachOK(testID, testSecret)
	_ = h.attachOK(secondID, otherSecret)
	done := make(chan error, 1)
	go func() {
		c, resp, err := websocket.DefaultDialer.Dial(wsURL(h.server.URL)+downstreamPath, http.Header{
			"Host": {testID + testSuffix}, "X-Whale-Route": {strings.Repeat("a", 22)},
		})
		if resp != nil {
			_ = resp.Body.Close()
		}
		if c != nil {
			_ = c.Close()
		}
		done <- err
	}()
	frame := a.expectControl("ws-open")
	if frame.Host != testID+testSuffix {
		t.Fatal("managed target changed")
	}
	for _, h := range frame.Headers {
		if strings.EqualFold(h[0], "x-whale-route") {
			t.Fatal("forwarded private routing metadata")
		}
	}
	a.sendControl(map[string]any{"t": "ws-accept", "id": frame.ID})
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestPrivateWriteTurnDoesNotStarveReadyStream(t *testing.T) {
	var q privateWrites
	<-q.enqueue() // A starts writing.
	b := q.enqueue()
	select {
	case <-b:
		t.Fatal("two concurrent writers")
	default:
	}
	q.leave()
	a := q.enqueue() // A is ready again, but B was waiting.
	select {
	case <-b:
	default:
		t.Fatal("B did not get its turn")
	}
	select {
	case <-a:
		t.Fatal("A overtook B")
	default:
	}
	q.leave()
	select {
	case <-a:
	default:
		t.Fatal("A was starved")
	}
	q.leave()
}

func TestPrivateBudgetReturnedOnAbort(t *testing.T) {
	b := &byteBudget{}
	sock := &connectorSocket{private: &privateWrites{budget: b}}
	if !b.reserve(privateBufferLimit - 100) {
		t.Fatal("budget unavailable")
	}
	st := newWSStream(1, sock)
	st.push(chunkWSText, make([]byte, 1, 90))
	st.push(chunkWSText, make([]byte, 1, 12))
	select {
	case <-st.abort:
	default:
		t.Fatal("backing capacity bypassed limit")
	}
	st.dispose()
	st.push(chunkWSText, make([]byte, 1))
	if got := b.used.Load(); got != privateBufferLimit-100 {
		t.Fatalf("leaked reservation: %d", got)
	}
}
